// Settings, the one HTTP identity, positions, manifests and small helpers.
import Foundation
import WebKit
import AppKit
import CryptoKit

let appVersion = Bundle.main.object(forInfoDictionaryKey: "CFBundleShortVersionString") as? String ?? "0.0.0"

var supportDir: URL = {
    // AASMAAN_HOME keeps a test run away from the real data.
    let env = ProcessInfo.processInfo.environment["AASMAAN_HOME"]
    let u = env.map { URL(fileURLWithPath: $0) } ?? FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask)[0].appendingPathComponent("Aasmaan Media")
    try? FileManager.default.createDirectory(at: u, withIntermediateDirectories: true)
    return u
}()

func logLine(_ s: String) { NSLog("aasmaan: %@", s) }

struct Failure: LocalizedError { let message: String; init(_ m: String) { message = m }; var errorDescription: String? { message } }

final class Prefs {
    static let shared = Prefs()
    let d: UserDefaults = ProcessInfo.processInfo.environment["AASMAAN_HOME"] != nil ? UserDefaults(suiteName: "aasmaan.player.mac.test")! : .standard
    private func s(_ k: String, _ def: String) -> String { d.string(forKey: k) ?? def }
    private func b(_ k: String, _ def: Bool) -> Bool { d.object(forKey: k) == nil ? def : d.bool(forKey: k) }
    var muxUrl: String { get { s("muxUrl", "") } set { var v = newValue.trimmingCharacters(in: .whitespaces); while v.hasSuffix("/") { v.removeLast() }; d.set(v, forKey: "muxUrl") } }
    var authUser: String { get { s("authUser", "") } set { d.set(newValue, forKey: "authUser") } }
    var authPass: String { get { s("authPass", "") } set { d.set(newValue, forKey: "authPass") } }
    var downloadFolder: String? { get { d.string(forKey: "downloadFolder") } set { d.set(newValue, forKey: "downloadFolder") } }
    var unmeteredOnly: Bool { get { b("wifiOnly", true) } set { d.set(newValue, forKey: "wifiOnly") } }
    var defaultPlayer: String { get { s("defaultPlayer", "builtin") } set { d.set(newValue, forKey: "defaultPlayer") } }
    var youtubeMode: String { get { s("youtubeMode", "app") } set { d.set(newValue, forKey: "youtubeMode") } }
    var routeMode: String { get { s("routeMode", "auto") } set { d.set(newValue, forKey: "routeMode") } }
    var seekStep: Int { get { max(1, d.object(forKey: "seekStep") == nil ? 10 : d.integer(forKey: "seekStep")) } set { d.set(newValue, forKey: "seekStep") } }
    var subtitleScale: Double { get { d.object(forKey: "subScale") == nil ? 1 : d.double(forKey: "subScale") } set { d.set(newValue, forKey: "subScale") } }
    var subtitleBackground: Bool { get { b("subBg", false) } set { d.set(newValue, forKey: "subBg") } }
    var subtitleBottom: Double { get { d.object(forKey: "subBottom") == nil ? 0.08 : d.double(forKey: "subBottom") } set { d.set(newValue, forKey: "subBottom") } }
    var audioLang: String { get { s("audioLang", "") } set { d.set(newValue, forKey: "audioLang") } }
    var subLang: String { get { s("subLang", "") } set { d.set(newValue, forKey: "subLang") } }
    var backgroundPlay: Bool { get { b("bgPlay", true) } set { d.set(newValue, forKey: "bgPlay") } }
    var autoPip: Bool { get { b("autoPip", false) } set { d.set(newValue, forKey: "autoPip") } }
    var gestureBrightness: Bool { get { b("gBright", true) } set { d.set(newValue, forKey: "gBright") } }
    var gestureVolume: Bool { get { b("gVol", true) } set { d.set(newValue, forKey: "gVol") } }
    var gestureSeek: Bool { get { b("gSeek", true) } set { d.set(newValue, forKey: "gSeek") } }
    var hardwareDecoding: Bool { get { b("hwdec", true) } set { d.set(newValue, forKey: "hwdec") } }
    var autoUpdate: Bool { get { b("autoUpdate", true) } set { d.set(newValue, forKey: "autoUpdate") } }
    var installId: String { if let v = d.string(forKey: "installId") { return v }; let v = UUID().uuidString.lowercased(); d.set(v, forKey: "installId"); return v }
    func blob(_ k: String) -> String? { d.string(forKey: "blob." + k) }
    func setBlob(_ k: String, _ v: String?) { if let v { d.set(v, forKey: "blob." + k) } else { d.removeObject(forKey: "blob." + k) } }
}

