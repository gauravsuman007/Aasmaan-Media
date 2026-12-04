package aasmaan.player.player

import android.app.AlertDialog
import android.app.PictureInPictureParams
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.graphics.Color
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Rational
import android.view.View
import android.view.WindowManager
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.annotation.OptIn
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.CaptionStyleCompat
import androidx.media3.ui.PlayerView
import androidx.media3.ui.SubtitleView
import aasmaan.player.DirectLookup
import aasmaan.player.direct.WebLink
import aasmaan.player.direct.WebLinks
import aasmaan.player.DownloadState
import aasmaan.player.download.LocalPlayback
import aasmaan.player.download.LivePlaylist
import aasmaan.player.MuxJson
import aasmaan.player.net.MuxHttp
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import aasmaan.player.PanelItem
import aasmaan.player.PlayRequest
import aasmaan.player.PlaybackStatus
import aasmaan.player.PlayerPanel
import aasmaan.player.ProgressEntry
import aasmaan.player.R
import aasmaan.player.app
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * The built-in player. Hardware decode onto a SurfaceView, MX-style gestures,
 * continuous pinch zoom, audio / subtitle / quality / speed menus, the
 * stremio-tv & live-tv extras (info chips, plugin panels with seekable items,
 * live edge, ClearKey, fallback sources), multi-file titles as one timeline,
 * resume, PiP, background play, sleep timer, audio boost, lock.
 */
@OptIn(UnstableApi::class)
class PlayerActivity : ComponentActivity(), GestureController.Callbacks {

    private lateinit var req: PlayRequest
    private lateinit var player: ExoPlayer
    private lateinit var playerView: PlayerView
    private lateinit var gestures: GestureController
    private lateinit var audio: AudioManager

    private lateinit var controls: View
    private lateinit var indicator: TextView
    private lateinit var loading: ProgressBar
    private lateinit var seek: SeekBar
    private lateinit var elapsed: TextView
    private lateinit var total: TextView
    private lateinit var playBtn: ImageButton
    private lateinit var unlockBtn: ImageButton
    private lateinit var resumeChip: TextView
    private lateinit var speedBtn: TextView
    private lateinit var aspectBtn: TextView
    private lateinit var liveBtn: TextView
    private lateinit var partLabel: TextView

    private val ui = Handler(Looper.getMainLooper())
    override var locked = false
    private var scrubbing = false
    private var fallbackIndex = -1
    private var qualityIndex = -1
    private var speed = 1f
    private var aspect = 0 // 0 fit, 1 crop, 2 stretch, 3 16:9, 4 4:3
    private var rotationMode = 0 // 0 follow video, 1 landscape, 2 portrait, 3 sensor
    private var sleepAt = 0L
    private var sleepEndOfFile = false
    private var volumeLevel = 0f // 0..1 system volume, 1..2 boost
    private var brightness = -1f
    private var startedAt: Double? = null

    /** "direct" while fetching from the source itself; null = through the server (`req.parts`). */
    private var routeId: String? = null

    /** Seconds each part lasts, when every one is known: then the timeline is the whole title. */
    private var durations: DoubleArray? = null

    // ---- lifecycle ------------------------------------------------------------

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val json = intent.getStringExtra(EXTRA_REQUEST) ?: pending ?: return finish()
        req = runCatching { MuxJson.decodeFromString(PlayRequest.serializer(), json) }.getOrNull() ?: return finish()
        pending = json

        setContentView(R.layout.activity_player)
        immersive()
        audio = getSystemService(AUDIO_SERVICE) as AudioManager
        volumeControlStream = AudioManager.STREAM_MUSIC

        playerView = findViewById(R.id.player_view)
        controls = findViewById(R.id.controls)
        indicator = findViewById(R.id.indicator)
        loading = findViewById(R.id.loading)
        seek = findViewById(R.id.seek)
        elapsed = findViewById(R.id.elapsed)
        total = findViewById(R.id.total)
        playBtn = findViewById(R.id.btn_play)
        unlockBtn = findViewById(R.id.btn_unlock)
        resumeChip = findViewById(R.id.resume_chip)
        speedBtn = findViewById(R.id.btn_speed)
        aspectBtn = findViewById(R.id.btn_aspect)
        liveBtn = findViewById(R.id.btn_live)
        partLabel = findViewById(R.id.part_label)

        player = PlayerEngine.get(this)
        playerView.player = player
        playerView.setShutterBackgroundColor(Color.BLACK)
        applySubtitleStyle()
        gestures = GestureController(findViewById(R.id.touch), playerView, this)

        startService(Intent(this, PlaybackService::class.java))
        player.addListener(listener)
        restoreBrightness()

