package aasmaan.player.download

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** Reading a streaming playlist well enough to save the video it describes. */
object Hls {
    class Unsupported(message: String) : Exception(message)

    data class Variant(val url: String, val bandwidth: Long, val height: Int)

    data class Key(val url: String, val iv: ByteArray?)

    /** [sequence] is the segment's media sequence number: the default AES IV. */
    data class Segment(val url: String, val seconds: Double, val key: Key?, val sequence: Long, val jump: Boolean = false)

    data class Media(val init: String?, val segments: List<Segment>) {
        val seconds get() = segments.sumOf { it.seconds }
    }

    fun isPlaylist(head: String) = head.trimStart('﻿', ' ', '\r', '\n').startsWith("#EXTM3U")

    fun isMaster(text: String) = "#EXT-X-STREAM-INF" in text

    private fun attributes(line: String): Map<String, String> =
        Regex("([A-Z0-9-]+)=(\"[^\"]*\"|[^,]*)").findAll(line.substringAfter(':'))
            .associate { it.groupValues[1] to it.groupValues[2].trim('"') }

    private fun join(base: HttpUrl, ref: String): String =
        base.resolve(ref)?.toString() ?: throw Unsupported("the playlist has an unreadable address")

    /** The best picture up to 1080p; above that only when nothing smaller is offered. */
    fun best(text: String, url: String): Variant {
        val base = url.toHttpUrlOrNull() ?: throw Unsupported("not a web playlist")
        val lines = text.lines().map { it.trim() }
        val separateAudio = lines.filter { it.startsWith("#EXT-X-MEDIA:") }.map(::attributes)
            .filter { it["TYPE"] == "AUDIO" && it["URI"] != null }.mapNotNull { it["GROUP-ID"] }.toSet()
        val all = lines.withIndex().filter { it.value.startsWith("#EXT-X-STREAM-INF") }.mapNotNull { (i, line) ->
            val a = attributes(line)
            val ref = lines.drop(i + 1).firstOrNull { it.isNotEmpty() && !it.startsWith("#") } ?: return@mapNotNull null
            if (a["AUDIO"] in separateAudio) return@mapNotNull null
            Variant(join(base, ref), a["BANDWIDTH"]?.toLongOrNull() ?: 0L, a["RESOLUTION"]?.substringAfter('x')?.toIntOrNull() ?: 0)
        }
        if (all.isEmpty()) throw Unsupported(if (separateAudio.isEmpty()) "the playlist lists no video" else "this source keeps its sound apart, which cannot be saved yet")
        val order = compareBy<Variant> { it.height }.thenBy { it.bandwidth }
        return all.filter { it.height <= 1088 }.maxWithOrNull(order) ?: all.minWithOrNull(order)!!
    }

    fun media(text: String, url: String): Media {
        val base = url.toHttpUrlOrNull() ?: throw Unsupported("not a web playlist")
        if ("#EXT-X-ENDLIST" !in text) throw Unsupported("this is a live stream")
        var sequence = 0L
        var seconds = 0.0
        var key: Key? = null
        var init: String? = null
        var jump = false
        val segments = ArrayList<Segment>()
        for (line in text.lines().map { it.trim() }) {
            when {
                line.startsWith("#EXT-X-MEDIA-SEQUENCE:") -> sequence = line.substringAfter(':').toLongOrNull() ?: 0L
                line.startsWith("#EXTINF:") -> seconds = line.substringAfter(':').substringBefore(',').toDoubleOrNull() ?: 0.0
                line == "#EXT-X-DISCONTINUITY" -> jump = true
                line.startsWith("#EXT-X-BYTERANGE") -> throw Unsupported("this playlist format cannot be saved yet")
                line.startsWith("#EXT-X-KEY:") -> {
                    val a = attributes(line)
                    key = when (a["METHOD"]) {
                        "NONE" -> null
                        "AES-128" -> Key(join(base, a["URI"] ?: throw Unsupported("the playlist's key has no address")), a["IV"]?.let(::hex))
                        else -> throw Unsupported("this source is copy-protected")
                    }
                }
                line.startsWith("#EXT-X-MAP:") -> {
                    val a = attributes(line)
                    if (a["BYTERANGE"] != null || key != null) throw Unsupported("this playlist format cannot be saved yet")
                    val next = join(base, a["URI"] ?: throw Unsupported("the playlist's header has no address"))
                    if (init != null && init != next) throw Unsupported("this playlist changes format part-way")
                    init = next
                }
                line.isNotEmpty() && !line.startsWith("#") -> {
                    segments.add(Segment(join(base, line), seconds, key, sequence++, jump))
                    jump = false
                    seconds = 0.0
                }
            }
        }
        if (segments.isEmpty()) throw Unsupported("the playlist is empty")
        return Media(init, segments)
    }

    private fun hex(value: String): ByteArray {
        val digits = value.removePrefix("0x").removePrefix("0X").padStart(32, '0')
        return ByteArray(16) { digits.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
    }

    fun ivFor(segment: Segment): ByteArray =
        segment.key?.iv ?: ByteArray(16) { if (it < 8) 0 else (segment.sequence ushr ((15 - it) * 8)).toByte() }

    /**
     * Some hosts disguise TS segments as pictures by putting a picture's header
     * in front. Where the video really starts; 0 for anything that is not that.
     */
    fun transportStart(bytes: ByteArray): Int {
        fun sync(at: Int) = (0..2).all { at + it * 188 < bytes.size && bytes[at + it * 188] == 0x47.toByte() }
        if (sync(0)) return 0
        // fMP4 segments start with a box, not a sync byte.
        if (bytes.size > 8 && String(bytes, 4, 4, Charsets.ISO_8859_1) in setOf("ftyp", "styp", "moof", "sidx", "moov", "emsg", "prft")) return 0
        return (1 until minOf(bytes.size, 8192)).firstOrNull(::sync) ?: 0
    }
}