/// ONE IDENTITY FOR EVERY HTTP STACK: the web view's cookie store, both ways.
/// The app header and password go to the server's own address only, checked at every redirect hop.
final class Http: NSObject, URLSessionTaskDelegate {
    static let shared = Http()
    private(set) lazy var session: URLSession = {
        let c = URLSessionConfiguration.ephemeral
        c.httpShouldSetCookies = false; c.httpCookieAcceptPolicy = .never; c.httpCookieStorage = nil
        c.requestCachePolicy = .reloadIgnoringLocalCacheData; c.urlCache = nil
        c.timeoutIntervalForRequest = 60; c.httpMaximumConnectionsPerHost = 8
        return URLSession(configuration: c, delegate: self, delegateQueue: nil)
    }()

    var base: String { Prefs.shared.muxUrl }
    static func port(_ u: URL) -> Int { u.port ?? (u.scheme == "https" ? 443 : 80) }
    func isMux(_ u: URL?) -> Bool {
        guard let u, let b = URL(string: base), u.scheme == "http" || u.scheme == "https" else { return false }
        return u.host?.lowercased() == b.host?.lowercased() && Http.port(u) == Http.port(b)
    }
    func isMux(_ s: String?) -> Bool { isMux(s.flatMap { URL(string: $0) }) }
    func absolute(_ s: String) -> String {
        if s.contains("://") { return s }
        guard let b = URL(string: base + "/"), let r = URL(string: s, relativeTo: b) else { return s }
        return r.absoluteString
    }
    var basicHeader: String? {
        let p = Prefs.shared
        return p.authUser.isEmpty ? nil : "Basic " + Data("\(p.authUser):\(p.authPass)".utf8).base64EncodedString()
    }
    func withUserInfo(_ s: String) -> String {
        let p = Prefs.shared
        guard !p.authUser.isEmpty, isMux(s), var c = URLComponents(string: s) else { return s }
        c.user = p.authUser; c.password = p.authPass
        return c.string ?? s
    }
    var isRemote: Bool {
        guard let h = URL(string: base)?.host?.lowercased() else { return false }
        if h.hasSuffix(".local") || h.hasSuffix(".lan") || h.hasSuffix(".home.arpa") || h == "localhost" { return false }
        let o = h.split(separator: ".").compactMap { Int($0) }
        if o.count != 4 { return !(h.contains(":") && (h.hasPrefix("fd") || h == "::1")) }
        return !(o[0] == 10 || o[0] == 127 || (o[0] == 192 && o[1] == 168) || (o[0] == 172 && (16...31).contains(o[1]))
            || (o[0] == 169 && o[1] == 254) || (o[0] == 100 && (64...127).contains(o[1])))
    }

    @MainActor private func cookies() async -> [HTTPCookie] { await WKWebsiteDataStore.default().httpCookieStore.allCookies() }

