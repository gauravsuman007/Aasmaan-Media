// One download: resolve, wait for the server to prepare, transfer every part with
// Range resume, then subtitles and artwork. Playlists are saved segment by segment.
import Foundation
import CommonCrypto

struct LoginRequired: Error {}
struct Fatal: LocalizedError { var errorDescription: String?; init(_ s: String) { errorDescription = s } }
struct Mismatch: LocalizedError { var errorDescription: String? }

@MainActor struct Transfer {
    let id: String
    private var store: Downloads { Downloads.shared }
    private var http: Http { Http.shared }
    private func shown(_ t: String) -> String { store.get(id).map { AppLocks.shared.mask($0.meta.request.app, $0.meta.appName, t) } ?? t }

    func work() async {
        var failures = 0
        while !Task.isCancelled {
            guard let e = store.get(id), e.meta.state != .DONE else { return }
            do { try await run(e); return }
            catch is CancellationError { return }
            catch is LoginRequired {
                store.update(id) { $0.state = .NEEDS_LOGIN; $0.error = "Signed out of \($0.appName)" }
                store.notify("Sign in to \(e.meta.appName)", "\"\(shown(e.meta.request.title))\" resumes once you open \(e.meta.appName) again."); return
            }
            catch let x as Fatal { fail(e, x.localizedDescription); return }
            catch let x as Hls.Unsupported { fail(e, x.localizedDescription); return }
            catch {
                if Task.isCancelled { return }
                // A dropped connection is ordinary: wait and carry on from the bytes here.
                if (error as NSError).domain == NSPOSIXErrorDomain && (error as NSError).code == ENOSPC { fail(e, "The disk is full"); return }
                store.update(id) { $0.state = .QUEUED; $0.error = error.localizedDescription }
                failures += 1
                try? await Task.sleep(nanoseconds: UInt64(min(120, 15 * failures)) * 1_000_000_000)
            }
        }
    }
    private func fail(_ e: Downloads.Entry, _ why: String) {
        store.update(id) { $0.state = .ERROR; $0.error = why }
        store.notify("Download failed", "\(shown(e.meta.request.title)): \(why)")
    }

    private func resolve(_ url: String) async throws -> ResolveResponse {
        let (d, r) = try await http.data(url, ["Accept": "application/json"])
        if Http.looksLikeLogin(r) || r.statusCode == 401 { throw LoginRequired() }
        if r.statusCode == 404 || r.statusCode == 410 { throw Fatal("No longer available (\(r.statusCode))") }
        if (400..<500).contains(r.statusCode) && r.statusCode != 408 && r.statusCode != 429 {
            let msg = ((try? JSONSerialization.jsonObject(with: d)) as? [String: Any])?["message"] as? String
            throw Fatal(msg ?? "Refused (\(r.statusCode))")
        }
        guard (200..<300).contains(r.statusCode) else { throw Failure("Resolve answered \(r.statusCode)") }
        guard let out = decode(ResolveResponse.self, d) else { throw Fatal("The server's answer could not be read") }
        return out
    }

