package aasmaan.player.player

import android.content.Context
import android.media.audiofx.LoudnessEnhancer
import android.net.Uri
import android.util.Base64
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.MimeTypes
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.drm.DefaultDrmSessionManager
import androidx.media3.exoplayer.drm.DrmSessionManager
import androidx.media3.exoplayer.drm.FrameworkMediaDrm
import androidx.media3.exoplayer.drm.LocalMediaDrmCallback
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.MergingMediaSource
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import aasmaan.player.PlayRequest
import aasmaan.player.app
import aasmaan.player.download.LivePlaylist
import aasmaan.player.download.LiveReaders

/**
 * The one ExoPlayer, process-wide, so the activity, PiP and the background
 * media session all drive the same instance.
 *
 *  - HARDWARE FIRST. Platform MediaCodec decoders are tried before the ffmpeg
 *    extension (EXTENSION_RENDERER_MODE_ON puts extensions after platform),
 *    and decoder fallback is on, so a codec the chip cannot do drops to the
 *    next decoder instead of failing.
 *  - Every request carries the WebView's cookies (MuxHttp's jar), so a
 *    stream behind the multiplexer is the same device as the page.
 */
@OptIn(UnstableApi::class)
object PlayerEngine {
    private var exo: ExoPlayer? = null
    lateinit var trackSelector: DefaultTrackSelector; private set
    private var loudness: LoudnessEnhancer? = null

    /** Keys for the current item, read by the DRM provider at load time. */
    @Volatile private var clearKeys: Map<String, String> = emptyMap()
    @Volatile private var headers: Map<String, String> = emptyMap()
    /** Headers a direct source asked for (Referer…). One set per title: parts share an origin. */
    @Volatile private var partHeaders: Map<String, String> = emptyMap()

    /** 0 = off; up to 1000 mB (+10 dB), the "volume over 100%" gesture. */
    var boostMillibels: Int = 0
        set(v) {
            field = v.coerceIn(0, 1000)
            applyBoost()
        }

    fun get(context: Context): ExoPlayer = exo ?: build(context.applicationContext).also { exo = it }

    val current: ExoPlayer? get() = exo

