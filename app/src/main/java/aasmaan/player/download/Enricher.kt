package aasmaan.player.download

import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import androidx.documentfile.provider.DocumentFile
import aasmaan.player.App
import aasmaan.player.Details
import aasmaan.player.DownloadRequest
import aasmaan.player.MuxJson
import aasmaan.player.net.MuxHttp
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * Keeps beside each download everything needed to SHOW it with no connection:
 * its details, poster, wide artwork and, for a creator's video, the creator's
 * picture and banner.
 *
 * It runs as soon as a download is queued -- these are small and need not wait
 * for Wi-Fi or for the video -- and again later for whatever is still missing,
 * which also fills in downloads made before the app kept any of this.
 */
object Enricher {
    const val POSTER = "poster"
    const val BACKDROP = "backdrop"
    const val THUMBNAIL = "thumbnail"
    const val CREATOR = "creator"
    const val CREATOR_BANNER = "creator-banner"

    /** Everything before the app's native API: its mount, absolute or app-relative. */
    private fun prefix(resolve: String) = resolve.substringBefore("/api/native/", "")

    /** Where a title's details are: named by the app, or derived from riven's address. */
    fun titleUrl(request: DownloadRequest): String? =
        (request.meta["details"] as? JsonPrimitive)?.contentOrNull
            ?: request.resolve.takeIf { "/api/native/download/media/" in it }
                ?.replace("/api/native/download/media/", "/api/native/meta/media/")?.substringBefore('?')

    fun creatorUrl(resolve: String, creator: String?, page: String?): String? {
        if ("/api/native/download/direct?" !in resolve) return null
        val handle = creator?.takeIf { it.isNotBlank() }
            ?: page?.let { Regex("/x/onlyfans/([^/?#]+)").find(it)?.groupValues?.get(1) }
        return handle?.let { "${prefix(resolve)}/api/native/meta/creator/${java.net.URLEncoder.encode(it, "UTF-8").replace("+", "%20")}" }
    }

    /** An image path as the app that named it must be asked for it. */
    fun artUrl(resolve: String, image: String): String =
        if (image.startsWith("/") && !image.startsWith("//") && !image.startsWith("/app/")) prefix(resolve) + image else image

    fun meta(e: DownloadStore.Entry, key: String): String? =
        (e.meta.request.meta[key] as? JsonPrimitive)?.contentOrNull

    private fun fetchDetails(app: App, url: String): Details? = runCatching {
        app.http.get(url, mapOf("Accept" to "application/json")).use { r ->
            if (!r.isSuccessful || MuxHttp.looksLikeLoginPage(r)) null
            else MuxJson.decodeFromString(Details.serializer(), r.body.string())
        }
    }.getOrNull()

    fun image(dir: DocumentFile, name: String): DocumentFile? =
        dir.listFiles().firstOrNull { it.name?.substringBeforeLast('.') == name && it.length() > 0 }

    private fun saveImage(app: App, dir: DocumentFile, name: String, url: String): Boolean = runCatching {
        app.http.get(url).use { r ->
            val type = r.header("Content-Type").orEmpty()
            if (!r.isSuccessful || !type.startsWith("image/")) return false
            val extension = when {
                "webp" in type -> "webp"
                "png" in type -> "png"
                else -> "jpg"
            }
            val bytes = r.body.bytes()
            val file = Storage.fileIn(dir, "$name.$extension", type)
            app.contentResolver.openOutputStream(file.uri, "wt")!!.use { it.write(bytes) }
            true
        }
    }.getOrDefault(false)

    /** Blocking. Safe to call repeatedly: only what is missing is fetched. */
    fun enrich(app: App, id: String) {
        var e = app.downloads.get(id) ?: return
        val resolve = e.meta.request.resolve

        // The poster first, from what the page handed over: it is what a
        // download in progress is recognised by.
        var dir = app.downloads.dirOf(e) ?: return
        if (image(dir, POSTER) == null) e.meta.request.poster?.let { saveImage(app, dir, POSTER, artUrl(resolve, it)) }

        val had = e.meta.details
        // Programmes saved before the episode list was sent are asked again.
        val noEpisodes = had != null && had.episodes.isEmpty() && meta(e, "kind") == "episode"
        if (had == null || noEpisodes) {
            titleUrl(e.meta.request)?.let { fetchDetails(app, it) }?.let { found ->
                if (had == null || found.episodes.isNotEmpty()) app.downloads.update(id) { it.copy(details = found) }
            }
        }
        if (e.meta.creator == null) {
            creatorUrl(resolve, meta(e, "creator"), meta(e, "page"))?.let { fetchDetails(app, it) }?.let { found ->
                app.downloads.update(id) { it.copy(creator = found) }
            }
        }

        e = app.downloads.get(id) ?: return
        dir = app.downloads.dirOf(e) ?: return
        e.meta.details?.let { d ->
            if (image(dir, POSTER) == null) d.poster?.let { saveImage(app, dir, POSTER, artUrl(resolve, it)) }
            if (image(dir, BACKDROP) == null) d.backdrop?.let { saveImage(app, dir, BACKDROP, artUrl(resolve, it)) }
        }
        // An episode's own picture.
        if (image(dir, THUMBNAIL) == null) meta(e, "thumbnail")?.let { saveImage(app, dir, THUMBNAIL, artUrl(resolve, it)) }
        e.meta.creator?.let { c ->
            if (image(dir, CREATOR) == null) c.poster?.let { saveImage(app, dir, CREATOR, artUrl(resolve, it)) }
            if (image(dir, CREATOR_BANNER) == null) c.backdrop?.let { saveImage(app, dir, CREATOR_BANNER, artUrl(resolve, it)) }
        }
        if (image(dir, POSTER) == null) posterFromVideo(app, id)
    }

    /**
     * No artwork anywhere (many web links): a frame of the video itself. Works
     * on a part-downloaded file when its start is enough to decode, and simply
     * does nothing when it is not -- it is tried again later.
     */
    fun posterFromVideo(app: App, id: String): Boolean = runCatching {
        val e = app.downloads.get(id) ?: return false
        val dir = app.downloads.dirOf(e) ?: return false
        if (image(dir, POSTER) != null) return true
        val name = e.meta.parts.firstOrNull()?.filename ?: return false
        val video = dir.findFile(name)?.takeIf { it.length() > 2_000_000 } ?: return false
        val retriever = MediaMetadataRetriever()
        val frame: Bitmap = try {
            retriever.setDataSource(app, video.uri)
            // A little way in: the first frame is usually black or a title card.
            retriever.getScaledFrameAtTime(15_000_000, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, 640, 640)
                ?: retriever.getScaledFrameAtTime(0, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, 640, 640)
                ?: return false
        } finally {
            retriever.release()
        }
        val file = Storage.fileIn(dir, "$POSTER.jpg", "image/jpeg")
        app.contentResolver.openOutputStream(file.uri, "wt")!!.use { frame.compress(Bitmap.CompressFormat.JPEG, 85, it) }
        true
    }.getOrDefault(false)
}