    private func run(_ entry: Downloads.Entry) async throws {
        let req = entry.meta.request
        let resolved = try await resolve(req.resolve)
        if resolved.parts.isEmpty { throw Fatal("Nothing to download") }
        try Task.checkCancellation()
        if resolved.parts.count == 1 && resolved.parts[0].label != nil { try await fromSources(entry, resolved); return }
        let dir = store.dirOf(entry)
        let hasBytes = entry.meta.parts.contains { fileSize(dir.appendingPathComponent($0.filename)) > 0 }
        let names = resolved.parts.map { Sources.clean($0.filename) }
        if hasBytes && !Sources.sameFiles(entry.meta.parts.map { ($0.filename, $0.size) }, zip(names, resolved.parts).map { ($0, $1.size) }) { store.keepAndSplit(id); return }
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        store.update(id) { m in
            m.origin = resolved.origin ?? req.metaString("source") ?? m.origin
            m.release = resolved.release ?? m.release
            m.superseded = false; m.routeNote = nil; m.error = nil
            m.state = resolved.prepare ? .PREPARING : .DOWNLOADING
            let old = m.parts
            m.parts = resolved.parts.enumerated().map { i, p in
                let o = i < old.count && old[i].filename == names[i] ? old[i] : nil
                return LocalPart(filename: names[i], size: p.size ?? o?.size, duration: p.duration ?? o?.duration, done: o?.done == true, tailStart: o?.tailStart)
            }
            m.bytesTotal = resolved.parts.reduce(0) { $0 + ($1.size ?? 0) }
        }
        if resolved.prepare { try await waitPrepared(resolved) }
        try Task.checkCancellation()
        store.update(id) { $0.state = .DOWNLOADING }

        let direct = await directLookup(req, resolved)
        var directParts = direct.parts
        func show(_ label: String, _ note: String?) { store.update(id) { $0.route = label; $0.routeNote = note } }
        if directParts != nil { show("Direct · \(direct.label ?? "")", direct.note) } else { show("Via server", direct.note) }
        await Enricher.enrich(id)

        let total = resolved.parts.reduce(0) { $0 + ($1.size ?? 0) }
        var before: Int64 = 0
        for (i, part) in resolved.parts.enumerated() {
            try Task.checkCancellation()
            let file = dir.appendingPathComponent(names[i])
            if let a = store.get(id)?.meta.parts[i], a.done, part.size == nil || fileSize(file) == part.size { before += fileSize(file); continue }
            var url = directParts?[i].0 ?? part.url, headers = directParts?[i].1 ?? part.headers
            await prepareForPlayback(url, headers, dir, names[i], i)
            var empty = 0, size: Int64 = -1
            while size < 0 {
                let had = fileSize(file)
                do { size = try await transfer(url, headers, file, store.get(id)?.meta.parts[i].size, before, total, i) }
                catch is CancellationError { throw CancellationError() }
                catch {
                    try Task.checkCancellation()
                    empty = fileSize(file) > had ? 0 : empty + 1
                    let network = error is URLError || error is Failure
                    if directParts != nil && (!network || empty >= 3) {
                        directParts = nil; url = part.url; headers = part.headers
                        show("Via server", "the direct source failed: \(error.localizedDescription)"); empty = 0; continue
                    }
                    if !network || empty >= 4 { throw error }
                    try await Task.sleep(nanoseconds: UInt64(3 * (empty + 1)) * 1_000_000_000)
                }
            }
            before += size
            store.update(id) { $0.parts[i].done = true; $0.parts[i].size = size; $0.parts[i].tailStart = nil; $0.bytesDone = before }
            try? FileManager.default.removeItem(at: file.appendingPathExtension("tail"))
        }

        var subs: [LocalSubtitle] = []
        for (i, s) in resolved.subtitles.enumerated() {
            var ext = String((s.url.split(separator: "?").first.map(String.init) ?? "").split(separator: ".").last?.prefix(4) ?? "vtt")
            if !["vtt", "srt", "ass", "ssa", "ttml"].contains(ext) { ext = "vtt" }
            let name = Sources.clean("\((names[0] as NSString).deletingPathExtension).\(s.language ?? String(i)).\(ext)")
            if let (d, r) = try? await http.data(s.url), (200..<300).contains(r.statusCode), !Http.looksLikeLogin(r), (try? d.write(to: dir.appendingPathComponent(name))) != nil {
                subs.append(LocalSubtitle(filename: name, label: s.label, language: s.language))
            }
        }
        store.update(id) { $0.state = .DONE; $0.subtitles = subs; $0.doneAt = nowMs(); $0.bytesDone = before; $0.bytesTotal = before; $0.error = nil }
        await Enricher.posterFromVideo(id)
        store.artVersion += 1
        store.notify("Downloaded", shown(req.title))
    }

    // MARK: direct addresses

