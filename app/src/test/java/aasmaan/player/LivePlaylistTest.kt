package aasmaan.player

import aasmaan.player.download.Hls
import aasmaan.player.download.LivePlaylist
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LivePlaylistTest {
    @Test
    fun offersTheWholeRunningTimeFromTheStart() {
        val text = LivePlaylist.text(listOf(4.0, 6.5, 2.0), listOf(2), fragmented = true)
        // What the downloader itself reads back is what it was given.
        val media = Hls.media(text, "https://x/index.m3u8")
        assertEquals(12.5, media.seconds, 0.001)
        assertEquals(listOf(false, false, true), media.segments.map { it.jump })
        assertEquals("https://x/init.mp4", media.init)
        assertEquals("https://x/s1.m4s", media.segments[1].url)
    }

    @Test
    fun namesAndRanges() {
        assertEquals(LivePlaylist.Request.Playlist, LivePlaylist.parse("/index.m3u8"))
        assertEquals(LivePlaylist.Request.Header, LivePlaylist.parse("/init.mp4"))
        assertEquals(LivePlaylist.Request.Segment(12), LivePlaylist.parse("/s12.ts"))
        assertNull(LivePlaylist.parse("/other"))
        assertEquals(100L until 150L, LivePlaylist.range(100, listOf(150L, 300L), 0))
        assertEquals(150L until 300L, LivePlaylist.range(100, listOf(150L, 300L), 1))
        assertNull(LivePlaylist.range(100, listOf(150L, 300L), 2))
    }
}
