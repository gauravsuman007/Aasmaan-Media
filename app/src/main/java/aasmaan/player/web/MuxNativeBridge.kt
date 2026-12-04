package aasmaan.player.web

import android.content.Intent
import android.webkit.JavascriptInterface
import android.widget.Toast
import aasmaan.player.AppManifest
import aasmaan.player.BuildConfigLite
import aasmaan.player.DownloadRequest
import aasmaan.player.MuxJson
import aasmaan.player.PlayRequest
import aasmaan.player.app
import aasmaan.player.offline.OfflineActivity
import aasmaan.player.player.ExternalPlayer
import aasmaan.player.player.PlayerActivity
import aasmaan.player.settings.SettingsActivity
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/**
 * `window.MuxNative`. Every method:
 *
 *  - answers ONLY the multiplexer's own origin. Apps embed third-party
 *    pages; none of them may queue downloads or launch intents;
 *  - checks that the app named in a request is the app whose page is
 *    calling (`/app/<slug>/...`), so one app cannot write into another's
 *    folder or offline section;
 *  - turns app-relative URLs into absolute multiplexer URLs, so routing is by
 *    path and never by "whichever app is in front".
 *
 * Returns are JSON strings; malformed input returns "" rather than throwing
 * into the page.
 */
class MuxNativeBridge(private val activity: MainActivity) {
    private val app get() = activity.app

    private fun allowed(): Boolean = app.http.isMuxUrl(activity.currentUrl)

    /** The slug of the calling page, from `/app/<slug>/...`, or null on the picker. */
    private fun callerApp(): String? {
        val segs = activity.currentUrl?.toHttpUrlOrNull()?.pathSegments ?: return null
        return if (segs.size >= 2 && segs[0] == "app") segs[1] else null
    }

    private fun appOk(requested: String): Boolean {
        val caller = callerApp() ?: return true // direct, not behind /app/: trust the page's own claim
        return caller == requested
    }

    private fun prefixed(url: String?): String? {
        if (url == null) return null
        if (url.contains("://")) return url
        val caller = callerApp() ?: return app.http.absolute(url)
        val path = if (url.startsWith("/app/")) url else "/app/$caller${if (url.startsWith("/")) "" else "/"}$url"
        return app.http.absolute(path)
    }

    @JavascriptInterface
    fun version(): Int = if (allowed()) BuildConfigLite.BRIDGE_VERSION else 0

    @JavascriptInterface
    fun capabilities(): String = if (!allowed()) "[]" else
        """["download","play","external","offline","pip","subtitles","quality","clearkey","bottombar","audiourl","ytlookup"]"""

    // ---- downloads ----------------------------------------------------------

    /** One DownloadRequest or an array of them. Returns the ids as a JSON array. */
    @JavascriptInterface
    fun enqueue(json: String): String {
        if (!allowed()) return ""
        return runCatching {
            val trimmed = json.trim()
            val list = if (trimmed.startsWith("[")) MuxJson.decodeFromString(ListSerializer(DownloadRequest.serializer()), trimmed)
            else listOf(MuxJson.decodeFromString(DownloadRequest.serializer(), trimmed))
            val ids = list.mapNotNull { normalise(it) }.map { app.downloads.enqueue(it) }
            if (ids.size == 1) currentPage()?.let { app.downloads.seenOn(ids[0], it) }
            activity.runOnUiThread {
                val wifi = if (app.prefs.wifiOnly) " (Wi-Fi only)" else ""
                Toast.makeText(activity, if (ids.size == 1) "Download queued$wifi" else "${ids.size} downloads queued$wifi", Toast.LENGTH_SHORT).show()
            }
            MuxJson.encodeToString(ListSerializer(String.serializer()), ids)
        }.getOrElse { "" }
    }

    /** Fill the app from the caller, make URLs absolute; null if it names another app. */
    private fun normalise(r: DownloadRequest): DownloadRequest? {
        val slug = r.app.ifBlank { callerApp() ?: "app" }
        if (!appOk(slug)) return null
        return r.copy(app = slug, resolve = prefixed(r.resolve)!!, poster = prefixed(r.poster))
    }