    static func wantDirect() -> Bool {
        switch Prefs.shared.routeMode { case "server": return false; case "direct": return true; default: return Http.shared.isRemote }
    }
    /// The server supplies names, sizes and order; only the addresses are swapped.
    private func directLookup(_ req: DownloadRequest, _ server: ResolveResponse) async -> (parts: [(String, [String: String])]?, label: String?, note: String?) {
        if !Transfer.wantDirect() { return (nil, nil, "your Video route setting") }
        let media = req.resolve.contains("/api/native/download/media/")
        let url: String
        if media { url = req.resolve.replacingOccurrences(of: "/api/native/download/media/", with: "/api/native/play/media/") }
        else if req.resolve.contains("/api/native/download/direct?") { url = req.resolve.replacingOccurrences(of: "/api/native/download/direct?", with: "/api/native/direct-source?") }
        else { return (nil, nil, "this app offers no direct link") }
        let route: RouteOption?, reason: String?
        if media {
            guard let p = await http.json(PlayRequest.self, url) else { return (nil, nil, "the direct link lookup failed") }
            route = p.routes.first { $0.id == "direct" }; reason = p.directUnavailable
        } else {
            guard let f = await http.json(DirectLookup.self, url) else { return (nil, nil, "the direct link lookup failed") }
            route = f.route; reason = f.reason
        }
        guard let route, route.parts.count == server.parts.count else { return (nil, nil, reason ?? "no direct link for this title") }
        return (route.parts.map { ($0.url, $0.headers) }, route.label, route.note)
    }

    // MARK: bytes

    private func waitPrepared(_ resolved: ResolveResponse) async throws {
        for part in resolved.parts {
            var tries = 0
            while true {
                let (_, r) = try await http.data(part.url, method: "HEAD")
                if r.statusCode == 200 || r.statusCode == 206 { break }
                if r.statusCode != 202 { throw Failure("Prepare answered \(r.statusCode)") }
                tries += 1
                if tries > 720 { throw Fatal("The server never finished preparing the file") }
                try await Task.sleep(nanoseconds: 10_000_000_000)
            }
        }
    }
    private func range(_ url: String, _ headers: [String: String], _ start: Int64, _ count: Int64) async -> (Data, Int64)? {
        var h = headers; h["Range"] = "bytes=\(start)-\(start + count - 1)"
        // Checked from the headers first: a source ignoring Range would send the whole file.
        guard let q = try? await http.request(url, h), let (body, r) = try? await http.stream(q) else { return nil }
        defer { body.cancel() }
        guard r.statusCode == 206, !Http.looksLikeLogin(r), let total = r.value(forHTTPHeaderField: "Content-Range")?.split(separator: "/").last.flatMap({ Int64($0) }) else { return nil }
        var d = Data(); d.reserveCapacity(Int(min(count, 1 << 24)))
        do { while let piece = try await body.next() { d.append(piece) } } catch { return nil }
        return (d, total)
    }
    /// The final size and, when it sits at the end, the index: what a player needs to start early.
    private func prepareForPlayback(_ url: String, _ headers: [String: String], _ dir: URL, _ name: String, _ i: Int) async {
        guard let total = await range(url, headers, 0, 16)?.1 else { return }
        if store.get(id)?.meta.parts.indices.contains(i) == true && fileSize(dir.appendingPathComponent(name)) == 0 { store.update(id) { $0.parts[i].size = total } }
        let ext = (name as NSString).pathExtension.lowercased()
        var wanted: Range<Int64>?
        if ["mp4", "m4v", "mov"].contains(ext) { wanted = await Mp4Index.trailingMoov(total) { at, n in await range(url, headers, at, Int64(n)).map { [UInt8]($0.0) } ?? [] } }
        else if ["mkv", "webm"].contains(ext) && total > Mp4Index.mkvTail * 2 { wanted = (total - Mp4Index.mkvTail)..<total }
        guard let w = wanted else { return }
        let tail = dir.appendingPathComponent(name).appendingPathExtension("tail")
        if fileSize(tail) != Int64(w.count) {
            guard let got = await range(url, headers, w.lowerBound, Int64(w.count)), got.0.count == w.count else { return }
            try? got.0.write(to: tail)
        }
        store.update(id) { if $0.parts.indices.contains(i) { $0.parts[i].tailStart = w.lowerBound } }
    }

