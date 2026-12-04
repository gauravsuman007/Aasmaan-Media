// A loopback server the player reads from. Three jobs:
//  - the server's files are fetched with the app's cookies and password, which
//    then never reach a CDN: a redirect elsewhere is handed back to the player;
//  - a download plays while it arrives (the Android app's muxdl://);
//  - a streaming download plays from its saved segments (muxhls://).
import Foundation
import Network

final class Proxy: @unchecked Sendable {
    static let shared = Proxy()
    private var listener: NWListener?
    private(set) var port: UInt16 = 0
    private let secret = UUID().uuidString.replacingOccurrences(of: "-", with: "")
    private let queue = DispatchQueue(label: "proxy", attributes: .concurrent)

    func start() {
        let p = NWParameters.tcp
        p.requiredLocalEndpoint = .hostPort(host: "127.0.0.1", port: .any)
        guard let l = try? NWListener(using: p) else { logLine("proxy could not start"); return }
        let ready = DispatchSemaphore(value: 0)
        l.stateUpdateHandler = { s in if case .ready = s { ready.signal() } else if case .failed = s { ready.signal() } }
        l.newConnectionHandler = { [weak self] c in c.start(queue: self!.queue); self!.read(c, Data()) }
        l.start(queue: queue)
        _ = ready.wait(timeout: .now() + 3)
        listener = l; port = l.port?.rawValue ?? 0
    }

    private var root: String { "http://127.0.0.1:\(port)/\(secret)" }

    /// The address the player should open for [url].
    func wrap(_ url: String) -> String {
        guard Http.shared.isMux(url), let c = URLComponents(string: url) else { return url }
        return root + "/mux" + c.percentEncodedPath + (c.percentEncodedQuery.map { "?" + $0 } ?? "")
    }
    func growing(_ id: String, _ part: Int, _ name: String) -> String { "\(root)/dl/\(id)/\(part)/\(name.addingPercentEncoding(withAllowedCharacters: .urlPathAllowed) ?? "video")" }
    func segments(_ id: String) -> String { "\(root)/hls/\(id)/index.m3u8" }

    private func read(_ c: NWConnection, _ buffer: Data) {
        c.receive(minimumIncompleteLength: 1, maximumLength: 65536) { data, _, end, err in
            var b = buffer
            if let data { b.append(data) }
            if let r = b.range(of: Data("\r\n\r\n".utf8)) {
                let head = String(decoding: b[..<r.lowerBound], as: UTF8.self)
                Task { await self.serve(c, head) }
            } else if end || err != nil || b.count > 65536 { c.cancel() } else { self.read(c, b) }
        }
    }

    private func send(_ c: NWConnection, _ d: Data) async -> Bool {
        await withCheckedContinuation { k in c.send(content: d, completion: .contentProcessed { k.resume(returning: $0 == nil) }) }
    }
    private func head(_ c: NWConnection, _ status: Int, _ h: [String: String]) async -> Bool {
        var s = "HTTP/1.1 \(status) \(status < 300 ? "OK" : "No")\r\nConnection: close\r\n"
        h.forEach { s += "\($0): \($1)\r\n" }
        return await send(c, Data((s + "\r\n").utf8))
    }
    private func finish(_ c: NWConnection) {
        c.send(content: nil, contentContext: .finalMessage, isComplete: true, completion: .contentProcessed { _ in c.cancel() })
    }
    private func reply(_ c: NWConnection, _ status: Int, _ body: Data = Data(), _ type: String = "text/plain") async {
        _ = await head(c, status, ["Content-Length": "\(body.count)", "Content-Type": type])
        _ = await send(c, body); finish(c)
    }

    private func serve(_ c: NWConnection, _ request: String) async {
        let lines = request.components(separatedBy: "\r\n")
        let first = lines[0].split(separator: " ")
        guard first.count >= 2 else { c.cancel(); return }
        let method = String(first[0]), target = String(first[1])
        var headers: [String: String] = [:]
        for l in lines.dropFirst() { if let i = l.firstIndex(of: ":") { headers[l[..<i].lowercased()] = l[l.index(after: i)...].trimmingCharacters(in: .whitespaces) } }
        let prefix = "/\(secret)/"
        guard target.hasPrefix(prefix) else { await reply(c, 404); return }
        let rest = String(target.dropFirst(prefix.count))
        if rest.hasPrefix("mux/") { await forward(c, method, "/" + rest.dropFirst(4), headers) }
        else if rest.hasPrefix("dl/") { let p = rest.split(separator: "/"); await grow(c, method, String(p[1]), Int(p[2]) ?? 0, headers["range"]) }
        else if rest.hasPrefix("hls/") { let p = rest.split(separator: "/"); await hls(c, String(p[1]), String(p[2])) }
        else { await reply(c, 404) }
    }

