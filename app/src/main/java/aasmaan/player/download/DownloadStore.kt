package aasmaan.player.download

import android.content.Context
import androidx.documentfile.provider.DocumentFile
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.WorkInfo
import java.util.concurrent.TimeUnit
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.workDataOf
import aasmaan.player.DownloadMeta
import aasmaan.player.DownloadRequest
import aasmaan.player.LocalPart
import aasmaan.player.DownloadState
import aasmaan.player.MuxJson
import aasmaan.player.app
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import java.security.MessageDigest

/**
 * Index of downloads, rebuilt from the `.muxmeta.json` sidecars on disk.
 *
 * THE FILESYSTEM IS THE SOURCE OF TRUTH. There is no database: a reinstall,
 * "clear data", or a folder copied from another phone shows up after a
 * rescan exactly as it was. The in-memory map only saves walking the tree.
 */
class DownloadStore(private val context: Context) {

    data class Entry(val meta: DownloadMeta, val path: List<String>)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val entries = LinkedHashMap<String, Entry>()
    private val _all = MutableStateFlow<List<Entry>>(emptyList())
    val all: StateFlow<List<Entry>> = _all

    /** Live byte progress, kept out of the sidecar so we are not rewriting it every chunk. */
    val live = MutableStateFlow<Map<String, Live>>(emptyMap())

    init {
        scope.launch {
            rescan()
            // Anything that was under way when the process ended (KEEP: no duplicate).
            _all.value.filter { it.meta.state in setOf(DownloadState.QUEUED, DownloadState.PREPARING, DownloadState.DOWNLOADING) }
                .forEach { start(it.meta.id) }
            enrichAll()
        }
    }

    private val enriching = java.util.concurrent.locks.ReentrantLock()

    /** Details and artwork for one download, off the caller's thread. */
    fun enrich(id: String) {
        scope.launch {
            enriching.lock()
            try {
                runCatching { Enricher.enrich(context.app, id) }
                bump()
            } finally {
                enriching.unlock()
            }
        }
    }

    /** Whatever is still missing, for every download. Cheap when nothing is. */
    fun enrichAll() {
        _all.value.forEach { enrich(it.meta.id) }
    }

    /** Increments when files beside a download change, so artwork is re-read. */
    val artVersion = MutableStateFlow(0)
    private fun bump() {
        artVersion.value += 1
    }

    fun get(id: String): Entry? = synchronized(entries) { entries[id] }

    fun forApp(app: String): List<Entry> = _all.value.filter { it.meta.request.app == app }

    @Synchronized
    fun rescan() {
        val root = Storage.root(context)
        val found = LinkedHashMap<String, Entry>()
        fun walk(dir: DocumentFile, path: List<String>, depth: Int) {
            if (depth > 7) return
            val kids = dir.listFiles()
            // Downloads made before the folders were hidden are covered here.
            if (depth == 0 || kids.any { it.name == SIDECAR }) Storage.hide(dir)
            kids.firstOrNull { it.name == SIDECAR }?.let { f ->
                read(f)?.let { meta -> found[meta.id] = Entry(meta, path) }
            }
            kids.filter { it.isDirectory }.forEach { walk(it, path + (it.name ?: return@forEach), depth + 1) }
        }
        runCatching { walk(root, emptyList(), 0) }
        synchronized(entries) {
            entries.clear()
            entries.putAll(found)
        }
        publish()
        found.values.toList().forEach { runCatching { recoverOrphans(it) } }
        found.keys.toList().forEach { discardJoined(it) }
    }

    /** A finished streaming download no longer needs the segments it was joined from. */
    fun discardJoined(id: String) {
        val e = get(id) ?: return
        if (e.meta.state != DownloadState.DONE || LiveReaders.holds(id) || e.meta.parts.none { it.segmented }) return
        val dir = dirOf(e) ?: return
        runCatching { HlsDownload.discard(dir) }
        update(id) { m -> m.copy(parts = m.parts.map { it.copy(segmented = false) }) }
    }