    /// Range-resumed transfer into the file. Returns the final size.
    private func transfer(_ url: String, _ headers: [String: String], _ file: URL, _ knownSize: Int64?, _ before: Int64, _ total: Int64, _ i: Int) async throws -> Int64 {
        let have = fileSize(file)
        var h = headers; h["Accept-Encoding"] = "identity"
        if have > 0 { h["Range"] = "bytes=\(have)-" }
        let (body, r) = try await http.stream(try await http.request(url, h))
        defer { body.cancel() }
        if Http.looksLikeLogin(r) || r.statusCode == 401 { if http.isMux(r.url) { throw LoginRequired() }; throw Fatal("The source answered with a web page") }
        if r.statusCode == 416 && have > 0 { return have }
        if r.statusCode == 404 || r.statusCode == 410 { throw Fatal("The file is gone (\(r.statusCode))") }
        guard (200..<300).contains(r.statusCode) else { throw Failure("Server answered \(r.statusCode)") }
        let resumed = r.statusCode == 206 && have > 0
        let start = resumed ? have : 0
        let expected = r.expectedContentLength >= 0 ? start + r.expectedContentLength : -1
        if expected > 0 {
            // Never append to, or truncate, a file whose size this source does not match.
            if have > 0, let k = knownSize, k > 0, expected != k { throw Fatal("This source has a different file (\(expected) bytes, expected \(k))") }
            store.update(id) { if $0.parts.indices.contains(i) { $0.parts[i].size = expected } }
        }
        if !FileManager.default.fileExists(atPath: file.path) { FileManager.default.createFile(atPath: file.path, contents: nil) }
        let out = try FileHandle(forWritingTo: file)
        defer { try? out.close() }
        if resumed { try out.seekToEnd() } else { try out.truncate(atOffset: 0) }
        var written = start, buffer = Data(), tickAt = Date(), tickBytes = start, rate: Int64 = 0, first = !resumed
        buffer.reserveCapacity(1 << 19)
        func flush() throws {
            if first && !buffer.isEmpty { first = false; if buffer.starts(with: Data("#EXTM3U".utf8)) { throw Fatal("Source is a streaming playlist; the server has to prepare it first") } }
            try out.write(contentsOf: buffer); written += Int64(buffer.count); buffer.removeAll(keepingCapacity: true)
            let dt = Date().timeIntervalSince(tickAt)
            if dt > 1 {
                let instant = Int64(Double(written - tickBytes) / dt)
                rate = rate == 0 ? instant : (rate * 2 + instant) / 3
                tickBytes = written; tickAt = Date()
                store.live[id] = Live(done: before + written, total: total > 0 ? total : max(0, before + expected), rate: rate)
            }
        }
        do {
            while let piece = try await body.next() {
                buffer.append(piece)
                if buffer.count >= 1 << 19 { try Task.checkCancellation(); try flush() }
            }
        } catch { try? flush(); throw error }
        try flush()
        if expected > 0 && written != expected { throw Failure("Connection ended early (\(written) of \(expected) bytes)") }
        return written
    }

    // MARK: one file, several places it could come from

    private struct Way { var url: String; var headers: [String: String]; var route: String; var playlist: Bool? }

    private func waysFor(_ s: ResolvedPart, _ notes: inout [String]) async -> [Way] {
        let server = Way(url: s.url, headers: s.headers, route: "Via server", playlist: nil)
        var direct: Way?
        if Prefs.shared.routeMode == "server" {}
        else if let web = WebLink.parse(http.absolute(s.url)) {
            let found = await ScraperRuntime.shared.lookup(web, duration: nil)
            if let route = found.route, let p = route.parts.first { direct = Way(url: p.url, headers: p.headers, route: "Direct · \(route.label)", playlist: p.mime?.contains("mpegurl")) }
            else if let why = found.reason { notes.append(why) }
        } else if let d = s.direct, d.preferred || Transfer.wantDirect() {
            direct = Way(url: d.url, headers: d.headers, route: "Direct · \(d.label ?? s.label ?? "")", playlist: nil)
        }
        return [direct, server].compactMap { $0 }
    }
    private func looksLikePlaylist(_ w: Way) async throws -> Bool {
        if w.playlist == true { return true }
        var h = w.headers; h["Range"] = "bytes=0-15"
        let (body, r) = try await http.stream(try await http.request(w.url, h))
        defer { body.cancel() }
        if http.isMux(r.url) && (r.statusCode == 401 || Http.looksLikeLogin(r)) { throw LoginRequired() }
        guard (200..<300).contains(r.statusCode) else { throw Failure("the source answered \(r.statusCode)") }
        var head = Data()
        while head.count < 16, let piece = try await body.next() { head.append(piece) }
        let type = (r.value(forHTTPHeaderField: "Content-Type") ?? "").lowercased()
        if type.hasPrefix("text/html") { throw Failure("the source answered with a web page") }
        return type.contains("mpegurl") || Hls.isPlaylist(String(decoding: head.prefix(16), as: UTF8.self))
    }