    /** `[{id,key,title,state,done,total,error}]` for the calling app's downloads. */
    @JavascriptInterface
    fun status(appSlug: String): String {
        if (!allowed() || !appOk(appSlug)) return "[]"
        val live = app.downloads.live.value
        val arr: JsonArray = buildJsonArray {
            app.downloads.forApp(appSlug).forEach { e ->
                val m = e.meta
                val p = live[m.id]
                add(buildJsonObject {
                    put("id", m.id)
                    put("key", m.request.key)
                    put("title", m.request.title)
                    put("state", m.state.name.lowercase())
                    put("done", p?.done ?: m.bytesDone)
                    put("total", p?.total ?: m.bytesTotal)
                    m.error?.let { put("error", it) }
                })
            }
        }
        return arr.toString()
    }

    @JavascriptInterface
    fun cancel(id: String) {
        if (!allowed()) return
        val e = app.downloads.get(id) ?: return
        if (appOk(e.meta.request.app)) app.downloads.delete(id)
    }

    @JavascriptInterface
    fun pause(id: String) {
        if (!allowed()) return
        val e = app.downloads.get(id) ?: return
        if (appOk(e.meta.request.app)) app.downloads.pause(id)
    }

    @JavascriptInterface
    fun resume(id: String) {
        if (!allowed()) return
        val e = app.downloads.get(id) ?: return
        if (appOk(e.meta.request.app)) app.downloads.start(id, now = true)
    }

    @JavascriptInterface
    fun openOffline(appSlug: String?) {
        if (!allowed()) return
        activity.startActivity(Intent(activity, OfflineActivity::class.java).putExtra(OfflineActivity.EXTRA_APP, appSlug ?: callerApp()))
        // An app's `/downloads` page only exists to open this screen. Step it
        // off the history now, underneath, so Back from the downloads lands on
        // the page they were opened from.
        activity.runOnUiThread {
            val path = activity.web.url?.toHttpUrlOrNull()?.encodedPath.orEmpty().trimEnd('/')
            if (path.endsWith("/downloads") && activity.web.canGoBack()) activity.web.goBack()
        }
    }

    /**
     * Everything on THIS phone for the calling app, for its Downloads page and
     * poster badges. Progress positions are what this phone last saw.
     */
    @JavascriptInterface
    fun downloads(appSlug: String): String {
        if (!allowed() || !appOk(appSlug)) return "[]"
        val live = app.downloads.live.value
        return buildJsonArray {
            app.downloads.forApp(appSlug).forEach { e ->
                val m = e.meta
                val now = live[m.id]
                val seen = app.progress.get(appSlug, m.request.key)
                add(buildJsonObject {
                    put("id", m.id)
                    put("key", m.request.key)
                    put("title", m.request.title)
                    put("state", m.state.name.lowercase())
                    put("done", now?.done ?: m.bytesDone)
                    put("total", now?.total ?: m.bytesTotal)
                    put("speed", now?.bytesPerSecond ?: 0L)
                    m.route?.let { put("route", aasmaan.player.download.Sources.routeText(it)) }
                    put("playable", aasmaan.player.download.LocalPlayback.playable(e))
                    put("files", m.parts.size)
                    put("section", m.request.section ?: "")
                    put("addedAt", m.createdAt)
                    m.request.poster?.let { put("poster", it) }
                    m.request.meta["page"]?.let { put("page", it) }
                    m.request.meta["site"]?.let { put("group", it) }
                    seen?.let { put("position", it.position); put("duration", it.duration) }
                    m.error?.let { put("error", it) }
                })
            }
        }.toString()
    }

    /** Play a download, finished or still arriving. */
    @JavascriptInterface
    fun playDownload(id: String): Boolean {
        if (!allowed()) return false
        val e = app.downloads.get(id) ?: return false
        if (!appOk(e.meta.request.app) || !aasmaan.player.download.LocalPlayback.playable(e)) return false
        val request = aasmaan.player.download.LocalPlayback.request(app, e, fromStart = false) ?: return false
        // Watching it: do not leave it sitting out a retry delay.
        if (e.meta.state == aasmaan.player.DownloadState.QUEUED) app.downloads.start(id, now = true)
        activity.runOnUiThread { PlayerActivity.start(activity, request) }
        return true
    }

    /** The title page being shown, mount prefix removed. */
    private fun currentPage(): String? =
        aasmaan.player.download.Sources.titlePage(activity.currentUrl?.toHttpUrlOrNull()?.encodedPath)

