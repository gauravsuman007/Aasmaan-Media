// The download store and transfers. The filesystem is the source of truth:
// a `.muxmeta.json` beside each download, and "Rescan" rebuilds the list.
import Foundation
import AppKit
import Network
import UserNotifications
import CommonCrypto

struct Live { var done: Int64; var total: Int64; var rate: Int64
    var speed: String { rate > 0 ? "\(humanBytes(rate))/s" : "" } }

/// Files a player is reading, so they are not removed under it.
@MainActor enum LiveReaders {
    private static var held = Set<String>()
    static func hold(_ id: String) { held.insert(id) }
    static func holds(_ id: String) -> Bool { held.contains(id) }
    static func releaseAll() { let was = held; held = []; was.forEach { Downloads.shared.discardJoined($0) } }
}

let sidecarName = ".muxmeta.json"

@MainActor final class Downloads: ObservableObject {
    static let shared = Downloads()
    struct Entry: Identifiable { var meta: DownloadMeta; var path: [String]; var id: String { meta.id } }

    @Published private(set) var all: [Entry] = []
    @Published var live: [String: Live] = [:]
    @Published var artVersion = 0
    private var entries: [String: Entry] = [:]
    private var jobs: [String: Task<Void, Never>] = [:]
    private let monitor = NWPathMonitor()
    private var metered = false, online = true
    private var enrichQueue: Task<Void, Never>?
    private let fm = FileManager.default

    var root: URL {
        if let f = Prefs.shared.downloadFolder, fm.isWritableFile(atPath: f) { return URL(fileURLWithPath: f) }
        let u = supportDir.appendingPathComponent("Downloads")
        try? fm.createDirectory(at: u, withIntermediateDirectories: true)
        return u
    }

    func start() {
        monitor.pathUpdateHandler = { p in
            Task { @MainActor in
                let d = Downloads.shared
                d.metered = p.isExpensive || p.isConstrained; d.online = p.status == .satisfied
                d.networkChanged()
            }
        }
        monitor.start(queue: .global())
        rescan()
        for e in all where [.QUEUED, .PREPARING, .DOWNLOADING].contains(e.meta.state) { startJob(e.id) }
        enrichAll()
    }

    private var networkOk: Bool { online && !(Prefs.shared.unmeteredOnly && metered) }
    func networkChanged() {
        if !networkOk {
            for (id, job) in jobs { job.cancel(); jobs[id] = nil; update(id) { if $0.state != .DONE { $0.state = .QUEUED } } }
        } else { for e in all where e.meta.state == .QUEUED { startJob(e.id) } }
    }

    // MARK: index

    func rescan() {
        var found: [String: Entry] = [:]
        func walk(_ dir: URL, _ path: [String], _ depth: Int) {
            if depth > 7 { return }
            let kids = (try? fm.contentsOfDirectory(at: dir, includingPropertiesForKeys: [.isDirectoryKey])) ?? []
            if let d = try? Data(contentsOf: dir.appendingPathComponent(sidecarName)), let m = decode(DownloadMeta.self, d) { found[m.id] = Entry(meta: m, path: path); hide(dir) }
            for k in kids where (try? k.resourceValues(forKeys: [.isDirectoryKey]).isDirectory) == true { walk(k, path + [k.lastPathComponent], depth + 1) }
        }
        hide(root)
        walk(root, [], 0)
        entries = found
        publish()
        for id in found.keys { discardJoined(id) }
    }
    /// Kept out of media libraries, as on Android.
    private func hide(_ dir: URL) { let f = dir.appendingPathComponent(".nomedia"); if !fm.fileExists(atPath: f.path) { fm.createFile(atPath: f.path, contents: nil) } }
    private func publish() { all = entries.values.sorted { $0.meta.createdAt > $1.meta.createdAt } }

    func get(_ id: String) -> Entry? { entries[id] }
    func forApp(_ app: String) -> [Entry] { all.filter { $0.meta.request.app == app } }
    func versions(_ app: String, _ key: String) -> [Entry] { all.filter { $0.meta.request.app == app && $0.meta.request.key == key } }
    func dirOf(_ e: Entry) -> URL { e.path.reduce(root) { $0.appendingPathComponent($1) } }
    func directory(_ id: String) -> URL? { entries[id].map(dirOf) }
    func fileInfo(_ id: String, _ i: Int) -> (file: URL, size: Int64?, tailStart: Int64?, done: Bool)? {
        guard let e = entries[id], i < e.meta.parts.count else { return nil }
        let p = e.meta.parts[i]
        return (dirOf(e).appendingPathComponent(p.filename), p.size, p.tailStart, p.done || e.meta.state == .DONE)
    }

