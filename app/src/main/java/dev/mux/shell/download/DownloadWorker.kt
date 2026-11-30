package dev.mux.shell.download

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.WorkerParameters
import dev.mux.shell.App
import dev.mux.shell.DownloadMeta
import dev.mux.shell.DownloadState
import dev.mux.shell.LocalPart
import dev.mux.shell.LocalSubtitle
import dev.mux.shell.MuxJson
import dev.mux.shell.R
import dev.mux.shell.ResolveResponse
import dev.mux.shell.app
import dev.mux.shell.net.MuxHttp
import dev.mux.shell.player.GrowingFileDataSource
import dev.mux.shell.offline.OfflineActivity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlin.coroutines.coroutineContext
import okhttp3.Request
import java.io.IOException

/**
 * One download: resolve, (wait for the server to prepare), transfer every
 * part with Range resume, then subtitles and poster, then mark it DONE in the
 * sidecar. WorkManager owns retries, network constraints and process death.
 */
class DownloadWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {

    private val store get() = applicationContext.app.downloads
    private val http get() = applicationContext.app.http
    private val id get() = inputData.getString(KEY_ID)!!
    private val notifId get() = 0x4D00 + (id.hashCode() and 0xFFF)

    override suspend fun getForegroundInfo(): ForegroundInfo = foreground("Preparing…", 0, 0)

    override suspend fun doWork(): Result {
        // Android may restart this job before the list has been read after a
        // process start (an update, say); read it rather than give the download up.
        val entry = store.get(id) ?: run { store.rescan(); store.get(id) } ?: return Result.failure()
        if (entry.meta.state == DownloadState.DONE) return Result.success()
        safeForeground(foreground("Starting…", 0, 0))

        return try {
            run(entry)
            Result.success()
        } catch (e: CancellationException) {
            throw e
        } catch (e: LoginRequired) {
            store.update(id) { it.copy(state = DownloadState.NEEDS_LOGIN, error = "Signed out of ${it.appName}") }
            alert("Sign in to ${entry.meta.appName}", "\"${entry.meta.request.title}\" resumes once you open ${entry.meta.appName} again.")
            Result.success()
        } catch (e: Fatal) {
            store.update(id) { it.copy(state = DownloadState.ERROR, error = e.message) }
            alert("Download failed", "${entry.meta.request.title}: ${e.message}")
            Result.failure()
        } catch (e: IOException) {
            // Paused or deleted: the read failed because we were cancelled. Marking
            // it queued here would let it start again by itself.
            if (isStopped) return Result.success()
            // A dropped connection is ordinary on a phone and costs nothing: the
            // next attempt resumes from the bytes already here. It never turns
            // into a permanent failure -- Android stopping the job a few times
            // during a large file used to end the download for good.
            store.update(id) { it.copy(state = DownloadState.QUEUED, error = e.message) }
            Result.retry()
        } catch (e: Exception) {
            store.update(id) { it.copy(state = DownloadState.ERROR, error = e.message ?: e.javaClass.simpleName) }
            Result.failure()
        }
    }

