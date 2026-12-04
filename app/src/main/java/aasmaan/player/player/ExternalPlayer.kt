package aasmaan.player.player

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Parcelable
import android.webkit.CookieManager
import android.widget.Toast
import androidx.core.content.FileProvider
import aasmaan.player.PlayRequest
import aasmaan.player.app
import java.io.File

/**
 * Hand a video to MX Player, VLC, Just Player…
 *
 * ALWAYS A TYPED INTENT. `ACTION_VIEW` on an http URI with no MIME type is a
 * web intent on modern Android: media players are not even candidates and the
 * browser opens it. A typed setDataAndType (video MIME) is what brings up the
 * chooser.
 *
 * NEVER A PLAYLIST FILE. `audio/x-mpegurl` is the HLS type; MX, VLC and
 * ExoPlayer all send it to their HLS parser, which rejects a plain .m3u. A
 * multi-file title goes over as the first file plus MX's `video_list` extra
 * (one plain URI per file); players that ignore the extra play file one.
 */
object ExternalPlayer {

    fun open(context: Context, r: PlayRequest, positionSec: Double? = null) {
        if (r.parts.isEmpty()) return
        // An arriving download is only readable by our own player.
        if (r.parts.any { it.url.startsWith("${GrowingFileDataSource.SCHEME}:") || it.url.startsWith("${aasmaan.player.download.LivePlaylist.SCHEME}:") }) {
            Toast.makeText(context, "Another player can open this once the download has finished", Toast.LENGTH_LONG).show()
            PlayerActivity.start(context, r)
            return
        }
        // Behind Basic auth the other app needs the password too: in the URL for
        // players that take user:pass@host, and as a header for MX below.
        val uris = r.parts.map { toShareable(context, context.app.http.withUserInfo(it.url)) }
        val first = uris.first()
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(first, r.parts.first().mime?.takeIf { it.startsWith("video/") } ?: "video/*")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            putExtra("title", r.title)
            putExtra(Intent.EXTRA_TITLE, r.title)
            (positionSec ?: r.startAt)?.let { s ->
                val ms = (s * 1000).toLong()
                putExtra("position", ms.toInt()) // MX Player
                putExtra("from_start", false)
            }
            // Read access for EVERY file, not only the one in `data`: a content:// URI in an
            // extra is unreadable to the other app without its own grant.
            if (uris.any { it.scheme == "content" }) {
                clipData = android.content.ClipData.newRawUri(r.title, first).also { clip ->
                    uris.drop(1).forEach { clip.addItem(android.content.ClipData.Item(it)) }
                }
            }
            if (uris.size > 1) {
                putExtra("video_list", uris.toTypedArray<Parcelable>())
                putExtra("video_list.name", r.parts.mapIndexed { i, p -> p.title ?: "${r.title} · ${i + 1}" }.toTypedArray())
                putExtra("video_list_is_explicit", true)
            }
            // The external app has no cookie jar of its own. Hand the mux device cookie over
            // for players that honour a headers extra (MX). Direct-play URLs need none.
            if (first.scheme?.startsWith("http") == true && context.app.http.isMuxUrl(first.toString())) {
                val headers = mutableListOf<String>()
                CookieManager.getInstance().getCookie(first.toString())?.let { headers += listOf("Cookie", it) }
                context.app.http.basicHeader()?.let { headers += listOf("Authorization", it) }
                if (headers.isNotEmpty()) putExtra("headers", headers.toTypedArray())
            }
            if (r.subtitles.isNotEmpty()) {
                putExtra("subs", r.subtitles.map { Uri.parse(context.app.http.withUserInfo(it.url)) }.toTypedArray<Parcelable>())
                putExtra("subs.name", r.subtitles.map { it.label }.toTypedArray())
            }
        }
        try {
            context.startActivity(Intent.createChooser(intent, "Open with").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(context, "No video player installed", Toast.LENGTH_LONG).show()
        }
    }

    /** Local files go out as content:// with a read grant; http stays as it is. */
    fun toShareable(context: Context, url: String): Uri {
        val u = Uri.parse(url)
        if (u.scheme == "file") {
            return FileProvider.getUriForFile(context, "${context.packageName}.files", File(u.path!!))
        }
        return u
    }
}