    private fun build(ctx: Context): ExoPlayer {
        onReleased = { id -> Thread { ctx.app.downloads.discardJoined(id) }.start() }
        val prefs = ctx.app.prefs
        val http = OkHttpDataSource.Factory(ctx.app.http.client).also { f ->
            f.setDefaultRequestProperties(emptyMap())
        }
        val headerAware = object : androidx.media3.datasource.DataSource.Factory {
            override fun createDataSource() = http.createDataSource().also { ds ->
                headers.forEach { (k, v) -> ds.setRequestProperty(k, v) }
                partHeaders.forEach { (k, v) -> ds.setRequestProperty(k, v) }
            }
        }
        // `muxdl:` is a download still arriving; everything else is the usual stack.
        val dataSource = GrowingFileDataSource.Router(ctx, DefaultDataSource.Factory(ctx, headerAware))

        val mediaSources = DefaultMediaSourceFactory(ctx)
            .setDataSourceFactory(dataSource)
            .setDrmSessionManagerProvider { item -> drmFor(item) }

        trackSelector = DefaultTrackSelector(ctx).apply {
            parameters = buildUponParameters()
                .setPreferredAudioLanguage(prefs.preferredAudioLang.ifBlank { null })
                .setPreferredTextLanguage(prefs.preferredSubLang.ifBlank { null })
                // Let the chip decide: never cap resolution to the screen.
                .setViewportSizeToPhysicalDisplaySize(ctx, false)
                .setForceHighestSupportedBitrate(false)
                .build()
        }

        val renderers = DefaultRenderersFactory(ctx)
            .setEnableDecoderFallback(true)
            .setExtensionRendererMode(
                if (prefs.ffmpegAudio) DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON
                else DefaultRenderersFactory.EXTENSION_RENDERER_MODE_OFF,
            )

        val load = DefaultLoadControl.Builder()
            .setBufferDurationsMs(30_000, 120_000, 1_500, 3_000)
            .build()

        return ExoPlayer.Builder(ctx, renderers)
            .setMediaSourceFactory(JoinedAudio(mediaSources))
            .setTrackSelector(trackSelector)
            .setLoadControl(load)
            .setAudioAttributes(
                AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MOVIE).build(),
                true,
            )
            .setHandleAudioBecomingNoisy(true)
            .setWakeMode(C.WAKE_MODE_NETWORK)
            .setSeekBackIncrementMs(prefs.seekStepSec * 1000L)
            .setSeekForwardIncrementMs(prefs.seekStepSec * 1000L)
            .build().also { p ->
                p.addListener(object : Player.Listener {
                    override fun onAudioSessionIdChanged(audioSessionId: Int) {
                        loudness?.release()
                        loudness = runCatching { LoudnessEnhancer(audioSessionId) }.getOrNull()
                        applyBoost()
                    }
                })
            }
    }

    /** An item tagged with a sound address plays its picture and that, as one. */
    private class JoinedAudio(private val inner: MediaSource.Factory) : MediaSource.Factory by inner {
        override fun createMediaSource(mediaItem: MediaItem): MediaSource {
            val picture = inner.createMediaSource(mediaItem)
            val sound = mediaItem.localConfiguration?.tag as? String ?: return picture
            return MergingMediaSource(picture, inner.createMediaSource(MediaItem.fromUri(sound)))
        }
    }

    private fun applyBoost() {
        val l = loudness ?: return
        runCatching {
            l.setTargetGain(boostMillibels)
            l.enabled = boostMillibels > 0
        }
    }

    private fun drmFor(item: MediaItem): DrmSessionManager {
        val keys = clearKeys
        if (item.localConfiguration?.drmConfiguration == null || keys.isEmpty()) return DrmSessionManager.DRM_UNSUPPORTED
        fun b64(hex: String): String {
            val bytes = hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
            return Base64.encodeToString(bytes, Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP)
        }
        val json = keys.entries.joinToString(",", "{\"keys\":[", "],\"type\":\"temporary\"}") { (kid, k) ->
            "{\"kty\":\"oct\",\"kid\":\"${b64(kid)}\",\"k\":\"${b64(k)}\"}"
        }
        return DefaultDrmSessionManager.Builder()
            .setUuidAndExoMediaDrmProvider(C.CLEARKEY_UUID, FrameworkMediaDrm.DEFAULT_PROVIDER)
            .build(LocalMediaDrmCallback(json.encodeToByteArray()))
    }

    /** One MediaItem per part; external subtitles ride on the first. */
    fun items(r: PlayRequest, override: String? = null): List<MediaItem> {
        clearKeys = r.clearKeys
        headers = r.headers
        // Segments being played from stay on disk, even once the MP4 is made.
        hold(r.downloadId?.takeIf { id -> r.parts.any { it.url.startsWith("${LivePlaylist.SCHEME}:") && Uri.parse(it.url).host == id } })
        val parts = if (override != null) listOf(r.parts.first().copy(url = override)) else r.parts
        partHeaders = parts.firstOrNull()?.headers.orEmpty()
        return parts.mapIndexed { i, part ->
            val b = MediaItem.Builder()
                .setUri(part.url)
                .setMediaId("${r.app}:${r.key}:$i")
                .setMediaMetadata(
                    MediaMetadata.Builder()
                        .setTitle(if (parts.size > 1) "${r.title} · ${part.title ?: "file ${i + 1}"}" else r.title)
                        .setArtist(r.subtitle)
                        .setArtworkUri(r.poster?.let(Uri::parse))
                        .build(),
                )
            mimeOf(part.url, part.mime)?.let(b::setMimeType)
            part.audioUrl?.let(b::setTag)
            if (r.clearKeys.isNotEmpty()) b.setDrmConfiguration(MediaItem.DrmConfiguration.Builder(C.CLEARKEY_UUID).build())
            if (r.live) b.setLiveConfiguration(MediaItem.LiveConfiguration.Builder().setTargetOffsetMs(8_000).build())
            if (i == 0 && r.subtitles.isNotEmpty()) {
                b.setSubtitleConfigurations(
                    r.subtitles.map { s ->
                        MediaItem.SubtitleConfiguration.Builder(Uri.parse(s.url))
                            .setMimeType(s.mime ?: subtitleMime(s.url))
                            .setLanguage(s.language)
                            .setLabel(s.label)
                            .build()
                    },
                )
            }
            b.build()
        }
    }

    fun mimeOf(url: String, declared: String?): String? {
        val d = declared?.lowercase()
        if (d != null) {
            if ("mpegurl" in d) return MimeTypes.APPLICATION_M3U8
            if ("dash" in d) return MimeTypes.APPLICATION_MPD
        }
        val path = url.substringBefore('?').lowercase()
        return when {
            path.endsWith(".m3u8") -> MimeTypes.APPLICATION_M3U8
            path.endsWith(".mpd") -> MimeTypes.APPLICATION_MPD
            else -> null
        }
    }

    fun subtitleMime(url: String): String = when (url.substringBefore('?').substringAfterLast('.').lowercase()) {
        "srt" -> MimeTypes.APPLICATION_SUBRIP
        "ass", "ssa" -> MimeTypes.TEXT_SSA
        "ttml", "xml", "dfxp" -> MimeTypes.APPLICATION_TTML
        else -> MimeTypes.TEXT_VTT
    }

    private fun hold(id: String?) {
        val before = LiveReaders.held
        LiveReaders.held = id
        if (before != null && before != id) released(before)
    }

    private var onReleased: (String) -> Unit = {}
    private fun released(id: String) = onReleased(id)

    fun release() {
        hold(null)
        loudness?.release()
        loudness = null
        exo?.release()
        exo = null
    }
}
