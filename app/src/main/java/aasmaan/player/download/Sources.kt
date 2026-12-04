package aasmaan.player.download

/**
 * A TITLE CAN HAVE SEVERAL SOURCES on the phone -- an older release, the one
 * the library has now, a web video downloaded from the title's page -- and
 * each is its own download with its own folder. Nothing here ever turns one
 * source into another. These are the rules for which belong together.
 */
object Sources {

    /**
     * How a route is shown. A TorBox CDN host name is long and says nothing:
     * "TorBox" it is. Applied when shown, so older downloads read right too.
     */
    fun routeText(route: String): String =
        if (route.contains("torbox", ignoreCase = true) || route.contains("tb-cdn", ignoreCase = true)) "TorBox" else route


    /** A page address reduced to what identifies a title, or null for any other page. */
    fun titlePage(page: String?): String? =
        page?.let(::barePath)?.takeIf { it.startsWith("/details/") || it.startsWith("/detail/") }

    /** A page's path without the multiplexer's mount or stremio-tv's session. */
    fun barePath(page: String): String = page.replace(Regex("^/app/[\\w-]+"), "").replace(Regex("^/s/[^/]+"), "").substringBefore('?')

    /** How far one download is, 0 to 1. */
    fun fraction(complete: Boolean, done: Long, total: Long): Float =
        if (complete) 1f else if (total > 0) (done.toFloat() / total).coerceIn(0f, 0.99f) else 0f

    enum class Phase { DONE, ACTIVE, QUEUED, PAUSED, FAILED }

    /** What a poster says: a bar's length, and the words above it. */
    data class Status(val fraction: Float, val complete: Boolean, val label: String)

    /**
     * One status for several files (a season, a programme): the average of how
     * far each is, since a file not yet started has no known size.
     */
    fun status(files: List<Pair<Phase, Float>>): Status {
        if (files.isNotEmpty() && files.all { it.first == Phase.DONE }) return Status(1f, true, "On this device")
        val overall = if (files.isEmpty()) 0f else files.sumOf { it.second.toDouble() }.toFloat() / files.size
        val percent = "${(overall * 100).toInt()}%"
        val open = files.map { it.first }.filter { it != Phase.DONE }
        val label = when {
            Phase.ACTIVE in open -> percent
            Phase.QUEUED in open -> if (overall > 0f) percent else "Queued"
            Phase.PAUSED in open -> "Paused · $percent"
            Phase.FAILED in open -> "Failed · $percent"
            else -> percent
        }
        return Status(overall, false, label)
    }

    /**
     * Group by shared marks: two downloads are one title when they share the
     * app's key or a title page, directly or through a third. Order kept.
     */
    fun <T> group(items: List<T>, marks: (T) -> Set<String>): List<List<T>> {
        val parent = IntArray(items.size) { it }
        fun find(i: Int): Int = if (parent[i] == i) i else find(parent[i]).also { parent[i] = it }
        val owner = HashMap<String, Int>()
        items.forEachIndexed { i, item ->
            marks(item).forEach { mark ->
                val other = owner.putIfAbsent(mark, i)
                if (other != null) parent[find(i)] = find(other)
            }
        }
        return items.indices.groupBy { find(it) }.values.map { indices -> indices.map { items[it] } }
    }

    /** Whether what the app offers now is the files already here. */
    fun sameFiles(have: List<Pair<String, Long?>>, offered: List<Pair<String, Long?>>): Boolean =
        have.size == offered.size && have.zip(offered).all { (a, b) ->
            a.first == b.first && (a.second == null || b.second == null || a.second == b.second)
        }

    fun quality(text: String): String? =
        Regex("(?i)(?<![a-z0-9])(2160p|1440p|1080p|1080i|720p|576p|480p|4k)(?![a-z0-9])").find(text)?.value?.lowercase()

    /**
     * Where a half-downloaded MP4's separately fetched end belongs: right after
     * the media data, whose box says how long it is. [head] reads the partial
     * file. Returns the offset of the first box after `mdat`, or null.
     */
    fun endOfMediaData(read: (offset: Long, count: Int) -> ByteArray): Long? {
        var offset = 0L
        repeat(64) {
            val head = read(offset, 16)
            if (head.size < 16) return null
            fun u32(at: Int) = (0..3).fold(0L) { acc, i -> (acc shl 8) or (head[at + i].toLong() and 0xff) }
            var length = u32(0)
            if (length == 1L) length = (u32(8) shl 32) or u32(12)
            if (length < 8) return null
            if (String(head, 4, 4, Charsets.ISO_8859_1) == "mdat") return offset + length
            offset += length
        }
        return null
    }
}