    static func cookieHeader(_ all: [HTTPCookie], for url: URL) -> String? {
        let host = url.host?.lowercased() ?? "", path = url.path.isEmpty ? "/" : url.path
        let hit = all.filter { c in
            let d = c.domain.lowercased()
            let domainOk = d.hasPrefix(".") ? (host == d.dropFirst() || host.hasSuffix(d)) : host == d
            let p = c.path
            let pathOk = path == p || (path.hasPrefix(p) && (p.hasSuffix("/") || path.dropFirst(p.count).hasPrefix("/")))
            return domainOk && pathOk && (!c.isSecure || url.scheme == "https") && (c.expiresDate.map { $0 > Date() } ?? true)
        }
        return hit.isEmpty ? nil : hit.sorted { $0.path.count > $1.path.count }.map { "\($0.name)=\($0.value)" }.joined(separator: "; ")
    }

    /// A request carrying what this address should get, and nothing else.
    func prepare(_ req: URLRequest) async -> URLRequest {
        var r = req
        guard let url = r.url else { return r }
        if let c = Http.cookieHeader(await cookies(), for: url) { r.setValue(c, forHTTPHeaderField: "Cookie") } else { r.setValue(nil, forHTTPHeaderField: "Cookie") }
        if isMux(url) {
            r.setValue("shell/\(appVersion);id=\(Prefs.shared.installId)", forHTTPHeaderField: "X-Mux-Client")
            if r.value(forHTTPHeaderField: "Authorization") == nil, let b = basicHeader { r.setValue(b, forHTTPHeaderField: "Authorization") }
        } else {
            r.setValue(nil, forHTTPHeaderField: "X-Mux-Client")
            if r.value(forHTTPHeaderField: "Authorization") == basicHeader { r.setValue(nil, forHTTPHeaderField: "Authorization") }
        }
        return r
    }

    @MainActor func store(_ response: URLResponse?) {
        guard let h = response as? HTTPURLResponse, let url = h.url, let fields = h.allHeaderFields as? [String: String] else { return }
        for c in HTTPCookie.cookies(withResponseHeaderFields: fields, for: url) { WKWebsiteDataStore.default().httpCookieStore.setCookie(c) }
    }

    func urlSession(_ s: URLSession, task: URLSessionTask, willPerformHTTPRedirection response: HTTPURLResponse, newRequest request: URLRequest, completionHandler: @escaping (URLRequest?) -> Void) {
        Task { await self.store(response); completionHandler(await self.prepare(request)) }
    }

    func request(_ url: String, _ headers: [String: String] = [:], method: String = "GET", body: Data? = nil, timeout: TimeInterval = 60) async throws -> URLRequest {
        guard let u = URL(string: absolute(url)) else { throw Failure("Unreadable address") }
        var r = URLRequest(url: u, timeoutInterval: timeout)
        r.httpMethod = method; r.httpBody = body
        headers.forEach { r.setValue($1, forHTTPHeaderField: $0) }
        return await prepare(r)
    }

    func data(_ url: String, _ headers: [String: String] = [:], method: String = "GET", body: Data? = nil, timeout: TimeInterval = 60) async throws -> (Data, HTTPURLResponse) {
        let (d, r) = try await session.data(for: try await request(url, headers, method: method, body: body, timeout: timeout))
        await store(r)
        guard let h = r as? HTTPURLResponse else { throw Failure("Not an HTTP answer") }
        return (d, h)
    }

    /// A successful, non sign-in-page JSON answer, or nil.
    func json<T: Decodable>(_ t: T.Type, _ url: String) async -> T? {
        guard let (d, r) = try? await data(url, ["Accept": "application/json"]), (200..<300).contains(r.statusCode), !Http.looksLikeLogin(r) else { return nil }
        return decode(t, d)
    }

    /// A protected route asked without a login answers with the sign-in page and a 200.
    static func looksLikeLogin(_ r: HTTPURLResponse) -> Bool { (r.value(forHTTPHeaderField: "Content-Type") ?? "").lowercased().hasPrefix("text/html") }

    /// HTTP status of the handshake URL, or -1 when the server cannot be reached.
    func probeCode() async -> Int {
        guard !base.isEmpty, let (_, r) = try? await data(base + "/System/Info/Public", timeout: 4) else { return -1 }
        return r.statusCode
    }
    func reachable() async -> Bool { let c = await probeCode(); return (200..<500).contains(c) && c != 401 && c != 407 }
}

