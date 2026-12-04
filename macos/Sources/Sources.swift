// Pure rules shared with the Android app: which downloads belong together, and
// reading playlists and MP4 boxes.
import Foundation

enum Sources {
    static func routeText(_ r: String) -> String { r.range(of: "torbox|tb-cdn", options: [.regularExpression, .caseInsensitive]) != nil ? "TorBox" : r }
    static func barePath(_ page: String) -> String {
        let p = page.replacingOccurrences(of: "^/app/[\\w-]+", with: "", options: .regularExpression).replacingOccurrences(of: "^/s/[^/]+", with: "", options: .regularExpression)
        return String(p.split(separator: "?", maxSplits: 1, omittingEmptySubsequences: false).first ?? "")
    }
    static func titlePage(_ page: String?) -> String? {
        guard let p = page.map(barePath), p.hasPrefix("/details/") || p.hasPrefix("/detail/") else { return nil }
        return p
    }
    static func fraction(_ complete: Bool, _ done: Int64, _ total: Int64) -> Double { complete ? 1 : total > 0 ? max(0, min(0.99, Double(done) / Double(total))) : 0 }
    enum Phase { case done, active, queued, paused, failed }
    struct Status { var fraction: Double; var complete: Bool; var label: String }
    static func status(_ files: [(Phase, Double)]) -> Status {
        if !files.isEmpty && files.allSatisfy({ $0.0 == .done }) { return Status(fraction: 1, complete: true, label: "On this device") }
        let overall = files.isEmpty ? 0 : files.reduce(0) { $0 + $1.1 } / Double(files.count)
        let pct = "\(Int(overall * 100))%"
        let open = files.map { $0.0 }.filter { $0 != .done }
        let label = open.contains(.active) ? pct : open.contains(.queued) ? (overall > 0 ? pct : "Queued") : open.contains(.paused) ? "Paused · \(pct)" : open.contains(.failed) ? "Failed · \(pct)" : pct
        return Status(fraction: overall, complete: false, label: label)
    }
    /// One title when two share a mark, directly or through a third. Order kept.
    static func group<T>(_ items: [T], _ marks: (T) -> Set<String>) -> [[T]] {
        var parent = Array(items.indices)
        func find(_ i: Int) -> Int { if parent[i] != i { parent[i] = find(parent[i]) }; return parent[i] }
        var owner: [String: Int] = [:]
        for (i, item) in items.enumerated() { for m in marks(item) { if let o = owner[m] { parent[find(i)] = find(o) } else { owner[m] = i } } }
        var order: [Int] = [], groups: [Int: [T]] = [:]
        for i in items.indices { let r = find(i); if groups[r] == nil { order.append(r) }; groups[r, default: []].append(items[i]) }
        return order.map { groups[$0]! }
    }
    static func sameFiles(_ have: [(String, Int64?)], _ offered: [(String, Int64?)]) -> Bool {
        have.count == offered.count && zip(have, offered).allSatisfy { a, b in a.0 == b.0 && (a.1 == nil || b.1 == nil || a.1 == b.1) }
    }
    static func quality(_ text: String) -> String? {
        text.range(of: "(?<![a-z0-9])(2160p|1440p|1080p|1080i|720p|576p|480p|4k)(?![a-z0-9])", options: [.regularExpression, .caseInsensitive]).map { text[$0].lowercased() }
    }
    static func clean(_ name: String) -> String {
        var s = name.replacingOccurrences(of: "[\\\\/:*?\"<>|\\x00-\\x1f]", with: " ", options: .regularExpression)
            .replacingOccurrences(of: "\\s+", with: " ", options: .regularExpression).trimmingCharacters(in: .whitespaces)
        while s.hasSuffix(".") { s.removeLast() }
        while s.utf8.count > 200 || s.count > 120 { s.removeLast() }
        // Never a way out of the folder.
        return s.isEmpty || s == "." || s == ".." ? "Untitled" : s
    }
}