    private suspend fun run(entry: DownloadStore.Entry) {
        val req = entry.meta.request
        val resolved = resolve(req.resolve)
        if (resolved.parts.isEmpty()) throw Fatal("Nothing to download")

        coroutineContext.ensureActive()
        // DIFFERENT FILES THAN THE ONES ALREADY HERE: another source. This
        // download keeps its own; the new ones are downloaded separately.
        val here = store.dirOf(entry)
        val hasBytes = entry.meta.parts.any { (here?.findFile(it.filename)?.length() ?: 0L) > 0L }
        val offered = resolved.parts.map { Storage.clean(it.filename) to it.size }
        if (hasBytes && !Sources.sameFiles(entry.meta.parts.map { it.filename to it.size }, offered)) {
            store.keepAndSplit(id)
            return
        }

        val dir = Storage.mkdirs(Storage.root(applicationContext), entry.path)
        Storage.hide(dir)
        val names = resolved.parts.map { Storage.clean(it.filename) }
        var meta = store.update(id) { m ->
            m.copy(
                origin = resolved.origin ?: Enricher.meta(entry, "source") ?: m.origin,
                release = resolved.release ?: m.release,
                superseded = false,
                routeNote = null,
                state = if (resolved.prepare) DownloadState.PREPARING else DownloadState.DOWNLOADING,
                error = null,
                parts = resolved.parts.mapIndexed { i, p ->
                    val old = m.parts.getOrNull(i)?.takeIf { it.filename == names[i] }
                    LocalPart(names[i], p.size ?: old?.size, p.duration ?: old?.duration, old?.done == true, old?.tailStart)
                },
                bytesTotal = resolved.parts.sumOf { it.size ?: 0L },
            )
        }!!

        if (resolved.prepare) waitPrepared(resolved)
        coroutineContext.ensureActive()
        meta = store.update(id) { it.copy(state = DownloadState.DOWNLOADING) }!!

        // Straight from the source when the route setting allows; the server's
        // own links stay in hand and take over if the source refuses.
        val direct = DirectSource.find(applicationContext.app, req, resolved)
        var directParts = direct.parts
        fun showRoute(label: String, note: String?) {
            meta = store.update(id) { it.copy(route = label, routeNote = note) }!!
        }
        if (directParts != null) showRoute("Direct · ${direct.label}", direct.note) else showRoute("Via server", direct.note)

        // Anything the first attempt could not fetch (queued while offline).
        runCatching { Enricher.enrich(applicationContext.app, id) }

        val total = resolved.parts.sumOf { it.size ?: 0L }
        var before = 0L
        resolved.parts.forEachIndexed { i, part ->
            coroutineContext.ensureActive()
            val file = Storage.fileIn(dir, names[i], Storage.mimeFor(names[i]))
            val already = meta.parts[i]
            if (already.done && (part.size == null || file.length() == part.size)) {
                before += file.length()
                return@forEachIndexed
            }
            // First what a player needs to start on a half-finished file: its
            // final size and, when it sits at the end, its index.
            var source = directParts?.get(i) ?: part
            runCatching { prepareForPlayback(source.url, source.headers, dir, names[i], i) }
            // Reconnect at once while bytes are still arriving; only a run of
            // attempts that move nothing goes back to WorkManager to wait.
            var empty = 0
            var size = -1L
            while (size < 0) {
                val had = file.length()
                try {
                    val expectedSize = store.get(id)?.meta?.parts?.getOrNull(i)?.size
                    size = transfer(source.url, source.headers, file, expectedSize, before, total, req.title, i, resolved.parts.size)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    coroutineContext.ensureActive()
                    empty = if (file.length() > had) 0 else empty + 1
                    if (directParts != null && (e !is IOException || empty >= 3)) {
                        // The source refused or keeps failing: the server can still fetch it.
                        directParts = null
                        source = part
                        showRoute("Via server", "the direct source failed: ${e.message ?: "refused"}")
                        empty = 0
                        continue
                    }
                    if (e !is IOException || empty >= 4) throw e
                    delay(3_000L * (empty + 1))
                }
            }
            before += size
            meta = store.update(id) { m ->
                m.copy(parts = m.parts.toMutableList().also { it[i] = it[i].copy(done = true, size = size, tailStart = null) }, bytesDone = before)
            }!!
            dir.findFile(names[i] + GrowingFileDataSource.TAIL_SUFFIX)?.delete()
        }

        // Subtitles beside the video, named after it so other players pick them up too.
        val subs = resolved.subtitles.mapIndexedNotNull { i, s ->
            runCatching {
                val ext = s.url.substringBefore('?').substringAfterLast('.', "vtt").take(4)
                val base = names.first().substringBeforeLast('.')
                val name = "$base.${s.language ?: i}.$ext"
                val f = Storage.fileIn(dir, name, Storage.mimeFor(name))
                http.get(s.url).use { r ->
                    if (!r.isSuccessful || MuxHttp.looksLikeLoginPage(r)) return@runCatching null
                    applicationContext.contentResolver.openOutputStream(f.uri, "wt")!!.use { r.body.byteStream().copyTo(it) }
                }
                LocalSubtitle(name, s.label, s.language)
            }.getOrNull()
        }

        // With the whole file here, a frame can always stand in for missing art.
        runCatching { Enricher.posterFromVideo(applicationContext.app, id) }

        store.update(id) { it.copy(state = DownloadState.DONE, subtitles = subs, doneAt = System.currentTimeMillis(), bytesDone = before, bytesTotal = before, error = null) }
        store.live.value = store.live.value - id
        done(req.title)
    }

    private fun resolve(url: String): ResolveResponse {
        http.get(url, mapOf("Accept" to "application/json")).use { r ->
            if (MuxHttp.looksLikeLoginPage(r) || r.code == 401) throw LoginRequired()
            if (r.code == 404 || r.code == 410) throw Fatal("No longer available (${r.code})")
            // Any other 4xx is the app saying "no" (e.g. 422: a streaming playlist); retrying will not change it.
            if (r.code in 400..499 && r.code != 408 && r.code != 429) throw Fatal(reason(r.body.string()) ?: "Refused (${r.code})")
            if (!r.isSuccessful) throw IOException("Resolve answered ${r.code}")
            return MuxJson.decodeFromString(r.body.string())
        }
    }

