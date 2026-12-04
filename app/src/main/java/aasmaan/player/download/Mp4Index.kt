package aasmaan.player.download

/**
 * Where a video's index lives, so it can be fetched BEFORE the rest.
 *
 * A player needs the index to play anything. Many MP4s keep it (`moov`) at
 * the very END, so a purely front-to-back download is unplayable until the
 * last byte. MP4 is a list of boxes, each starting with its own length, so a
 * few tiny range requests find exactly where `moov` is.
 */
object Mp4Index {
    /** Never prefetch more than this; a bigger index is not worth holding up the video for. */
    const val MAX_TAIL = 96L * 1024 * 1024
    /** Matroska keeps its seek table (Cues) near the end and gives no cheap way to find it. */
    const val MKV_TAIL = 8L * 1024 * 1024

    data class Range(val start: Long, val endExclusive: Long)

    /**
     * The `moov` box's range when it comes AFTER the media data, else null.
     * [read] returns up to `count` bytes at `offset`.
     */
    fun trailingMoov(size: Long, read: (offset: Long, count: Int) -> ByteArray): Range? {
        var offset = 0L
        var mediaSeen = false
        repeat(64) {
            if (offset + 8 > size) return null
            val head = read(offset, 16)
            if (head.size < 8) return null
            var length = u32(head, 0)
            val type = String(head, 4, 4, Charsets.ISO_8859_1)
            if (length == 1L) {
                if (head.size < 16) return null
                length = (u32(head, 8) shl 32) or u32(head, 12)
            } else if (length == 0L) {
                length = size - offset
            }
            if (length < 8 || offset + length > size) return null
            if (type == "moov") {
                // Before the media data: arrives first anyway.
                return if (mediaSeen && length <= MAX_TAIL) Range(offset, offset + length) else null
            }
            if (type == "mdat") mediaSeen = true
            offset += length
        }
        return null
    }

    private fun u32(b: ByteArray, at: Int): Long =
        ((b[at].toLong() and 0xff) shl 24) or ((b[at + 1].toLong() and 0xff) shl 16) or
            ((b[at + 2].toLong() and 0xff) shl 8) or (b[at + 3].toLong() and 0xff)
}
