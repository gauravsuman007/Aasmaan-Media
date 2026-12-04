package aasmaan.player

import kotlinx.serialization.json.JsonObject
import aasmaan.player.direct.PublicNet
import aasmaan.player.direct.ScraperBundles
import aasmaan.player.direct.WebLinks
import aasmaan.player.download.DownloadStore
import aasmaan.player.download.Mp4Index
import aasmaan.player.download.Enricher
import aasmaan.player.download.Sources
import aasmaan.player.download.DirectSource
import aasmaan.player.download.Storage
import aasmaan.player.player.PlayerEngine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The JSON below is what riven-tpdb-frontend sends (`$lib/native-shell.ts`,
 * the /api/native routes). If a field is renamed on either side, this is where it
 * shows, instead of as a silent no-op on a phone.
 */
class ContractTest {

    @org.junit.Test
    fun `a TorBox route is just TorBox`() {
        val text = aasmaan.player.download.Sources::routeText
        org.junit.Assert.assertEquals("TorBox", text("Direct · node-1.eu.tb-cdn.st"))
        org.junit.Assert.assertEquals("TorBox", text("Direct · TorBox CDN"))
        org.junit.Assert.assertEquals("Direct · some-site", text("Direct · some-site"))
        org.junit.Assert.assertEquals("Via server", text("Via server"))
    }


    @Test
    fun decodesRivenLibraryPlayRequest() {
        val json = """
            {"app":"riven","key":"media:862","title":"Drive","poster":null,
             "parts":[{"url":"/Videos/abc/stream.mkv?static=true&playSessionId=t","duration":1712.5,"title":"File 1"},
                      {"url":"/Videos/abc/stream.mkv?static=true&playSessionId=t&part=1","duration":1500,"title":"File 2"}],
             "startAt":5000,"progressUrl":"/api/native/progress",
             "download":{"app":"riven","key":"media:862","title":"Drive","folder":["Library","Drive"],
                         "poster":null,"section":"library","resolve":"/api/native/download/media/862",
                         "meta":{"page":"/details/media/862"}}}
        """
        val r = MuxJson.decodeFromString(PlayRequest.serializer(), json)
        assertEquals(2, r.parts.size)
        assertEquals(5000.0, r.startAt!!, 0.0)
        assertEquals("library", r.download!!.section)
        assertEquals(listOf("Library", "Drive"), r.download!!.folder)
    }

    @Test
    fun decodesDirectPlayWithMimeAndNullDownload() {
        val r = MuxJson.decodeFromString(
            PlayRequest.serializer(),
            """{"app":"","key":"","title":"Clip","subtitle":null,"poster":null,
               "parts":[{"url":"/api/v1/x/t/v","mime":"application/vnd.apple.mpegurl","duration":null}],"download":null}""",
        )
        assertNull(r.download)
        assertEquals("application/x-mpegURL", PlayerEngine.mimeOf(r.parts[0].url, r.parts[0].mime))
    }

    @Test
    fun decodesResolveResponseAndManifest() {
        val res = MuxJson.decodeFromString(
            ResolveResponse.serializer(),
            """{"parts":[{"url":"/direct-play/tok/Clip.mp4","filename":"Clip.mp4"}],"expires":1764460000}""",
        )
        assertEquals("Clip.mp4", res.parts[0].filename)
        assertTrue(!res.prepare)

        val m = MuxJson.decodeFromString(
            AppManifest.serializer(),
            """{"app":"","name":"Riven TPDB","color":"#f59e0b",
               "sections":[{"id":"web","label":"Web links","groupBy":"meta.site","sort":"downloadedAt"}],
               "actions":[{"id":"page","label":"Open its page","builtin":"openUrl","url":"{page}","online":true}],
               "progress":"/api/native/progress"}""",
        )
        assertEquals("openUrl", m.actions[0].builtin)
        assertTrue(m.actions[0].online)
    }

    @Test
    fun decodesDirectRouteFromRiven() {
        val r = MuxJson.decodeFromString(
            PlayRequest.serializer(),
            """{"key":"media:1","title":"T","parts":[{"url":"/Videos/a/stream.mkv?static=true","duration":10,"title":"T"}],
               "routes":[{"id":"direct","label":"cdn.torbox.app","parts":[{"url":"https://cdn.torbox.app/x","duration":10,"title":"T"}]}],
               "directUnavailable":null}""",
        )
        assertEquals("direct", r.routes.single().id)
        assertEquals("https://cdn.torbox.app/x", r.routes[0].parts[0].url)
        assertNull(r.directUnavailable)

        val none = MuxJson.decodeFromString(
            PlayRequest.serializer(),
            """{"parts":[{"url":"/v"}],"routes":[],"directUnavailable":"direct playback is disabled in settings"}""",
        )
        assertTrue(none.routes.isEmpty())
        assertEquals("direct playback is disabled in settings", none.directUnavailable)
    }