    /**
     * Play the copy on this phone, asking which when there are several. False
     * when there is none with anything to play, so the caller streams instead.
     */
    private fun playCopies(appSlug: String, key: String, startAt: Double?, progressUrl: String?): Boolean {
        if (key.isBlank()) return false
        // A library title's Play offers every source of the title, including web
        // videos downloaded from its page. A particular web video plays only itself.
        val exact = app.downloads.versions(appSlug, key)
        val all = if (key.startsWith("media:")) {
            val pages = setOfNotNull("/details/riven/${key.removePrefix("media:")}", currentPage())
            app.downloads.titles().filter { group ->
                group.first().meta.request.app == appSlug &&
                    group.any { e -> e.meta.request.key == key || app.downloads.pagesOf(e).any { it in pages } }
            }.flatten()
        } else exact
        val copies = app.downloads.ordered(all).filter { aasmaan.player.download.LocalPlayback.playable(it) }
        if (copies.isEmpty()) return false
        currentPage()?.let { page -> copies.forEach { app.downloads.seenOn(it.meta.id, page) } }

        fun start(e: aasmaan.player.download.DownloadStore.Entry) {
            Thread {
                val local = aasmaan.player.download.LocalPlayback.request(app, e, fromStart = false) ?: return@Thread
                if (e.meta.state == aasmaan.player.DownloadState.QUEUED) app.downloads.start(e.meta.id, now = true)
                // With several sources the title's one remembered position may belong to
                // another of them: each resumes at its own. "Start over" still holds.
                val from = if (copies.size > 1 && startAt != 0.0) null else startAt
                val request = local.copy(
                    startAt = from,
                    progressUrl = (progressUrl ?: local.progressUrl).takeIf { e.meta.request.key == key },
                )
                activity.runOnUiThread {
                    if (app.prefs.defaultPlayer == "external" && e.meta.state == aasmaan.player.DownloadState.DONE) ExternalPlayer.open(activity, request)
                    else PlayerActivity.start(activity, request)
                }
            }.start()
        }

        if (copies.size == 1) {
            start(copies[0])
        } else {
            activity.runOnUiThread {
                android.app.AlertDialog.Builder(activity, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                    .setTitle("Play which source?")
                    .setItems(copies.map { aasmaan.player.download.LocalPlayback.describe(it) }.toTypedArray()) { _, w -> start(copies[w]) }
                    .show()
            }
        }
        return true
    }

    /**
     * Asked by a page's Play button before it prepares a stream: true when the
     * phone's own copy has taken over. [startAt] below zero = where it was left.
     */
    @JavascriptInterface
    fun playLocal(appSlug: String, key: String, startAt: Double): Boolean =
        allowed() && appOk(appSlug) && playCopies(appSlug, key, startAt.takeIf { it >= 0 }, app.manifests.get(appSlug)?.progress)

    /**
     * What the injected badge script draws: a status for each poster. A poster
     * is found by the page it links to, or by a download key it is marked with.
     * Several sources of one film are as done as the best of them; a
     * programme's episodes count together.
     */
    @JavascriptInterface
    fun badges(): String {
        if (!allowed()) return "[]"
        val caller = callerApp()
        val live = app.downloads.live.value
        val mine = app.downloads.all.value.filter { (caller == null || it.meta.request.app == caller) && !(it.meta.superseded && it.meta.state != aasmaan.player.DownloadState.DONE) }
        fun badge(files: List<aasmaan.player.download.DownloadStore.Entry>, pages: Collection<String>, key: String?) = buildJsonObject {
            val status = aasmaan.player.download.Sources.status(files.map { app.downloads.progressOf(it, live[it.meta.id]) })
            put("done", status.complete)
            put("fraction", status.fraction)
            put("label", status.label)
            put("pages", buildJsonArray { pages.forEach { add(kotlinx.serialization.json.JsonPrimitive(it)) } })
            key?.let { put("key", it) }
        }
        return buildJsonArray {
            val (episodes, films) = mine.partition { app.downloads.isEpisode(it) }
            app.downloads.titles(films).forEach { group ->
                val best = group.firstOrNull { it.meta.state == aasmaan.player.DownloadState.DONE } ?: group.first()
                add(badge(listOf(best), group.flatMap { app.downloads.pagesOf(it) }.distinct(), null))
            }
            episodes.groupBy { it.meta.request.app to app.downloads.posterPages(it) }.forEach { (group, files) -> add(badge(files, group.second, null)) }
            episodes.forEach { add(badge(listOf(it), emptyList(), it.meta.request.key)) }
        }.toString()
    }

    // ---- playback -----------------------------------------------------------

    private fun parsePlay(json: String): PlayRequest? = runCatching {
        val r = MuxJson.decodeFromString(PlayRequest.serializer(), json)
        val slug = r.app.ifBlank { callerApp() ?: "" }
        if (!appOk(slug)) return null
        r.copy(
            app = slug,
            poster = prefixed(r.poster),
            parts = r.parts.map { it.copy(url = prefixed(it.url)!!) },
            subtitles = r.subtitles.map { it.copy(url = prefixed(it.url)!!) },
            qualities = r.qualities.map { it.copy(url = prefixed(it.url)!!) },
            fallbacks = r.fallbacks.mapNotNull { prefixed(it) },
            directResolve = prefixed(r.directResolve),
            statusUrl = prefixed(r.statusUrl),
            routes = r.routes.map { rt -> rt.copy(parts = rt.parts.map { it.copy(url = prefixed(it.url)!!) }) },
            progressUrl = prefixed(r.progressUrl),
            nextUrl = prefixed(r.nextUrl),
            ytBundles = prefixed(r.ytBundles),
            download = r.download?.let { normalise(it.copy(app = it.app.ifBlank { slug })) },
        )
    }.getOrNull()

    /** Built-in player. Returns false if the request could not be read. */
    @JavascriptInterface
    fun play(json: String): Boolean {
        if (!allowed()) return false
        val parsed = parsePlay(json) ?: return false
        // A copy on this phone is what plays, finished or still arriving.
        parsed.download?.let { d ->
            if (playCopies(d.app, d.key, parsed.startAt, parsed.progressUrl)) return true
        }
        val r = parsed
        activity.runOnUiThread {
            val video = r.ytId
            if (video != null) {
                // The lookup is the built-in player's, so "external" does not apply.
                if (app.prefs.youtubeMode == "youtube") aasmaan.player.player.YouTubeApp.open(activity, video)
                else PlayerActivity.start(activity, r)
            } else when (app.prefs.defaultPlayer) {
                "external" -> ExternalPlayer.open(activity, r)
                else -> PlayerActivity.start(activity, r)
            }
        }
        return true
    }

    /** Typed ACTION_VIEW chooser (MX Player, VLC, …), whatever the default player is. */
    @JavascriptInterface
    fun openExternal(json: String): Boolean {
        if (!allowed()) return false
        val r = parsePlay(json) ?: return false
        activity.runOnUiThread { ExternalPlayer.open(activity, r) }
        return true
    }

    /** "builtin" | "external" | "web": lets a page keep its own player when asked to. */
    @JavascriptInterface
    fun defaultPlayer(): String = if (allowed()) app.prefs.defaultPlayer else "web"

    // ---- offline manifest ---------------------------------------------------

    @JavascriptInterface
    fun registerApp(json: String) {
        if (!allowed()) return
        runCatching {
            val parsed = MuxJson.decodeFromString(AppManifest.serializer(), json)
            val m = parsed.copy(app = parsed.app.ifBlank { callerApp() ?: "app" })
            if (appOk(m.app)) {
                app.manifests.register(m.copy(progress = prefixed(m.progress), keepAlive = prefixed(m.keepAlive)))
                app.downloads.adopt(m.app)
            }
        }
    }

    @JavascriptInterface
    fun notify(text: String) {
        if (!allowed()) return
        activity.runOnUiThread { Toast.makeText(activity, text.take(120), Toast.LENGTH_SHORT).show() }
    }

    @JavascriptInterface
    fun alert(title: String, message: String) {
        if (!allowed()) return
        activity.runOnUiThread {
            if (activity.isFinishing) return@runOnUiThread
            android.app.AlertDialog.Builder(activity, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle(title.take(200))
                .setMessage(message.take(600))
                .setPositiveButton("OK", null)
                .show()
        }
    }

    @JavascriptInterface
    fun openSettings() {
        if (!allowed()) return
        activity.startActivity(Intent(activity, SettingsActivity::class.java))
    }
}
