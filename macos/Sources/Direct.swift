// Web links and YouTube are looked up on this Mac with the server's own bundle,
// in a hidden web view with no network of its own. No scraper code lives here.
import Foundation
import WebKit

struct WebLink { var scraper, rid, type, id, title: String; var season, episode: Int?; var bundles: URL
    static func parse(_ url: String) -> WebLink? {
        guard var c = URLComponents(string: url) else { return nil }
        let path = c.path.split(separator: "/").map(String.init)
        guard path.count >= 3, path[path.count - 3] == "plugin", path[path.count - 2] == "web-links", ["resolve", "resolve.m3u8"].contains(path.last!) else { return nil }
        let items = c.queryItems ?? []
        func q(_ n: String) -> String { items.first { $0.name == n }?.value ?? "" }
        guard !q("scraper").isEmpty, !q("rid").isEmpty else { return nil }
        c.query = nil
        c.path = "/" + (path.dropLast() + ["app"]).joined(separator: "/")
        guard let b = c.url else { return nil }
        return WebLink(scraper: q("scraper"), rid: q("rid"), type: q("type"), id: q("id"), title: q("title"), season: Int(q("season")), episode: Int(q("episode")), bundles: b)
    }
}

/// The only network a scraper gets: public addresses, no cookies, none of the app's headers.
enum PublicNet {
    static func isPublic(_ ip: [UInt8]) -> Bool {
        if ip.count == 4 {
            let a = ip[0], b = ip[1]
            return !(a == 0 || a == 10 || a == 127 || a >= 224 || (a == 100 && b & 0xc0 == 64) || (a == 169 && b == 254) || (a == 172 && b & 0xf0 == 16) || (a == 192 && b == 168))
        }
        if ip.count != 16 { return false }
        if ip[0..<10].allSatisfy({ $0 == 0 }) { // ::, ::1 and IPv4-mapped
            return ip[10] == 0xff && ip[11] == 0xff && isPublic(Array(ip[12...]))
        }
        return !(ip[0] & 0xfe == 0xfc || ip[0] == 0xff || (ip[0] == 0xfe && ip[1] & 0x80 == 0x80))
    }
    static func isPublicHost(_ host: String) -> Bool {
        var res: UnsafeMutablePointer<addrinfo>?
        var hints = addrinfo(); hints.ai_socktype = SOCK_STREAM
        guard getaddrinfo(host, nil, &hints, &res) == 0 else { return false }
        defer { freeaddrinfo(res) }
        var p = res, any = false
        while let a = p {
            var bytes: [UInt8] = []
            if a.pointee.ai_family == AF_INET { a.pointee.ai_addr.withMemoryRebound(to: sockaddr_in.self, capacity: 1) { s in bytes = withUnsafeBytes(of: s.pointee.sin_addr) { Array($0) } } }
            else if a.pointee.ai_family == AF_INET6 { a.pointee.ai_addr.withMemoryRebound(to: sockaddr_in6.self, capacity: 1) { s in bytes = withUnsafeBytes(of: s.pointee.sin6_addr) { Array($0) } } }
            if !isPublic(bytes) { return false }
            any = true; p = a.pointee.ai_next
        }
        return any
    }
    static func allowed(_ u: URL?) -> Bool { guard let u, u.scheme == "http" || u.scheme == "https", let h = u.host else { return false }; return isPublicHost(h) }

    static let session: URLSession = {
        let c = URLSessionConfiguration.ephemeral
        c.httpShouldSetCookies = false; c.httpCookieStorage = nil; c.urlCache = nil
        c.timeoutIntervalForRequest = 15; c.timeoutIntervalForResource = 30
        return URLSession(configuration: c)
    }()
}

struct ScraperInfo: Codable { var id: String; var direct: Bool; var reason: String? }
struct ScraperBundle: Codable { var bridge: Int; var sha256: String; var script: String; var scrapers: [ScraperInfo] }
struct ScraperBundles: Codable { var bundles: [ScraperBundle]? }
struct Resolved: Decodable { var url: String?; var kind: String?; var headers: [String: String]?; var server: String?; var error: String?; var audio: String? }

@MainActor final class ScraperRuntime: NSObject, WKNavigationDelegate, WKScriptMessageHandlerWithReply {
    static let shared = ScraperRuntime()
    static let bridge = 1
    private var web: WKWebView?
    private var loaded: String?
    private var ready: CheckedContinuation<Void, Never>?
    private let userAgent = "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/18.0 Safari/605.1.15"