    /** SvelteKit errors are `{"message": "..."}`. */
    private fun reason(body: String): String? =
        Regex("\"message\"\\s*:\\s*\"([^\"]+)\"").find(body)?.groupValues?.get(1)

    /** 202 while the server builds the file (HLS remux); give it up to two hours. */
    private suspend fun waitPrepared(resolved: ResolveResponse) {
        for (part in resolved.parts) {
            var tries = 0
            while (true) {
                val code = http.client.newCall(
                    Request.Builder().url(http.absolute(part.url)).head().build(),
                ).execute().use { it.code }
                if (code == 200 || code == 206) break
                if (code != 202) throw IOException("Prepare answered $code")
                if (++tries > 720) throw Fatal("The server never finished preparing the file")
                safeForeground(foreground("Preparing on the server…", 0, 0))
                delay(10_000)
            }
        }
    }

    private fun recordSize(index: Int, size: Long) {
        val part = store.get(id)?.meta?.parts?.getOrNull(index) ?: return
        if (part.size == size) return
        store.update(id) { m -> m.copy(parts = m.parts.toMutableList().also { it[index] = it[index].copy(size = size) }) }
    }

    /** Bytes [start, start+count) of [url]; also the file's total size. Null without Range support. */
    private fun ranged(url: String, headers: Map<String, String>, range: String): Request =
        Request.Builder().url(http.absolute(url)).apply { headers.forEach { (k, v) -> header(k, v) } }.header("Range", range).build()

    private fun range(url: String, headers: Map<String, String>, start: Long, count: Int): Pair<ByteArray, Long>? =
        http.client.newCall(ranged(url, headers, "bytes=$start-${start + count - 1}")).execute().use { r ->
            val total = r.header("Content-Range")?.substringAfter('/')?.toLongOrNull()
            if (r.code != 206 || total == null || MuxHttp.looksLikeLoginPage(r)) null else r.body.bytes() to total
        }

    private fun prepareForPlayback(url: String, headers: Map<String, String>, dir: androidx.documentfile.provider.DocumentFile, name: String, index: Int) {
        val total = range(url, headers, 0, 16)?.second ?: return
        recordSize(index, total)
        val extension = name.substringAfterLast('.', "").lowercase()
        val wanted = when (extension) {
            "mp4", "m4v", "mov" -> Mp4Index.trailingMoov(total) { at, n -> range(url, headers, at, n)?.first ?: ByteArray(0) }
            "mkv", "webm" -> if (total > Mp4Index.MKV_TAIL * 2) Mp4Index.Range(total - Mp4Index.MKV_TAIL, total) else null
            else -> null
        } ?: return
        val tail = Storage.fileIn(dir, name + GrowingFileDataSource.TAIL_SUFFIX)
        val length = wanted.endExclusive - wanted.start
        if (tail.length() != length) {
            http.client.newCall(ranged(url, headers, "bytes=${wanted.start}-${wanted.endExclusive - 1}")).execute().use { r ->
                if (r.code != 206 || MuxHttp.looksLikeLoginPage(r)) return
                applicationContext.contentResolver.openOutputStream(tail.uri, "wt")!!.use { r.body.byteStream().copyTo(it) }
            }
            if (tail.length() != length) return
        }
        store.update(id) { m -> m.copy(parts = m.parts.toMutableList().also { it[index] = it[index].copy(tailStart = wanted.start) }) }
    }

