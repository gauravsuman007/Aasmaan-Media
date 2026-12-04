package aasmaan.player.download

import java.util.Locale

/**
 * The playlist a player is given for a streaming download still arriving:
 * every segment of the source, in order, each read out of the joined file on
 * this phone. The whole running time is there from the start; a segment not
 * saved yet is waited for.
 */
object LivePlaylist {
    const val SCHEME = "muxhls"
    private const val INDEX = "index.m3u8"
    private const val INIT = "init.mp4"

    fun uri(id: String) = "$SCHEME://$id/$INDEX"

    sealed interface Request {
        data object Playlist : Request
        data object Header : Request
        data class Segment(val index: Int) : Request
    }

    fun parse(path: String): Request? {
        val name = path.substringAfterLast('/')
        return when (name) {
            INDEX -> Request.Playlist
            INIT -> Request.Header
            else -> name.substringBefore('.').removePrefix("s").toIntOrNull()?.takeIf { name.startsWith("s") }?.let(Request::Segment)
        }
    }

    fun text(seconds: List<Double>, jumps: List<Int>, fragmented: Boolean): String = buildString {
        append("#EXTM3U\n#EXT-X-VERSION:7\n#EXT-X-PLAYLIST-TYPE:VOD\n#EXT-X-MEDIA-SEQUENCE:0\n")
        append("#EXT-X-TARGETDURATION:${kotlin.math.ceil(seconds.maxOrNull() ?: 1.0).toInt().coerceAtLeast(1)}\n")
        if (fragmented) append("#EXT-X-MAP:URI=\"$INIT\"\n")
        val breaks = jumps.toSet()
        seconds.forEachIndexed { i, length ->
            if (i in breaks) append("#EXT-X-DISCONTINUITY\n")
            append("#EXTINF:${"%.5f".format(Locale.ROOT, length)},\ns$i.${if (fragmented) "m4s" else "ts"}\n")
        }
        append("#EXT-X-ENDLIST\n")
    }

    /** Where segment [index] lies in the joined file, or null while it has not arrived. */
    fun range(headerBytes: Long, ends: List<Long>, index: Int): LongRange? {
        val end = ends.getOrNull(index) ?: return null
        val start = if (index == 0) headerBytes else ends[index - 1]
        return start until end
    }
}
