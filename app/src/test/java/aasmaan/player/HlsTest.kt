package aasmaan.player

import aasmaan.player.download.Hls
import aasmaan.player.download.Sources
import aasmaan.player.download.Sources.Phase
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class HlsTest {
    private val at = "https://cdn.example.com/v/master.m3u8"

    @Test
    fun bestPictureUpTo1080() {
        val master = """
            #EXTM3U
            #EXT-X-STREAM-INF:BANDWIDTH=900,RESOLUTION=640x360,CODECS="avc1,mp4a"
            low.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=9000,RESOLUTION=3840x2160
            uhd.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=5000,RESOLUTION=1920x1080
            /hd/index.m3u8
        """.trimIndent()
        assertTrue(Hls.isMaster(master))
        assertEquals("https://cdn.example.com/hd/index.m3u8", Hls.best(master, at).url)
    }

    @Test
    fun soundKeptApartIsRefused() {
        val master = "#EXTM3U\n#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"a\",URI=\"a.m3u8\"\n#EXT-X-STREAM-INF:BANDWIDTH=1,AUDIO=\"a\"\nv.m3u8\n"
        assertThrows(Hls.Unsupported::class.java) { Hls.best(master, at) }
    }

    @Test
    fun segmentsKeysAndHeader() {
        val media = Hls.media(
            "#EXTM3U\n#EXT-X-MEDIA-SEQUENCE:7\n#EXT-X-MAP:URI=\"init.mp4\"\n#EXTINF:4.0,\na.jpg\n#EXT-X-KEY:METHOD=AES-128,URI=\"k\"\n#EXTINF:2.5,\nb.html\n#EXT-X-ENDLIST\n",
            at,
        )
        assertEquals("https://cdn.example.com/v/init.mp4", media.init)
        assertEquals(6.5, media.seconds, 0.001)
        assertEquals(null, media.segments[0].key)
        assertEquals("https://cdn.example.com/v/k", media.segments[1].key!!.url)
        assertArrayEquals(ByteArray(16).also { it[15] = 8 }, Hls.ivFor(media.segments[1]))
    }

    @Test
    fun liveAndProtectedAreRefused() {
        assertThrows(Hls.Unsupported::class.java) { Hls.media("#EXTM3U\n#EXTINF:4,\na.ts\n", at) }
        assertThrows(Hls.Unsupported::class.java) {
            Hls.media("#EXTM3U\n#EXT-X-KEY:METHOD=SAMPLE-AES,URI=\"k\"\n#EXTINF:4,\na.ts\n#EXT-X-ENDLIST\n", at)
        }
    }

    @Test
    fun disguisedSegmentsAreUncovered() {
        val ts = ByteArray(600).also { for (i in 0..2) it[i * 188] = 0x47 }
        assertEquals(0, Hls.transportStart(ts))
        assertEquals(70, Hls.transportStart(ByteArray(70) { 1 } + ts))
        assertEquals(0, Hls.transportStart(byteArrayOf(0, 0, 0, 24) + "ftypiso5".toByteArray() + ByteArray(600)))
    }

    @Test
    fun aGroupReportsItsOverallProgress() {
        val some = Sources.status(listOf(Phase.DONE to 1f, Phase.ACTIVE to 0.5f, Phase.QUEUED to 0f, Phase.QUEUED to 0f))
        assertEquals("37%", some.label)
        assertEquals(false, some.complete)
        assertEquals("On this device", Sources.status(listOf(Phase.DONE to 1f, Phase.DONE to 1f)).label)
        assertEquals("Queued", Sources.status(listOf(Phase.QUEUED to 0f)).label)
        assertEquals("Paused · 40%", Sources.status(listOf(Phase.PAUSED to 0.4f)).label)
        assertEquals("Failed · 50%", Sources.status(listOf(Phase.DONE to 1f, Phase.FAILED to 0f)).label)
    }

    @Test
    fun stremioPagesLoseTheirSession() {
        assertEquals("/detail/series/tt1", Sources.titlePage("/app/stremio-tv/s/abc/detail/series/tt1?season=2"))
        assertEquals("/details/riven/5", Sources.titlePage("/app/riven/details/riven/5"))
    }
}