    /** Range-resumed transfer into [file]. Returns the final size on disk. */
    private suspend fun transfer(
        url: String,
        headers: Map<String, String>,
        file: androidx.documentfile.provider.DocumentFile,
        /** The size already established for this file; another source must agree. */
        knownSize: Long?,
        before: Long,
        total: Long,
        title: String,
        index: Int,
        count: Int,
    ): Long {
        val have = file.length()
        val req = Request.Builder().url(http.absolute(url))
        headers.forEach { (k, v) -> req.header(k, v) }
        if (have > 0) req.header("Range", "bytes=$have-")
        http.client.newCall(req.build()).execute().use { r ->
            if (MuxHttp.looksLikeLoginPage(r) || r.code == 401) throw LoginRequired()
            if (r.code == 416 && have > 0) return have // already complete
            if (r.code == 404 || r.code == 410) throw Fatal("The file is gone (${r.code})")
            if (!r.isSuccessful) throw IOException("Server answered ${r.code}")

            val resumed = r.code == 206 && have > 0
            val start = if (resumed) have else 0L
            val length = r.body.contentLength()
            val expected = if (length >= 0) start + length else -1L
            if (expected > 0) {
                // Appending bytes of a DIFFERENT file would corrupt the one here.
                // (A reply ignoring Range would otherwise truncate what is here.)
                if (have > 0 && knownSize != null && knownSize > 0 && expected != knownSize) {
                    throw Fatal("This source has a different file ($expected bytes, expected $knownSize)")
                }
                recordSize(index, expected)
            }

            val input = r.body.byteStream()
            val buf = ByteArray(256 * 1024)
            var written = start
            var lastTick = System.currentTimeMillis()
            var tickBytes = written
            var framed = false
            var rate = 0L

            applicationContext.contentResolver.openOutputStream(file.uri, if (resumed) "wa" else "wt")!!.use { out ->
                var first = !resumed
                while (true) {
                    coroutineContext.ensureActive()
                    val n = input.read(buf)
                    if (n < 0) break
                    if (first) {
                        first = false
                        // A playlist saved as a video is not a video. The server must remux it.
                        if (n >= 7 && String(buf, 0, 7) == "#EXTM3U") throw Fatal("Source is a streaming playlist; the server has to prepare it first")
                    }
                    out.write(buf, 0, n)
                    written += n
                    val now = System.currentTimeMillis()
                    if (now - lastTick > 1000) {
                        // Smoothed, so the figure does not jump with every buffer.
                        val instant = (written - tickBytes) * 1000 / (now - lastTick)
                        rate = if (rate == 0L) instant else (rate * 2 + instant) / 3
                        tickBytes = written
                        lastTick = now
                        val done = before + written
                        val all = if (total > 0) total else if (expected > 0) before + expected else 0
                        val live = Live(done, all, rate)
                        store.live.value = store.live.value + (id to live)
                        // Still no poster: try a frame once enough has arrived.
                        if (!framed && index == 0 && written > 24_000_000) {
                            framed = true
                            if (Enricher.posterFromVideo(applicationContext.app, id)) store.artVersion.value += 1
                        }
                        val label = if (count > 1) "$title · file ${index + 1}/$count" else title
                        val how = listOfNotNull(store.get(id)?.meta?.route?.let(Sources::routeText), live.speed().ifBlank { null }).joinToString(" · ")
                        safeForeground(foreground(label, done, all, how))
                    }
                }
            }
            if (expected > 0 && written != expected) throw IOException("Connection ended early ($written of $expected bytes)")
            return written
        }
    }

    // ---- notifications ------------------------------------------------------

    /**
     * Android 12+ refuses to START a foreground service from the background,
     * which is exactly when a Wi-Fi-only download wakes up. The transfer
     * carries on as ordinary background work; only the ongoing notification
     * is lost, never the download.
     */
    private suspend fun safeForeground(info: ForegroundInfo) {
        runCatching { setForeground(info) }
    }

    private fun openOffline(): PendingIntent = PendingIntent.getActivity(
        applicationContext, 0,
        Intent(applicationContext, OfflineActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        PendingIntent.FLAG_IMMUTABLE,
    )

    private fun foreground(text: String, done: Long, total: Long, how: String = ""): ForegroundInfo {
        val pct = if (total > 0) ((done * 100) / total).toInt() else 0
        val n = NotificationCompat.Builder(applicationContext, App.CH_DOWNLOADS)
            .setSmallIcon(R.drawable.ic_notify)
            .setContentTitle(text)
            .setContentText(if (total > 0) "${human(done)} of ${human(total)} · $pct%" else "Downloading")
            .setSubText(how.ifBlank { null })
            .setProgress(100, pct, total <= 0)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openOffline())
            .build()
        return if (Build.VERSION.SDK_INT >= 29) ForegroundInfo(notifId, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        else ForegroundInfo(notifId, n)
    }

    private fun done(title: String) = notify(
        NotificationCompat.Builder(applicationContext, App.CH_DOWNLOADS)
            .setSmallIcon(R.drawable.ic_notify)
            .setContentTitle("Downloaded")
            .setContentText(title)
            .setAutoCancel(true)
            .setContentIntent(openOffline())
            .build(),
    )

    private fun alert(title: String, text: String) = notify(
        NotificationCompat.Builder(applicationContext, App.CH_ALERTS)
            .setSmallIcon(R.drawable.ic_notify)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setAutoCancel(true)
            .setContentIntent(openOffline())
            .build(),
    )

    @android.annotation.SuppressLint("MissingPermission")
    private fun notify(n: android.app.Notification) {
        runCatching { NotificationManagerCompat.from(applicationContext).notify(notifId + 1, n) }
    }

    class LoginRequired : Exception()
    class Fatal(message: String) : Exception(message)

    companion object {
        const val KEY_ID = "id"

        fun human(b: Long): String = when {
            b >= 1L shl 30 -> "%.1f GB".format(b / (1L shl 30).toDouble())
            b >= 1L shl 20 -> "%.0f MB".format(b / (1L shl 20).toDouble())
            else -> "${b / 1024} KB"
        }
    }
}
