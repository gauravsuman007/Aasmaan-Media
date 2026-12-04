package aasmaan.player.download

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
import aasmaan.player.App
import aasmaan.player.DownloadMeta
import aasmaan.player.DownloadState
import aasmaan.player.LocalPart
import aasmaan.player.LocalSubtitle
import aasmaan.player.MuxJson
import aasmaan.player.R
import aasmaan.player.ResolveResponse
import aasmaan.player.ResolvedPart
import aasmaan.player.direct.WebLinks
import androidx.documentfile.provider.DocumentFile
import java.io.File
import aasmaan.player.app
import aasmaan.player.net.MuxHttp
import aasmaan.player.player.GrowingFileDataSource
import aasmaan.player.offline.OfflineActivity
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

    /** The app a download belongs to, as (slug, name): its titles are kept out of notifications while its downloads are locked. */
    private var owner: Pair<String, String>? = null

    private fun shown(title: String) = owner?.let { applicationContext.app.locks.mask(it.first, it.second, title) } ?: title

    override suspend fun getForegroundInfo(): ForegroundInfo = foreground("Preparing…", 0, 0)

    override suspend fun doWork(): Result {
        // Android may restart this job before the list has been read after a
        // process start (an update, say); read it rather than give the download up.
        val entry = store.get(id) ?: run { store.rescan(); store.get(id) } ?: return Result.failure()
        if (entry.meta.state == DownloadState.DONE) return Result.success()
        owner = entry.meta.request.app to entry.meta.appName
        safeForeground(foreground("Starting…", 0, 0))

        return try {
            run(entry)
            Result.success()
        } catch (e: CancellationException) {
            throw e
        } catch (e: LoginRequired) {
            store.update(id) { it.copy(state = DownloadState.NEEDS_LOGIN, error = "Signed out of ${it.appName}") }
            alert("Sign in to ${entry.meta.appName}", "\"${shown(entry.meta.request.title)}\" resumes once you open ${entry.meta.appName} again.")
            Result.success()
        } catch (e: Fatal) {
            store.update(id) { it.copy(state = DownloadState.ERROR, error = e.message) }
            alert("Download failed", "${shown(entry.meta.request.title)}: ${e.message}")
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
        if (resolved.parts.size == 1 && resolved.parts[0].label != null) {
            fromSources(entry, resolved)
            return
        }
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
        done(shown(req.title))
    }

    // ---- one file, several places it could come from --------------------------

    /** One way to fetch one source. */
    private class Way(val url: String, val headers: Map<String, String>, val route: String, val playlist: Boolean?)

    /** Direct first where the Video route setting allows, then through the server. */
    private suspend fun waysFor(source: ResolvedPart, notes: MutableList<String>): List<Way> {
        val app = applicationContext.app
        val server = Way(source.url, source.headers, "Via server", null)
        val web = WebLinks.parse(http.absolute(source.url))
        val direct = when {
            app.prefs.routeMode == "server" -> null
            // A web link goes direct even at home: the server only relays it.
            web != null -> {
                val found = app.scrapers.lookup(web, null)
                val part = found.route?.parts?.firstOrNull()
                if (part == null) found.reason?.let { notes.add(it) }
                part?.let { Way(it.url, it.headers, "Direct · ${found.route.label}", it.mime?.contains("mpegurl")) }
            }
            source.direct != null && (source.direct.preferred || DirectSource.wanted(app)) ->
                Way(source.direct.url, source.direct.headers, "Direct · ${source.direct.label ?: source.label}", null)
            else -> null
        }
        return listOfNotNull(direct, server)
    }

    /** Whether the address answers with a playlist; throws when it does not answer. */
    private fun looksLikePlaylist(way: Way): Boolean {
        if (way.playlist == true) return true
        val request = Request.Builder().url(http.absolute(way.url)).header("Range", "bytes=0-15")
        way.headers.forEach { (k, v) -> request.header(k, v) }
        http.client.newCall(request.build()).execute().use { r ->
            if (http.isMuxUrl(r.request.url.toString()) && (r.code == 401 || MuxHttp.looksLikeLoginPage(r))) throw LoginRequired()
            if (!r.isSuccessful) throw IOException("the source answered ${r.code}")
            val head = ByteArray(16)
            var n = 0
            val input = r.body.byteStream()
            while (n < head.size) {
                val read = input.read(head, n, head.size - n)
                if (read < 0) break
                n += read
            }
            val type = r.header("Content-Type").orEmpty().lowercase()
            if (type.startsWith("text/html")) throw IOException("the source answered with a web page")
            return "mpegurl" in type || Hls.isPlaylist(String(head, 0, n))
        }
    }

    private suspend fun fromSources(entry: DownloadStore.Entry, resolved: ResolveResponse) {
        val dir = Storage.mkdirs(Storage.root(applicationContext), entry.path)
        Storage.hide(dir)
        val kept = entry.meta.parts.firstOrNull()?.let { part ->
            (dir.findFile(part.filename)?.length() ?: 0L) > 0 || HlsDownload(applicationContext.app, dir, part.filename).started()
        } == true
        // With bytes here, only the source they came from may add to them.
        val pinned = entry.meta.pinned?.takeIf { kept }
        val candidates = if (pinned != null) listOf(pinned) else resolved.parts + resolved.alternates
        val notes = ArrayList<String>()
        var last: Exception = IOException("no source answered")

        runCatching { Enricher.enrich(applicationContext.app, id) }

        for (source in candidates) {
            val name = if (pinned != null) entry.meta.parts[0].filename else Storage.clean(source.filename)
            val hls = HlsDownload(applicationContext.app, dir, name)
            for (way in waysFor(source, notes)) {
                coroutineContext.ensureActive()
                try {
                    val playlist = hls.started() || looksLikePlaylist(way)
                    store.update(id) { m ->
                        val old = m.parts.firstOrNull()?.takeIf { it.filename == name }
                        m.copy(
                            state = DownloadState.DOWNLOADING, error = null, pinned = source,
                            origin = source.label, release = source.release ?: m.release,
                            route = way.route, routeNote = notes.lastOrNull().takeIf { way.route == "Via server" },
                            parts = listOf(old ?: LocalPart(name, null, null, false, null)),
                        )
                    }
                    if (playlist) savePlaylist(entry, dir, name, hls, way) else saveFile(entry, dir, name, way)
                    return
                } catch (e: CancellationException) {
                    throw e
                } catch (e: LoginRequired) {
                    throw e
                } catch (e: HlsDownload.Mismatch) {
                    // The other way may still serve the same version.
                    last = Fatal(e.message ?: "the source changed")
                    notes.add(e.message ?: "the source changed")
                } catch (e: Exception) {
                    coroutineContext.ensureActive()
                    last = e
                    notes.add("${source.label}: ${e.message ?: "failed"}")
                }
            }
            // Part of this one is here: wait and carry on with it rather than start another.
            val begun = hls.started() || (dir.findFile(name)?.length() ?: 0L) > 0
            if (begun) break
            // Nothing arrived: leave no empty files behind for the next source.
            hls.cleanUp()
            dir.findFile(name)?.delete()
        }
        if (last is Hls.Unsupported) throw Fatal(last.message ?: "this source cannot be saved")
        throw last
    }

    private suspend fun saveFile(entry: DownloadStore.Entry, dir: DocumentFile, name: String, way: Way) {
        val file = Storage.fileIn(dir, name, Storage.mimeFor(name))
        runCatching { prepareForPlayback(way.url, way.headers, dir, name, 0) }
        val expected = store.get(id)?.meta?.parts?.firstOrNull()?.size
        val size = transfer(way.url, way.headers, file, expected, 0, expected ?: 0, entry.meta.request.title, 0, 1)
        finish(entry, dir, name, size, null)
        dir.findFile(name + GrowingFileDataSource.TAIL_SUFFIX)?.delete()
    }

    private suspend fun savePlaylist(entry: DownloadStore.Entry, dir: DocumentFile, name: String, hls: HlsDownload, way: Way) {
        val title = entry.meta.request.title
        var framed = false
        var recorded = 0L
        // From here the player can start on it.
        fun playable(seconds: Double) {
            store.update(id) { m -> m.copy(parts = m.parts.map { it.copy(segmented = true, duration = seconds) }) }
        }
        val joined = hls.run(way.url, way.headers, ::playable) { done, expected, rate ->
            val live = Live(done, expected, rate)
            store.live.value = store.live.value + (id to live)
            // Kept now and then so a paused download still shows how far it got.
            if (System.currentTimeMillis() - recorded > 5000) {
                recorded = System.currentTimeMillis()
                store.update(id) { it.copy(bytesDone = done, bytesTotal = expected) }
            }
            if (!framed && done > 24_000_000) framed = true
            safeForeground(foreground(shown(title), done, expected, live.speed()))
        }

        safeForeground(foreground("Finishing ${shown(title)}", 0, 0))
        val temporary = File(applicationContext.cacheDir, "remux-$id.mp4")
        temporary.delete()
        var finalName = name
        var failed = Remux.toMp4(applicationContext, joined.file.uri, temporary)
        if (failed == null && temporary.length() > 0) {
            val out = Storage.fileIn(dir, name, Storage.mimeFor(name))
            applicationContext.contentResolver.openOutputStream(out.uri, "wt")!!.use { sink -> temporary.inputStream().use { it.copyTo(sink) } }
        } else {
            // Kept as the joined segments: it plays, though joined MP4 pieces cannot be sought.
            failed = failed ?: "nothing was written"
            android.util.Log.w("DownloadWorker", "remux failed: $failed")
            finalName = name.substringBeforeLast('.') + if (joined.fragmented) ".m4v" else ".ts"
            val out = Storage.fileIn(dir, finalName, Storage.mimeFor(finalName))
            applicationContext.contentResolver.openOutputStream(out.uri, "wt")!!.use { sink ->
                applicationContext.contentResolver.openInputStream(joined.file.uri)!!.use { it.copyTo(sink) }
            }
        }
        temporary.delete()
        val size = dir.findFile(finalName)?.length() ?: 0L
        finish(entry, dir, finalName, size, joined.seconds)
        // A player part-way through the arriving copy goes on reading it.
        store.discardJoined(id)
    }

    private fun finish(entry: DownloadStore.Entry, dir: DocumentFile, name: String, size: Long, seconds: Double?) {
        runCatching { Enricher.posterFromVideo(applicationContext.app, id) }
        store.update(id) { m ->
            m.copy(
                state = DownloadState.DONE, error = null, doneAt = System.currentTimeMillis(), pinned = null,
                parts = listOf(LocalPart(name, size, seconds ?: m.parts.firstOrNull()?.duration, true, null, m.parts.firstOrNull()?.segmented == true)),
                bytesDone = size, bytesTotal = size,
            )
        }
        store.live.value = store.live.value - id
        done(shown(entry.meta.request.title))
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
                        safeForeground(foreground(shown(label), done, all, how))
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
