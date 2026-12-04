package aasmaan.player.lock

import aasmaan.player.App
import aasmaan.player.MuxJson
import aasmaan.player.net.MuxHttp
import kotlinx.serialization.Serializable
import okhttp3.Request
import java.security.MessageDigest

/** What an app's `/api/lock/offline` answers: its screen lock, to apply to its downloads. */
@Serializable
data class RemoteLock(
    /** Marks this as an answer to this question, not some other JSON. */
    val appLock: Boolean = false,
    val enabled: Boolean = false,
    val timeoutMinutes: Int = 10,
    /** "salt:hash", the way the web app stores the code. */
    val verifier: String? = null,
)

@Serializable
data class LockRecord(
    val enabled: Boolean,
    val timeoutMinutes: Int,
    val verifier: String,
    /** When this section was last in use while open. 0 = it has to be unlocked. */
    val lastActive: Long = 0,
    val failed: Int = 0,
    val blockedUntil: Long = 0,
)

/** The rules, free of Android so they can be tested. They are the web app's own. */
object LockRules {
    const val MAX_ATTEMPTS = 5
    const val COOLDOWN_MS = 30_000L

    fun isLocked(r: LockRecord?, now: Long): Boolean =
        r != null && r.enabled && now - r.lastActive >= maxOf(1, r.timeoutMinutes) * 60_000L

    /** Use only keeps an open section open; it never reopens a locked one. */
    fun touched(r: LockRecord, now: Long): LockRecord = if (isLocked(r, now)) r else r.copy(lastActive = now)

    fun matches(pin: String, verifier: String): Boolean {
        val salt = verifier.substringBefore(':', "")
        val expected = verifier.substringAfter(':', "")
        if (salt.isEmpty() || expected.isEmpty()) return false
        val actual = Scrypt.derive(pin.toByteArray(), salt.toByteArray()).joinToString("") { "%02x".format(it) }
        return MessageDigest.isEqual(actual.toByteArray(), expected.lowercase().toByteArray())
    }

    /** The new record, and null on success or what to tell the viewer. */
    fun attempt(r: LockRecord, pin: String, now: Long): Pair<LockRecord, String?> {
        if (r.failed >= MAX_ATTEMPTS && now < r.blockedUntil) {
            return r to "Too many attempts. Try again in ${(r.blockedUntil - now + 999) / 1000}s."
        }
        if (matches(pin, r.verifier)) return r.copy(lastActive = now, failed = 0, blockedUntil = 0) to null
        val failed = if (now < r.blockedUntil) r.failed + 1 else 1
        return r.copy(failed = failed, blockedUntil = now + COOLDOWN_MS) to "Incorrect PIN"
    }

    /** Take the server's answer. A changed code locks again. */
    fun merged(old: LockRecord?, remote: RemoteLock): LockRecord? {
        val verifier = remote.verifier
        if (!remote.enabled || verifier.isNullOrBlank()) return null
        val same = old?.takeIf { it.verifier == verifier }
        return same?.copy(enabled = true, timeoutMinutes = remote.timeoutMinutes)
            ?: LockRecord(true, remote.timeoutMinutes, verifier)
    }
}

/**
 * The screen lock on an app's downloads, one per app. It uses the app's own
 * code and idle time, works with no network, and covers only that app's
 * section. Like the web app's, it is a screen lock and not an authentication
 * boundary: the files themselves are not encrypted.
 */
class AppLocks(private val app: App) {
    private fun name(slug: String) = "lock.$slug"

    @Synchronized
    private fun get(slug: String): LockRecord? =
        app.prefs.getBlob(name(slug))?.let { runCatching { MuxJson.decodeFromString(LockRecord.serializer(), it) }.getOrNull() }

    @Synchronized
    private fun put(slug: String, r: LockRecord?) =
        app.prefs.putBlob(name(slug), r?.let { MuxJson.encodeToString(LockRecord.serializer(), it) })

    fun isLocked(slug: String): Boolean = LockRules.isLocked(get(slug), System.currentTimeMillis())

    @Synchronized
    fun touch(slug: String) {
        val r = get(slug) ?: return
        val now = System.currentTimeMillis()
        if (now - r.lastActive < 3_000) return
        val next = LockRules.touched(r, now)
        if (next != r) put(slug, next)
    }

    /** Blocking (scrypt is slow on purpose). Null when unlocked. */
    fun unlock(slug: String, pin: String): String? {
        val r = get(slug) ?: return null
        val (next, error) = LockRules.attempt(r, pin, System.currentTimeMillis())
        synchronized(this) { put(slug, next) }
        return error
    }

    /** A title as it may appear outside the app, e.g. in a notification. */
    fun mask(slug: String, appName: String, title: String): String =
        if (isLocked(slug)) "A $appName download" else title

    /**
     * Blocking. Ask each app for its lock. Anything but a clear answer (no
     * network, a sign-in page, an app with no lock) leaves what is kept as it is.
     */
    fun refresh(slugs: Collection<String>) {
        val quiet = app.http.client.newBuilder().followRedirects(false).followSslRedirects(false).build()
        slugs.forEach { slug ->
            runCatching {
                val request = Request.Builder().url(app.http.absolute("/app/$slug/api/lock/offline")).header("Accept", "application/json").build()
                quiet.newCall(request).execute().use { r ->
                    if (!r.isSuccessful || MuxHttp.looksLikeLoginPage(r)) return@use
                    val remote = MuxJson.decodeFromString(RemoteLock.serializer(), r.body.string())
                    if (remote.appLock) synchronized(this) { put(slug, LockRules.merged(get(slug), remote)) }
                }
            }
        }
    }
}
