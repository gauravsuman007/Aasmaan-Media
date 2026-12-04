// The screen lock on an app's downloads: the app's own code, checked offline.
// A screen lock only; the files are not encrypted.
import Foundation
import CommonCrypto

struct RemoteLock: Codable { var appLock: Bool?; var enabled: Bool?; var timeoutMinutes: Int?; var verifier: String? }
struct LockRecord: Codable, Equatable { var enabled: Bool; var timeoutMinutes: Int; var verifier: String; var lastActive: Int64 = 0; var failed = 0; var blockedUntil: Int64 = 0 }

enum LockRules {
    static func isLocked(_ r: LockRecord?, _ now: Int64) -> Bool { guard let r, r.enabled else { return false }; return now - r.lastActive >= Int64(max(1, r.timeoutMinutes)) * 60_000 }
    static func touched(_ r: LockRecord, _ now: Int64) -> LockRecord { var n = r; if !isLocked(r, now) { n.lastActive = now }; return n }
    static func matches(_ pin: String, _ verifier: String) -> Bool {
        let p = verifier.split(separator: ":", maxSplits: 1).map(String.init)
        guard p.count == 2, !p[0].isEmpty, !p[1].isEmpty else { return false }
        return Scrypt.derive(Array(pin.utf8), Array(p[0].utf8)).map { String(format: "%02x", $0) }.joined() == p[1].lowercased()
    }
    static func attempt(_ r: LockRecord, _ pin: String, _ now: Int64) -> (LockRecord, String?) {
        if r.failed >= 5 && now < r.blockedUntil { return (r, "Too many attempts. Try again in \((r.blockedUntil - now + 999) / 1000)s.") }
        var n = r
        if matches(pin, r.verifier) { n.lastActive = now; n.failed = 0; n.blockedUntil = 0; return (n, nil) }
        n.failed = now < r.blockedUntil ? r.failed + 1 : 1; n.blockedUntil = now + 30_000
        return (n, "Incorrect PIN")
    }
    static func merged(_ old: LockRecord?, _ remote: RemoteLock) -> LockRecord? {
        guard remote.enabled == true, let v = remote.verifier, !v.isEmpty else { return nil }
        if var same = old, same.verifier == v { same.enabled = true; same.timeoutMinutes = remote.timeoutMinutes ?? 10; return same }
        return LockRecord(enabled: true, timeoutMinutes: remote.timeoutMinutes ?? 10, verifier: v)
    }
}

/// scrypt with Node's default cost (N=16384, r=8, p=1).
enum Scrypt {
    static func derive(_ password: [UInt8], _ salt: [UInt8], length: Int = 32, n: Int = 16384, r: Int = 8, p: Int = 1) -> [UInt8] {
        func pbkdf2(_ salt: [UInt8], _ len: Int) -> [UInt8] {
            var out = [UInt8](repeating: 0, count: len)
            password.withUnsafeBufferPointer { pw in
                _ = CCKeyDerivationPBKDF(CCPBKDFAlgorithm(kCCPBKDF2), pw.baseAddress.map { UnsafeRawPointer($0).assumingMemoryBound(to: CChar.self) }, password.count, salt, salt.count, CCPseudoRandomAlgorithm(kCCPRFHmacAlgSHA256), 1, &out, len)
            }
            return out
        }
        let block = 128 * r, words = 32 * r
        var b = pbkdf2(salt, p * block)
        func mix(_ x: inout [UInt32]) {
            var y = [UInt32](repeating: 0, count: words)
            var t = Array(x[(2 * r - 1) * 16..<2 * r * 16])
            for i in 0..<2 * r {
                for k in 0..<16 { t[k] ^= x[i * 16 + k] }
                var z = t
                func q(_ a: Int, _ b: Int, _ c: Int, _ d: Int) {
                    func rot(_ v: UInt32, _ s: UInt32) -> UInt32 { v << s | v >> (32 - s) }
                    z[b] ^= rot(z[a] &+ z[d], 7); z[c] ^= rot(z[b] &+ z[a], 9); z[d] ^= rot(z[c] &+ z[b], 13); z[a] ^= rot(z[d] &+ z[c], 18)
                }
                for _ in 0..<4 { q(0, 4, 8, 12); q(5, 9, 13, 1); q(10, 14, 2, 6); q(15, 3, 7, 11); q(0, 1, 2, 3); q(5, 6, 7, 4); q(10, 11, 8, 9); q(15, 12, 13, 14) }
                for k in 0..<16 { t[k] = t[k] &+ z[k] }
                let at = (i / 2 + (i % 2) * r) * 16
                for k in 0..<16 { y[at + k] = t[k] }
            }
            x = y
        }
        for i in 0..<p {
            var x = (0..<words).map { k -> UInt32 in let a = i * block + k * 4; return (0..<4).reduce(0) { $0 | UInt32(b[a + $1]) << (8 * $1) } }
            var v: [[UInt32]] = []; v.reserveCapacity(n)
            for _ in 0..<n { v.append(x); mix(&x) }
            for _ in 0..<n { let pick = v[Int(x[(2 * r - 1) * 16]) & (n - 1)]; for k in 0..<words { x[k] ^= pick[k] }; mix(&x) }
            for k in 0..<words { for s in 0..<4 { b[i * block + k * 4 + s] = UInt8(truncatingIfNeeded: x[k] >> (8 * s)) } }
        }
        return pbkdf2(b, length)
    }
}

@MainActor final class AppLocks: ObservableObject {
    static let shared = AppLocks()
    @Published var version = 0
    private func get(_ s: String) -> LockRecord? { Prefs.shared.blob("lock.\(s)").flatMap { decode(LockRecord.self, Data($0.utf8)) } }
    private func put(_ s: String, _ r: LockRecord?) { Prefs.shared.setBlob("lock.\(s)", r.map(encodeString)) }
    func isLocked(_ s: String) -> Bool { LockRules.isLocked(get(s), nowMs()) }
    func touch(_ s: String) {
        guard let r = get(s), nowMs() - r.lastActive >= 3000 else { return }
        let n = LockRules.touched(r, nowMs()); if n != r { put(s, n) }
    }
    func unlock(_ s: String, _ pin: String) async -> String? {
        guard let r = get(s) else { return nil }
        let now = nowMs()
        let (next, error) = await Task.detached { LockRules.attempt(r, pin, now) }.value
        put(s, next); version += 1
        return error
    }
    func mask(_ s: String, _ appName: String, _ title: String) -> String { isLocked(s) ? "A \(appName) download" : title }
    /// Anything but a clear answer leaves what is kept as it is.
    func refresh(_ slugs: Set<String>) async {
        for s in slugs {
            guard let r = try? await Http.shared.request("/app/\(s)/api/lock/offline", ["Accept": "application/json"]),
                  let (d, resp) = try? await Http.shared.session.data(for: r, delegate: NoRedirect()), let h = resp as? HTTPURLResponse,
                  h.statusCode == 200, !Http.looksLikeLogin(h), let remote = decode(RemoteLock.self, d), remote.appLock == true else { continue }
            put(s, LockRules.merged(get(s), remote))
        }
        version += 1
    }
}