    func save(_ meta: DownloadMeta, _ path: [String]) {
        let dir = path.reduce(root) { $0.appendingPathComponent($1) }
        do {
            try fm.createDirectory(at: dir, withIntermediateDirectories: true)
            try Data(encodeString(meta).utf8).write(to: dir.appendingPathComponent(sidecarName), options: .atomic)
        } catch { logLine("could not save a download record: \(error.localizedDescription)") }
        entries[meta.id] = Entry(meta: meta, path: path)
        publish()
    }
    @discardableResult func update(_ id: String, _ change: (inout DownloadMeta) -> Void) -> DownloadMeta? {
        guard var e = entries[id] else { return nil }
        change(&e.meta); save(e.meta, e.path)
        return e.meta
    }

    // MARK: titles

    func isEpisode(_ e: Entry) -> Bool { e.meta.request.metaString("kind") == "episode" }
    private func marks(_ e: Entry) -> Set<String> {
        let app = e.meta.request.app, key = e.meta.request.key
        if isEpisode(e) { return ["\(app)|key|\(key)"] }
        var pages = e.meta.pages + (e.meta.details?.pages ?? [])
        if let p = e.meta.request.metaString("page") { pages.append(p) }
        if key.hasPrefix("media:") { pages.append("/details/riven/" + key.dropFirst(6)) }
        var out = Set(pages.compactMap { Sources.titlePage($0) }.map { "\(app)|page|\($0)" })
        out.insert("\(app)|key|\(key)")
        return out
    }
    func pagesOf(_ e: Entry) -> Set<String> { Set(marks(e).compactMap { (m: String) -> String? in m.range(of: "|page|").map { String(m[$0.upperBound...]) } }) }
    func posterPages(_ e: Entry) -> Set<String> { isEpisode(e) ? Set([Sources.titlePage(e.meta.request.metaString("page"))].compactMap { $0 }) : pagesOf(e) }
    func ordered(_ l: [Entry]) -> [Entry] { l.sorted { ($0.meta.lastPlayedAt ?? 0, $0.meta.createdAt) > ($1.meta.lastPlayedAt ?? 0, $1.meta.createdAt) } }
    func titles(_ l: [Entry]? = nil) -> [[Entry]] { Sources.group(l ?? all, marks).map(ordered) }
    func sourcesOf(_ id: String) -> [Entry] { titles().first { $0.contains { $0.id == id } } ?? [] }
    func played(_ id: String) { update(id) { $0.lastPlayedAt = nowMs() } }
    func progressOf(_ e: Entry) -> (Sources.Phase, Double) {
        let phase: Sources.Phase
        switch e.meta.state { case .DONE: phase = .done; case .DOWNLOADING, .PREPARING: phase = .active; case .QUEUED: phase = .queued; case .PAUSED: phase = .paused; default: phase = .failed }
        let l = live[e.id]
        return (phase, Sources.fraction(phase == .done, l?.done ?? e.meta.bytesDone, l?.total ?? e.meta.bytesTotal))
    }
    func seenOn(_ id: String, _ page: String) {
        guard let e = get(id), !e.meta.pages.contains(page) else { return }
        update(id) { $0.pages = Array(($0.pages + [page]).suffix(6)) }
    }
    /// Downloads filed under "app" before the page knew its name get their real owner.
    func adopt(_ slug: String) {
        guard !slug.isEmpty, slug != "app" else { return }
        for e in all where e.meta.request.app == "app" && e.meta.request.resolve.contains("/api/native/") {
            update(e.id) { m in
                m.request.app = slug
                m.request.resolve = m.request.resolve.replacingOccurrences(of: "/api/native/", with: "/app/\(slug)/api/native/").replacingOccurrences(of: "/app/\(slug)/app/\(slug)/", with: "/app/\(slug)/")
            }
        }
    }

    // MARK: adding