enum Mp4Index {
    static let maxTail: Int64 = 96 << 20, mkvTail: Int64 = 8 << 20
    private static func u32(_ b: [UInt8], _ at: Int) -> Int64 { (0..<4).reduce(0) { $0 << 8 | Int64(b[at + $1]) } }
    /// The `moov` box's range when it comes after the media data.
    static func trailingMoov(_ size: Int64, _ read: (Int64, Int) async -> [UInt8]) async -> Range<Int64>? {
        var offset: Int64 = 0, mediaSeen = false
        for _ in 0..<64 {
            if offset + 8 > size { return nil }
            let h = await read(offset, 16)
            if h.count < 8 { return nil }
            var len = u32(h, 0)
            let type = String(decoding: h[4..<8], as: UTF8.self)
            if len == 1 { if h.count < 16 { return nil }; let hi = u32(h, 8); if hi > 0xFFFF { return nil }; len = hi << 32 | u32(h, 12) }
            else if len == 0 { len = size - offset }
            if len < 8 || offset + len > size { return nil }
            if type == "moov" { return mediaSeen && len <= maxTail ? offset..<offset + len : nil }
            if type == "mdat" { mediaSeen = true }
            offset += len
        }
        return nil
    }
}

enum Hls {
    struct Unsupported: LocalizedError { var errorDescription: String?; init(_ s: String) { errorDescription = s } }
    struct Variant { var url: String; var bandwidth: Int; var height: Int }
    struct Key { var url: String; var iv: [UInt8]? }
    struct Segment { var url: String; var seconds: Double; var key: Key?; var sequence: UInt64; var jump = false }
    struct Media { var initURL: String?; var segments: [Segment]; var seconds: Double { segments.reduce(0) { $0 + $1.seconds } } }

