// libmpv, loaded at run time so a newer engine can replace it without a new app.
import Foundation

struct MpvEvent { var event_id: Int32; var error: Int32; var reply: UInt64; var data: UnsafeMutableRawPointer? }
struct MpvEndFile { var reason: Int32; var error: Int32 }
struct MpvLog { var prefix: UnsafePointer<CChar>?; var level: UnsafePointer<CChar>?; var text: UnsafePointer<CChar>? }

struct EngineLib {
    let version: String, path: String
    let create: @convention(c) () -> OpaquePointer?
    let initialize: @convention(c) (OpaquePointer) -> Int32
    let destroy: @convention(c) (OpaquePointer) -> Void
    let setOption: @convention(c) (OpaquePointer, UnsafePointer<CChar>, UnsafePointer<CChar>) -> Int32
    let setProperty: @convention(c) (OpaquePointer, UnsafePointer<CChar>, UnsafePointer<CChar>) -> Int32
    let getProperty: @convention(c) (OpaquePointer, UnsafePointer<CChar>) -> UnsafeMutablePointer<CChar>?
    let free: @convention(c) (UnsafeMutableRawPointer?) -> Void
    let command: @convention(c) (OpaquePointer, UnsafeMutablePointer<UnsafePointer<CChar>?>) -> Int32
    let waitEvent: @convention(c) (OpaquePointer, Double) -> UnsafeMutableRawPointer
    let wakeup: @convention(c) (OpaquePointer) -> Void
    let errorString: @convention(c) (Int32) -> UnsafePointer<CChar>
    let logMessages: @convention(c) (OpaquePointer, UnsafePointer<CChar>) -> Int32
    let remux: @convention(c) (UnsafePointer<CChar>, UnsafePointer<CChar>) -> Int32

    let frame: @convention(c) (UnsafePointer<CChar>, Double, Int32, UnsafePointer<CChar>) -> Int32

    static let abi: Int32 = 1

    static func load(_ path: String, version: String) throws -> EngineLib {
        guard let h = dlopen(path, RTLD_NOW | RTLD_LOCAL) else { throw Failure(String(cString: dlerror())) }
        func f<T>(_ n: String, _ t: T.Type) throws -> T {
            guard let p = dlsym(h, n) else { throw Failure("the engine has no \(n)") }
            return unsafeBitCast(p, to: t)
        }
        let abiFn = try f("aasmaan_engine_abi", (@convention(c) () -> Int32).self)
        guard abiFn() == abi else { throw Failure("this engine needs a different app version") }
        return EngineLib(version: version, path: path,
            create: try f("mpv_create", (@convention(c) () -> OpaquePointer?).self),
            initialize: try f("mpv_initialize", (@convention(c) (OpaquePointer) -> Int32).self),
            destroy: try f("mpv_terminate_destroy", (@convention(c) (OpaquePointer) -> Void).self),
            setOption: try f("mpv_set_option_string", (@convention(c) (OpaquePointer, UnsafePointer<CChar>, UnsafePointer<CChar>) -> Int32).self),
            setProperty: try f("mpv_set_property_string", (@convention(c) (OpaquePointer, UnsafePointer<CChar>, UnsafePointer<CChar>) -> Int32).self),
            getProperty: try f("mpv_get_property_string", (@convention(c) (OpaquePointer, UnsafePointer<CChar>) -> UnsafeMutablePointer<CChar>?).self),
            free: try f("mpv_free", (@convention(c) (UnsafeMutableRawPointer?) -> Void).self),
            command: try f("mpv_command", (@convention(c) (OpaquePointer, UnsafeMutablePointer<UnsafePointer<CChar>?>) -> Int32).self),
            waitEvent: try f("mpv_wait_event", (@convention(c) (OpaquePointer, Double) -> UnsafeMutableRawPointer).self),
            wakeup: try f("mpv_wakeup", (@convention(c) (OpaquePointer) -> Void).self),
            errorString: try f("mpv_error_string", (@convention(c) (Int32) -> UnsafePointer<CChar>).self),
            logMessages: try f("mpv_request_log_messages", (@convention(c) (OpaquePointer, UnsafePointer<CChar>) -> Int32).self),
            remux: try f("aasmaan_remux", (@convention(c) (UnsafePointer<CChar>, UnsafePointer<CChar>) -> Int32).self),
            frame: try f("aasmaan_frame", (@convention(c) (UnsafePointer<CChar>, Double, Int32, UnsafePointer<CChar>) -> Int32).self))
    }
}

/// Which engine runs: the newest downloaded one that loads, else the one shipped in the app.
enum Engine {
    static var installedDir: URL { supportDir.appendingPathComponent("engines") }
    static let bundledVersion = Bundle.main.object(forInfoDictionaryKey: "AasmaanEngineVersion") as? String ?? "0"