    static func idFor(_ app: String, _ key: String) -> String {
        let d = Array("\(app)\u{0}\(key)".utf8)
        var out = [UInt8](repeating: 0, count: Int(CC_SHA1_DIGEST_LENGTH))
        CC_SHA1(d, CC_LONG(d.count), &out)
        return out.prefix(10).map { String(format: "%02x", $0) }.joined()
    }
    /// Two sources never share a folder.
    private func freePath(_ wanted: [String], _ id: String) -> [String] {
        func taken(_ p: [String]) -> Bool {
            let low = p.map { $0.lowercased() }
            if entries.values.contains(where: { $0.id != id && $0.path.map { $0.lowercased() } == low }) { return true }
            let side = p.reduce(root) { $0.appendingPathComponent($1) }.appendingPathComponent(sidecarName)
            guard fm.fileExists(atPath: side.path) else { return false }
            return (try? Data(contentsOf: side)).flatMap { decode(DownloadMeta.self, $0) }?.id != id
        }
        var path = wanted.map(Sources.clean), n = 2
        while taken(path) { path = wanted.dropLast().map(Sources.clean) + [Sources.clean("\(wanted.last!.prefix(110)) (\(n))")]; n += 1 }
        return path
    }
    @discardableResult func enqueue(_ req: DownloadRequest) -> String {
        let here = versions(req.app, req.key)
        let id = (here.filter { !$0.meta.superseded }.max { $0.meta.createdAt < $1.meta.createdAt } ?? here.first)?.id ?? Downloads.idFor(req.app, req.key)
        let manifest = Manifests.shared.all[req.app]
        let appFolder = manifest?.name ?? req.app
        let existing = get(id)
        var m = existing?.meta ?? DownloadMeta(id: id, request: req)
        m.request = req; m.appName = appFolder; m.appColor = manifest?.color; m.error = nil
        if existing?.meta.state != .DONE { m.state = .QUEUED }
        save(m, existing?.path ?? freePath([appFolder] + (req.folder.isEmpty ? [req.title] : req.folder), id))
        enrich(id)
        if m.state != .DONE { startJob(id) }
        return id
    }
    private func addSource(_ from: Entry) -> String {
        let id = Downloads.idFor(from.meta.request.app, "\(from.meta.request.key)#\(nowMs())")
        let base = from.path.last!.replacingOccurrences(of: " \\(\\d+\\)$", with: "", options: .regularExpression)
        var m = DownloadMeta(id: id, request: from.meta.request, appName: from.meta.appName)
        m.appColor = from.meta.appColor; m.pages = from.meta.pages
        save(m, freePath(from.path.dropLast() + [base], id))
        return id
    }
    /// False when the app offers the files already here.
    func addVersion(_ e: Entry) async throws -> Bool {
        let (d, r) = try await Http.shared.data(e.meta.request.resolve, ["Accept": "application/json"])
        guard (200..<300).contains(r.statusCode), let fresh = decode(ResolveResponse.self, d) else { throw Failure("the server answered \(r.statusCode)") }
        let offered = fresh.parts.map { (Sources.clean($0.filename), $0.size) }
        if versions(e.meta.request.app, e.meta.request.key).contains(where: { Sources.sameFiles($0.meta.parts.map { ($0.filename, $0.size) }, offered) }) { return false }
        let id = addSource(e); enrich(id); resume(id)
        return true
    }
    /// The app now offers different files: the ones here stay, the new ones get their own copy.
    func keepAndSplit(_ id: String) {
        guard let old = get(id) else { return }
        let first = !old.meta.superseded
        update(id) { $0.state = old.meta.state == .DONE ? .DONE : .PAUSED; $0.superseded = true; $0.error = nil; $0.routeNote = "The server now offers a different source. What is here is kept and can still be played." }
        if !first { return }
        let next = versions(old.meta.request.app, old.meta.request.key).filter { $0.id != id && !$0.meta.superseded }.max { $0.meta.createdAt < $1.meta.createdAt }?.id ?? addSource(old)
        enrich(next); startJob(next)
    }

    // MARK: control

