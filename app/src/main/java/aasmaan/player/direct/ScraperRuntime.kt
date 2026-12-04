package aasmaan.player.direct

import android.annotation.SuppressLint
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.util.Log
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import aasmaan.player.App
import aasmaan.player.DirectLookup
import aasmaan.player.MuxJson
import aasmaan.player.PlayPart
import aasmaan.player.RouteOption
import aasmaan.player.net.MuxHttp
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.Serializable
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

@Serializable
data class ScraperInfo(val id: String, val direct: Boolean, val reason: String? = null)

@Serializable
data class ScraperBundle(val bridge: Int, val sha256: String, val script: String, val scrapers: List<ScraperInfo>)

@Serializable
data class ScraperBundles(val bundles: List<ScraperBundle> = emptyList())

@Serializable
data class Resolved(
    val url: String? = null,
    val kind: String = "hls",
    val headers: Map<String, String> = emptyMap(),
    val server: String? = null,
    val error: String? = null,
    /** The sound, when it is served apart from the picture. */
    val audio: String? = null,
)

/**
 * THE HOME RELAY'S JOB, ON THE PHONE. The scrapers' own code (a bundle their
 * repository generates, downloaded from the user's server) runs in a hidden
 * WebView and turns a row into the real address and the headers it needs. The
 * player then fetches from the source itself.
 *
 * The app contains no scraper code: this is only the host of the bundle's
 * contract, version [BRIDGE]. The WebView loads nothing from the network; its
 * one way out is [Host.fetch], through [PublicNet].
 */
class ScraperRuntime(private val app: App) {
    private val lock = Mutex()
    private var web: WebView? = null
    private var loaded: String? = null
    private val results = ConcurrentHashMap<Int, CompletableDeferred<String>>()
    private val tokens = AtomicInteger()
    /** NOT `view.post`: a view that is never on screen holds those back for ever. */
    private val main = Handler(Looper.getMainLooper())