    private func fromSources(_ entry: Downloads.Entry, _ resolved: ResolveResponse) async throws {
        let dir = store.dirOf(entry), fm = FileManager.default
        try fm.createDirectory(at: dir, withIntermediateDirectories: true)
        let kept = entry.meta.parts.first.map { fileSize(dir.appendingPathComponent($0.filename)) > 0 || HlsDownload(dir: dir, name: $0.filename).started } ?? false
        // With bytes here, only the source they came from may add to them.
        let pinned = kept ? entry.meta.pinned : nil
        var notes: [String] = [], last: Error = Failure("no source answered")
        await Enricher.enrich(id)
        for source in pinned.map({ [$0] }) ?? (resolved.parts + resolved.alternates) {
            let name = pinned != nil ? entry.meta.parts[0].filename : Sources.clean(source.filename)
            let hls = HlsDownload(dir: dir, name: name)
            for way in await waysFor(source, &notes) {
                try Task.checkCancellation()
                do {
                    var playlist = hls.started
                    if !playlist { playlist = try await looksLikePlaylist(way) }
                    store.update(id) { m in
                        let old = m.parts.first?.filename == name ? m.parts.first : nil
                        m.state = .DOWNLOADING; m.error = nil; m.pinned = source; m.origin = source.label; m.release = source.release ?? m.release
                        m.route = way.route; m.routeNote = way.route == "Via server" ? notes.last : nil
                        m.parts = [old ?? LocalPart(filename: name)]
                    }
                    if playlist { try await savePlaylist(entry, dir, name, hls, way) } else { try await saveFile(entry, dir, name, way) }
                    return
                } catch is CancellationError { throw CancellationError() }
                catch let x as LoginRequired { throw x }
                catch let x as Mismatch { last = Fatal(x.localizedDescription); notes.append(x.localizedDescription) }
                catch { try Task.checkCancellation(); last = error; notes.append("\(source.label ?? "source"): \(error.localizedDescription)") }
            }
            if hls.started || fileSize(dir.appendingPathComponent(name)) > 0 { break }
            hls.cleanUp()
            try? fm.removeItem(at: dir.appendingPathComponent(name))
        }
        throw last
    }

    private func saveFile(_ entry: Downloads.Entry, _ dir: URL, _ name: String, _ way: Way) async throws {
        await prepareForPlayback(way.url, way.headers, dir, name, 0)
        let expected = store.get(id)?.meta.parts.first?.size
        let file = dir.appendingPathComponent(name)
        let size = try await transfer(way.url, way.headers, file, expected, 0, expected ?? 0, 0)
        await finish(entry, name, size, nil)
        try? FileManager.default.removeItem(at: file.appendingPathExtension("tail"))
    }