    func startJob(_ id: String) {
        guard jobs[id] == nil, networkOk, let e = get(id), e.meta.state != .DONE else { return }
        // Three at a time; the rest wait their turn.
        if jobs.count >= 3 { return }
        jobs[id] = Task { [weak self] in
            await Transfer(id: id).work()
            guard let self, !Task.isCancelled else { return }
            self.jobs[id] = nil; self.live[id] = nil
            if let next = self.all.reversed().first(where: { $0.meta.state == .QUEUED && $0.meta.error == nil && self.jobs[$0.id] == nil }) { self.startJob(next.id) }
        }
    }
    func resume(_ id: String) {
        if let s = get(id)?.meta.state, [.PAUSED, .ERROR, .NEEDS_LOGIN, .QUEUED].contains(s) { update(id) { $0.state = .QUEUED; $0.error = nil } }
        startJob(id)
    }
    func pause(_ id: String) { jobs[id]?.cancel(); jobs[id] = nil; live[id] = nil; update(id) { if $0.state != .DONE { $0.state = .PAUSED } } }
    private var unfinished: [Entry] { all.filter { $0.meta.state != .DONE && !$0.meta.superseded } }
    func pauseAll() { unfinished.filter { $0.meta.state != .PAUSED }.forEach { pause($0.id) } }
    func resumeAll() { unfinished.forEach { resume($0.id) } }
    func resumeAllWaiting() { for e in all where e.meta.state == .QUEUED || e.meta.state == .NEEDS_LOGIN { resume(e.id) } }
    func delete(_ id: String) {
        jobs[id]?.cancel(); jobs[id] = nil; live[id] = nil
        guard let e = entries.removeValue(forKey: id) else { return }
        // Only ever a folder holding this download's own record, never the root.
        let dir = dirOf(e)
        if !e.path.isEmpty, fm.fileExists(atPath: dir.appendingPathComponent(sidecarName).path) {
            try? fm.removeItem(at: dir)
            var parent = dir.deletingLastPathComponent()
            while parent.path != root.path && ((try? fm.contentsOfDirectory(atPath: parent.path)) ?? ["x"]).filter({ $0 != ".nomedia" && $0 != ".DS_Store" }).isEmpty {
                try? fm.removeItem(at: parent); parent = parent.deletingLastPathComponent()
            }
        }
        publish()
    }
    func discardJoined(_ id: String) {
        guard let e = get(id), e.meta.state == .DONE, !LiveReaders.holds(id), e.meta.parts.contains(where: { $0.segmented }) else { return }
        HlsDownload.discard(dirOf(e))
        update(id) { m in for i in m.parts.indices { m.parts[i].segmented = false } }
    }

    // MARK: details and artwork

    func art(_ e: Entry, _ name: String) -> NSImage? { artFile(dirOf(e), name).flatMap { NSImage(contentsOf: $0) } }
    func artFile(_ dir: URL, _ name: String) -> URL? {
        ((try? fm.contentsOfDirectory(at: dir, includingPropertiesForKeys: nil)) ?? []).first { $0.deletingPathExtension().lastPathComponent == name && $0.pathExtension != "part" && fileSize($0) > 0 }
    }
    func enrich(_ id: String) {
        let before = enrichQueue
        enrichQueue = Task { await before?.value; await Enricher.enrich(id); artVersion += 1 }
    }
    func enrichAll() { all.forEach { enrich($0.id) } }

    func notify(_ title: String, _ body: String) {
        guard Bundle.main.bundleIdentifier != nil else { return }
        let c = UNMutableNotificationContent(); c.title = title; c.body = body
        UNUserNotificationCenter.current().add(UNNotificationRequest(identifier: UUID().uuidString, content: c, trigger: nil))
    }
}

/// Details and artwork kept beside each download, so it can be shown offline.
@MainActor enum Enricher {
    static func prefix(_ resolve: String) -> String { resolve.range(of: "/api/native/").map { String(resolve[..<$0.lowerBound]) } ?? "" }
    static func titleUrl(_ r: DownloadRequest) -> String? {
        if let d = r.metaString("details") { return d }
        guard r.resolve.contains("/api/native/download/media/") else { return nil }
        return String(r.resolve.replacingOccurrences(of: "/api/native/download/media/", with: "/api/native/meta/media/").split(separator: "?")[0])
    }
    static func creatorUrl(_ resolve: String, _ creator: String?, _ page: String?) -> String? {
        guard resolve.contains("/api/native/download/direct?") else { return nil }
        var handle = creator.flatMap { $0.trimmingCharacters(in: .whitespaces).isEmpty ? nil : $0 }
        if handle == nil, let p = page, let r = p.range(of: "/x/onlyfans/[^/?#]+", options: .regularExpression) { handle = p[r].split(separator: "/").last.map(String.init) }
        var safe = CharacterSet.alphanumerics; safe.insert(charactersIn: "-_.*")
        return handle?.addingPercentEncoding(withAllowedCharacters: safe).map { "\(prefix(resolve))/api/native/meta/creator/\($0)" }
    }
    static func artUrl(_ resolve: String, _ image: String) -> String { image.hasPrefix("/") && !image.hasPrefix("//") && !image.hasPrefix("/app/") ? prefix(resolve) + image : image }

