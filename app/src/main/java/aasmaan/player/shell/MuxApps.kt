package aasmaan.player.shell

import aasmaan.player.App
import aasmaan.player.MuxJson
import aasmaan.player.net.MuxHttp
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import okhttp3.Request

@Serializable
data class MuxApp(
    val slug: String,
    val name: String = slug,
    val description: String? = null,
    val color: String? = null,
    val signedIn: Boolean = false,
)

/** What the multiplexer's `/__mux/apps` answers. */
@Serializable
data class MuxAppList(val name: String = "", val apps: List<MuxApp> = emptyList())

/**
 * The apps behind the multiplexer, which of them this phone hides, and keeping
 * every signed-in one signed in.
 */
class MuxApps(private val app: App) {

    /** The last list the server gave, for when it cannot be reached. */
    fun cached(): MuxAppList? =
        app.prefs.getBlob("muxApps")?.let { runCatching { MuxJson.decodeFromString(MuxAppList.serializer(), it) }.getOrNull() }

    /** Blocking. Null when the server cannot be reached or is too old to say. */
    fun fetch(): MuxAppList? = runCatching {
        app.http.get("${app.http.base}/__mux/apps", mapOf("Accept" to "application/json")).use { r ->
            if (!r.isSuccessful || MuxHttp.looksLikeLoginPage(r)) return null
            val text = r.body.string()
            val found = MuxJson.decodeFromString(MuxAppList.serializer(), text)
            app.prefs.putBlob("muxApps", text)
            found
        }
    }.getOrNull()

    // ---- show / hide ------------------------------------------------------

    private val names = ListSerializer(String.serializer())

    var hidden: Set<String>
        get() = app.prefs.getBlob("hiddenApps")?.let { runCatching { MuxJson.decodeFromString(names, it).toSet() }.getOrNull() } ?: emptySet()
        private set(v) = app.prefs.putBlob("hiddenApps", MuxJson.encodeToString(names, v.sorted()))

    /** Changed here and not yet written into the web picker's own storage. */
    var hiddenDirty: Boolean
        get() = app.prefs.getBlob("hiddenDirty") == "1"
        set(v) = app.prefs.putBlob("hiddenDirty", if (v) "1" else null)

    fun setHidden(slug: String, hide: Boolean) {
        hidden = if (hide) hidden + slug else hidden - slug
        hiddenDirty = true
    }

    /** What the web picker's storage says, taken when nothing newer was chosen here. */
    fun adoptHidden(slugs: List<String>) {
        if (!hiddenDirty) hidden = slugs.toSet()
    }

    /** The slugs as a JSON array, to hand to the page. */
    fun hiddenJson(): String = MuxJson.encodeToString(names, hidden.sorted())

    // ---- sessions ---------------------------------------------------------

    @Volatile private var refreshedAt = 0L
    @Volatile private var refreshing = false

    /**
     * Visit every signed-in app, not only the one on screen, so that none of
     * their logins idles out. The requests carry `X-Mux-Client`, which the
     * multiplexer takes as background traffic: the app in front stays in front.
     * Redirects are not followed, since a bare one would be sent to whatever
     * app is in front. Also brings each app's downloads lock up to date.
     */
    fun refreshSessions() {
        if (app.prefs.muxUrl.isBlank() || refreshing || System.currentTimeMillis() - refreshedAt < 5 * 60_000) return
        refreshing = true
        Thread {
            try {
                val list = fetch() ?: return@Thread
                val quiet = app.http.client.newBuilder().followRedirects(false).followSslRedirects(false).build()
                list.apps.filter { it.signedIn }.forEach { one ->
                    runCatching {
                        val url = app.http.absolute(keepAlivePath(one.slug, app.manifests.get(one.slug)?.keepAlive))
                        quiet.newCall(Request.Builder().url(url).header("Accept", "text/html").build()).execute().use { it.body.bytes() }
                    }
                }
                app.locks.refresh((list.apps.map { it.slug } + app.downloads.all.value.map { it.meta.request.app }).toSet())
                refreshedAt = System.currentTimeMillis()
                // A download that was waiting for a login can try again.
                app.downloads.resumeAllWaiting()
            } finally {
                refreshing = false
            }
        }.start()
    }

    companion object {
        /** The address that touches an app's session, always through its own mount. */
        fun keepAlivePath(slug: String, declared: String?): String = when {
            declared.isNullOrBlank() -> "/app/$slug/"
            declared.contains("://") || declared.startsWith("/app/") -> declared
            else -> "/app/$slug/" + declared.removePrefix("/")
        }
    }
}