    private fun read(f: DocumentFile): DownloadMeta? = runCatching {
        context.contentResolver.openInputStream(f.uri)!!.use { MuxJson.decodeFromString<DownloadMeta>(it.readBytes().decodeToString()) }
    }.getOrNull()

    private fun publish() {
        _all.value = synchronized(entries) { entries.values.sortedByDescending { it.meta.createdAt } }
    }

    /**
     * Downloads queued before the page knew its own app name were filed under
     * "app". Once that app registers, give them their real owner and prefix
     * their address, so they route to it whichever app is in front.
     */
    fun adopt(slug: String) {
        if (slug.isBlank() || slug == "app") return
        _all.value.filter { it.meta.request.app == "app" && "/api/native/" in it.meta.request.resolve }.forEach { e ->
            update(e.meta.id) { m ->
                fun fix(u: String?) = u?.replace("/api/native/", "/app/$slug/api/native/")?.replace("/app/$slug/app/$slug/", "/app/$slug/")
                m.copy(request = m.request.copy(app = slug, resolve = fix(m.request.resolve)!!))
            }
        }
    }

    /** Every copy of a title on this phone; usually one. */
    fun versions(app: String, key: String): List<Entry> =
        _all.value.filter { it.meta.request.app == app && it.meta.request.key == key }

    /** Remember a page this title was shown on. */
    fun seenOn(id: String, page: String) {
        val e = get(id) ?: return
        if (page in e.meta.pages) return
        update(id) { it.copy(pages = (it.pages + page).takeLast(6)) }
    }

    /**
     * Fetch what the app offers NOW as another copy beside the one here --
     * for a title whose release has changed. False when it is the same files.
     * Blocking: call off the main thread.
     */
    fun addVersion(e: Entry): Boolean {
        val fresh = context.app.http.get(e.meta.request.resolve, mapOf("Accept" to "application/json")).use { r ->
            if (!r.isSuccessful) error("the server answered ${r.code}")
            MuxJson.decodeFromString(aasmaan.player.ResolveResponse.serializer(), r.body.string())
        }
        val offered = fresh.parts.map { Storage.clean(it.filename) to it.size }
        val same = versions(e.meta.request.app, e.meta.request.key).any { v ->
            v.meta.parts.size == offered.size &&
                v.meta.parts.zip(offered).all { (have, new) -> have.filename == new.first && (new.second == null || have.size == null || have.size == new.second) }
        }
        if (same) return false
        val id = addSource(e)
        enrich(id)
        start(id, now = true)
        return true
    }

    /** The download for an app's title, however it was filed. */
    fun find(app: String, key: String): Entry? =
        _all.value.firstOrNull { it.meta.request.app == app && it.meta.request.key == key }

    // ---- titles and their sources -------------------------------------------

    private fun marks(e: Entry): Set<String> {
        val app = e.meta.request.app
        // Episodes share their programme's page and are still different titles.
        if (isEpisode(e)) return setOf("$app|key|${e.meta.request.key}")
        val pages = (e.meta.pages + listOfNotNull(Enricher.meta(e, "page")) + e.meta.details?.pages.orEmpty() +
            listOfNotNull(e.meta.request.key.takeIf { it.startsWith("media:") }?.let { "/details/riven/${it.removePrefix("media:")}" }))
            .mapNotNull { Sources.titlePage(it) }
        return pages.map { "$app|page|$it" }.toSet() + "$app|key|${e.meta.request.key}"
    }

    fun isEpisode(e: Entry) = Enricher.meta(e, "kind") == "episode"

    /** The pages whose posters speak for this download; a programme's, for an episode. */
    fun posterPages(e: Entry): Set<String> =
        if (isEpisode(e)) listOfNotNull(Sources.titlePage(Enricher.meta(e, "page"))).toSet() else pagesOf(e)