    static func saveImage(_ dir: URL, _ name: String, _ url: String) async {
        guard Downloads.shared.artFile(dir, name) == nil, let (d, r) = try? await Http.shared.data(url), (200..<300).contains(r.statusCode) else { return }
        let type = r.value(forHTTPHeaderField: "Content-Type") ?? ""
        guard type.hasPrefix("image/"), FileManager.default.fileExists(atPath: dir.path) else { return }
        try? d.write(to: dir.appendingPathComponent("\(name).\(type.contains("webp") ? "webp" : type.contains("png") ? "png" : "jpg")"))
    }
    /// Safe to repeat: only what is missing is fetched.
    static func enrich(_ id: String) async {
        let store = Downloads.shared
        guard var e = store.get(id) else { return }
        let dir = store.dirOf(e), resolve = e.meta.request.resolve, meta = e.meta.request
        if let p = meta.poster { await saveImage(dir, "poster", artUrl(resolve, p)) }
        let had = e.meta.details
        let noEpisodes = had != nil && had!.episodes.isEmpty && meta.metaString("kind") == "episode"
        if had == nil || noEpisodes, let u = titleUrl(meta), let found = await Http.shared.json(Details.self, u), had == nil || !found.episodes.isEmpty { store.update(id) { $0.details = found } }
        if e.meta.creator == nil, let u = creatorUrl(resolve, meta.metaString("creator"), meta.metaString("page")), let found = await Http.shared.json(Details.self, u) { store.update(id) { $0.creator = found } }
        guard let now = store.get(id) else { return }
        e = now
        if let d = e.meta.details {
            if let p = d.poster { await saveImage(dir, "poster", artUrl(resolve, p)) }
            if let p = d.backdrop { await saveImage(dir, "backdrop", artUrl(resolve, p)) }
        }
        if let t = meta.metaString("thumbnail") { await saveImage(dir, "thumbnail", artUrl(resolve, t)) }
        if let c = e.meta.creator {
            if let p = c.poster { await saveImage(dir, "creator", artUrl(resolve, p)) }
            if let p = c.backdrop { await saveImage(dir, "creator-banner", artUrl(resolve, p)) }
        }
        await posterFromVideo(id)
    }
    /// No artwork anywhere: a frame of the video itself.
    static func posterFromVideo(_ id: String) async {
        let store = Downloads.shared
        guard let e = store.get(id), let name = e.meta.parts.first?.filename else { return }
        let dir = store.dirOf(e), video = dir.appendingPathComponent(name)
        guard store.artFile(dir, "poster") == nil, fileSize(video) > 2_000_000, e.meta.state == .DONE else { return }
        guard let grab = Engine.lib?.frame else { return }
        let raw = FileManager.default.temporaryDirectory.appendingPathComponent("frame-\(id).rgb")
        defer { try? FileManager.default.removeItem(at: raw) }
        let from = video.path, to = raw.path, width: Int32 = 640
        // A little way in: the first frame is usually black or a title card.
        let height = await Task.detached { () -> Int32 in let h = grab(from, 15, width, to); return h > 0 ? h : grab(from, 0, width, to) }.value
        guard height > 0, let pixels = try? Data(contentsOf: raw), pixels.count == Int(width) * Int(height) * 3,
              let provider = CGDataProvider(data: pixels as CFData),
              let image = CGImage(width: Int(width), height: Int(height), bitsPerComponent: 8, bitsPerPixel: 24, bytesPerRow: Int(width) * 3, space: CGColorSpaceCreateDeviceRGB(), bitmapInfo: CGBitmapInfo(rawValue: 0), provider: provider, decode: nil, shouldInterpolate: true, intent: .defaultIntent),
              let jpeg = NSBitmapImageRep(cgImage: image).representation(using: .jpeg, properties: [.compressionFactor: 0.85]),
              FileManager.default.fileExists(atPath: dir.path) else { return }
        try? jpeg.write(to: dir.appendingPathComponent("poster.jpg"))
    }
}