    private func savePlaylist(_ entry: Downloads.Entry, _ dir: URL, _ name: String, _ hls: HlsDownload, _ way: Way) async throws {
        var recorded = Date.distantPast
        let joined = try await hls.run(way.url, way.headers, playable: { seconds in
            store.update(id) { m in for i in m.parts.indices { m.parts[i].segmented = true; m.parts[i].duration = seconds } }
        }, progress: { done, expected, rate in
            store.live[id] = Live(done: done, total: expected, rate: rate)
            if Date().timeIntervalSince(recorded) > 5 { recorded = Date(); store.update(id) { $0.bytesDone = done; $0.bytesTotal = expected } }
        })
        // Copied into an MP4 (joined pieces cannot be sought). If that fails the joined file is kept.
        let temporary = FileManager.default.temporaryDirectory.appendingPathComponent("remux-\(id).mp4")
        try? FileManager.default.removeItem(at: temporary)
        let remux = Engine.lib?.remux
        let from = joined.file.path, to = temporary.path
        let rc: Int32 = await Task.detached { remux?(from, to) ?? -1 }.value
        var finalName = name
        if rc == 0 && fileSize(temporary) > 0 {
            finalName = (name as NSString).deletingPathExtension + ".mp4"
            try? FileManager.default.removeItem(at: dir.appendingPathComponent(finalName))
            try FileManager.default.moveItem(at: temporary, to: dir.appendingPathComponent(finalName))
            if finalName != name { try? FileManager.default.removeItem(at: dir.appendingPathComponent(name)) }
        } else {
            logLine("remux failed: \(rc)")
            finalName = (name as NSString).deletingPathExtension + (joined.fragmented ? ".m4v" : ".ts")
            try? FileManager.default.removeItem(at: dir.appendingPathComponent(finalName))
            try FileManager.default.copyItem(at: joined.file, to: dir.appendingPathComponent(finalName))
        }
        try? FileManager.default.removeItem(at: joined.file)
        await finish(entry, finalName, fileSize(dir.appendingPathComponent(finalName)), joined.seconds)
        store.discardJoined(id)
    }

    private func finish(_ entry: Downloads.Entry, _ name: String, _ size: Int64, _ seconds: Double?) async {
        store.update(id) { m in
            let old = m.parts.first
            m.state = .DONE; m.error = nil; m.doneAt = nowMs(); m.pinned = nil
            m.parts = [LocalPart(filename: name, size: size, duration: seconds ?? old?.duration, done: true, segmented: old?.segmented == true)]
            m.bytesDone = size; m.bytesTotal = size
        }
        await Enricher.posterFromVideo(id)
        store.artVersion += 1
        store.notify("Downloaded", shown(entry.meta.request.title))
    }
}

/// Saves a finished (VOD) playlist: segments into `<name>.hls/`, then joined.
@MainActor struct HlsDownload {
    let dir: URL, name: String
    var work: URL { dir.appendingPathComponent(name + ".hls") }
    var started: Bool { FileManager.default.fileExists(atPath: work.appendingPathComponent("index.m3u8").path) }
    func cleanUp() { try? FileManager.default.removeItem(at: work) }
    nonisolated static func workName(_ dir: URL, _ id: String) -> String {
        ((try? FileManager.default.contentsOfDirectory(atPath: dir.path)) ?? []).first { $0.hasSuffix(".hls") } ?? "none.hls"
    }
    static func discard(_ dir: URL) {
        for n in (try? FileManager.default.contentsOfDirectory(atPath: dir.path)) ?? [] where n.hasSuffix(".hls") { try? FileManager.default.removeItem(at: dir.appendingPathComponent(n)) }
    }
    struct Joined { var file: URL; var fragmented: Bool; var seconds: Double }

    private func get(_ url: String, _ headers: [String: String]) async throws -> (Data, URL) {
        var last: Error = Failure("failed")
        for attempt in 0..<4 {
            try Task.checkCancellation()
            do {
                let (d, r) = try await Http.shared.data(url, headers)
                if Http.shared.isMux(r.url) && (r.statusCode == 401 || Http.looksLikeLogin(r)) { throw LoginRequired() }
                guard (200..<300).contains(r.statusCode) else { throw Failure("the source answered \(r.statusCode)") }
                return (d, r.url ?? URL(string: url)!)
            } catch let x as LoginRequired { throw x }
            catch { last = error; try await Task.sleep(nanoseconds: UInt64(attempt + 1) * 1_500_000_000) }
        }
        throw last
    }
    private func decrypt(_ d: Data, _ key: Data, _ iv: [UInt8]) throws -> Data {
        var out = Data(count: d.count + 16), moved = 0
        let size = out.count
        let rc = out.withUnsafeMutableBytes { o in d.withUnsafeBytes { i in key.withUnsafeBytes { k in
            CCCrypt(CCOperation(kCCDecrypt), CCAlgorithm(kCCAlgorithmAES), CCOptions(kCCOptionPKCS7Padding), k.baseAddress, 16, iv, i.baseAddress, d.count, o.baseAddress, size, &moved)
        } } }
        guard rc == kCCSuccess else { throw Failure("a segment could not be decrypted") }
        return out.prefix(moved)
    }

