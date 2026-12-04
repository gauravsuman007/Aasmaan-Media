package aasmaan.player.player

import android.content.Context
import android.content.Intent
import android.net.Uri

/** Hand a video to the YouTube app (or a browser, without it). */
object YouTubeApp {
    fun open(context: Context, id: String): Boolean {
        if (!Regex("^[A-Za-z0-9_-]{11}$").matches(id)) return false
        val view = Intent(Intent.ACTION_VIEW, Uri.parse("https://www.youtube.com/watch?v=$id")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return runCatching { context.startActivity(Intent(view).setPackage("com.google.android.youtube")) }
            .recoverCatching { context.startActivity(view) }
            .isSuccess
    }
}