/// A download as something the player can play, finished or not.
@MainActor enum LocalPlayback {
    static func playable(_ e: Downloads.Entry) -> Bool { e.meta.state == .DONE || (e.meta.parts.first?.size ?? 0) > 0 || e.meta.parts.first?.segmented == true }
    static func originOf(_ e: Downloads.Entry) -> String { e.meta.origin ?? e.meta.request.metaString("source") ?? (e.meta.superseded ? "Earlier download" : "Library") }
    static func sizeOf(_ e: Downloads.Entry) -> Int64 { let s = e.meta.parts.reduce(0) { $0 + ($1.size ?? 0) }; return s > 0 ? s : e.meta.bytesTotal }
    static func stateOf(_ e: Downloads.Entry) -> String {
        if e.meta.state == .DONE { return "complete" }
        let total = e.meta.bytesTotal > 0 ? e.meta.bytesTotal : sizeOf(e)
        let have = max(Downloads.shared.live[e.id]?.done ?? e.meta.bytesDone, e.meta.parts.filter { $0.done }.reduce(0) { $0 + ($1.size ?? 0) })
        let pct = total > 0 ? "\(have * 100 / total)% downloaded" : "downloading"
        return e.meta.state == .PAUSED ? "\(pct) · paused" : pct
    }
    static func describe(_ e: Downloads.Entry) -> String {
        let q = Sources.quality(e.meta.parts.map { $0.filename }.joined(separator: " ") + " " + (e.meta.release ?? ""))
        return [originOf(e), q, sizeOf(e) > 0 ? humanBytes(sizeOf(e)) : nil, stateOf(e)].compactMap { $0 }.joined(separator: " · ") + "\n" + (e.meta.release ?? e.meta.parts.first?.filename ?? e.path.last ?? "")
    }
    static func localKey(_ e: Downloads.Entry) -> String { "dl:\(e.id)" }
    static func progressOf(_ e: Downloads.Entry) -> ProgressEntry? {
        ProgressStore.shared.get(e.meta.request.app, localKey(e)) ?? (Downloads.shared.sourcesOf(e.id).count <= 1 ? ProgressStore.shared.get(e.meta.request.app, e.meta.request.key) : nil)
    }
    static func request(_ e: Downloads.Entry, fromStart: Bool) -> PlayRequest? {
        let dir = Downloads.shared.dirOf(e), done = e.meta.state == .DONE
        let parts: [PlayPart] = e.meta.parts.enumerated().compactMap { i, p in
            let f = dir.appendingPathComponent(p.filename)
            let title = (p.filename as NSString).deletingPathExtension
            if (done || p.done) && FileManager.default.fileExists(atPath: f.path) { return PlayPart(url: f.absoluteString, duration: p.duration, title: title) }
            if !done && p.segmented { return PlayPart(url: "muxhls://\(e.id)", duration: p.duration, title: title) }
            if !done { return PlayPart(url: "muxdl://\(e.id)/\(i)", duration: p.duration, title: title) }
            return nil
        }
        if parts.isEmpty { return nil }
        var r = PlayRequest(parts: parts)
        r.app = e.meta.request.app; r.key = e.meta.request.key; r.title = e.meta.request.title
        r.subtitle = done ? e.meta.appName : "\(e.meta.appName) · still downloading"
        r.subtitles = e.meta.subtitles.compactMap { s in
            let f = dir.appendingPathComponent(s.filename)
            return FileManager.default.fileExists(atPath: f.path) ? SubtitleTrack(url: f.absoluteString, label: s.label, language: s.language) : nil
        }
        r.startAt = fromStart ? 0 : nil
        r.localKey = localKey(e); r.downloadId = e.id
        r.progressUrl = e.meta.request.metaString("progress") ?? Manifests.shared.all[r.app]?.progress
        return r
    }
}
