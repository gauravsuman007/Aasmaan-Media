package aasmaan.player.download

import aasmaan.player.App
import aasmaan.player.DownloadState
import aasmaan.player.PlayPart
import aasmaan.player.PlayRequest
import aasmaan.player.SubtitleTrack
import aasmaan.player.player.GrowingFileDataSource

/** A download as something the player can play, finished or not. */
object LocalPlayback {

    /** Whether there is anything to start on. */
    fun playable(e: DownloadStore.Entry): Boolean =
        e.meta.state == DownloadState.DONE || (e.meta.parts.firstOrNull()?.size ?: 0L) > 0L || e.meta.parts.firstOrNull()?.segmented == true

    /** Where a source came from, for the tag that tells copies apart. */
    fun originOf(e: DownloadStore.Entry): String =
        e.meta.origin ?: Enricher.meta(e, "source") ?: if (e.meta.superseded) "Earlier download" else "Library"

    fun qualityOf(e: DownloadStore.Entry): String? =
        Sources.quality(e.meta.parts.joinToString(" ") { it.filename } + " " + e.meta.release.orEmpty())

    fun sizeOf(e: DownloadStore.Entry): Long = e.meta.parts.sumOf { it.size ?: 0L }.takeIf { it > 0 } ?: e.meta.bytesTotal

    fun stateOf(e: DownloadStore.Entry, done: Long = e.meta.bytesDone): String {
        if (e.meta.state == DownloadState.DONE) return "complete"
        val total = e.meta.bytesTotal.takeIf { it > 0 } ?: sizeOf(e)
        val have = maxOf(done, e.meta.parts.filter { it.done }.sumOf { it.size ?: 0L })
        val percent = if (total > 0) "${have * 100 / total}% downloaded" else "downloading"
        return if (e.meta.state == DownloadState.PAUSED) "$percent · paused" else percent
    }

    /** Two lines telling copies of a title apart. */
    fun describe(e: DownloadStore.Entry): String =
        listOfNotNull(originOf(e), qualityOf(e), sizeOf(e).takeIf { it > 0 }?.let(DownloadWorker::human), stateOf(e)).joinToString(" · ") +
            "\n" + (e.meta.release ?: e.meta.parts.firstOrNull()?.filename ?: e.path.last())

    /** This source's own resume position; the title's shared one only when it is the only source. */
    fun progressOf(app: App, e: DownloadStore.Entry) =
        app.progress.get(e.meta.request.app, localKey(e))
            ?: app.progress.get(e.meta.request.app, e.meta.request.key).takeIf { app.downloads.sourcesOf(e.meta.id).size <= 1 }

    fun localKey(e: DownloadStore.Entry) = "dl:${e.meta.id}"

    /** Call off the main thread: it reads the folder. Null when there is nothing to play. */
    fun request(app: App, e: DownloadStore.Entry, fromStart: Boolean): PlayRequest? {
        val dir = app.downloads.dirOf(e) ?: return null
        val files = dir.listFiles().associateBy { it.name }
        val done = e.meta.state == DownloadState.DONE
        val parts = e.meta.parts.mapIndexedNotNull { i, p ->
            val finished = files[p.filename]?.takeIf { done || p.done }
            val title = p.filename.substringBeforeLast('.')
            when {
                finished != null -> PlayPart(finished.uri.toString(), p.duration, title)
                // A streaming source still coming: its own playlist over what is saved.
                !done && p.segmented -> PlayPart(LivePlaylist.uri(e.meta.id), p.duration, title, "application/vnd.apple.mpegurl")
                // Still coming: read it as it grows.
                !done -> PlayPart(GrowingFileDataSource.uri(e.meta.id, i), p.duration, title)
                else -> null
            }
        }
        if (parts.isEmpty()) return null
        val subs = e.meta.subtitles.mapNotNull { s ->
            files[s.filename]?.let { SubtitleTrack(it.uri.toString(), s.label, s.language) }
        }
        return PlayRequest(
            app = e.meta.request.app,
            key = e.meta.request.key,
            title = e.meta.request.title,
            subtitle = if (done) e.meta.appName else "${e.meta.appName} · still downloading",
            parts = parts,
            subtitles = subs,
            startAt = if (fromStart) 0.0 else null,
            localKey = localKey(e),
            downloadId = e.meta.id,
            // An app that tracks each file apart names the address with the download.
            progressUrl = Enricher.meta(e, "progress") ?: app.manifests.get(e.meta.request.app)?.progress,
        )
    }
}