    static func isPlaylist(_ head: String) -> Bool { head.trimmingCharacters(in: CharacterSet(charactersIn: "\u{feff} \r\n")).hasPrefix("#EXTM3U") }
    static func isMaster(_ t: String) -> Bool { t.contains("#EXT-X-STREAM-INF") }
    private static func attributes(_ line: String) -> [String: String] {
        let body = String(line.drop { $0 != ":" }.dropFirst())
        let re = try! NSRegularExpression(pattern: "([A-Z0-9-]+)=(\"[^\"]*\"|[^,]*)")
        var out: [String: String] = [:]
        for m in re.matches(in: body, range: NSRange(body.startIndex..., in: body)) {
            out[String(body[Range(m.range(at: 1), in: body)!])] = body[Range(m.range(at: 2), in: body)!].trimmingCharacters(in: CharacterSet(charactersIn: "\""))
        }
        return out
    }
    private static func lines(_ t: String) -> [String] { t.components(separatedBy: "\n").map { $0.trimmingCharacters(in: .whitespacesAndNewlines) } }
    private static func join(_ base: URL, _ ref: String) throws -> String {
        guard let u = URL(string: ref, relativeTo: base)?.absoluteURL, u.scheme == "http" || u.scheme == "https" else { throw Unsupported("the playlist has an unreadable address") }
        return u.absoluteString
    }
    /// The best picture up to 1080p; above that only when nothing smaller is offered.
    static func best(_ text: String, _ url: String) throws -> Variant {
        guard let base = URL(string: url) else { throw Unsupported("not a web playlist") }
        let l = lines(text)
        let separate = Set(l.filter { $0.hasPrefix("#EXT-X-MEDIA:") }.map(attributes).filter { $0["TYPE"] == "AUDIO" && $0["URI"] != nil }.compactMap { $0["GROUP-ID"] })
        var all: [Variant] = []
        for (i, line) in l.enumerated() where line.hasPrefix("#EXT-X-STREAM-INF") {
            let a = attributes(line)
            guard let ref = l.dropFirst(i + 1).first(where: { !$0.isEmpty && !$0.hasPrefix("#") }) else { continue }
            if let g = a["AUDIO"], separate.contains(g) { continue }
            all.append(Variant(url: try join(base, ref), bandwidth: a["BANDWIDTH"].flatMap { Int($0) } ?? 0, height: a["RESOLUTION"].flatMap { Int($0.split(separator: "x").last ?? "") } ?? 0))
        }
        if all.isEmpty { throw Unsupported(separate.isEmpty ? "the playlist lists no video" : "this source keeps its sound apart, which cannot be saved yet") }
        let order: (Variant, Variant) -> Bool = { ($0.height, $0.bandwidth) < ($1.height, $1.bandwidth) }
        return all.filter { $0.height <= 1088 }.max(by: order) ?? all.min(by: order)!
    }
    static func media(_ text: String, _ url: String) throws -> Media {
        guard let base = URL(string: url) else { throw Unsupported("not a web playlist") }
        if !text.contains("#EXT-X-ENDLIST") { throw Unsupported("this is a live stream") }
        var sequence: UInt64 = 0, seconds = 0.0, key: Key?, initURL: String?, jump = false, segments: [Segment] = []
        for line in lines(text) {
            let after = String(line.drop { $0 != ":" }.dropFirst())
            if line.hasPrefix("#EXT-X-MEDIA-SEQUENCE:") { sequence = UInt64(after) ?? 0 }
            else if line.hasPrefix("#EXTINF:") { seconds = Double(after.split(separator: ",").first ?? "") ?? 0 }
            else if line == "#EXT-X-DISCONTINUITY" { jump = true }
            else if line.hasPrefix("#EXT-X-BYTERANGE") { throw Unsupported("this playlist format cannot be saved yet") }
            else if line.hasPrefix("#EXT-X-KEY:") {
                let a = attributes(line)
                switch a["METHOD"] {
                case "NONE": key = nil
                case "AES-128": guard let u = a["URI"] else { throw Unsupported("the playlist's key has no address") }; key = Key(url: try join(base, u), iv: a["IV"].map(hex))
                default: throw Unsupported("this source is copy-protected")
                }
            } else if line.hasPrefix("#EXT-X-MAP:") {
                let a = attributes(line)
                if a["BYTERANGE"] != nil || key != nil { throw Unsupported("this playlist format cannot be saved yet") }
                guard let u = a["URI"] else { throw Unsupported("the playlist's header has no address") }
                let next = try join(base, u)
                if let i = initURL, i != next { throw Unsupported("this playlist changes format part-way") }
                initURL = next
            } else if !line.isEmpty && !line.hasPrefix("#") {
                segments.append(Segment(url: try join(base, line), seconds: seconds, key: key, sequence: sequence, jump: jump))
                sequence += 1; jump = false; seconds = 0
            }
        }
        if segments.isEmpty { throw Unsupported("the playlist is empty") }
        return Media(initURL: initURL, segments: segments)
    }
    private static func hex(_ v: String) -> [UInt8] {
        var d = v.lowercased().hasPrefix("0x") ? String(v.dropFirst(2)) : v
        d = String(String(repeating: "0", count: max(0, 32 - d.count)) + d)
        let c = Array(d)
        return (0..<16).map { UInt8(String(c[$0 * 2...$0 * 2 + 1]), radix: 16) ?? 0 }
    }
    static func ivFor(_ s: Segment) -> [UInt8] { s.key?.iv ?? (0..<16).map { $0 < 8 ? 0 : UInt8(truncatingIfNeeded: s.sequence >> UInt64((15 - $0) * 8)) } }
    /// Some hosts put a picture's header in front of TS segments. Where the video really starts.
    static func transportStart(_ b: [UInt8]) -> Int {
        func sync(_ at: Int) -> Bool { (0...2).allSatisfy { at + $0 * 188 < b.count && b[at + $0 * 188] == 0x47 } }
        if sync(0) { return 0 }
        if b.count > 8 && ["ftyp", "styp", "moof", "sidx", "moov", "emsg", "prft"].contains(String(decoding: b[4..<8], as: UTF8.self)) { return 0 }
        return (1..<max(1, min(b.count, 8192))).first(where: sync) ?? 0
    }
}