    @Test
    fun decodesDirectLookupFromRiven() {
        val ok = MuxJson.decodeFromString(
            DirectLookup.serializer(),
            """{"route":{"id":"direct","label":"cdn.site.com","note":"skips the VPN",
                "parts":[{"url":"https://cdn.site.com/v.mp4","mime":"video/mp4","headers":{"Referer":"https://site.com/","User-Agent":"Mozilla"}}]},
               "reason":null}""",
        )
        assertEquals("skips the VPN", ok.route!!.note)
        assertEquals("https://site.com/", ok.route!!.parts[0].headers["Referer"])
        val no = MuxJson.decodeFromString(DirectLookup.serializer(), """{"route":null,"reason":"the add-on did not answer in time"}""")
        assertNull(no.route)
        val req = MuxJson.decodeFromString(PlayRequest.serializer(), """{"parts":[{"url":"/v"}],"directResolve":"/api/native/direct-source?site=a&videoId=b&addon=c"}""")
        assertTrue(req.directResolve!!.startsWith("/api/native/direct-source"))
    }

    @Test
    fun decodesPlaybackStatusFromRiven() {
        val s = MuxJson.decodeFromString(
            PlaybackStatus.serializer(),
            """{"playable":false,"state":"recaching","message":"TorBox had deleted this release.","progress":0.34}""",
        )
        assertTrue(!s.playable)
        assertEquals("recaching", s.state)
    }

    private fun box(type: String, length: Int): ByteArray =
        java.nio.ByteBuffer.allocate(length).putInt(length).put(type.toByteArray()).array()

    private fun trailing(file: ByteArray) = Mp4Index.trailingMoov(file.size.toLong()) { at, n ->
        file.copyOfRange(at.toInt(), minOf(file.size, at.toInt() + n))
    }

    @Test
    fun findsAnIndexAtTheEndOfAnMp4() {
        val file = box("ftyp", 24) + box("mdat", 4000) + box("moov", 300)
        assertEquals(Mp4Index.Range(4024, 4324), trailing(file))
    }

    @Test
    fun leavesAFrontIndexAndNonsenseAlone() {
        assertNull(trailing(box("ftyp", 24) + box("moov", 300) + box("mdat", 4000)))
        assertNull(trailing(ByteArray(100) { 7 }))
        // A box claiming to run past the end of the file.
        assertNull(trailing(box("ftyp", 24) + java.nio.ByteBuffer.allocate(16).putInt(9999).put("mdat".toByteArray()).array()))
    }

    @Test
    fun directLinksComeFromEndpointsTheServerAlreadyHas() {
        assertEquals("http://h/app/riven/api/native/play/media/879", DirectSource.lookupUrl("http://h/app/riven/api/native/download/media/879"))
        assertEquals("/api/native/direct-source?site=a&videoId=b", DirectSource.lookupUrl("/api/native/download/direct?site=a&videoId=b"))
        assertNull(DirectSource.lookupUrl("/other/app/resolve"))
    }

    @Test
    fun decodesRivenDownloadDetails() {
        val d = MuxJson.decodeFromString(
            Details.serializer(),
            """{"title":"T","description":null,"date":"2021-09-21","runtime":5000,"studio":"S","network":null,"rating":null,
               "imdbRating":7.1,"imdbVotes":10,"tags":["a"],"cast":["P"],"directors":[],"poster":"https://x/p.jpg",
               "backdrop":"/art/wide?u=z","facts":[{"label":"SKU","value":"1"}]}""",
        )
        assertEquals(listOf("P"), d.cast)
        assertEquals("1", d.facts.single().value)
        assertNull(d.rating)
    }

    @Test
    fun detailsAndArtworkAddressesComeFromTheResolveUrl() {
        val resolve = "http://h/app/riven/api/native/download/media/879"
        fun asked(url: String, meta: JsonObject = JsonObject(emptyMap())) = DownloadRequest(key = "k", title = "t", resolve = url, meta = meta)
        assertEquals("http://h/app/riven/api/native/meta/media/879", Enricher.titleUrl(asked(resolve)))
        // An app may name the address itself (stremio-tv does).
        assertEquals("/m", Enricher.titleUrl(asked(resolve, JsonObject(mapOf("details" to kotlinx.serialization.json.JsonPrimitive("/m"))))))
        assertEquals("http://h/app/riven/art/wide?u=z", Enricher.artUrl(resolve, "/art/wide?u=z"))
        assertEquals("https://x/p.jpg", Enricher.artUrl(resolve, "https://x/p.jpg"))
        val web = "http://h/app/riven/api/native/download/direct?site=a&videoId=b&addon=onlyfans"
        assertNull(Enricher.titleUrl(asked(web)))
        assertEquals("http://h/app/riven/api/native/meta/creator/some.one", Enricher.creatorUrl(web, "some.one", null))
        assertEquals("http://h/app/riven/api/native/meta/creator/abc", Enricher.creatorUrl(web, null, "/x/onlyfans/abc"))
        assertNull(Enricher.creatorUrl(web, null, "/details/tpdb/movie/x"))
    }