    /** One download's phase and how far it is. */
    fun progressOf(e: Entry, now: Live? = live.value[e.meta.id]): Pair<Sources.Phase, Float> {
        val phase = when (e.meta.state) {
            DownloadState.DONE -> Sources.Phase.DONE
            DownloadState.DOWNLOADING, DownloadState.PREPARING -> Sources.Phase.ACTIVE
            DownloadState.QUEUED -> Sources.Phase.QUEUED
            DownloadState.PAUSED -> Sources.Phase.PAUSED
            DownloadState.ERROR, DownloadState.NEEDS_LOGIN -> Sources.Phase.FAILED
        }
        return phase to Sources.fraction(phase == Sources.Phase.DONE, now?.done ?: e.meta.bytesDone, now?.total ?: e.meta.bytesTotal)
    }

    fun pagesOf(e: Entry): Set<String> = marks(e).filter { "|page|" in it }.map { it.substringAfter("|page|") }.toSet()

    /** Every title on the phone, each as its sources, the last played first. */
    fun titles(list: List<Entry> = _all.value): List<List<Entry>> = Sources.group(list, ::marks).map(::ordered)

    fun sourcesOf(id: String): List<Entry> = titles().firstOrNull { g -> g.any { it.meta.id == id } }.orEmpty()

    /** Last played first; before anything is played, the newest first. */
    fun ordered(list: List<Entry>): List<Entry> =
        list.sortedWith(compareByDescending<Entry> { it.meta.lastPlayedAt ?: 0L }.thenByDescending { it.meta.createdAt })

    fun played(id: String) {
        scope.launch { update(id) { it.copy(lastPlayedAt = System.currentTimeMillis()) } }
    }

    /**
     * A folder no other download is using. Two sources must never share one:
     * the second would overwrite the first's record, and deleting either would
     * delete both.
     */
    @Synchronized
    private fun freePath(wanted: List<String>, id: String): List<String> {
        val taken = synchronized(entries) { entries.values.filter { it.meta.id != id }.map { e -> e.path.map { it.lowercase() } }.toSet() }
        var path = wanted.map { Storage.clean(it) }
        var n = 2
        while (path.map { it.lowercase() } in taken || occupied(path, id)) {
            path = wanted.dropLast(1).map { Storage.clean(it) } + Storage.clean("${wanted.last().take(110)} ($n)")
            n++
        }
        return path
    }

    /** A folder with someone else's record in it, indexed or not. */
    private fun occupied(path: List<String>, id: String): Boolean {
        val sidecar = Storage.find(Storage.root(context), path)?.findFile(SIDECAR) ?: return false
        return read(sidecar)?.id != id
    }

    /** A new, separate copy of a title, beside whatever is already here. */
    @Synchronized
    private fun addSource(from: Entry): String {
        val id = idFor(from.meta.request.app, "${from.meta.request.key}#${System.currentTimeMillis()}")
        val base = from.path.last().replace(Regex(" \\(\\d+\\)$"), "")
        val path = freePath(from.path.dropLast(1) + base, id)
        save(
            DownloadMeta(id = id, request = from.meta.request, appName = from.meta.appName, appColor = from.meta.appColor, pages = from.meta.pages),
            path,
        )
        return id
    }

    /**
     * The app now offers different files for a download that already has some.
     * THE ONES HERE STAY: this copy is paused and kept, and the new files get a
     * copy of their own (once -- not again each time the old one is resumed).
     */
    @Synchronized
    fun keepAndSplit(id: String) {
        val old = get(id) ?: return
        val first = !old.meta.superseded
        val complete = old.meta.state == DownloadState.DONE
        update(id) {
            it.copy(
                state = if (complete) DownloadState.DONE else DownloadState.PAUSED,
                superseded = true,
                error = null,
                routeNote = "The server now offers a different source. What is here is kept and can still be played.",
            )
        }
        if (!first) return
        val others = versions(old.meta.request.app, old.meta.request.key).filter { it.meta.id != id && !it.meta.superseded }
        val next = others.maxByOrNull { it.meta.createdAt }?.meta?.id ?: addSource(old)
        enrich(next)
        start(next, now = true)
    }

