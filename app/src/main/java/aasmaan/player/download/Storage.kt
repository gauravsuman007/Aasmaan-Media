package aasmaan.player.download

import android.content.Context
import android.net.Uri
import androidx.documentfile.provider.DocumentFile
import aasmaan.player.app
import java.io.File

/**
 * The download root and nested folders under it.
 *
 * Either a SAF tree the user picked (real folders, visible to file managers
 * and other players) or, until they pick one, the app's own external files
 * folder. Both are DocumentFile, so the rest of the code never branches.
 *
 * NESTING WORKS HERE because each path segment is its own createDirectory
 * call. (The Jellyfin client passed a whole name as ONE segment and SAF
 * turned every "/" into "_".)
 */
object Storage {
    fun root(context: Context): DocumentFile {
        context.app.prefs.downloadTree?.let { tree ->
            DocumentFile.fromTreeUri(context, Uri.parse(tree))?.takeIf { it.canWrite() }?.let { return it }
        }
        val dir = File(context.getExternalFilesDir(null), "Downloads").apply { mkdirs() }
        return DocumentFile.fromFile(dir)
    }

    /**
     * `.nomedia` tells Android's media scanner -- what galleries and most video
     * players list from -- to skip a folder. Always on, for the root and every
     * download's own folder.
     */
    fun hide(dir: DocumentFile) {
        runCatching { if (dir.findFile(".nomedia") == null) fileIn(dir, ".nomedia") }
    }

    fun rootLabel(context: Context): String =
        context.app.prefs.downloadTree?.let { Uri.parse(it).lastPathSegment?.substringAfter(':') ?: "Chosen folder" }
            ?: "App storage (Android/data/aasmaan.player)"

    /** Characters no filesystem behind SAF will take, and ones that read badly in a file manager. */
    fun clean(name: String): String =
        name.replace(Regex("[\\\\/:*?\"<>|\\u0000-\\u001f]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
            .trimEnd('.')
            .take(120)
            .ifBlank { "Untitled" }

    fun mkdirs(parent: DocumentFile, segments: List<String>): DocumentFile {
        var dir = parent
        for (raw in segments) {
            val name = clean(raw)
            dir = dir.findFile(name)?.takeIf { it.isDirectory } ?: dir.createDirectory(name)
                ?: error("Cannot create folder \"$name\" in ${dir.name}")
            if (dir.name != name && dir.uri.scheme != "file") {
                // A provider that renamed it ("Drive (1)") would split one title over two folders.
                android.util.Log.w("mux", "folder created as ${dir.name} for $name")
            }
        }
        return dir
    }

    /** Relative path segments under the root, kept in the download id so it can be found again. */
    fun find(root: DocumentFile, segments: List<String>): DocumentFile? {
        var dir: DocumentFile = root
        for (raw in segments) dir = dir.findFile(clean(raw))?.takeIf { it.isDirectory } ?: return null
        return dir
    }

    /**
     * The named file in [dir], created if missing.
     *
     * A plain-file DocumentFile (app storage) APPENDS the MIME type's
     * extension to the name it is given, so "Drive.mkv" would become
     * "Drive.mkv.mkv" and never be found again. Those are created with
     * java.io.File instead; SAF providers keep a name that already ends in
     * the right extension.
     */
    fun fileIn(dir: DocumentFile, name: String, mime: String = "application/octet-stream"): DocumentFile {
        dir.findFile(name)?.let { return it }
        if (dir.uri.scheme == "file") {
            val f = File(dir.uri.path!!, name)
            if (!f.exists()) f.createNewFile()
            return DocumentFile.fromFile(f)
        }
        return dir.createFile(mime, name) ?: error("Cannot create \"$name\"")
    }

    fun mimeFor(name: String): String = when (name.substringAfterLast('.', "").lowercase()) {
        "mp4", "m4v" -> "video/mp4"
        "mkv" -> "video/x-matroska"
        "webm" -> "video/webm"
        "ts" -> "video/mp2t"
        "avi" -> "video/x-msvideo"
        "mov" -> "video/quicktime"
        "vtt" -> "text/vtt"
        "srt" -> "application/x-subrip"
        "ass", "ssa" -> "text/x-ssa"
        "webp" -> "image/webp"
        "jpg", "jpeg" -> "image/jpeg"
        "png" -> "image/png"
        "json" -> "application/json"
        else -> "application/octet-stream"
    }
}
