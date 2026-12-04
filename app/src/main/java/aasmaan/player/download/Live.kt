package aasmaan.player.download

/** What a running download is doing right now; not written to disk. */
data class Live(val done: Long, val total: Long, val bytesPerSecond: Long = 0) {
    fun speed(): String = if (bytesPerSecond <= 0) "" else
        if (bytesPerSecond >= 1_000_000) "%.1f MB/s".format(bytesPerSecond / 1_000_000.0)
        else "${bytesPerSecond / 1000} KB/s"
}