    /**
     * Videos lying in a download's folder that its record no longer lists.
     * Up to 0.5.0 a changed release rewrote the file list and left the old file
     * behind like this. Each becomes a source of its own again. App storage
     * only: a chosen folder cannot be rearranged reliably.
     */
    private fun recoverOrphans(found: Entry) {
        val dir = dirOf(found) ?: return
        if (dir.uri.scheme != "file" || found.meta.parts.isEmpty()) return
        val listed = found.meta.parts.map { it.filename }.toSet()
        val folder = java.io.File(dir.uri.path!!)
        folder.listFiles().orEmpty()
            .filter { it.isFile && it.name !in listed && it.length() > 1_000_000 && it.extension.lowercase() in VIDEO }
            .forEach { video ->
                val id = idFor(found.meta.request.app, "${found.meta.request.key}#orphan#${video.name}")
                if (get(id) != null) return@forEach
                val tail = java.io.File(folder, video.name + aasmaan.player.player.GrowingFileDataSource.TAIL_SUFFIX).takeIf { it.isFile }
                // The size it will be: where the media data ends, plus the fetched end.
                val mediaEnd = runCatching {
                    java.io.RandomAccessFile(video, "r").use { raf ->
                        Sources.endOfMediaData { at, n ->
                            if (at + n > raf.length()) ByteArray(0) else ByteArray(n).also { raf.seek(at); raf.readFully(it) }
                        }
                    }
                }.getOrNull()
                val total = mediaEnd?.let { it + (tail?.length() ?: 0L) }
                val complete = total != null && tail == null && video.length() >= total
                val path = freePath(found.path.dropLast(1) + "${found.path.last().take(100)} (earlier)", id)
                val target = Storage.mkdirs(Storage.root(context), path)
                val targetFolder = java.io.File(target.uri.path!!)
                val modified = video.lastModified()
                // A move within app storage: no bytes are copied, so it cannot half-write.
                if (tail != null && !tail.renameTo(java.io.File(targetFolder, tail.name))) return@forEach
                if (!video.renameTo(java.io.File(targetFolder, video.name))) return@forEach
                save(
                    DownloadMeta(
                        id = id,
                        request = found.meta.request,
                        appName = found.meta.appName,
                        appColor = found.meta.appColor,
                        pages = found.meta.pages,
                        state = if (complete) DownloadState.DONE else DownloadState.PAUSED,
                        parts = listOf(LocalPart(video.name, total ?: java.io.File(targetFolder, video.name).length(), null, complete, if (tail != null) mediaEnd else null)),
                        superseded = true,
                        release = video.name,
                        routeNote = "An earlier source, kept from before the title's release changed.",
                        createdAt = minOf(modified, found.meta.createdAt - 1),
                        bytesDone = java.io.File(targetFolder, video.name).length(),
                        bytesTotal = total ?: 0L,
                    ),
                    path,
                )
                Storage.hide(target)
            }
    }

    fun dirOf(e: Entry): DocumentFile? = Storage.find(Storage.root(context), e.path)

    fun save(meta: DownloadMeta, path: List<String>) {
        val dir = Storage.mkdirs(Storage.root(context), path)
        val f = Storage.fileIn(dir, SIDECAR, "application/json")
        context.contentResolver.openOutputStream(f.uri, "wt")!!.use {
            it.write(MuxJson.encodeToString(DownloadMeta.serializer(), meta).encodeToByteArray())
        }
        synchronized(entries) { entries[meta.id] = Entry(meta, path) }
        publish()
    }

    // Synchronized: the worker and the enricher both rewrite a sidecar, and a
    // read-change-write that interleaves would drop one of their changes.
    @Synchronized
    fun update(id: String, change: (DownloadMeta) -> DownloadMeta): DownloadMeta? {
        val e = get(id) ?: return null
        val next = change(e.meta)
        save(next, e.path)
        return next
    }