    private func forward(_ c: NWConnection, _ method: String, _ path: String, _ headers: [String: String]) async {
        var h: [String: String] = ["Accept-Encoding": "identity"]
        if let r = headers["range"] { h["Range"] = r }
        if let a = headers["accept"] { h["Accept"] = a }
        guard let req = try? await Http.shared.request(Http.shared.base + path, h, method: method) else { await reply(c, 502); return }
        do {
            let (body, r) = try await ChunkStream.open(Http.shared.session, req) { _, q in Http.shared.isMux(q.url) ? await Http.shared.prepare(q) : nil }
            defer { body.cancel() }
            await Http.shared.store(r)
            if (300..<400).contains(r.statusCode), let to = r.value(forHTTPHeaderField: "Location"), let abs = URL(string: to, relativeTo: req.url) {
                _ = await head(c, 302, ["Location": abs.absoluteString, "Content-Length": "0"]); finish(c); return
            }
            if Http.looksLikeLogin(r) && (200..<300).contains(r.statusCode) { await reply(c, 401); return }
            let type = r.value(forHTTPHeaderField: "Content-Type") ?? "application/octet-stream"
            let playlist = type.lowercased().contains("mpegurl") || (path.split(separator: "?").first ?? "").hasSuffix(".m3u8")
            if playlist && method == "GET" {
                var text = Data()
                while let piece = try await body.next() { text.append(piece); if text.count > 8_000_000 { break } }
                await reply(c, r.statusCode, Data(rewrite(String(decoding: text, as: UTF8.self)).utf8), "application/vnd.apple.mpegurl"); return
            }
            var out = ["Content-Type": type, "Accept-Ranges": r.value(forHTTPHeaderField: "Accept-Ranges") ?? "bytes"]
            for k in ["Content-Length", "Content-Range"] { if let v = r.value(forHTTPHeaderField: k) { out[k] = v } }
            guard await head(c, r.statusCode, out) else { c.cancel(); return }
            while let piece = try await body.next() { if !(await send(c, piece)) { c.cancel(); return } }
            finish(c)
        } catch { c.cancel() }
    }

    /// Absolute and root-relative server addresses in a playlist come back through here.
    private func rewrite(_ text: String) -> String {
        func fix(_ u: String) -> String {
            if u.hasPrefix("/") && !u.hasPrefix("//") { return "/\(secret)/mux\(u)" }
            return wrap(u)
        }
        return text.components(separatedBy: "\n").map { line -> String in
            let t = line.trimmingCharacters(in: .whitespacesAndNewlines)
            if t.isEmpty { return line }
            if !t.hasPrefix("#") { return fix(t) }
            guard let r = t.range(of: "URI=\"[^\"]*\"", options: .regularExpression) else { return line }
            let u = String(t[r].dropFirst(5).dropLast())
            return t.replacingCharacters(in: r, with: "URI=\"\(fix(u))\"")
        }.joined(separator: "\n")
    }

    /// Reports the final length and waits for bytes that are not there yet.
    private func grow(_ c: NWConnection, _ method: String, _ id: String, _ index: Int, _ range: String?) async {
        guard let info = await Downloads.shared.fileInfo(id, index), let total = info.size, total > 0 else { await reply(c, 404); return }
        var start: Int64 = 0, end = total - 1
        if let range, range.hasPrefix("bytes=") {
            let p = range.dropFirst(6).split(separator: "-", omittingEmptySubsequences: false)
            if let a = Int64(p.first ?? "") { start = a; if p.count > 1, let b = Int64(p[1]) { end = min(b, end) } }
            else if p.count > 1, let n = Int64(p[1]) { start = max(0, total - n) }
        }
        if start > end { await reply(c, 416); return }
        var h = ["Content-Type": "application/octet-stream", "Accept-Ranges": "bytes", "Content-Length": "\(end - start + 1)"]
        if range != nil { h["Content-Range"] = "bytes \(start)-\(end)/\(total)" }
        guard await head(c, range == nil ? 200 : 206, h), method != "HEAD" else { finish(c); return }
        let gone = Gone()
        c.receive(minimumIncompleteLength: 1, maximumLength: 1) { _, _, _, _ in gone.value = true }
        var at = start
        while at <= end && !gone.value {
            guard let now = await Downloads.shared.fileInfo(id, index) else { break }
            let have = fileSize(now.file)
            let want = Int(min(262144, end - at + 1))
            var piece: Data?
            if at < have { piece = readAt(now.file, at, Int(min(Int64(want), have - at))) }
            else if let t = now.tailStart, at >= t, !now.done { let tail = now.file.appendingPathExtension("tail"); if at - t < fileSize(tail) { piece = readAt(tail, at - t, want) } }
            if let piece, !piece.isEmpty { if !(await send(c, piece)) { break }; at += Int64(piece.count) }
            else { try? await Task.sleep(nanoseconds: 400_000_000) }
        }
        finish(c)
    }

    private final class Gone: @unchecked Sendable { var value = false }

    private func hls(_ c: NWConnection, _ id: String, _ name: String) async {
        guard let dir = await Downloads.shared.directory(id) else { await reply(c, 404); return }
        let work = dir.appendingPathComponent(HlsDownload.workName(dir, id))
        if name == "index.m3u8" {
            guard let text = try? String(contentsOf: work.appendingPathComponent("index.m3u8"), encoding: .utf8) else { await reply(c, 404); return }
            await reply(c, 200, Data(text.utf8), "application/vnd.apple.mpegurl"); return
        }
        guard !name.contains("..") else { await reply(c, 404); return }
        let file = work.appendingPathComponent(name)
        for _ in 0..<1200 {
            if let d = try? Data(contentsOf: file) { await reply(c, 200, d, "application/octet-stream"); return }
            if await Downloads.shared.directory(id) == nil { break }
            try? await Task.sleep(nanoseconds: 500_000_000)
        }
        await reply(c, 404)
    }
}

func fileSize(_ u: URL) -> Int64 { ((try? FileManager.default.attributesOfItem(atPath: u.path))?[.size] as? NSNumber)?.int64Value ?? 0 }
func readAt(_ u: URL, _ at: Int64, _ n: Int) -> Data? {
    guard let h = try? FileHandle(forReadingFrom: u) else { return nil }
    defer { try? h.close() }
    try? h.seek(toOffset: UInt64(max(0, at)))
    return try? h.read(upToCount: n)
}
