package aasmaan.player.download

import androidx.documentfile.provider.DocumentFile
import aasmaan.player.App
import aasmaan.player.MuxJson
import aasmaan.player.net.MuxHttp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.Serializable
import okhttp3.Request
import java.io.IOException
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * A streaming playlist saved as ONE file: its segments in order, appended to
 * `<name>.hls`. `<name>.hls.json` records how many are in and how long the
 * file was then, so a resume cuts off a half-written segment and carries on.
 */
class HlsDownload(private val app: App, private val dir: DocumentFile, private val name: String) {

    @Serializable
    data class State(
        val segments: Int,
        val height: Int,
        val done: Int,
        val bytes: Long,
        val fragmented: Boolean,
        /** For playing it as it arrives: each segment's length, where each saved one ends, the header's size. */
        val seconds: List<Double> = emptyList(),
        val jumps: List<Int> = emptyList(),
        val header: Long = 0,
        val ends: List<Long> = emptyList(),
    )

    class Result(val file: DocumentFile, val seconds: Double, val fragmented: Boolean)

    /** A source that is not the one the bytes here came from. */
    class Mismatch : Exception("the source now serves a different version; delete this download and start it again")

    private val workName = "$name$SUFFIX"
    private val stateName = "$workName.json"

    fun started(): Boolean = (state()?.done ?: 0) > 0

    private fun state(): State? = readState(app, dir.findFile(stateName))

    private fun save(state: State) {
        val file = Storage.fileIn(dir, stateName, "application/octet-stream")
        app.contentResolver.openOutputStream(file.uri, "wt")!!.use { it.write(MuxJson.encodeToString(State.serializer(), state).toByteArray()) }
    }

    fun cleanUp() {
        dir.findFile(workName)?.delete()
        dir.findFile(stateName)?.delete()
    }

    private fun fetch(url: String, headers: Map<String, String>): Pair<ByteArray, String> {
        val request = Request.Builder().url(app.http.absolute(url))
        headers.forEach { (k, v) -> request.header(k, v) }
        app.http.client.newCall(request.build()).execute().use { r ->
            if (MuxHttp.looksLikeLoginPage(r) && app.http.isMuxUrl(r.request.url.toString())) throw DownloadWorker.LoginRequired()
            if (!r.isSuccessful) throw IOException("the source answered ${r.code}")
            return r.body.bytes() to r.request.url.toString()
        }
    }

    /**
     * [playable] is called once there is something to play; [progress] gets
     * bytes written, the expected size, and bytes per second.
     */
    suspend fun run(url: String, headers: Map<String, String>, playable: (seconds: Double) -> Unit = {}, progress: suspend (Long, Long, Long) -> Unit): Result = coroutineScope {
        var (body, at) = fetch(url, headers)
        var text = body.decodeToString()
        if (!Hls.isPlaylist(text)) throw IOException("the source did not answer with a video playlist")
        var height = 0
        if (Hls.isMaster(text)) {
            val variant = Hls.best(text, at)
            height = variant.height
            val next = fetch(variant.url, headers)
            text = next.first.decodeToString()
            at = next.second
        }
        val media = Hls.media(text, at)
        val total = media.seconds

        var have = state()
        var file = dir.findFile(workName)
        if (have != null && have.done > 0) {
            if (have.segments != media.segments.size || have.height != height) throw Mismatch()
            if (file == null || file.length() < have.bytes) have = null
        }
        if (have == null || have.done == 0) {
            file = Storage.fileIn(dir, workName, "application/octet-stream")
            app.contentResolver.openOutputStream(file.uri, "wt")!!.close()
            have = State(media.segments.size, height, 0, 0, media.init != null)
        }
        val lengths = media.segments.map { it.seconds }
        val jumps = media.segments.indices.filter { media.segments[it].jump }
        var header = have.header
        val ends = ArrayList(have.ends.take(have.done))
        if (have.done > 0) playable(total)
        val target = file!!
        // A segment cut off by a pause is dropped and fetched again.
        if (target.length() != have.bytes) {
            app.contentResolver.openFileDescriptor(target.uri, "rw")!!.use { fd ->
                java.io.FileOutputStream(fd.fileDescriptor).channel.use { it.truncate(have.bytes) }
            }
        }

        val keys = java.util.concurrent.ConcurrentHashMap<String, ByteArray>()
        fun segment(s: Hls.Segment): ByteArray {
            var bytes = fetch(s.url, headers).first
            s.key?.let { key ->
                val secret = keys.getOrPut(key.url) { fetch(key.url, headers).first }
                val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
                cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(secret, "AES"), IvParameterSpec(Hls.ivFor(s)))
                bytes = cipher.doFinal(bytes)
            }
            val from = Hls.transportStart(bytes)
            return if (from == 0) bytes else bytes.copyOfRange(from, bytes.size)
        }

        var written = have.bytes
        var done = have.done
        var secondsDone = media.segments.take(done).sumOf { it.seconds }
        var lastTick = System.currentTimeMillis()
        var tickBytes = written
        var rate = 0L
        app.contentResolver.openOutputStream(target.uri, "wa")!!.use { out ->
            if (done == 0) media.init?.let {
                val bytes = fetch(it, headers).first
                out.write(bytes)
                written += bytes.size
                header = bytes.size.toLong()
            }
            // A few at a time, written in order.
            for (group in media.segments.drop(done).chunked(PARALLEL)) {
                coroutineContext.ensureActive()
                val fetched = group.map { s -> s to async(Dispatchers.IO) { retrying { segment(s) } } }
                for ((s, bytes) in fetched) {
                    val data = bytes.await()
                    coroutineContext.ensureActive()
                    out.write(data)
                    out.flush()
                    written += data.size
                    secondsDone += s.seconds
                    done++
                    ends.add(written)
                    save(State(media.segments.size, height, done, written, media.init != null, lengths, jumps, header, ends))
                    if (done == minOf(PARALLEL, media.segments.size)) playable(total)
                }
                val now = System.currentTimeMillis()
                if (now - lastTick > 1000) {
                    val instant = (written - tickBytes) * 1000 / (now - lastTick)
                    rate = if (rate == 0L) instant else (rate * 2 + instant) / 3
                    tickBytes = written
                    lastTick = now
                    // No size is announced: judge it from how much of the running time is in.
                    val expected = if (total > 0 && secondsDone > 0) (written * (total / secondsDone)).toLong() else 0L
                    progress(written, expected, rate)
                }
            }
        }
        Result(target, total, media.init != null)
    }

    private fun <T> retrying(block: () -> T): T {
        var tries = 0
        while (true) {
            try {
                return block()
            } catch (e: IOException) {
                if (++tries >= 3) throw e
                Thread.sleep(1500L * tries)
            }
        }
    }

    companion object {
        const val SUFFIX = ".hls"
        const val STATE_SUFFIX = "$SUFFIX.json"

        /** Null when missing, or caught half-written: ask again. */
        fun readState(app: App, file: DocumentFile?): State? = runCatching {
            app.contentResolver.openInputStream(file!!.uri)!!.use { MuxJson.decodeFromString(State.serializer(), it.readBytes().decodeToString()) }
        }.getOrNull()

        /** The joined segments and their record, once nothing is reading them. */
        fun discard(dir: DocumentFile) {
            dir.listFiles().filter { it.name?.endsWith(SUFFIX) == true || it.name?.endsWith(STATE_SUFFIX) == true }.forEach { it.delete() }
        }

        private const val PARALLEL = 4
    }
}