    func lookup(_ link: WebLink, duration: Double?, pinned: ScraperBundle? = nil) async -> DirectLookup {
        do {
            return try await withThrowingTaskGroup(of: DirectLookup.self) { g in
                g.addTask { try await self.resolve(link, duration, pinned) }
                g.addTask { try await Task.sleep(nanoseconds: 45_000_000_000); throw Failure("the source did not answer in time") }
                defer { g.cancelAll() }
                return try await g.next()!
            }
        } catch { return DirectLookup(route: nil, reason: error.localizedDescription) }
    }

    /// With the server's current YouTube.js; if it fails, the one that last worked here.
    func youtube(_ id: String, _ bundles: String) async -> DirectLookup {
        guard let list = URL(string: Http.shared.absolute(bundles)) else { return DirectLookup(route: nil, reason: "no lookup address") }
        let link = WebLink(scraper: "youtube", rid: id, type: "", id: "", title: "", season: nil, episode: nil, bundles: list)
        let first = await lookup(link, duration: nil)
        if first.route != nil { return first }
        guard let good = Prefs.shared.blob("youtubeScript"), good.count == 64, good != loaded, good.allSatisfy({ $0.isHexDigit }),
              FileManager.default.fileExists(atPath: dir.appendingPathComponent("\(good).js").path) else { return first }
        let second = await lookup(link, duration: nil, pinned: ScraperBundle(bridge: ScraperRuntime.bridge, sha256: good, script: "", scrapers: [ScraperInfo(id: "youtube", direct: true, reason: nil)]))
        return second.route != nil ? second : first
    }

    private var dir: URL { let d = supportDir.appendingPathComponent("scraper-bundles"); try? FileManager.default.createDirectory(at: d, withIntermediateDirectories: true); return d }

    private func resolve(_ link: WebLink, _ duration: Double?, _ pinned: ScraperBundle?) async throws -> DirectLookup {
        var bundles: [ScraperBundle]
        if let pinned { bundles = [pinned] } else {
            let (d, r) = try await Http.shared.data(link.bundles.absoluteString, ["Accept": "application/json"])
            if r.statusCode == 404 { throw Failure("update Web Links on your server to play this directly") }
            guard r.statusCode == 200, !Http.looksLikeLogin(r) else { throw Failure("your server did not list its scrapers (\(r.statusCode))") }
            bundles = decode(ScraperBundles.self, d)?.bundles ?? []
        }
        guard let b = bundles.first(where: { $0.scrapers.contains { $0.id == link.scraper } }) else { throw Failure("update this scraper on your server to play it directly") }
        guard b.bridge == ScraperRuntime.bridge else { throw Failure("these scrapers need a newer app") }
        let info = b.scrapers.first { $0.id == link.scraper }!
        guard info.direct else { throw Failure(info.reason ?? "this source needs your server") }
        let script = try await scriptOf(b, link.bundles)
        let view = try await runtime(b.sha256, script)
        var query: [String: Any] = ["scraper": link.scraper, "rid": link.rid, "type": link.type, "id": link.id, "title": link.title]
        if let s = link.season { query["season"] = s }
        if let e = link.episode { query["episode"] = e }
        let answer = try await view.callAsyncJavaScript("try { return JSON.stringify(await AasmaanDirect.resolve(query)) } catch (e) { return JSON.stringify({ error: String(e && e.message || e) }) }", arguments: ["query": query], contentWorld: .page)
        guard let text = answer as? String, let found = decode(Resolved.self, Data(text.utf8)) else { throw Failure("the lookup on this Mac failed") }
        guard let url = found.url else { return DirectLookup(route: nil, reason: found.error ?? "no direct link from this Mac") }
        var headers = found.headers ?? [:]
        if !headers.keys.contains(where: { $0.lowercased() == "user-agent" }) { headers["User-Agent"] = userAgent }
        let youtube = link.scraper == "youtube"
        if youtube { Prefs.shared.setBlob("youtubeScript", b.sha256) }
        let label = [youtube ? "YouTube" : link.scraper, found.server].compactMap { $0 }.joined(separator: " · ")
        let mime = found.kind == "mp4" ? "video/mp4" : (found.kind ?? "hls") == "hls" ? "application/vnd.apple.mpegurl" : nil
        return DirectLookup(route: RouteOption(id: "direct", label: label, parts: [PlayPart(url: url, duration: duration, mime: mime, audioUrl: found.audio, headers: headers)], preferred: youtube), reason: nil)
    }

