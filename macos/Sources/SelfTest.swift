// Only with AASMAAN_SELFTEST set: drives the real engine and player and prints what happened.
import AppKit

@MainActor enum SelfTest {
    static func runIfAsked() {
        let env = ProcessInfo.processInfo.environment
        // A test home is required, so a self-test can never touch real settings or downloads.
        guard let what = env["AASMAAN_SELFTEST"], env["AASMAAN_HOME"] != nil else { return }
        func out(_ s: String) { FileHandle.standardOutput.write(Data("SELFTEST \(s)\n".utf8)) }
        Task {
            out("version=\(appVersion) engine=\(Engine.lib?.version ?? "none: \(Engine.failure ?? "")")")
            let parts = what.split(separator: " ").map(String.init)
            switch parts[0] {
            case "play":
                for file in parts.dropFirst() {
                    var r = PlayRequest(parts: [PlayPart(url: file.contains("://") ? file : URL(fileURLWithPath: file).absoluteString)])
                    r.title = (file as NSString).lastPathComponent; r.key = "selftest:" + r.title; r.app = "selftest"; r.startAt = 0
                    Player.play(r)
                    try? await Task.sleep(nanoseconds: 4_000_000_000)
                    out("\(r.title): \(Player.current?.report() ?? "no player")")
                    Player.current?.seek(to: 12)
                    try? await Task.sleep(nanoseconds: 2_000_000_000)
                    out("\(r.title) after seek: \(Player.current?.report() ?? "no player")")
                }
                if env["AASMAAN_HOLD"] != nil { return }
            case "download":
                // download <resolve url>: queue it and wait.
                Prefs.shared.muxUrl = String(parts[1].prefix { $0 != "#" }); Prefs.shared.unmeteredOnly = false
                var q = DownloadRequest(); q.app = "selftest"; q.key = "k\(nowMs())"; q.title = "Self test"; q.resolve = parts[2]
                let id = Downloads.shared.enqueue(q)
                for _ in 0..<120 {
                    try? await Task.sleep(nanoseconds: 500_000_000)
                    let m = Downloads.shared.get(id)?.meta
                    if m?.state == .DONE || m?.state == .ERROR { break }
                }
                let e = Downloads.shared.get(id)
                out("state=\(e?.meta.state.rawValue ?? "?") error=\(e?.meta.error ?? "-") files=\(e?.meta.parts.map { "\($0.filename):\($0.size ?? 0)" }.joined(separator: ",") ?? "")")
                if let e { out("poster=\(Downloads.shared.art(e, "poster") != nil)") }
                if let e, let r = LocalPlayback.request(e, fromStart: true) { Player.play(r); try? await Task.sleep(nanoseconds: 4_000_000_000); out("playback \(Player.current?.report() ?? "none")") }
            case "update":
                await Updater.shared.checkEngine(); out(Updater.shared.engineStatus)
                await Updater.shared.checkApp(); out(Updater.shared.status)
                if Updater.shared.ready != nil && env["AASMAAN_INSTALL"] != nil { out("installing"); Updater.shared.install(relaunch: false); return }
            case "growing":
                // growing <base> <resolve url>: start a slow download and play it while it arrives.
                Prefs.shared.muxUrl = parts[1]; Prefs.shared.unmeteredOnly = false
                var q = DownloadRequest(); q.app = "selftest"; q.key = "g\(nowMs())"; q.title = "Growing"; q.resolve = parts[2]
                let id = Downloads.shared.enqueue(q)
                try? await Task.sleep(nanoseconds: 5_000_000_000)
                if let e = Downloads.shared.get(id), let r = LocalPlayback.request(e, fromStart: true) {
                    Player.play(r); try? await Task.sleep(nanoseconds: 6_000_000_000)
                    out("download=\(Downloads.shared.get(id)?.meta.state.rawValue ?? "?") \(Player.current?.report() ?? "none")")
                }
                Downloads.shared.delete(id)
            case "snapshot":
                // The native screens, drawn by the app itself into PNGs.
                guard let d = AppDelegate.shared, let view = d.window.contentView else { break }
                let screens: [(String, () -> Void)] = [("downloads", { d.show(.downloads) }), ("title", { d.offline.title = Downloads.shared.all.first?.id }), ("apps", { d.show(.apps) }), ("settings", { d.show(.settings) })]
                for (name, open) in screens {
                    open(); try? await Task.sleep(nanoseconds: 2_500_000_000)
                    if let rep = view.bitmapImageRepForCachingDisplay(in: view.bounds) {
                        view.cacheDisplay(in: view.bounds, to: rep)
                        try? rep.representation(using: .png, properties: [:])?.write(to: URL(fileURLWithPath: "\(parts[1])/\(name).png"))
                        out("saved \(name)")
                    }
                }
            default: break
            }
            NSApp.terminate(nil)
        }
    }
}