        wireControls()
        adaptToWidth(resources.configuration)
        // The zoom is re-clamped whenever the picture's box actually changes size
        // (fold, rotation, split screen), after layout rather than guessing when.
        playerView.addOnLayoutChangeListener { _, l, t, r, b, ol, ot, orr, ob ->
            if (r - l != orr - ol || b - t != ob - ot) playerView.post { gestures.relayout() }
        }
        findViewById<View>(R.id.up_next).setOnClickListener { playNext() }
        startWithRoute(savedInstanceState?.getDouble("pos"))

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (locked) {
                    flashUnlock()
                    return
                }
                finish()
            }
        })
        ui.post(tick)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        val json = intent.getStringExtra(EXTRA_REQUEST) ?: return
        saveProgress()
        req = MuxJson.decodeFromString(PlayRequest.serializer(), json)
        pending = json
        fallbackIndex = -1
        qualityIndex = -1
        gestures.reset()
        startWithRoute(null)
    }

    private fun load(restoreAt: Double?) {
        durations = req.parts.map { it.duration ?: -1.0 }.toDoubleArray().takeIf { d -> d.size > 1 && d.all { it > 0 } }
        findViewById<TextView>(R.id.title).text = req.title
        findViewById<TextView>(R.id.subtitle_text).apply {
            text = req.subtitle.orEmpty()
            visibility = if (req.subtitle.isNullOrBlank()) View.GONE else View.VISIBLE
        }
        buildChips()
        buildPanelButtons()
        val multi = req.parts.size > 1
        findViewById<View>(R.id.btn_prev).visibility = if (multi) View.VISIBLE else View.GONE
        findViewById<View>(R.id.btn_next).visibility = if (multi) View.VISIBLE else View.GONE
        findViewById<View>(R.id.btn_quality).visibility = View.VISIBLE
        findViewById<TextView>(R.id.btn_download).apply {
            // Hidden for a title that is already a local file.
            val local = req.parts.all { isLocal(it.url) }
            visibility = if (req.download != null && !local) View.VISIBLE else View.GONE
            text = "Download"
            isEnabled = true
        }

        val override = when {
            qualityIndex >= 0 -> req.qualities[qualityIndex].url
            fallbackIndex >= 0 -> req.fallbacks[fallbackIndex]
            else -> null
        }
        // A quality or fallback choice is a server-side source; it means "through the server".
        if (override != null) routeId = null
        val route = req.routes.firstOrNull { it.id == routeId }
        player.setMediaItems(PlayerEngine.items(if (route != null) req.copy(parts = route.parts) else req, override))
        renderRoute()
        player.prepare()
        everReady = false
        ui.removeCallbacks(startWatchdog)
        ui.postDelayed(startWatchdog, 12_000)

        // Resume: explicit position, else what this phone last saw (unless nearly finished).
        // A downloaded source remembers its own place: another copy of the title
        // may be a different cut with a different timeline.
        val stored = req.downloadId?.let { id -> app.downloads.get(id)?.let { LocalPlayback.progressOf(app, it) } }
            ?: app.progress.get(req.app, req.key).takeIf { req.localKey == null }
        if (restoreAt == null) req.downloadId?.let { app.downloads.played(it) }
        // A reload (route switch, fallback) passes where playback had got to. A
        // failure in the first second passes ~0, which must not throw away the
        // resume point the title was opened with.
        val at = restoreAt?.takeIf { it > 1 } ?: req.startAt ?: stored?.takeIf { it.position > 30 && (it.duration <= 0 || it.position < it.duration * 0.95) }?.position
        if (at != null && at > 1 && !req.live) {
            seekGlobal(at)
            startedAt = at
            showResumeChip(at)
        }
        if (restoreAt == null) {
            forgetNext()
            showArt()
        }
        player.setPlaybackSpeed(speed)
        player.playWhenReady = true
        showControls()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putDouble("pos", globalPosition())
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (app.prefs.autoPip && player.isPlaying && Build.VERSION.SDK_INT < Build.VERSION_CODES.S) enterPip()
    }

    override fun onPictureInPictureModeChanged(inPip: Boolean, newConfig: Configuration) {
        super.onPictureInPictureModeChanged(inPip, newConfig)
        if (inPip) {
            controls.visibility = View.GONE
            gestures.enabled = false
            gestures.reset()
            playerView.subtitleView?.visibility = View.GONE
        } else {
            gestures.enabled = true
            playerView.subtitleView?.visibility = View.VISIBLE
            immersive()
            // The PiP window was swiped away rather than expanded: stop, as MX does.
            if (!lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED) && !app.prefs.backgroundPlay) {
                player.pause()
            }
        }
    }

    /**
     * Folding, unfolding, rotation and split screen all land here: the activity
     * is NOT recreated, so the player, its surface and its buffer carry on.
     */
    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        adaptToWidth(newConfig)
        applyOrientation()
        applyAspect()
        if (!locked && controls.visibility == View.VISIBLE) scheduleHide()
    }

    /** Fit the control rows to a narrow cover screen or a wide inner one. */
    private fun adaptToWidth(config: Configuration) {
        val dp = resources.displayMetrics.density
        val narrow = config.screenWidthDp < 600
        for (id in intArrayOf(R.id.btn_prev, R.id.btn_rew, R.id.btn_play, R.id.btn_ff, R.id.btn_next)) {
            val v = findViewById<View>(id)
            val lp = v.layoutParams as LinearLayout.LayoutParams
            val margin = if (config.screenWidthDp < 480) 0 else (10 * dp).toInt()
            lp.marginStart = margin
            lp.marginEnd = margin
            v.layoutParams = lp
        }
        // The action strip scrolls; on a narrow screen cap it so the title keeps its room.
        val strip = findViewById<View>(R.id.top_actions).parent as View
        strip.layoutParams = strip.layoutParams.apply {
            width = if (narrow) (config.screenWidthDp * 0.6f * dp).toInt() else LinearLayout.LayoutParams.WRAP_CONTENT
        }
        // The bottom row has less room too: drop the word, keep the state.
        findViewById<TextView>(R.id.btn_route).apply {
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            maxWidth = (config.screenWidthDp * (if (narrow) 0.34f else 0.5f) * dp).toInt()
        }
    }

    override fun onStop() {
        super.onStop()
        saveProgress()
        val pip = Build.VERSION.SDK_INT >= 24 && isInPictureInPictureMode
        if (!pip && !app.prefs.backgroundPlay && !isFinishing) player.pause()
    }

    override fun onDestroy() {
        ui.removeCallbacksAndMessages(null)
        if (::player.isInitialized) {
            saveProgress()
            player.removeListener(listener)
            playerView.player = null
            if (isFinishing) {
                pending = null
                player.stop()
                player.clearMediaItems()
                stopService(Intent(this, PlaybackService::class.java))
                PlayerEngine.release()
            }
        }
        super.onDestroy()
    }

    // ---- player events ----------------------------------------------------------

    private val listener = object : Player.Listener {
        override fun onIsPlayingChanged(isPlaying: Boolean) {
            playBtn.setImageResource(if (isPlaying) R.drawable.ic_pause else R.drawable.ic_play)
            if (isPlaying) scheduleHide() else showControls(keep = true)
            updatePipParams()
            if (!isPlaying) saveProgress()
        }

        override fun onPlaybackStateChanged(state: Int) {
            loading.visibility = if (state == Player.STATE_BUFFERING) View.VISIBLE else View.GONE
            if (state == Player.STATE_READY) everReady = true
            if (state == Player.STATE_ENDED) {
                saveProgress(ended = true)
                val stop = sleepEndOfFile
                sleepEndOfFile = false
                if (!stop && hasNext()) playNext() else showControls(keep = true)
            }
        }

        override fun onMediaItemTransition(item: androidx.media3.common.MediaItem?, reason: Int) {
            if (sleepEndOfFile && reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO) {
                player.pause()
                sleepEndOfFile = false
                toast("Sleep timer: paused")
            }
            updatePartLabel()
        }

        override fun onRenderedFirstFrame() {
            findViewById<View>(R.id.art).visibility = View.GONE
        }

        override fun onVideoSizeChanged(size: VideoSize) {
            applyAspect()
            applyOrientation()
            updatePipParams()
            playerView.post { gestures.relayout() }
        }

        override fun onTracksChanged(tracks: Tracks) {
            applyHdrMode(tracks)
            findViewById<View>(R.id.btn_audio).visibility =
                if (tracks.groups.count { it.type == C.TRACK_TYPE_AUDIO } > 1 || tracks.groups.any { it.type == C.TRACK_TYPE_AUDIO && it.length > 1 }) View.VISIBLE else View.GONE
        }

        override fun onPlayerError(error: PlaybackException) {
            val pos = globalPosition()
            // A direct link the source refused (expired, IP-bound, geo-blocked):
            // the server can still fetch it, so go there without asking.
            if (routeId != null && app.prefs.routeMode == "direct") {
                // "Direct only": a refused link is not an excuse to use the server.
                val video = req.ytId
                if (video != null) cannotPlayVideo(video, error.errorCodeName) { retryDirect(pos) }
                else sourceFailed(error, pos)
                return
            }
            if (routeId != null) {
                saveProgress()
                routeId = null
                toast("Direct stream failed — playing through the server")
                load(pos)
                return
            }
            // The server may know why (a deleted release being fetched again).
            explainFailure(pos) { sourceFailed(error, pos) }
        }

        private fun sourceFailed(error: PlaybackException, pos: Double) {
            // Try the next source by itself before bothering anyone.
            if (fallbackIndex + 1 < req.fallbacks.size) {
                fallbackIndex++
                toast("Source failed, trying another (${fallbackIndex + 1}/${req.fallbacks.size})")
                load(pos)
                return
            }
            req.ytId?.let { video ->
                cannotPlayVideo(video, error.errorCodeName) { fallbackIndex = -1; load(pos) }
                return
            }
            AlertDialog.Builder(this@PlayerActivity, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle("Can't play this")
                .setMessage("${error.errorCodeName}\n${error.cause?.message ?: error.message.orEmpty()}")
                .setPositiveButton("Retry") { _, _ -> fallbackIndex = -1; load(pos) }
                .setNeutralButton("Open in…") { _, _ -> ExternalPlayer.open(this@PlayerActivity, req, pos); finish() }
                .setNegativeButton("Close") { _, _ -> finish() }
                .show()
        }
    }

    // ---- why it will not play ----------------------------------------------------

    private var everReady = false
    private var problemDialog: AlertDialog? = null

    /** Null when there is nothing to ask or no answer. */
    private suspend fun askStatus(): PlaybackStatus? {
        val url = req.statusUrl ?: return null
        val part = player.currentMediaItemIndex
        return withContext(Dispatchers.IO) {
            runCatching {
                // The check may itself send a release back to the provider: allow it time.
                app.http.get("$url${if ('?' in url) '&' else '?'}part=$part").use { r ->
                    if (!r.isSuccessful || MuxHttp.looksLikeLoginPage(r)) null
                    else MuxJson.decodeFromString(PlaybackStatus.serializer(), r.body.string())
                }
            }.getOrNull()
        }
    }

    private fun showProblem(status: PlaybackStatus, pos: Double) {
        if (isFinishing || problemDialog?.isShowing == true) return
        player.stop()
        loading.visibility = View.GONE
        problemDialog = dialog()
            .setTitle(if (status.state == "recaching") "Being fetched again" else "Can't play this")
            .setMessage(status.message)
            .setCancelable(false)
            .setPositiveButton("Retry") { _, _ -> load(pos) }
            .setNegativeButton("Close") { _, _ -> finish() }
            .show()
    }

    private fun explainFailure(pos: Double, otherwise: () -> Unit) {
        lifecycleScope.launch {
            val status = askStatus()
            if (isFinishing) return@launch
            if (status != null && !status.playable) showProblem(status, pos) else otherwise()
        }
    }

    /** Still nothing after a while is a failure ExoPlayer may never report. */
    private val startWatchdog = Runnable {
        if (everReady || isFinishing) return@Runnable
        val asked = req
        lifecycleScope.launch {
            val status = askStatus()
            if (!everReady && !isFinishing && asked === req && status != null && !status.playable) {
                showProblem(status, globalPosition())
            }
        }
    }

    // ---- timeline (seconds of the WHOLE title) ------------------------------------

    private fun offsetOf(index: Int): Double = durations?.take(index)?.sum() ?: 0.0

    fun globalPosition(): Double = offsetOf(player.currentMediaItemIndex) + player.currentPosition / 1000.0

    fun totalDuration(): Double {
        durations?.let { return it.sum() }
        val d = player.duration
        return if (d == C.TIME_UNSET) 0.0 else d / 1000.0
    }

    fun seekGlobal(sec: Double) {
        val d = durations
        if (d == null) {
            player.seekTo((sec * 1000).toLong().coerceAtLeast(0))
            return
        }
        var rest = sec.coerceIn(0.0, d.sum() - 0.5)
        for (i in d.indices) {
            if (rest < d[i] || i == d.lastIndex) {
                player.seekTo(i, (rest * 1000).toLong())
                return
            }
            rest -= d[i]
        }
    }

    private var lockTouched = 0L

    private val tick = object : Runnable {
        override fun run() {
            if (!scrubbing) renderTime()
            renderUpNext()
            renderDownloadWait()
            if (growingId() != null) renderRoute()
            if (sleepAt > 0 && System.currentTimeMillis() >= sleepAt) {
                sleepAt = 0
                player.pause()
                toast("Sleep timer: paused")
            }
            if (player.isPlaying && System.currentTimeMillis() - lastSave > 15_000) saveProgress()
            // Watching counts as using the app: an unlocked downloads section stays unlocked.
            if (player.isPlaying && System.currentTimeMillis() - lockTouched > 5_000) {
                lockTouched = System.currentTimeMillis()
                app.locks.touch(req.app)
            }
            ui.postDelayed(this, 500)
        }
    }

    // ---- the title's art while it loads --------------------------------------------

    private fun showArt() {
        val view = findViewById<ImageView>(R.id.art)
        view.setImageDrawable(null)
        view.visibility = View.GONE
        val asked = req
        val url = asked.poster ?: return
        view.visibility = View.VISIBLE
        lifecycleScope.launch {
            val picture = withContext(Dispatchers.IO) { NextEpisode.bitmap(app, url) }
            if (req.poster == asked.poster && picture != null) view.setImageBitmap(picture)
        }
    }

    // ---- the next episode ------------------------------------------------------------

    private var upNext: UpNext? = null
    private var nextJob: Job? = null
    private var nextAsked = false
    /** Wanted before it had arrived: start it the moment it does. */
    private var nextWanted = false

    private fun forgetNext() {
        nextJob?.cancel()
        upNext = null
        nextAsked = false
        nextWanted = false
        findViewById<View>(R.id.up_next).visibility = View.GONE
    }

    private fun hasNext() = !req.live && (upNext != null || req.nextUrl != null || req.downloadId != null)

    private fun fetchNext() {
        if (nextAsked) return
        nextAsked = true
        val asked = req
        nextJob = lifecycleScope.launch {
            val found = withContext(Dispatchers.IO) { NextEpisode.find(app, asked) }
            upNext = found
            if (!nextWanted) return@launch
            nextWanted = false
            if (found != null) playNext() else {
                loading.visibility = View.GONE
                showControls(keep = true)
            }
        }
    }

    private fun playNext() {
        val next = upNext
        if (next == null) {
            if (nextAsked && nextJob?.isCompleted == true) {
                // Asked, and there is none.
                showControls(keep = true)
                return
            }
            nextWanted = true
            loading.visibility = View.VISIBLE
            fetchNext()
            return
        }
        // Moving on counts as having watched this one.
        saveProgress(ended = true)
        req = next.request
        pending = MuxJson.encodeToString(PlayRequest.serializer(), req)
        fallbackIndex = -1
        qualityIndex = -1
        routeId = null
        resumeChip.visibility = View.GONE
        gestures.reset()
        // Not the old picture's end while the new source is looked up.
        player.stop()
        player.clearMediaItems()
        startWithRoute(null)
    }

    /** The card over the last stretch of an episode. */
    private fun renderUpNext() {
        val card = findViewById<View>(R.id.up_next)
        val total = totalDuration()
        val left = total - globalPosition()
        val near = !req.live && total > 120 && player.playbackState != Player.STATE_IDLE
        if (near && left <= UP_NEXT_SECONDS + 15) fetchNext()
        val next = upNext
        val inPip = Build.VERSION.SDK_INT >= 24 && isInPictureInPictureMode
        val show = near && next != null && left <= UP_NEXT_SECONDS && !locked && !inPip
        if (show && card.visibility != View.VISIBLE) {
            findViewById<ImageView>(R.id.up_next_art).apply {
                setImageBitmap(next!!.art)
                visibility = if (next.art == null) View.GONE else View.VISIBLE
            }
            findViewById<TextView>(R.id.up_next_label).text = "Next episode · ${next!!.label}"
            findViewById<TextView>(R.id.up_next_title).text = next.title
        }
        card.visibility = if (show) View.VISIBLE else View.GONE
    }

    /** Set while the title is a download still arriving. */
    private fun growingId(): String? =
        req.parts.firstOrNull { it.url.startsWith("${GrowingFileDataSource.SCHEME}:") || it.url.startsWith("${LivePlaylist.SCHEME}:") }
            ?.let { android.net.Uri.parse(it.url).host }

    private var waitingShown = false

    /** Buffering on a download means "waiting for the downloader": say how far it is. */
    private fun renderDownloadWait() {
        val id = growingId() ?: return
        val entry = app.downloads.get(id)
        val waiting = entry != null && entry.meta.state != DownloadState.DONE && player.playbackState == Player.STATE_BUFFERING
        if (!waiting) {
            if (waitingShown) indicator.visibility = View.GONE
            waitingShown = false
            return
        }
        val now = app.downloads.live.value[id]
        val done = now?.done ?: entry!!.meta.bytesDone
        val all = now?.total ?: entry!!.meta.bytesTotal
        val pct = if (all > 0) " · ${(done * 100 / all)}% downloaded" else ""
        indicator.text = when (entry!!.meta.state) {
            DownloadState.PAUSED -> "Download paused$pct\nResume it from Downloads"
            DownloadState.ERROR, DownloadState.NEEDS_LOGIN -> "Download stopped$pct\n${entry.meta.error.orEmpty()}"
            DownloadState.QUEUED -> "Waiting for the download to start$pct"
            else -> "Waiting for the download$pct" + (now?.speed()?.ifBlank { null }?.let { "\n$it" } ?: "")
        }
        indicator.visibility = View.VISIBLE
        ui.removeCallbacks(hideIndicator)
        waitingShown = true
    }

    private fun renderTime() {
        val live = player.isCurrentMediaItemLive
        liveBtn.visibility = if (live) View.VISIBLE else View.GONE
        val tot = totalDuration()
        val pos = globalPosition()
        if (live && !player.isCurrentMediaItemSeekable) {
            elapsed.text = "LIVE"
            total.text = ""
            seek.isEnabled = false
            return
        }
        seek.isEnabled = true
        elapsed.text = fmt(pos)
        total.text = if (live) "-" + fmt((tot - pos).coerceAtLeast(0.0)) else fmt(tot)
        if (tot > 0) {
            seek.progress = ((pos / tot) * 1000).toInt()
            val buffered = offsetOf(player.currentMediaItemIndex) + player.bufferedPosition / 1000.0
            seek.secondaryProgress = ((buffered / tot) * 1000).toInt()
        }
    }

    private var lastSave = 0L

    private fun saveProgress(ended: Boolean = false) {
        if (!::req.isInitialized || req.live || req.key.isBlank()) return
        val tot = totalDuration()
        val pos = if (ended) tot else globalPosition()
        if (pos < 5 && !ended) return
        lastSave = System.currentTimeMillis()
        app.progress.put(ProgressEntry(req.app, req.key, pos, tot, System.currentTimeMillis()), req.progressUrl)
        req.localKey?.let { app.progress.put(ProgressEntry(req.app, it, pos, tot, System.currentTimeMillis()), null) }
    }

    // ---- controls -----------------------------------------------------------------

    private fun wireControls() {
        findViewById<View>(R.id.btn_back).setOnClickListener { finish() }
        playBtn.setOnClickListener { togglePlay() }
        findViewById<View>(R.id.btn_rew).setOnClickListener { stepSeek(-1) }
        findViewById<View>(R.id.btn_ff).setOnClickListener { stepSeek(1) }
        findViewById<View>(R.id.btn_prev).setOnClickListener {
            val i = player.currentMediaItemIndex
            if (player.currentPosition > 5000 || i == 0) player.seekTo(i, 0) else player.seekTo(i - 1, 0)
        }
        findViewById<View>(R.id.btn_next).setOnClickListener {
            if (player.hasNextMediaItem()) player.seekToNextMediaItem()
        }
        findViewById<View>(R.id.btn_audio).setOnClickListener { audioMenu() }
        findViewById<View>(R.id.btn_subs).setOnClickListener { subtitleMenu() }
        findViewById<View>(R.id.btn_quality).setOnClickListener { qualityMenu() }
        speedBtn.setOnClickListener { speedMenu() }
        findViewById<View>(R.id.btn_more).setOnClickListener { moreMenu() }
        findViewById<View>(R.id.btn_pip).setOnClickListener { enterPip() }
        findViewById<View>(R.id.btn_external).setOnClickListener {
            if (growingId() != null) {
                toast("Another player can open this once the download has finished")
                return@setOnClickListener
            }
            player.pause()
            ExternalPlayer.open(this, req, globalPosition())
        }
        findViewById<TextView>(R.id.btn_download).setOnClickListener { v ->
            val d = req.download ?: return@setOnClickListener
            app.downloads.enqueue(d)
            (v as TextView).text = "Queued"
            v.isEnabled = false
            toast(if (app.prefs.wifiOnly) "Download queued (Wi-Fi only)" else "Download queued")
        }
        findViewById<View>(R.id.btn_lock).setOnClickListener { lockControls(true) }
        unlockBtn.setOnClickListener { lockControls(false) }
        aspectBtn.setOnClickListener {
            aspect = (aspect + 1) % ASPECTS.size
            gestures.reset()
            applyAspect()
            flash(ASPECTS[aspect])
        }
        findViewById<View>(R.id.btn_rotate).setOnClickListener {
            rotationMode = (rotationMode + 1) % 4
            applyOrientation()
            flash(arrayOf("Rotation: follow video", "Landscape", "Portrait", "Auto-rotate")[rotationMode])
        }
        liveBtn.setOnClickListener { player.seekToDefaultPosition() }
        findViewById<View>(R.id.btn_route).setOnClickListener { routeMenu() }
        resumeChip.setOnClickListener {
            seekGlobal(0.0)
            resumeChip.visibility = View.GONE
        }

        seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar, p: Int, fromUser: Boolean) {
                if (fromUser) elapsed.text = fmt(totalDuration() * p / 1000.0)
            }

            override fun onStartTrackingTouch(s: SeekBar) {
                scrubbing = true
                ui.removeCallbacks(hide)
            }

            override fun onStopTrackingTouch(s: SeekBar) {
                scrubbing = false
                seekGlobal(totalDuration() * s.progress / 1000.0)
                scheduleHide()
            }
        })
        updatePartLabel()
    }

    private fun updatePartLabel() {
        partLabel.text = if (req.parts.size > 1) "File ${player.currentMediaItemIndex + 1}/${req.parts.size}" else ""
    }

    private fun togglePlay() {
        if (player.playbackState == Player.STATE_ENDED) {
            seekGlobal(0.0)
            player.play()
        } else if (player.isPlaying) player.pause() else player.play()
    }

    private fun stepSeek(dir: Int) {
        val step = app.prefs.seekStepSec.toDouble()
        seekGlobal((globalPosition() + dir * step).coerceAtLeast(0.0))
        flash(if (dir < 0) "« ${step.toInt()}s" else "${step.toInt()}s »")
    }

    private val hide = Runnable {
        if (player.isPlaying && !scrubbing) controls.visibility = View.GONE
    }

    private fun showControls(keep: Boolean = false) {
        if (locked) return
        controls.visibility = View.VISIBLE
        renderTime()
        ui.removeCallbacks(hide)
        if (!keep) scheduleHide()
    }

    private fun scheduleHide() {
        ui.removeCallbacks(hide)
        ui.postDelayed(hide, 3500)
    }

    private fun lockControls(on: Boolean) {
        locked = on
        if (on) {
            controls.visibility = View.GONE
            flashUnlock()
            requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LOCKED
        } else {
            unlockBtn.visibility = View.GONE
            applyOrientation()
            showControls()
        }
    }

    private fun flashUnlock() {
        unlockBtn.visibility = View.VISIBLE
        ui.removeCallbacks(hideUnlock)
        ui.postDelayed(hideUnlock, 2500)
    }

    private val hideUnlock = Runnable { if (locked) unlockBtn.visibility = View.GONE }

    private fun showResumeChip(at: Double) {
        resumeChip.text = "Resumed at ${fmt(at)} · Start over"
        resumeChip.visibility = View.VISIBLE
        ui.postDelayed({ resumeChip.visibility = View.GONE }, 7000)
    }

    // ---- gestures ---------------------------------------------------------------

    override val brightnessEnabled get() = app.prefs.gestureBrightness
    override val volumeEnabled get() = app.prefs.gestureVolume
    override val seekEnabled get() = app.prefs.gestureSeek && (!player.isCurrentMediaItemLive || player.isCurrentMediaItemSeekable)

    override fun onTap() {
        if (locked) {
            flashUnlock()
            return
        }
        if (controls.visibility == View.VISIBLE) {
            controls.visibility = View.GONE
        } else showControls()
    }

    override fun onDoubleTap(zone: Int) {
        when (zone) {
            0 -> togglePlay()
            else -> stepSeek(zone)
        }
    }

    override fun seekSpanSec(): Double {
        val t = totalDuration()
        return if (t <= 0) 120.0 else t.coerceIn(60.0, 600.0)
    }

    override fun onSeekPreview(deltaSec: Double) {
        val target = (globalPosition() + deltaSec).coerceIn(0.0, totalDuration().takeIf { it > 0 } ?: Double.MAX_VALUE)
        val sign = if (deltaSec >= 0) "+" else "-"
        indicator.text = "$sign${fmt(abs(deltaSec))}\n${fmt(target)}"
        indicator.visibility = View.VISIBLE
    }

    override fun onSeekCommit(deltaSec: Double) {
        indicator.visibility = View.GONE
        if (abs(deltaSec) >= 1) seekGlobal((globalPosition() + deltaSec).coerceAtLeast(0.0))
    }

    override fun onBrightness(delta: Float) {
        if (brightness < 0) brightness = currentSystemBrightness()
        brightness = (brightness + delta).coerceIn(0.01f, 1f)
        window.attributes = window.attributes.apply { screenBrightness = brightness }
        indicator.text = "☀ ${(brightness * 100).roundToInt()}%"
        indicator.visibility = View.VISIBLE
    }

    override fun onVolume(delta: Float) {
        val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC).toFloat()
        if (volumeLevel <= 0f && PlayerEngine.boostMillibels == 0) volumeLevel = audio.getStreamVolume(AudioManager.STREAM_MUSIC) / max
        volumeLevel = (volumeLevel + delta).coerceIn(0f, 2f)
        if (volumeLevel <= 1f) {
            audio.setStreamVolume(AudioManager.STREAM_MUSIC, (volumeLevel * max).roundToInt(), 0)
            PlayerEngine.boostMillibels = 0
        } else {
            audio.setStreamVolume(AudioManager.STREAM_MUSIC, max.toInt(), 0)
            PlayerEngine.boostMillibels = ((volumeLevel - 1f) * 1000).toInt()
        }
        indicator.text = if (volumeLevel > 1f) "🔊 ${(volumeLevel * 100).roundToInt()}% boost" else "🔊 ${(volumeLevel * 100).roundToInt()}%"
        indicator.visibility = View.VISIBLE
    }

    override fun onVerticalEnd() {
        indicator.visibility = View.GONE
        if (brightness > 0) app.prefs.lastBrightness = brightness
    }

    override fun onLongPress(down: Boolean) {
        if (down) {
            player.setPlaybackSpeed(2f)
            indicator.text = "2× ▶▶"
            indicator.visibility = View.VISIBLE
        } else {
            player.setPlaybackSpeed(speed)
            indicator.visibility = View.GONE
        }
    }

    override fun onZoom(scale: Float, fill: Boolean) {
        if (scale <= 1f) {
            flash("Fit")
            return
        }
        indicator.text = if (fill) "Fill screen" else "${(scale * 100).roundToInt()}%"
        indicator.visibility = View.VISIBLE
        ui.removeCallbacks(hideIndicator)
        ui.postDelayed(hideIndicator, 700)
    }

    private val hideIndicator = Runnable { indicator.visibility = View.GONE }

    private fun flash(text: String) {
        indicator.text = text
        indicator.visibility = View.VISIBLE
        ui.removeCallbacks(hideIndicator)
        ui.postDelayed(hideIndicator, 900)
    }

    private fun currentSystemBrightness(): Float = runCatching {
        Settings.System.getInt(contentResolver, Settings.System.SCREEN_BRIGHTNESS) / 255f
    }.getOrDefault(0.5f)

    private fun restoreBrightness() {
        val b = app.prefs.lastBrightness
        if (b > 0 && app.prefs.gestureBrightness) {
            brightness = b
            window.attributes = window.attributes.apply { screenBrightness = b }
        }
    }

    // ---- menus ------------------------------------------------------------------

    private fun dialog() = AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)

    private fun groupsOf(type: Int) = player.currentTracks.groups.filter { it.type == type && it.isSupported }

    private fun trackLabel(f: Format, type: Int): String {
        val parts = mutableListOf<String>()
        f.label?.takeIf { it.isNotBlank() }?.let(parts::add)
        f.language?.takeIf { it != "und" }?.let { parts.add(Locale.forLanguageTag(it).displayLanguage.ifBlank { it }) }
        if (type == C.TRACK_TYPE_AUDIO) {
            when (f.channelCount) {
                1 -> parts.add("mono"); 2 -> parts.add("stereo"); 6 -> parts.add("5.1"); 8 -> parts.add("7.1")
                else -> if (f.channelCount > 0) parts.add("${f.channelCount}ch")
            }
        }
        if (type == C.TRACK_TYPE_VIDEO && f.height > 0) parts.add("${f.height}p")
        (f.sampleMimeType ?: f.codecs)?.substringAfter('/')?.uppercase()?.let(parts::add)
        if (f.bitrate > 0) parts.add("%.1f Mbps".format(f.bitrate / 1_000_000.0))
        return parts.distinct().joinToString(" · ").ifBlank { "Track" }
    }

    private fun trackMenu(type: Int, title: String, extra: List<Pair<String, () -> Unit>> = emptyList(), withOff: Boolean = false, withAuto: Boolean = false) {
        val entries = mutableListOf<Pair<String, () -> Unit>>()
        var checked = -1
        val disabled = player.trackSelectionParameters.disabledTrackTypes.contains(type)
        if (withAuto) {
            entries += "Auto" to {
                player.trackSelectionParameters = player.trackSelectionParameters.buildUpon().clearOverridesOfType(type).build()
            }
            if (player.trackSelectionParameters.overrides.values.none { it.type == type }) checked = 0
        }
        if (withOff) {
            if (disabled) checked = entries.size
            entries += "Off" to {
                player.trackSelectionParameters = player.trackSelectionParameters.buildUpon().setTrackTypeDisabled(type, true).build()
            }
        }
        groupsOf(type).forEach { g ->
            for (i in 0 until g.length) {
                if (!g.isTrackSupported(i)) continue
                if (g.isTrackSelected(i) && !disabled && checked < 0) checked = entries.size
                val f = g.getTrackFormat(i)
                entries += trackLabel(f, type) to {
                    player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
                        .setTrackTypeDisabled(type, false)
                        .setOverrideForType(TrackSelectionOverride(g.mediaTrackGroup, i))
                        .build()
                }
            }
        }
        entries += extra
        if (entries.isEmpty()) {
            toast("No $title in this video")
            return
        }
        dialog().setTitle(title)
            .setSingleChoiceItems(entries.map { it.first }.toTypedArray(), checked) { d, which ->
                entries[which].second()
                d.dismiss()
            }.show()
    }

    private fun audioMenu() = trackMenu(C.TRACK_TYPE_AUDIO, "Audio")

    private fun subtitleMenu() = trackMenu(
        C.TRACK_TYPE_TEXT, "Subtitles",
        extra = listOf("Subtitle style…" to { subtitleStyleMenu() }),
        withOff = true,
    )

    private fun qualityMenu() {
        // Alternate sources the app offered (e.g. original / transcode / 720p mirror).
        val alt = req.qualities.mapIndexed { i, q ->
            "Source: ${q.label}" to {
                val pos = globalPosition()
                saveProgress()
                qualityIndex = i
                load(pos)
            }
        }
        if (groupsOf(C.TRACK_TYPE_VIDEO).sumOf { it.length } <= 1 && alt.isEmpty()) {
            val f = player.videoFormat
            toast(if (f != null) "Only one quality: ${trackLabel(f, C.TRACK_TYPE_VIDEO)}" else "Only one quality")
            return
        }
        trackMenu(C.TRACK_TYPE_VIDEO, "Quality", extra = alt, withAuto = true)
    }

    // ---- routing: straight from the source, or through the server ---------------

    /** Would the setting have this title play direct, if a direct route exists? */
    private fun wantDirect(): Boolean = when (app.prefs.routeMode) {
        "server" -> false
        "direct" -> true
        // A web link through the server is relayed (and tunnelled) even at home.
        // A route the app marks preferred (a cached debrid link) is taken too.
        else -> req.ytId != null || webLink() != null || req.routes.any { it.id == "direct" && it.preferred } || app.http.isRemote()
    }

    /** The current title, when it is a web link this phone can try to resolve itself. */
    private fun webLink(): WebLink? =
        if (req.live || req.parts.size != 1) null else WebLinks.parse(app.http.absolute(req.parts[0].url))

    private fun needsLookup(): Boolean =
        !lookedUp && ((req.ytId != null && req.routes.none { it.id == "direct" }) || webLink() != null || (req.directResolve != null && req.routes.none { it.id == "direct" }))

    private fun isLocal(url: String) =
        url.startsWith("content://") || url.startsWith("file://") ||
            url.startsWith("${GrowingFileDataSource.SCHEME}:") || url.startsWith("${LivePlaylist.SCHEME}:")

    private fun pickRoute(): String? = req.routes.firstOrNull { it.id == "direct" }?.id?.takeIf { wantDirect() }

    private var lookedUp = false

    /**
     * Find the direct route: a web link is resolved on this phone by the
     * scrapers' own code; a scraped video asks its app for the origin URL.
     * Bounded: on any failure the reason is shown and the server route plays,
     * so a slow site never leaves the player black.
     */
    private fun lookupDirect(then: () -> Unit) {
        if (!needsLookup()) return then()
        lookedUp = true
        val asked = req
        val web = webLink()
        val url = asked.directResolve
        val video = asked.ytId
        if (video != null) showArt()
        loading.visibility = View.VISIBLE
        if (web != null) toast("Finding the direct source…")
        lifecycleScope.launch {
            val found = if (video != null) app.scrapers.youtube(video, asked.ytBundles.orEmpty())
            else if (web != null) app.scrapers.lookup(web, asked.parts[0].duration) else withContext(Dispatchers.IO) {
                runCatching {
                    withTimeout(12_000) {
                        app.http.get(url!!, mapOf("Accept" to "application/json")).use { r ->
                            if (!r.isSuccessful || MuxHttp.looksLikeLoginPage(r)) DirectLookup(reason = "lookup failed (${r.code})")
                            else MuxJson.decodeFromString(DirectLookup.serializer(), r.body.string())
                        }
                    }
                }.getOrElse { DirectLookup(reason = "the source did not answer in time") }
            }
            // Another title was opened while this one was being looked up.
            if (req !== asked) return@launch
            val route = found.route
            req = asked.copy(
                routes = if (route != null) asked.routes.filter { it.id != "direct" } + route else asked.routes,
                directUnavailable = if (route != null) null else found.reason ?: asked.directUnavailable,
            )
            if (route == null && video != null && app.prefs.routeMode == "direct") {
                // "Direct only": nothing is streamed through the home server.
                cannotPlayVideo(video, found.reason ?: "no direct link", then)
                return@launch
            }
            if (route == null && (web != null || video != null) && req.routes.none { it.id == "direct" }) {
                toast("Through the server: ${req.directUnavailable}")
            }
            then()
        }
    }

    /** Ask for fresh links and try again. */
    private fun retryDirect(at: Double) {
        req = req.copy(routes = req.routes.filter { it.id != "direct" })
        routeId = null
        startWithRoute(at)
    }

    private fun cannotPlayVideo(video: String, why: String, retry: () -> Unit) {
        if (isFinishing || problemDialog?.isShowing == true) return
        player.stop()
        loading.visibility = View.GONE
        problemDialog = dialog()
            .setTitle("Can't play this video here")
            .setMessage(
                "No playable link could be got for it.\n\n$why" +
                    if (app.prefs.routeMode == "direct") "\n\nPlaying through your server is off (Settings, Video route)." else "",
            )
            .setCancelable(false)
            .setPositiveButton("Open in YouTube") { _, _ -> YouTubeApp.open(this, video); finish() }
            .setNeutralButton("Retry") { _, _ -> retry() }
            .setNegativeButton("Close") { _, _ -> finish() }
            .show()
    }

    private fun startWithRoute(restoreAt: Double?) {
        lookedUp = false
        if (wantDirect()) {
            lookupDirect {
                routeId = pickRoute()
                load(restoreAt)
            }
        } else {
            routeId = null
            load(restoreAt)
        }
    }

    private fun renderRoute() {
        val chip = findViewById<TextView>(R.id.btn_route)
        val route = req.routes.firstOrNull { it.id == routeId }
        val growing = growingId()?.let { app.downloads.get(it) }
        if (growing != null && growing.meta.state != DownloadState.DONE) {
            val speed = app.downloads.live.value[growing.meta.id]?.speed().orEmpty()
            val how = growing.meta.route?.let(aasmaan.player.download.Sources::routeText) ?: "Downloading"
            chip.text = "⬇ $how" + if (speed.isNotBlank()) " · $speed" else ""
            chip.setTextColor(if (growing.meta.route?.startsWith("Direct") == true) 0xFF7BD88F.toInt() else Color.WHITE)
        } else if (route != null) {
            chip.text = "⚡ " + aasmaan.player.download.Sources.routeText("Direct · ${route.label}") + (route.note?.let { " · $it" } ?: "")
            chip.setTextColor(0xFF7BD88F.toInt())
        } else {
            val local = req.parts.all { isLocal(it.url) }
            chip.text = if (local) "On this phone" else "⌂ Via server"
            chip.setTextColor(Color.WHITE)
        }
        chip.visibility = View.VISIBLE
    }

    private fun routeMenu() {
        // Not looked up yet (the setting said "through the server"): ask now, then offer.
        if (needsLookup()) {
            lookupDirect { routeMenu() }
            return
        }
        loading.visibility = View.GONE
        val direct = req.routes.firstOrNull { it.id == "direct" }
        if (req.parts.all { isLocal(it.url) }) {
            val e = growingId()?.let { app.downloads.get(it) }
            toast(
                if (e == null) "Playing a downloaded file from this phone"
                else "Download: ${e.meta.route?.let(aasmaan.player.download.Sources::routeText) ?: "starting"}" + (e.meta.routeNote?.let { " ($it)" } ?: ""),
            )
            return
        }
        val remote = app.http.isRemote()
        val labels = arrayOf(
            if (direct != null) "Direct from ${aasmaan.player.download.Sources.routeText(direct.label)}\nSkips your home connection" + if (direct.note != null) " — ${direct.note}" else ""
            else "Direct — not available\n${req.directUnavailable ?: "this source can only be fetched by the server"}",
            "Through the server\n" + if (remote) "Uses your home upload bandwidth (and the VPN, if routed)" else "Normal routing on your home network",
        )
        dialog().setTitle("Video route")
            .setSingleChoiceItems(labels, if (routeId != null) 0 else 1) { d, w ->
                d.dismiss()
                val next = if (w == 0) direct?.id else null
                if (w == 0 && direct == null) {
                    toast(req.directUnavailable ?: "No direct route for this video")
                    return@setSingleChoiceItems
                }
                if (next == routeId) return@setSingleChoiceItems
                val pos = globalPosition()
                saveProgress()
                routeId = next
                qualityIndex = -1
                fallbackIndex = -1
                load(pos)
            }.show()
    }

    private fun speedMenu() {
        val speeds = floatArrayOf(0.25f, 0.5f, 0.75f, 1f, 1.25f, 1.5f, 1.75f, 2f, 2.5f, 3f)
        dialog().setTitle("Speed")
            .setSingleChoiceItems(speeds.map { "${it}×" }.toTypedArray(), speeds.indexOfFirst { it == speed }) { d, w ->
                speed = speeds[w]
                player.setPlaybackSpeed(speed)
                speedBtn.text = "${speed}×"
                d.dismiss()
            }.show()
    }

    private fun subtitleStyleMenu() {
        val p = app.prefs
        val items = arrayOf(
            "Bigger", "Smaller",
            if (p.subtitleBackground) "Background: on" else "Background: off",
            "Move up", "Move down", "Reset",
        )
        dialog().setTitle("Subtitle style").setItems(items) { _, w ->
            when (w) {
                0 -> p.subtitleScale = (p.subtitleScale + 0.15f).coerceAtMost(3f)
                1 -> p.subtitleScale = (p.subtitleScale - 0.15f).coerceAtLeast(0.5f)
                2 -> p.subtitleBackground = !p.subtitleBackground
                3 -> p.subtitleBottom = (p.subtitleBottom + 0.04f).coerceAtMost(0.5f)
                4 -> p.subtitleBottom = (p.subtitleBottom - 0.04f).coerceAtLeast(0f)
                5 -> { p.subtitleScale = 1f; p.subtitleBackground = false; p.subtitleBottom = 0.08f }
            }
            applySubtitleStyle()
            if (w != 5) subtitleStyleMenu()
        }.show()
    }

    private fun applySubtitleStyle() {
        val p = app.prefs
        playerView.subtitleView?.apply {
            setFractionalTextSize(SubtitleView.DEFAULT_TEXT_SIZE_FRACTION * p.subtitleScale)
            setBottomPaddingFraction(p.subtitleBottom)
            setApplyEmbeddedStyles(true)
            setStyle(
                CaptionStyleCompat(
                    Color.WHITE,
                    if (p.subtitleBackground) 0x99000000.toInt() else Color.TRANSPARENT,
                    Color.TRANSPARENT,
                    CaptionStyleCompat.EDGE_TYPE_OUTLINE,
                    Color.BLACK,
                    null,
                ),
            )
        }
    }

    private fun moreMenu() {
        val sleepLabel = when {
            sleepEndOfFile -> "Sleep timer: end of file"
            sleepAt > 0 -> "Sleep timer: ${((sleepAt - System.currentTimeMillis()) / 60000) + 1} min"
            else -> "Sleep timer"
        }
        val items = mutableListOf(
            "Aspect: ${ASPECTS[aspect]}" to { aspectMenu() },
            "Reset zoom" to { gestures.reset() },
            sleepLabel to { sleepMenu() },
            (if (PlayerEngine.boostMillibels > 0) "Audio boost: +${PlayerEngine.boostMillibels / 100} dB" else "Audio boost: off") to { boostMenu() },
            (if (app.prefs.backgroundPlay) "Background play: on" else "Background play: off") to {
                app.prefs.backgroundPlay = !app.prefs.backgroundPlay
            },
            "Stats for nerds" to { stats() },
        )
        dialog().setTitle("More").setItems(items.map { it.first }.toTypedArray()) { _, w -> items[w].second() }.show()
    }

    private fun aspectMenu() {
        dialog().setTitle("Aspect").setSingleChoiceItems(ASPECTS, aspect) { d, w ->
            aspect = w
            gestures.reset()
            applyAspect()
            d.dismiss()
        }.show()
    }

    private fun applyAspect() {
        aspectBtn.text = ASPECTS[aspect]
        val frame = playerView.videoSurfaceView?.parent as? AspectRatioFrameLayout
        playerView.resizeMode = when (aspect) {
            1 -> AspectRatioFrameLayout.RESIZE_MODE_ZOOM
            2 -> AspectRatioFrameLayout.RESIZE_MODE_FILL
            else -> AspectRatioFrameLayout.RESIZE_MODE_FIT
        }
        // A forced ratio has to be re-applied after PlayerView sets the video's own.
        val forced = when (aspect) { 3 -> 16f / 9f; 4 -> 4f / 3f; else -> 0f }
        if (forced > 0) playerView.post { frame?.setAspectRatio(forced) }
    }

    private fun sleepMenu() {
        val opts = arrayOf("Off", "15 min", "30 min", "45 min", "60 min", "90 min", "End of current file")
        dialog().setTitle("Sleep timer").setItems(opts) { _, w ->
            sleepEndOfFile = w == 6
            sleepAt = when (w) {
                1 -> 15; 2 -> 30; 3 -> 45; 4 -> 60; 5 -> 90; else -> 0
            }.let { if (it > 0) System.currentTimeMillis() + it * 60_000L else 0L }
            if (w > 0) toast("Pausing ${opts[w].lowercase()}")
        }.show()
    }

    private fun boostMenu() {
        val opts = arrayOf("Off", "+2 dB", "+4 dB", "+6 dB", "+8 dB", "+10 dB")
        dialog().setTitle("Audio boost").setSingleChoiceItems(opts, PlayerEngine.boostMillibels / 200) { d, w ->
            PlayerEngine.boostMillibels = w * 200
            volumeLevel = if (w == 0) 0f else 1f + w * 0.2f
            d.dismiss()
        }.show()
    }

    private fun stats() {
        val v = player.videoFormat
        val a = player.audioFormat
        val vs = player.videoSize
        val dc = player.videoDecoderCounters
        val text = buildString {
            appendLine("Video: ${v?.let { trackLabel(it, C.TRACK_TYPE_VIDEO) } ?: "-"}")
            appendLine("Size: ${vs.width}×${vs.height}  ${v?.frameRate?.takeIf { it > 0 }?.let { "%.2f fps".format(it) } ?: ""}")
            v?.colorInfo?.let { appendLine("Colour: ${it.toLogString()}") }
            appendLine("Audio: ${a?.let { trackLabel(it, C.TRACK_TYPE_AUDIO) } ?: "-"}")
            dc?.let { appendLine("Dropped frames: ${it.droppedBufferCount}  rendered: ${it.renderedOutputBufferCount}") }
            appendLine("Buffered: ${fmt((player.bufferedPosition - player.currentPosition) / 1000.0)}")
            appendLine("Surface: SurfaceView (hardware overlay)")
            appendLine("Route: " + (req.routes.firstOrNull { it.id == routeId }?.let { "direct from ${aasmaan.player.download.Sources.routeText(it.label)}" } ?: "through the server"))
        }
        dialog().setTitle("Stats").setMessage(text).setPositiveButton("OK", null).show()
    }

    // ---- stremio-tv / live-tv extras --------------------------------------------

    private fun buildChips() {
        val box = findViewById<LinearLayout>(R.id.chips)
        box.removeAllViews()
        req.chips.take(4).forEach { c ->
            box.addView(TextView(this).apply {
                text = c
                setTextColor(Color.WHITE)
                textSize = 11f
                setBackgroundResource(R.drawable.bg_chip)
                setPadding(16, 4, 16, 4)
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { marginEnd = 12 }
            })
        }
    }

    private fun buildPanelButtons() {
        val box = findViewById<LinearLayout>(R.id.panel_buttons)
        box.removeAllViews()
        req.panels.take(4).forEach { panel ->
            val tv = layoutInflater.inflate(R.layout.player_text_button, box, false) as TextView
            tv.text = panel.label
            tv.setOnClickListener { panelMenu(panel) }
            box.addView(tv)
        }
    }

    private fun panelMenu(panel: PlayerPanel) {
        val pos = globalPosition()
        val labels = panel.items.map { item: PanelItem ->
            val time = item.start?.let { fmt(it) + "  " } ?: ""
            val now = if (item.start != null && item.stop != null && pos >= item.start && pos < item.stop) "▶ " else ""
            now + time + item.label + (item.note?.let { "\n$it" } ?: "")
        }
        dialog().setTitle(panel.heading ?: panel.label).setItems(labels.toTypedArray()) { _, w ->
            panel.items[w].start?.let { seekGlobal(it) }
        }.show()
    }

    // ---- window ------------------------------------------------------------------

    private fun immersive() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        WindowInsetsControllerCompat(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
    }

    private fun applyOrientation() {
        if (locked) return
        requestedOrientation = when (rotationMode) {
            1 -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            2 -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
            3 -> ActivityInfo.SCREEN_ORIENTATION_FULL_USER
            else -> {
                val v = player.videoSize
                when {
                    // An unfolded foldable or a tablet: it is near square, so forcing
                    // an orientation only flips the picture under the viewer's hands.
                    resources.configuration.smallestScreenWidthDp >= 600 -> ActivityInfo.SCREEN_ORIENTATION_FULL_USER
                    v.width == 0 -> ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
                    v.width * v.pixelWidthHeightRatio >= v.height -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                    else -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
                }
            }
        }
    }

    /** Let the display switch to its HDR mode for HDR10/HLG, as MX does. */
    private fun applyHdrMode(tracks: Tracks) {
        if (Build.VERSION.SDK_INT < 26) return
        val hdr = tracks.groups.any { g ->
            g.type == C.TRACK_TYPE_VIDEO && g.isSelected && (0 until g.length).any { i ->
                g.isTrackSelected(i) && g.getTrackFormat(i).colorInfo?.colorTransfer.let { it == C.COLOR_TRANSFER_ST2084 || it == C.COLOR_TRANSFER_HLG }
            }
        }
        window.colorMode = if (hdr) ActivityInfo.COLOR_MODE_HDR else ActivityInfo.COLOR_MODE_DEFAULT
    }

    private fun pipParams(): PictureInPictureParams? {
        if (Build.VERSION.SDK_INT < 26) return null
        val v = player.videoSize
        val b = PictureInPictureParams.Builder()
        if (v.width > 0 && v.height > 0) {
            val ratio = (v.width * v.pixelWidthHeightRatio / v.height).coerceIn(0.42f, 2.38f)
            b.setAspectRatio(Rational((ratio * 1000).toInt(), 1000))
        }
        if (Build.VERSION.SDK_INT >= 31) {
            b.setAutoEnterEnabled(app.prefs.autoPip && player.isPlaying)
            b.setSeamlessResizeEnabled(true)
        }
        return b.build()
    }

    private fun updatePipParams() {
        if (Build.VERSION.SDK_INT >= 26) pipParams()?.let { runCatching { setPictureInPictureParams(it) } }
    }

    private fun enterPip() {
        if (Build.VERSION.SDK_INT < 26) return
        if (!packageManager.hasSystemFeature("android.software.picture_in_picture")) return
        runCatching { enterPictureInPictureMode(pipParams()!!) }
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()

    companion object {
        const val EXTRA_REQUEST = "request"
        private const val UP_NEXT_SECONDS = 45
        private val ASPECTS = arrayOf("Fit", "Crop", "Stretch", "16:9", "4:3")

        /** The request survives the activity being recreated from the media notification. */
        @Volatile private var pending: String? = null

        fun start(context: Context, r: PlayRequest) {
            val json = MuxJson.encodeToString(PlayRequest.serializer(), r)
            pending = json
            context.startActivity(
                Intent(context, PlayerActivity::class.java)
                    .putExtra(EXTRA_REQUEST, json)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        }

        fun fmt(sec: Double): String {
            val s = sec.toLong().coerceAtLeast(0)
            val h = s / 3600
            val m = (s % 3600) / 60
            val r = s % 60
            return if (h > 0) "%d:%02d:%02d".format(h, m, r) else "%d:%02d".format(m, r)
        }
    }
}
