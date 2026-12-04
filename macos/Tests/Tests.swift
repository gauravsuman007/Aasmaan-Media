// Run by test.sh: the pure rules, against the same expectations as the Android tests.
import Foundation

var failed = 0
func check(_ ok: Bool, _ what: String, line: Int = #line) { if !ok { failed += 1; print("FAIL line \(line): \(what)") } }

@main struct Tests {
    static func main() async {
        let hex = { (b: [UInt8]) in b.map { String(format: "%02x", $0) }.joined() }
        // RFC 7914, N=16384.
        check(hex(Scrypt.derive(Array("pleaseletmein".utf8), Array("SodiumChloride".utf8), length: 64)).hasPrefix("7023bdcb3afd7348461c06cd81fd38eb"), "scrypt vector")
        let verifier = "ab:" + hex(Scrypt.derive(Array("1234".utf8), Array("ab".utf8)))
        var r = LockRecord(enabled: true, timeoutMinutes: 10, verifier: verifier)
        check(LockRules.isLocked(r, 1_000_000_000), "starts locked")
        r = LockRules.attempt(r, "1234", 1_000_000_000).0
        check(!LockRules.isLocked(r, 1_000_060_000), "open after the code")
        check(LockRules.attempt(r, "9999", 1_000_000_000).1 == "Incorrect PIN", "wrong code")

        check(Sources.titlePage("/app/riven/details/riven/5?x=1") == "/details/riven/5", "title page")
        check(Sources.titlePage("/app/riven/library") == nil, "other page")
        check(Sources.routeText("Direct · x.tb-cdn.st") == "TorBox", "route text")
        check(Sources.group(["a", "b", "c"]) { $0 == "c" ? ["2"] : ["1"] }.count == 2, "grouping")
        check(Sources.clean("a/b:c..") == "a b c", "clean name")
        check(Sources.clean("..") == "Untitled", "no way out of the folder")
        check(Versions.isNewer("0.10.0", than: "0.9.1"), "numeric versions")
        check(Versions.isNewer("1.10.0-n9.0.2", than: "1.9.5-n9.0.2"), "engine versions")
        check(!Versions.isNewer("1.1.0-n9.0.2", than: "1.1.0-n9.0.2"), "same version")

        let master = "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=9,RESOLUTION=3840x2160\nuhd.m3u8\n#EXT-X-STREAM-INF:BANDWIDTH=5,RESOLUTION=1920x1080\nhd.m3u8\n"
        check((try? Hls.best(master, "https://h/x/m.m3u8"))?.url == "https://h/x/hd.m3u8", "best variant")
        let media = "#EXTM3U\n#EXT-X-MEDIA-SEQUENCE:7\n#EXT-X-KEY:METHOD=AES-128,URI=\"k\"\n#EXTINF:4.0,\na.ts\n#EXT-X-ENDLIST\n"
        let m = try? Hls.media(media, "https://h/x/m.m3u8")
        check(m?.segments.first?.key?.url == "https://h/x/k" && Hls.ivFor(m!.segments[0]).last == 7, "key and iv")
        check((try? Hls.media("#EXTM3U\n#EXTINF:4,\na.ts", "https://h/m")) == nil, "live refused")
        check((try? Hls.media("#EXTM3U\n#EXTINF:4,\nfile:///etc/passwd\n#EXT-X-ENDLIST", "https://h/m")) == nil, "no local files")

        func box(_ type: String, _ n: Int) -> [UInt8] { [0, 0, UInt8(n >> 8), UInt8(n & 255)] + Array(type.utf8) + [UInt8](repeating: 0, count: n - 8) }
        let file = box("ftyp", 16) + box("mdat", 400) + box("moov", 64)
        let found = await Mp4Index.trailingMoov(Int64(file.count)) { at, n in Array(file.dropFirst(Int(at)).prefix(n)) }
        check(found == 416..<480, "moov at the end")

        let play = decode(PlayRequest.self, Data(#"{"app":"riven","key":"media:1","title":"T","parts":[{"url":"/x","duration":5}],"startAt":null,"routes":[{"id":"direct","label":"CDN","parts":[{"url":"https://c/y"}]}],"unknown":1}"#.utf8))
        check(play?.routes.first?.parts.first?.url == "https://c/y", "play request decodes")
        let meta = decode(DownloadMeta.self, Data(#"{"id":"1","request":{"key":"k","title":"t","resolve":"/r","meta":{"season":2}},"state":"DONE"}"#.utf8))
        check(meta?.state == .DONE && meta?.request.metaString("season") == "2", "sidecar from Android decodes")

        check(!PublicNet.isPublic([192, 168, 1, 1]) && !PublicNet.isPublic([100, 100, 0, 1]) && PublicNet.isPublic([1, 1, 1, 1]), "public v4")
        check(!PublicNet.isPublic([0xfd] + [UInt8](repeating: 0, count: 15)), "private v6")
        check(!PublicNet.isPublic([UInt8](repeating: 0, count: 10) + [0xff, 0xff, 127, 0, 0, 1]), "mapped loopback")
        check(WebLink.parse("http://s/app/x/plugin/web-links/resolve.m3u8?scraper=a&rid=1")?.bundles.absoluteString == "http://s/app/x/plugin/web-links/app", "web link")
        check(mountResolver("http://s/app/tv/next?x")("/play") .hasSuffix("/app/tv/play"), "mount kept")

        print(failed == 0 ? "All tests passed" : "\(failed) failed")
        exit(failed == 0 ? 0 : 1)
    }
}