/// App-relative addresses made absolute, keeping the `/app/<slug>` mount of [from].
func mountResolver(_ from: String) -> (String) -> String {
    let path = String(from.split(separator: "?", maxSplits: 1).first ?? "")
    let mount = path.range(of: "/app/[^/?]+", options: .regularExpression).map { String(path[$0]) } ?? ""
    return { u in
        if u.contains("://") { return u }
        if u.hasPrefix("/app/") { return Http.shared.absolute(u) }
        return Http.shared.absolute(mount + (u.hasPrefix("/") ? u : "/" + u))
    }
}

/// Positions in seconds of the whole title, per (app, key), queued for the app's own endpoint.
@MainActor final class ProgressStore {
    static let shared = ProgressStore()
    struct Pending: Codable, Equatable { var url: String; var entry: ProgressEntry }
    private var map: [String: ProgressEntry] = Prefs.shared.blob("progress").flatMap { decode([String: ProgressEntry].self, Data($0.utf8)) } ?? [:]
    private var pending: [Pending] = Prefs.shared.blob("progressPending").flatMap { decode([Pending].self, Data($0.utf8)) } ?? []
    private var syncing = false
    func get(_ app: String, _ key: String) -> ProgressEntry? { map[app + "\u{0}" + key] }
    func put(_ e: ProgressEntry, _ url: String?) {
        map[e.app + "\u{0}" + e.key] = e
        if map.count > 2000 { map = Dictionary(uniqueKeysWithValues: map.sorted { $0.value.at > $1.value.at }.prefix(2000).map { ($0.key, $0.value) }) }
        Prefs.shared.setBlob("progress", encodeString(map))
        guard let url else { return }
        pending.removeAll { $0.url == url && $0.entry.app == e.app && $0.entry.key == e.key }
        pending = Array((pending + [Pending(url: url, entry: e)]).suffix(500))
        save(); sync()
    }
    private func save() { Prefs.shared.setBlob("progressPending", encodeString(pending)) }
    func sync() {
        guard !syncing, !pending.isEmpty else { return }
        syncing = true
        Task {
            for (url, items) in Dictionary(grouping: pending, by: { $0.url }) {
                // The clock at send time lets the server move each `at` onto its own clock.
                if let (_, r) = try? await Http.shared.data(url, ["Content-Type": "application/json", "X-Client-Time": String(nowMs())], method: "POST", body: Data(encodeString(items.map { $0.entry }).utf8)),
                   (200..<300).contains(r.statusCode), !Http.looksLikeLogin(r) {
                    pending.removeAll { items.contains($0) }; save()
                }
            }
            syncing = false
        }
    }
}

@MainActor final class Manifests: ObservableObject {
    static let shared = Manifests()
    @Published var all: [String: AppManifest] = Prefs.shared.blob("manifests").flatMap { decode([String: AppManifest].self, Data($0.utf8)) } ?? [:]
    func register(_ m: AppManifest) { if all[m.app] != m { all[m.app] = m; Prefs.shared.setBlob("manifests", encodeString(all)) } }
    func resolved(_ app: String, _ name: String) -> AppManifest {
        guard var m = all[app] else { return AppManifest(app: app, name: name) }
        let d = AppManifest(app: app, name: m.name)
        m.sections = m.sections.filter { $0.id != "web" }
        if m.sections.isEmpty { m.sections = d.sections }
        if m.actions.isEmpty { m.actions = d.actions }
        return m
    }
}

struct MuxApp: Codable, Identifiable {
    var slug: String; var name: String; var description: String?; var color: String?; var signedIn: Bool
    var id: String { slug }
    enum CodingKeys: String, CodingKey { case slug, name, description, color, signedIn }
    init(from d: Decoder) throws {
        let c = try d.container(keyedBy: CodingKeys.self)
        slug = try c.decode(String.self, forKey: .slug); name = c.v(.name, slug); description = c.o(.description); color = c.o(.color); signedIn = c.v(.signedIn, false)
    }
}
struct MuxAppList: Codable { var name: String?; var apps: [MuxApp] }

