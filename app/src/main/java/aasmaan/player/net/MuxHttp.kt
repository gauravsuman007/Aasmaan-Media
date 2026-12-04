package aasmaan.player.net

import android.webkit.CookieManager
import aasmaan.player.App
import aasmaan.player.BuildConfigLite
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.util.concurrent.TimeUnit

/**
 * ONE IDENTITY FOR EVERY HTTP STACK.
 *
 * The multiplexer keeps every app's login on the server, keyed by one
 * `mux_device` cookie held by the WebView. Behind the Jellyfin client every
 * playback bug came from the native side being a different client with no
 * cookie jar. Here the downloader, ExoPlayer and metadata fetches share the
 * WebView's own CookieManager, in both directions, so they ARE the same
 * device: same logins, and routed by `/app/<slug>/` path rather than by
 * whichever app happens to be in front.
 */
class MuxHttp(private val app: App) {

    private val jar = object : CookieJar {
        override fun loadForRequest(url: HttpUrl): List<Cookie> {
            val raw = CookieManager.getInstance().getCookie(url.toString()) ?: return emptyList()
            return raw.split(";").mapNotNull { Cookie.parse(url, it.trim()) }
        }

        override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
            val cm = CookieManager.getInstance()
            cookies.forEach { cm.setCookie(url.toString(), it.toString()) }
            cm.flush()
        }
    }

    val client: OkHttpClient = OkHttpClient.Builder()
        .cookieJar(jar)
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .followRedirects(true)
        // A NETWORK interceptor, so it is asked again at every redirect hop.
        .addNetworkInterceptor { chain ->
            val req = chain.request()
            val b = req.newBuilder()
            // The app's identity and the password go ONLY to the server itself:
            // never to a poster CDN, a video source or anything else.
            if (isMuxUrl(req.url.toString())) {
                b.header("X-Mux-Client", "shell/${BuildConfigLite.VERSION};id=${app.installId}")
                if (req.header("Authorization") == null) basicHeader()?.let { b.header("Authorization", it) }
            } else {
                b.removeHeader("X-Mux-Client")
            }
            chain.proceed(b.build())
        }
        .build()

    /** Short timeouts for "is the multiplexer there at all". */
    val probe: OkHttpClient = client.newBuilder()
        .connectTimeout(3, TimeUnit.SECONDS)
        .readTimeout(3, TimeUnit.SECONDS)
        .build()

    val base: String get() = app.prefs.muxUrl

    /** `Basic …` for the saved credentials, or null when none are set. */
    fun basicHeader(): String? {
        val p = app.prefs
        if (!p.hasAuth) return null
        return okhttp3.Credentials.basic(p.authUser, p.authPass, Charsets.UTF_8)
    }

    /**
     * The same URL with the credentials in it, for an EXTERNAL player that
     * cannot be handed a header (VLC and most others accept user:pass@host).
     * Only for the server's own URLs.
     */
    fun withUserInfo(url: String): String {
        val p = app.prefs
        if (!p.hasAuth || !isMuxUrl(url)) return url
        val u = url.toHttpUrlOrNull() ?: return url
        return u.newBuilder().username(p.authUser).password(p.authPass).build().toString()
    }

    /**
     * Is the server being reached over the Internet rather than the LAN?
     * Private, link-local, CGNAT/Tailscale (100.64/10), loopback and
     * `.local`/`.lan` names count as home; anything else is "away".
     */
    fun isRemote(): Boolean {
        val host = base.toHttpUrlOrNull()?.host ?: return false
        if (host.endsWith(".local") || host.endsWith(".lan") || host.endsWith(".home.arpa") || host == "localhost") return false
        val o = host.split('.').mapNotNull { it.toIntOrNull() }
        if (o.size != 4) return !host.startsWith("[fd") && !host.startsWith("fd")
        return !(o[0] == 10 || o[0] == 127 || (o[0] == 192 && o[1] == 168) || (o[0] == 172 && o[1] in 16..31) ||
            (o[0] == 169 && o[1] == 254) || (o[0] == 100 && o[1] in 64..127))
    }

    /** Pages hand over app-relative (`/app/riven/...`) or absolute URLs; both resolve here. */
    fun absolute(url: String): String {
        if (url.startsWith("http://") || url.startsWith("https://")) return url
        if (url.startsWith("content://") || url.startsWith("file://")) return url
        val b = base.toHttpUrlOrNull() ?: return url
        return b.resolve(url)?.toString() ?: url
    }

    fun isMuxUrl(url: String?): Boolean {
        val u = url?.toHttpUrlOrNull() ?: return false
        val b = base.toHttpUrlOrNull() ?: return false
        return u.host == b.host && u.port == b.port
    }

    fun get(url: String, headers: Map<String, String> = emptyMap()): Response {
        val req = Request.Builder().url(absolute(url))
        headers.forEach { (k, v) -> req.header(k, v) }
        return client.newCall(req.build()).execute()
    }

    /** HTTP status of the server's handshake URL, or -1 if it cannot be reached at all. */
    fun probeCode(): Int = try {
        val b = base
        if (b.isBlank()) -1
        else probe.newCall(Request.Builder().url("$b/System/Info/Public").build()).execute().use { it.code }
    } catch (_: Exception) {
        -1
    }

    /** Up, and letting us in. A 401 means the server is there but the password is wrong. */
    fun reachable(): Boolean = probeCode().let { it in 200..499 && it != 401 && it != 407 }

    companion object {
        /**
         * A protected route asked without a login answers with the SIGN-IN PAGE
         * and a 200 (see riven's AGENTS.md). Never save or play that as media.
         */
        fun looksLikeLoginPage(r: Response): Boolean {
            val ct = r.header("Content-Type").orEmpty()
            return ct.startsWith("text/html")
        }
    }
}