    /** Queue (or re-queue: same app + key is the same download) and start the worker. */
    fun enqueue(req: DownloadRequest): String {
        val here = versions(req.app, req.key)
        val id = (here.filterNot { it.meta.superseded }.maxByOrNull { it.meta.createdAt } ?: here.firstOrNull())?.meta?.id
            ?: idFor(req.app, req.key)
        val manifest = context.app.manifests.get(req.app)
        val appFolder = manifest?.name ?: req.app
        val path = listOf(appFolder) + req.folder.ifEmpty { listOf(req.title) }
        val existing = get(id)
        val meta = (existing?.meta ?: DownloadMeta(id = id, request = req)).copy(
            request = req,
            appName = appFolder,
            appColor = manifest?.color,
            state = if (existing?.meta?.state == DownloadState.DONE) DownloadState.DONE else DownloadState.QUEUED,
            error = null,
        )
        save(meta, existing?.path ?: freePath(path, id))
        // At once, whatever the video's network setting: the download must be
        // recognisable while it waits.
        enrich(id)
        if (meta.state != DownloadState.DONE) start(id)
        return id
    }

    /**
     * [now] = a person asked (Resume, Play): replace a job that is sitting out
     * a retry delay. Without it a waiting job is left alone, and so is a
     * running one either way.
     */
    fun start(id: String, now: Boolean = false) {
        if (now && get(id)?.meta?.state in setOf(DownloadState.PAUSED, DownloadState.ERROR, DownloadState.NEEDS_LOGIN)) {
            update(id) { it.copy(state = DownloadState.QUEUED, error = null) }
        }
        val wifi = context.app.prefs.wifiOnly
        val work = OneTimeWorkRequestBuilder<DownloadWorker>()
            .setInputData(workDataOf(DownloadWorker.KEY_ID to id))
            .setConstraints(
                Constraints.Builder()
                    .setRequiredNetworkType(if (wifi) NetworkType.UNMETERED else NetworkType.CONNECTED)
                    .build(),
            )
            .addTag(TAG)
            // A fixed short wait. The default doubles each time, so a big file
            // interrupted a few times was soon waiting for hours.
            .setBackoffCriteria(BackoffPolicy.LINEAR, 15, TimeUnit.SECONDS)
            .build()
        val manager = WorkManager.getInstance(context)
        scope.launch {
            val running = runCatching { manager.getWorkInfosForUniqueWork("dl-$id").get().any { it.state == WorkInfo.State.RUNNING } }.getOrDefault(false)
            val policy = if (now && !running) ExistingWorkPolicy.REPLACE else ExistingWorkPolicy.KEEP
            manager.enqueueUniqueWork("dl-$id", policy, work)
        }
    }

    fun pause(id: String) {
        WorkManager.getInstance(context).cancelUniqueWork("dl-$id")
        update(id) { it.copy(state = DownloadState.PAUSED) }
    }

    private val unfinished get() = _all.value.filter { it.meta.state != DownloadState.DONE && !it.meta.superseded }

    fun pauseAll() {
        unfinished.filter { it.meta.state != DownloadState.PAUSED }.forEach { pause(it.meta.id) }
    }

    /** Everything unfinished, including what was paused or had failed: a person asked. */
    fun resumeAll() {
        unfinished.forEach { e ->
            update(e.meta.id) { it.copy(state = if (it.state == DownloadState.DOWNLOADING) it.state else DownloadState.QUEUED, error = null) }
            start(e.meta.id, now = true)
        }
    }

    fun resumeAllWaiting() {
        _all.value.filter { it.meta.state in setOf(DownloadState.QUEUED, DownloadState.NEEDS_LOGIN) }.forEach { start(it.meta.id) }
    }

    fun delete(id: String) {
        WorkManager.getInstance(context).cancelUniqueWork("dl-$id")
        val e = get(id) ?: return
        dirOf(e)?.delete()
        synchronized(entries) { entries.remove(id) }
        publish()
    }

    companion object {
        private val VIDEO = setOf("mp4", "m4v", "mkv", "webm", "mov", "avi", "ts")
        const val SIDECAR = ".muxmeta.json"
        const val TAG = "mux-download"

        fun idFor(app: String, key: String): String {
            val d = MessageDigest.getInstance("SHA-1").digest("$app\u0000$key".encodeToByteArray())
            return d.take(10).joinToString("") { "%02x".format(it) }
        }
    }
}