    private(set) static var failure: String?
    static let lib: EngineLib? = {
        let fm = FileManager.default
        let downloaded = ((try? fm.contentsOfDirectory(atPath: installedDir.path)) ?? [])
            .filter { Versions.isNewer($0, than: bundledVersion) }
            .sorted { Versions.isNewer($0, than: $1) }
        for v in downloaded {
            let dir = installedDir.appendingPathComponent(v)
            // Set before loading and cleared once it works: a version that crashes the app is skipped next time.
            let trial = dir.appendingPathComponent("trying")
            if fm.fileExists(atPath: trial.path) { logLine("engine \(v) did not start last time; skipped"); continue }
            fm.createFile(atPath: trial.path, contents: nil)
            do {
                let e = try EngineLib.load(dir.appendingPathComponent("libmpv.dylib").path, version: v)
                guard let h = e.create(), e.initialize(h) >= 0 else { throw Failure("it did not initialise") }
                e.destroy(h)
                try? fm.removeItem(at: trial)
                return e
            } catch { logLine("engine \(v): \(error.localizedDescription)") }
        }
        let shipped = (Bundle.main.privateFrameworksPath ?? "") + "/libmpv.dylib"
        do { return try EngineLib.load(shipped, version: bundledVersion) } catch { failure = error.localizedDescription; logLine("engine: \(error.localizedDescription)"); return nil }
    }()
}

/// One mpv instance. Events arrive on the main queue.
final class Mpv: @unchecked Sendable {
    let lib: EngineLib
    private var handle: OpaquePointer?
    private let lock = NSLock()
    private var alive = true
    var onEvent: ((_ id: Int32, _ endReason: Int32, _ error: String?) -> Void)?
    private(set) var lastError: String?

    init?(options: [String: String]) {
        guard let lib = Engine.lib, let h = lib.create() else { return nil }
        self.lib = lib; handle = h
        for (k, v) in options { let r = lib.setOption(h, k, v); if r < 0 { logLine("mpv option \(k)=\(v): \(String(cString: lib.errorString(r)))") } }
        _ = lib.logMessages(h, "warn")
        guard lib.initialize(h) >= 0 else { lib.destroy(h); return nil }
        let thread = Thread { [self] in
            while true {
                let e = lib.waitEvent(h, 1).load(as: MpvEvent.self)
                lock.lock(); let go = alive; lock.unlock()
                if !go || e.event_id == 1 { break }
                if e.event_id == 2, let d = e.data {
                    let m = d.assumingMemoryBound(to: MpvLog.self).pointee
                    let text = m.text.map { String(cString: $0) } ?? ""
                    logLine("mpv[\(m.prefix.map { String(cString: $0) } ?? "")] \(Mpv.redact(text.trimmingCharacters(in: .newlines)))")
                    continue
                }
                if e.event_id == 0 { continue }
                var reason: Int32 = 0; var err: String?
                if e.event_id == 7, let d = e.data {
                    let end = d.assumingMemoryBound(to: MpvEndFile.self).pointee
                    reason = end.reason
                    if end.reason == 4 { err = String(cString: lib.errorString(end.error)) }
                }
                let id = e.event_id
                DispatchQueue.main.async { self.onEvent?(id, reason, err) }
            }
            lib.destroy(h)
        }
        thread.start()
    }

    /// Addresses carry tokens; they stay out of the log.
    static func redact(_ s: String) -> String { s.replacingOccurrences(of: "https?://\\S+", with: "<url>", options: .regularExpression) }

    func set(_ name: String, _ value: String) { if let h = handle { _ = lib.setProperty(h, name, value) } }
    func set(_ name: String, _ value: Double) { set(name, String(value)) }
    func string(_ name: String) -> String? {
        guard let h = handle, let p = lib.getProperty(h, name) else { return nil }
        defer { lib.free(p) }
        return String(cString: p)
    }
    func double(_ name: String) -> Double? { string(name).flatMap { Double($0) } }
    func flag(_ name: String) -> Bool { string(name) == "yes" }

    @discardableResult func command(_ args: [String]) -> Bool {
        guard let h = handle else { return false }
        let c = args.map { strdup($0) }
        var p: [UnsafePointer<CChar>?] = c.map { UnsafePointer($0) } + [nil]
        let r = p.withUnsafeMutableBufferPointer { lib.command(h, $0.baseAddress!) }
        c.forEach { Darwin.free($0) }
        if r < 0 { logLine("mpv \(args.first ?? ""): \(String(cString: lib.errorString(r)))") }
        return r >= 0
    }

    func close() {
        guard let h = handle else { return }
        handle = nil
        lock.lock(); alive = false; lock.unlock()
        lib.wakeup(h)
    }
}

enum Versions {
    /// Numeric, part by part: "1.10.0-n9.0.2" is newer than "1.9.1-n8".
    static func parts(_ s: String) -> [Int] { s.split(whereSeparator: { !$0.isNumber }).map { Int($0) ?? 0 } }
    static func isNewer(_ a: String, than b: String) -> Bool {
        let x = parts(a), y = parts(b)
        for i in 0..<max(x.count, y.count) { let d = (i < x.count ? x[i] : 0) - (i < y.count ? y[i] : 0); if d != 0 { return d > 0 } }
        return false
    }
}