    func run(_ url: String, _ headers: [String: String], playable: (Double) -> Void, progress: (Int64, Int64, Int64) -> Void) async throws -> Joined {
        var (data, at) = try await get(url, headers)
        var text = String(decoding: data, as: UTF8.self)
        if Hls.isMaster(text) {
            let v = try Hls.best(text, at.absoluteString)
            (data, at) = try await get(v.url, headers)
            text = String(decoding: data, as: UTF8.self)
        }
        let media = try Hls.media(text, at.absoluteString)
        let fm = FileManager.default
        // A different playlist's pieces are never mixed with these.
        let mark = "\(media.segments.count) \(Int(media.seconds))"
        let markFile = work.appendingPathComponent("mark")
        if started, let old = try? String(contentsOf: markFile, encoding: .utf8), old != mark { throw Mismatch(errorDescription: "the source now serves a different version") }
        try fm.createDirectory(at: work, withIntermediateDirectories: true)
        try mark.write(to: markFile, atomically: true, encoding: .utf8)
        var index = "#EXTM3U\n#EXT-X-VERSION:7\n#EXT-X-PLAYLIST-TYPE:VOD\n#EXT-X-TARGETDURATION:\(Int((media.segments.map { $0.seconds }.max() ?? 10).rounded(.up)))\n"
        if media.initURL != nil { index += "#EXT-X-MAP:URI=\"init\"\n" }
        for (i, s) in media.segments.enumerated() { index += (s.jump ? "#EXT-X-DISCONTINUITY\n" : "") + "#EXTINF:\(s.seconds),\n\(i)\n" }
        try (index + "#EXT-X-ENDLIST\n").write(to: work.appendingPathComponent("index.m3u8"), atomically: true, encoding: .utf8)
        if let i = media.initURL, !fm.fileExists(atPath: work.appendingPathComponent("init").path) { try await get(i, headers).0.write(to: work.appendingPathComponent("init"), options: .atomic) }

        var keys: [String: Data] = [:], done: Int64 = 0, since = Date(), recent: Int64 = 0, rate: Int64 = 0, announced = false
        for (i, s) in media.segments.enumerated() {
            try Task.checkCancellation()
            let file = work.appendingPathComponent(String(i))
            if !fm.fileExists(atPath: file.path) {
                var d = try await get(s.url, headers).0
                if let k = s.key {
                    var key = keys[k.url]
                    if key == nil { key = try await get(k.url, headers).0; keys[k.url] = key }
                    d = try decrypt(d, key!, Hls.ivFor(s))
                }
                let skip = media.initURL == nil ? Hls.transportStart([UInt8](d.prefix(9000))) : 0
                try d.dropFirst(skip).write(to: file, options: .atomic)
                recent += Int64(d.count)
            }
            done += fileSize(file)
            let dt = Date().timeIntervalSince(since)
            if dt > 1 { rate = Int64(Double(recent) / dt); recent = 0; since = Date() }
            progress(done, done / Int64(i + 1) * Int64(media.segments.count), rate)
            if !announced && i >= min(2, media.segments.count - 1) { announced = true; playable(media.seconds) }
        }
        let joined = dir.appendingPathComponent(name + ".joined")
        fm.createFile(atPath: joined.path, contents: nil)
        let out = try FileHandle(forWritingTo: joined)
        defer { try? out.close() }
        if media.initURL != nil { try out.write(contentsOf: try Data(contentsOf: work.appendingPathComponent("init"))) }
        for i in media.segments.indices { try out.write(contentsOf: try Data(contentsOf: work.appendingPathComponent(String(i)))) }
        return Joined(file: joined, fragmented: media.initURL != nil, seconds: media.seconds)
    }
}