    @Test
    fun aChangedReleaseIsADifferentSource() {
        val old = listOf("release.part.1.mp4" to 9_000_000_000L as Long?)
        val new = listOf("Example Title Part 1.mp4" to 4_000_000_000L as Long?, "Example Title Part 2.mp4" to 5_000_000_000L as Long?)
        assertTrue(!Sources.sameFiles(old, new))
        assertTrue(Sources.sameFiles(old, old))
        assertTrue(Sources.sameFiles(old, listOf("release.part.1.mp4" to null)))
        assertTrue(!Sources.sameFiles(old, listOf("release.part.1.mp4" to 5L)))
    }

    @Test
    fun sourcesOfATitleGroupByKeyOrPage() {
        val marks = mapOf(
            "library" to setOf("k|media:879", "p|/details/tpdb/movie/x", "p|/details/riven/879"),
            "earlier" to setOf("k|media:879"),
            "weblink" to setOf("k|direct:a:b:c", "p|/details/tpdb/movie/x"),
            "other" to setOf("k|media:1", "p|/details/riven/1"),
        )
        val groups = Sources.group(marks.keys.toList()) { marks.getValue(it) }.map { it.toSet() }.toSet()
        assertEquals(setOf(setOf("library", "earlier", "weblink"), setOf("other")), groups)
        assertEquals("/details/tpdb/movie/x", Sources.titlePage("/app/riven/details/tpdb/movie/x?a=1"))
        assertNull(Sources.titlePage("/x/onlyfans/someone"))
    }

    @Test
    fun findsWhereAHalfDownloadedMp4Ends() {
        val file = box("ftyp", 32) + java.nio.ByteBuffer.allocate(16).putInt(1).put("mdat".toByteArray()).putLong(8_969_665_343L).array() + ByteArray(100)
        val end = Sources.endOfMediaData { at, n -> if (at + n > file.size) ByteArray(0) else file.copyOfRange(at.toInt(), at.toInt() + n) }
        assertEquals(32 + 8_969_665_343L, end)
    }

    @Test
    fun folderNamesAreSafeAndNestable() {
        assertEquals("AC DC Live", Storage.clean("AC/DC: Live"))
        assertEquals("Untitled", Storage.clean("  ...  "))
        assertTrue(Storage.clean("x".repeat(500)).length <= 120)
    }

    @Test
    fun sameAppAndKeyIsSameDownload() {
        assertEquals(DownloadStore.idFor("riven", "media:1"), DownloadStore.idFor("riven", "media:1"))
        assertNotEquals(DownloadStore.idFor("riven", "media:1"), DownloadStore.idFor("stremio", "media:1"))
    }

    @Test
    fun aWebLinkRouteNamesItsScraperAndItsBundle() {
        val link = WebLinks.parse("http://home:8097/app/stremio-tv/s/abc/plugin/web-links/resolve.m3u8?scraper=cinejoy&rid=cinejoy~Nebula&type=series&id=tt1%3A1%3A2&title=x&season=1&episode=2")!!
        assertEquals("cinejoy", link.scraper)
        assertEquals("cinejoy~Nebula", link.rid)
        assertEquals("tt1:1:2", link.id)
        assertEquals(2, link.episode)
        assertEquals("http://home:8097/app/stremio-tv/s/abc/plugin/web-links/app", link.bundles.toString())
        assertNull(WebLinks.parse("http://home:8097/app/stremio-tv/s/abc/plugin/web-links/segment?u=x"))
        assertNull(WebLinks.parse("http://home:8097/app/stremio-tv/direct/aGk"))
    }

    @Test
    fun scrapersReachOnlyPublicAddresses() {
        fun public(ip: String) = PublicNet.isPublic(java.net.InetAddress.getByName(ip))
        listOf("127.0.0.1", "10.0.0.4", "172.20.1.1", "192.168.1.1", "100.100.0.1", "169.254.1.1", "0.0.0.0", "::1", "fe80::1", "fd00::1")
            .forEach { assertTrue(it, !public(it)) }
        listOf("1.1.1.1", "100.128.0.1", "2606:4700:4700::1111").forEach { assertTrue(it, public(it)) }
    }

    @Test
    fun readsTheServersBundleList() {
        val list = MuxJson.decodeFromString(
            ScraperBundles.serializer(),
            """{"bundles":[{"package":"p","bridge":1,"version":"1.26.0","sha256":"ab","script":"app.js?package=p","scrapers":[{"id":"a","name":"A","direct":true},{"id":"v","direct":false,"reason":"needs your server"}]}]}""",
        )
        assertEquals(listOf(true, false), list.bundles[0].scrapers.map { it.direct })
    }

    @Test
    fun subtitleMimeFromExtension() {
        assertEquals("application/x-subrip", PlayerEngine.subtitleMime("http://h/s.srt?x=1"))
        assertEquals("text/vtt", PlayerEngine.subtitleMime("http://h/s"))
    }
}