    /// Kept by checksum, so each version is fetched once.
    private func scriptOf(_ b: ScraperBundle, _ list: URL) async throws -> String {
        guard b.sha256.count == 64, b.sha256.allSatisfy({ $0.isHexDigit }) else { throw Failure("bad scraper checksum") }
        let file = dir.appendingPathComponent("\(b.sha256).js")
        if let d = try? Data(contentsOf: file), sha256Hex(d) == b.sha256 { return String(decoding: d, as: UTF8.self) }
        guard let from = URL(string: b.script, relativeTo: list)?.absoluteURL, from.host == list.host, from.port == list.port else { throw Failure("the scraper bundle is not on your server") }
        let (d, r) = try await Http.shared.data(from.absoluteString)
        guard r.statusCode == 200, !Http.looksLikeLogin(r) else { throw Failure("could not download the scrapers (\(r.statusCode))") }
        guard sha256Hex(d) == b.sha256 else { throw Failure("the downloaded scrapers are damaged") }
        try d.write(to: file)
        return String(decoding: d, as: UTF8.self)
    }

    private func runtime(_ sha: String, _ script: String) async throws -> WKWebView {
        if let web, loaded == sha { return web }
        let c = WKWebViewConfiguration()
        c.websiteDataStore = .nonPersistent()
        c.userContentController.addScriptMessageHandler(self, contentWorld: .page, name: "aasmaanFetch")
        let v = WKWebView(frame: .zero, configuration: c)
        v.navigationDelegate = self
        // The policy blocks every load of its own. An https base makes it a secure context for WebCrypto.
        await withCheckedContinuation { (k: CheckedContinuation<Void, Never>) in
            ready = k
            v.loadHTMLString("<!doctype html><meta http-equiv=\"Content-Security-Policy\" content=\"default-src 'none'; script-src 'unsafe-inline' 'unsafe-eval'\"><script>globalThis.__aasmaanFetch = (r) => webkit.messageHandlers.aasmaanFetch.postMessage(r);</script>", baseURL: URL(string: "https://aasmaan.invalid/"))
        }
        // `void 0`: a script whose last value cannot be serialised is not an error.
        _ = try? await v.evaluateJavaScript(script + "\n;void 0")
        let version = (try? await v.evaluateJavaScript("String(globalThis.AasmaanDirect && AasmaanDirect.bridgeVersion)")) as? String
        guard version == String(ScraperRuntime.bridge) else { throw Failure("the scrapers did not load on this Mac") }
        web = v; loaded = sha
        return v
    }

    func webView(_ w: WKWebView, didFinish n: WKNavigation!) { ready?.resume(); ready = nil }
    func webView(_ w: WKWebView, didFail n: WKNavigation!, withError e: Error) { ready?.resume(); ready = nil }
    func webViewWebContentProcessDidTerminate(_ w: WKWebView) { web = nil; loaded = nil }
    func webView(_ w: WKWebView, decidePolicyFor a: WKNavigationAction) async -> WKNavigationActionPolicy {
        a.request.url?.host == "aasmaan.invalid" ? .allow : .cancel
    }

    /// The bundle's `__aasmaanFetch`.
    func userContentController(_ c: WKUserContentController, didReceive m: WKScriptMessage) async -> (Any?, String?) {
        func failed(_ why: String) -> (Any?, String?) { (ScraperRuntime.json(["status": 0, "url": "", "headers": [Any](), "body": "", "error": why]), nil) }
        guard let s = m.body as? String, let q = (try? JSONSerialization.jsonObject(with: Data(s.utf8))) as? [String: Any],
              let method = q["method"] as? String, let url = (q["url"] as? String).flatMap({ URL(string: $0) }) else { return failed("bad request") }
        guard await Task.detached(operation: { PublicNet.allowed(url) }).value else { return failed("not a public host") }
        var r = URLRequest(url: url); r.httpMethod = method
        var agent = false
        for pair in q["headers"] as? [[String]] ?? [] where pair.count == 2 {
            if pair[0].lowercased() == "accept-encoding" { continue }
            if pair[0].lowercased() == "user-agent" { agent = true }
            r.addValue(pair[1], forHTTPHeaderField: pair[0])
        }
        if !agent { r.setValue(userAgent, forHTTPHeaderField: "User-Agent") }
        if let b = q["body"] as? String { r.httpBody = Data(base64Encoded: b) }
        do {
            let follow = q["redirect"] as? String != "manual"
            let (stream, h) = try await ChunkStream.open(PublicNet.session, r) { _, next in follow && PublicNet.allowed(next.url) ? next : nil }
            defer { stream.cancel() }
            var body = Data()
            while let piece = try await stream.next() { body.append(piece); if body.count > 12 << 20 { return failed("the answer is too large") } }
            let headers = h.allHeaderFields.map { ["\($0.key)".lowercased(), "\($0.value)"] }
            return (ScraperRuntime.json(["status": h.statusCode, "url": h.url?.absoluteString ?? "", "headers": headers, "body": body.base64EncodedString()]), nil)
        } catch { return failed(error.localizedDescription) }
    }
    private static func json(_ o: [String: Any]) -> String { String(decoding: (try? JSONSerialization.data(withJSONObject: o)) ?? Data(), as: UTF8.self) }
}
