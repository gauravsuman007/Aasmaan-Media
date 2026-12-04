package aasmaan.player.player

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import aasmaan.player.MuxJson
import aasmaan.player.ProgressEntry
import aasmaan.player.app
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/**
 * Positions, in seconds of the WHOLE title, per (app, key).
 *
 * Kept locally so offline playback resumes, and queued for the app's own
 * progress endpoint so the phone and the television agree once the network
 * is back. The newest `at` wins on the server.
 */
class ProgressStore(private val context: Context) {
    @Serializable
    data class Pending(val url: String, val entry: ProgressEntry)

    private val prefs get() = context.app.prefs
    private val mapSer = MapSerializer(String.serializer(), ProgressEntry.serializer())
    private val pendSer = ListSerializer(Pending.serializer())

    private fun k(app: String, key: String) = "$app\u0000$key"

    @Synchronized
    private fun map(): MutableMap<String, ProgressEntry> =
        prefs.getBlob("progress")?.let { runCatching { MuxJson.decodeFromString(mapSer, it) }.getOrNull() }?.toMutableMap() ?: mutableMapOf()

    fun get(app: String, key: String): ProgressEntry? = map()[k(app, key)]

    @Synchronized
    fun put(entry: ProgressEntry, syncUrl: String?) {
        val m = map()
        m[k(entry.app, entry.key)] = entry
        // Bounded: the oldest positions go first.
        val trimmed = m.entries.sortedByDescending { it.value.at }.take(2000).associate { it.key to it.value }
        prefs.putBlob("progress", MuxJson.encodeToString(mapSer, trimmed))
        if (syncUrl != null) {
            val pending = pending().filterNot { it.url == syncUrl && it.entry.app == entry.app && it.entry.key == entry.key } + Pending(syncUrl, entry)
            prefs.putBlob("progressPending", MuxJson.encodeToString(pendSer, pending.takeLast(500)))
            scheduleSync()
        }
    }

    @Synchronized
    fun pending(): List<Pending> =
        prefs.getBlob("progressPending")?.let { runCatching { MuxJson.decodeFromString(pendSer, it) }.getOrNull() } ?: emptyList()

    @Synchronized
    fun clearSent(sent: List<Pending>) {
        val left = pending().filterNot { p -> sent.any { it.url == p.url && it.entry == p.entry } }
        prefs.putBlob("progressPending", MuxJson.encodeToString(pendSer, left))
    }

    fun scheduleSync() {
        WorkManager.getInstance(context).enqueueUniqueWork(
            "progress-sync",
            ExistingWorkPolicy.REPLACE,
            OneTimeWorkRequestBuilder<SyncWorker>()
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .build(),
        )
    }

    class SyncWorker(ctx: Context, p: WorkerParameters) : CoroutineWorker(ctx, p) {
        override suspend fun doWork(): Result {
            val store = applicationContext.app.progress
            val http = applicationContext.app.http
            val pending = store.pending()
            var failed = false
            pending.groupBy { it.url }.forEach { (url, items) ->
                val body = MuxJson.encodeToString(ListSerializer(ProgressEntry.serializer()), items.map { it.entry })
                val ok = runCatching {
                    http.client.newCall(
                        Request.Builder().url(http.absolute(url))
                            // The phone's clock at send time, so the server can put every
                            // entry's `at` on ITS clock (a slow phone clock must not get
                            // live updates rejected as stale).
                            .header("X-Client-Time", System.currentTimeMillis().toString())
                            .post(body.toRequestBody("application/json".toMediaType()))
                            .build(),
                    ).execute().use { it.isSuccessful && it.header("Content-Type")?.startsWith("text/html") != true }
                }.getOrDefault(false)
                if (ok) store.clearSent(items) else failed = true
            }
            return if (failed) Result.retry() else Result.success()
        }
    }
}