    /** A direct route for [link], or why there is none. Never throws, apart from cancellation. */
    suspend fun lookup(link: WebLink, duration: Double?, pinned: ScraperBundle? = null): DirectLookup {
        val started = System.currentTimeMillis()
        return try {
            withTimeout(TIMEOUT_MS) { resolve(link, duration, pinned) }.also {
                Log.i(TAG, "${link.scraper}: ${it.route?.label ?: it.reason} after ${System.currentTimeMillis() - started} ms")
            }
        } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
            Log.w(TAG, "${link.scraper}: no answer after $TIMEOUT_MS ms")
            DirectLookup(reason = "the source did not answer in time")
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "resolve ${link.scraper} failed", e)
            DirectLookup(reason = e.message ?: "the lookup on this phone failed")
        }
    }

    /**
     * A YouTube video, looked up on this phone with the server's current
     * YouTube.js. When a new version fails, the one that last worked here is
     * tried, so an upstream release that breaks does not take trailers with it.
     */
    suspend fun youtube(id: String, bundles: String): DirectLookup {
        val list = bundles.toHttpUrlOrNull() ?: return DirectLookup(reason = "no lookup address")
        val link = WebLink("youtube", id, "", "", "", null, null, list)
        val first = lookup(link, null)
        if (first.route != null) return first
        val good = app.prefs.getBlob(GOOD)?.takeIf { Regex("^[0-9a-f]{64}$").matches(it) } ?: return first
        val kept = File(File(app.filesDir, "scraper-bundles"), "$good.js")
        if (good == loaded || !kept.exists()) return first
        val second = lookup(link, null, ScraperBundle(BRIDGE, good, "", listOf(ScraperInfo("youtube", true))))
        return if (second.route != null) second else first
    }

    private suspend fun resolve(link: WebLink, duration: Double?, pinned: ScraperBundle?): DirectLookup {
        val bundles = if (pinned != null) listOf(pinned) else withContext(Dispatchers.IO) { bundlesAt(link.bundles) }
        val bundle = bundles.firstOrNull { b -> b.scrapers.any { it.id == link.scraper } }
            ?: return DirectLookup(reason = "update this scraper on your server to play it directly")
        if (bundle.bridge != BRIDGE) return DirectLookup(reason = "these scrapers need a newer app")
        val info = bundle.scrapers.first { it.id == link.scraper }
        if (!info.direct) return DirectLookup(reason = info.reason ?: "this source needs your server")
        val script = withContext(Dispatchers.IO) { scriptOf(bundle, link.bundles) }

        val query = JSONObject()
            .put("scraper", link.scraper).put("rid", link.rid).put("type", link.type)
            .put("id", link.id).put("title", link.title)
        link.season?.let { query.put("season", it) }
        link.episode?.let { query.put("episode", it) }

        val token = tokens.incrementAndGet()
        val answer = CompletableDeferred<String>()
        results[token] = answer
        val found = try {
            withContext(Dispatchers.Main) {
                val view = lock.withLock { runtime(bundle.sha256, script) }
                view.evaluateJavascript(
                    "AasmaanDirect.resolve($query).then(r => AasmaanHost.done($token, JSON.stringify(r)), " +
                        "e => AasmaanHost.done($token, JSON.stringify({ error: String(e && e.message || e) })))",
                    null,
                )
            }
            MuxJson.decodeFromString(Resolved.serializer(), answer.await())
        } finally {
            results.remove(token)
        }

        val url = found.url ?: return DirectLookup(reason = found.error ?: "no direct link from this phone")
        // Hosts that block "okhttp/…" expect what the lookup itself sent.
        val headers = if (found.headers.keys.any { it.equals("User-Agent", true) }) found.headers
        else found.headers + ("User-Agent" to userAgent)
        val label = listOfNotNull(link.scraper, found.server).joinToString(" · ")
        val mime = if (found.kind == "hls") "application/vnd.apple.mpegurl" else if (found.kind == "mp4") "video/mp4" else null
        val youtube = link.scraper == "youtube"
        if (youtube) app.prefs.putBlob(GOOD, bundle.sha256)
        return DirectLookup(
            RouteOption(
                "direct",
                if (youtube) listOfNotNull("YouTube", found.server).joinToString(" · ") else label,
                listOf(PlayPart(url, duration = duration, mime = mime, headers = headers, audioUrl = found.audio)),
                preferred = youtube,
            ),
        )
    }

    private fun bundlesAt(url: HttpUrl): List<ScraperBundle> =
        app.http.get(url.toString(), mapOf("Accept" to "application/json")).use { r ->
            if (r.code == 404) throw IOException("update Web Links on your server to play this directly")
            if (!r.isSuccessful || MuxHttp.looksLikeLoginPage(r)) throw IOException("your server did not list its scrapers (${r.code})")
            MuxJson.decodeFromString(ScraperBundles.serializer(), r.body.string()).bundles
        }

    /** The bundle's script, kept by checksum so it is fetched once per version. */
    private fun scriptOf(bundle: ScraperBundle, list: HttpUrl): String {
        require(Regex("^[0-9a-f]{64}$").matches(bundle.sha256)) { "bad scraper checksum" }
        val dir = File(app.filesDir, "scraper-bundles").apply { mkdirs() }
        val file = File(dir, "${bundle.sha256}.js")
        if (file.exists()) file.readText().takeIf { sha256(it) == bundle.sha256 }?.let { return it }
        val from = list.resolve(bundle.script)?.takeIf { it.host == list.host && it.port == list.port }
            ?: throw IOException("the scraper bundle is not on your server")
        val script = app.http.get(from.toString()).use { r ->
            if (!r.isSuccessful || MuxHttp.looksLikeLoginPage(r)) throw IOException("could not download the scrapers (${r.code})")
            r.body.string()
        }
        if (sha256(script) != bundle.sha256) throw IOException("the downloaded scrapers are damaged")
        dir.listFiles()?.filter { it.lastModified() < System.currentTimeMillis() - 30L * 24 * 3600_000 }?.forEach { it.delete() }
        file.writeText(script)
        return script
    }

    private fun sha256(text: String) =
        MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).joinToString("") { "%02x".format(it) }

    private val userAgent: String by lazy { WebSettings.getDefaultUserAgent(app).replace("; wv", "") }

    @SuppressLint("SetJavaScriptEnabled", "JavascriptInterface")
    private suspend fun runtime(sha: String, script: String): WebView {
        web?.takeIf { loaded == sha }?.let { return it }
        web?.destroy()
        web = null
        val view = WebView(app)
        view.settings.javaScriptEnabled = true
        view.settings.blockNetworkLoads = true
        view.settings.allowFileAccess = false
        view.settings.allowContentAccess = false
        val ready = CompletableDeferred<Unit>()
        view.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(v: WebView, request: WebResourceRequest) = true
            override fun onPageFinished(v: WebView, url: String) {
                ready.complete(Unit)
            }

            override fun onRenderProcessGone(v: WebView, detail: android.webkit.RenderProcessGoneDetail): Boolean {
                if (web === v) {
                    web = null
                    loaded = null
                }
                v.destroy()
                return true
            }
        }
        view.addJavascriptInterface(Host(view), "AasmaanHost")
        // An https base makes it a secure context, which WebCrypto requires.
        view.loadDataWithBaseURL("https://aasmaan.invalid/", PAGE, "text/html", "utf-8", null)
        ready.await()
        val check = CompletableDeferred<String>()
        view.evaluateJavascript(script) { view.evaluateJavascript("String(globalThis.AasmaanDirect && AasmaanDirect.bridgeVersion)") { check.complete(it) } }
        if (check.await().trim('"') != BRIDGE.toString()) {
            view.destroy()
            throw IOException("the scrapers did not load on this phone")
        }
        web = view
        loaded = sha
        return view
    }

    private inner class Host(private val view: WebView) {
        @JavascriptInterface
        fun done(token: Int, json: String) {
            results[token]?.complete(json)
        }

        /** The bundle's `__aasmaanFetch`: see `src/app/bridge.mts` in the scraper repository. */
        @JavascriptInterface
        fun fetch(id: Int, json: String) {
            fun reply(answer: JSONObject) {
                val script = "__aasmaanDone($id, ${JSONObject.quote(answer.toString())})"
                main.post { if (web === view) view.evaluateJavascript(script, null) }
            }
            fun failed(why: String?) =
                reply(JSONObject().put("status", 0).put("url", "").put("headers", JSONArray()).put("body", "").put("error", why ?: "failed"))

            try {
                val q = JSONObject(json)
                val method = q.getString("method")
                val request = Request.Builder().url(q.getString("url"))
                val headers = q.getJSONArray("headers")
                var hasAgent = false
                for (i in 0 until headers.length()) {
                    val pair = headers.getJSONArray(i)
                    // OkHttp unpacks gzip only when it chose the encoding itself.
                    if (pair.getString(0).equals("Accept-Encoding", true)) continue
                    if (pair.getString(0).equals("User-Agent", true)) hasAgent = true
                    request.addHeader(pair.getString(0), pair.getString(1))
                }
                if (!hasAgent) request.header("User-Agent", userAgent)
                val body = if (q.has("body")) Base64.decode(q.getString("body"), Base64.DEFAULT) else null
                request.method(method, body?.toRequestBody() ?: if (method in listOf("POST", "PUT", "PATCH")) ByteArray(0).toRequestBody() else null)

                var client = PublicNet.client
                if (q.optString("redirect") == "manual") client = client.newBuilder().followRedirects(false).followSslRedirects(false).build()
                client.newCall(request.build()).enqueue(object : Callback {
                    override fun onFailure(call: Call, e: IOException) = failed(e.message)
                    override fun onResponse(call: Call, response: Response) {
                        try {
                            response.use { r ->
                                val source = r.body.source()
                                if (source.request(MAX_BODY + 1)) return failed("the answer is too large")
                                val out = JSONArray()
                                for ((name, value) in r.headers) out.put(JSONArray().put(name).put(value))
                                reply(
                                    JSONObject().put("status", r.code).put("url", r.request.url.toString()).put("headers", out)
                                        .put("body", Base64.encodeToString(source.readByteArray(), Base64.NO_WRAP)),
                                )
                            }
                        } catch (e: Exception) {
                            failed(e.message)
                        }
                    }
                })
            } catch (e: Exception) {
                failed(e.message)
            }
        }
    }

    private companion object {
        const val TAG = "ScraperRuntime"
        const val GOOD = "youtubeScript"
        const val BRIDGE = 1
        const val TIMEOUT_MS = 45_000L
        const val MAX_BODY = 12L * 1024 * 1024
        const val PAGE = "<!doctype html><script>" +
            "(() => { const waiting = new Map(); let n = 0;" +
            "globalThis.__aasmaanFetch = (request) => new Promise((done) => { const id = ++n; waiting.set(id, done); AasmaanHost.fetch(id, request); });" +
            "globalThis.__aasmaanDone = (id, answer) => { const done = waiting.get(id); waiting.delete(id); if (done) done(answer); }; })();" +
            "</script>"
    }
}