@MainActor final class MuxApps: ObservableObject {
    static let shared = MuxApps()
    @Published var list: [MuxApp] = Prefs.shared.blob("muxApps").flatMap { decode(MuxAppList.self, Data($0.utf8))?.apps } ?? []
    @Published var hidden = Set(Prefs.shared.blob("hiddenApps").flatMap { decode([String].self, Data($0.utf8)) } ?? [])
    var hiddenDirty: Bool { get { Prefs.shared.blob("hiddenDirty") == "1" } set { Prefs.shared.setBlob("hiddenDirty", newValue ? "1" : nil) } }
    private var refreshedAt = Date.distantPast
    private var refreshing = false
    func fetch() async {
        if let found = await Http.shared.json(MuxAppList.self, Http.shared.base + "/__mux/apps") { list = found.apps; Prefs.shared.setBlob("muxApps", encodeString(found)) }
    }
    func setHidden(_ slug: String, _ hide: Bool) { if hide { hidden.insert(slug) } else { hidden.remove(slug) }; saveHidden(); hiddenDirty = true }
    func adoptHidden(_ s: [String]) { if !hiddenDirty { hidden = Set(s); saveHidden() } }
    private func saveHidden() { Prefs.shared.setBlob("hiddenApps", encodeString(hidden.sorted())) }
    static func keepAlivePath(_ slug: String, _ declared: String?) -> String {
        guard let d = declared, !d.isEmpty else { return "/app/\(slug)/" }
        if d.contains("://") || d.hasPrefix("/app/") { return d }
        return "/app/\(slug)/" + (d.hasPrefix("/") ? String(d.dropFirst()) : d)
    }
    /// Touch every signed-in app so no login idles out. Redirects are not followed.
    func refreshSessions() {
        guard !Prefs.shared.muxUrl.isEmpty, !refreshing, Date().timeIntervalSince(refreshedAt) > 300 else { return }
        refreshing = true
        Task {
            defer { refreshing = false }
            guard await Http.shared.reachable() else { return }
            await fetch()
            for one in list where one.signedIn {
                guard let r = try? await Http.shared.request(MuxApps.keepAlivePath(one.slug, Manifests.shared.all[one.slug]?.keepAlive), ["Accept": "text/html"]) else { continue }
                _ = try? await Http.shared.session.data(for: r, delegate: NoRedirect())
            }
            await AppLocks.shared.refresh(Set(list.map { $0.slug } + Downloads.shared.all.map { $0.meta.request.app }))
            refreshedAt = Date()
            Downloads.shared.resumeAllWaiting()
        }
    }
}

final class NoRedirect: NSObject, URLSessionTaskDelegate {
    func urlSession(_ s: URLSession, task: URLSessionTask, willPerformHTTPRedirection r: HTTPURLResponse, newRequest q: URLRequest, completionHandler: @escaping (URLRequest?) -> Void) { completionHandler(nil) }
}

func sha256Hex(_ d: Data) -> String { SHA256.hash(data: d).map { String(format: "%02x", $0) }.joined() }

func humanBytes(_ b: Int64) -> String {
    if b >= 1 << 30 { return String(format: "%.1f GB", Double(b) / Double(1 << 30)) }
    if b >= 1 << 20 { return String(format: "%.0f MB", Double(b) / Double(1 << 20)) }
    return "\(b / 1024) KB"
}
func clock(_ s: Double) -> String {
    let t = Int(max(0, s.isFinite ? s : 0))
    return t >= 3600 ? String(format: "%d:%02d:%02d", t / 3600, t / 60 % 60, t % 60) : String(format: "%d:%02d", t / 60, t % 60)
}
