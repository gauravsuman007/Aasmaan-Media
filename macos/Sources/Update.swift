// Over-the-air updates from this project's GitHub releases, for the app and for
// the video engine separately. Its own HTTP client: GitHub gets nothing of the
// server's. Every download must carry an Ed25519 signature made with the release key.
import Foundation
import CryptoKit
import AppKit

struct GHAsset: Codable { var name: String; var browser_download_url: String; var size: Int64? }
struct GHRelease: Codable { var tag_name: String; var draft: Bool?; var prerelease: Bool?; var assets: [GHAsset] }

@MainActor final class Updater: ObservableObject {
    static let shared = Updater()
    @Published var status = ""
    @Published var engineStatus = ""
    @Published var ready: String?
    @Published var busy = false
    private static let client = URLSession(configuration: .ephemeral)
    private static var feed: String {
        Bundle.main.object(forInfoDictionaryKey: "AasmaanFeed") as? String ?? "https://api.github.com/repos/gauravsuman007/Aasmaan-Media/releases?per_page=60"
    }
    /// For testing against a local feed. A downloaded file still needs the release signature.
    private var feedURL: String { ProcessInfo.processInfo.environment["AASMAAN_FEED"] ?? Updater.feed }
    static var publicKey: Curve25519.Signing.PublicKey? {
        (Bundle.main.object(forInfoDictionaryKey: "AasmaanUpdateKey") as? String).flatMap { Data(base64Encoded: $0) }.flatMap { try? .init(rawRepresentation: $0) }
    }
    /// The signature covers the file's name too, so one release cannot be passed off as another.
    static func verify(_ data: Data, name: String, signature: Data, key: Curve25519.Signing.PublicKey) -> Bool {
        key.isValidSignature(signature, for: Data(SHA256.hash(data: data)) + Data(name.utf8))
    }

    private func releases() async throws -> [GHRelease] {
        guard let u = URL(string: feedURL) else { throw Failure("bad feed address") }
        var r = URLRequest(url: u); r.setValue("application/vnd.github+json", forHTTPHeaderField: "Accept")
        let (d, resp) = try await Updater.client.data(for: r)
        if let h = resp as? HTTPURLResponse, h.statusCode != 200 { throw Failure("GitHub answered \(h.statusCode)") }
        guard let list = decode([GHRelease].self, d) else { throw Failure("the release list could not be read") }
        return list.filter { $0.draft != true && $0.prerelease != true }
    }
    private func newest(_ list: [GHRelease], prefix: String, than: String) -> (String, GHRelease)? {
        list.filter { $0.tag_name.hasPrefix(prefix) }.map { (String($0.tag_name.dropFirst(prefix.count)), $0) }
            .filter { Versions.isNewer($0.0, than: than) }.max { Versions.isNewer($1.0, than: $0.0) }
    }
    private func fetch(_ release: GHRelease, suffix: String) async throws -> Data {
        guard let asset = release.assets.first(where: { $0.name.hasSuffix(suffix) }), let sig = release.assets.first(where: { $0.name == asset.name + ".sig" }),
              let au = URL(string: asset.browser_download_url), let su = URL(string: sig.browser_download_url) else { throw Failure("the release has no signed \(suffix) file") }
        guard let key = Updater.publicKey else { throw Failure("this build has no update key") }
        let (s, _) = try await Updater.client.data(from: su)
        let (d, resp) = try await Updater.client.data(from: au)
        if let h = resp as? HTTPURLResponse, h.statusCode != 200 { throw Failure("GitHub answered \(h.statusCode)") }
        guard let signature = Data(base64Encoded: String(decoding: s, as: UTF8.self).trimmingCharacters(in: .whitespacesAndNewlines)),
              Updater.verify(d, name: asset.name, signature: signature, key: key) else { throw Failure("the download is not signed by the release key") }
        return d
    }
    private func run(_ exe: String, _ args: [String]) throws {
        let p = Process(); p.executableURL = URL(fileURLWithPath: exe); p.arguments = args
        try p.run(); p.waitUntilExit()
        if p.terminationStatus != 0 { throw Failure("\((exe as NSString).lastPathComponent) failed (\(p.terminationStatus))") }
    }
    private func unpack(_ data: Data) throws -> URL {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent("aasmaan-update-\(UUID().uuidString)")
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        let zip = dir.appendingPathComponent("u.zip"); try data.write(to: zip)
        try run("/usr/bin/ditto", ["-x", "-k", zip.path, dir.appendingPathComponent("x").path])
        return dir.appendingPathComponent("x")
    }

    /// Newer video libraries. Taken without asking; used from the next start.
    func checkEngine() async {
        do {
            let current = ((try? FileManager.default.contentsOfDirectory(atPath: Engine.installedDir.path)) ?? []).reduce(Engine.lib?.version ?? Engine.bundledVersion) { Versions.isNewer($1, than: $0) ? $1 : $0 }
            guard let (version, release) = newest(try await releases(), prefix: "engine-", than: current) else { engineStatus = "Video engine \(current) is the latest"; return }
            engineStatus = "Downloading video engine \(version)…"
            guard version.range(of: "^[0-9A-Za-z._-]+$", options: .regularExpression) != nil, !version.contains("..") else { throw Failure("bad version name") }
            let x = try unpack(try await fetch(release, suffix: ".engine.zip"))
            let lib = x.appendingPathComponent("libmpv.dylib")
            guard FileManager.default.fileExists(atPath: lib.path) else { throw Failure("the engine archive is empty") }
            let dest = Engine.installedDir.appendingPathComponent(version)
            try FileManager.default.createDirectory(at: Engine.installedDir, withIntermediateDirectories: true)
            try? FileManager.default.removeItem(at: dest)
            try FileManager.default.moveItem(at: x, to: dest)
            // Keep the one in use and the new one.
            for v in (try? FileManager.default.contentsOfDirectory(atPath: Engine.installedDir.path)) ?? [] where v != version && v != Engine.lib?.version {
                try? FileManager.default.removeItem(at: Engine.installedDir.appendingPathComponent(v))
            }
            engineStatus = "Video engine \(version) is ready: used from the next start"
        } catch { engineStatus = "Engine update failed: \(error.localizedDescription)" }
    }

    /// Downloads and unpacks a newer app; `install` swaps it in.
    private var staged: URL?
    func checkApp() async {
        guard !busy else { return }
        busy = true; defer { busy = false }
        do {
            status = "Checking…"
            guard let (version, release) = newest(try await releases(), prefix: "mac-v", than: appVersion) else { status = "You have the latest version"; return }
            status = "Downloading \(version)…"
            let x = try unpack(try await fetch(release, suffix: ".app.zip"))
            let app = x.appendingPathComponent("Aasmaan Media.app")
            guard let info = NSDictionary(contentsOf: app.appendingPathComponent("Contents/Info.plist")),
                  info["CFBundleIdentifier"] as? String == Bundle.main.bundleIdentifier,
                  let v = info["CFBundleShortVersionString"] as? String, Versions.isNewer(v, than: appVersion) else { throw Failure("the release is not a newer Aasmaan Media") }
            try run("/usr/bin/codesign", ["--verify", "--deep", "--strict", app.path])
            staged = app; ready = v; status = "Version \(v) is ready to install"
        } catch { status = "Update failed: \(error.localizedDescription)" }
    }
    func install(relaunch: Bool = true) {
        guard let staged else { return }
        let target = Bundle.main.bundleURL
        do {
            guard target.pathExtension == "app", FileManager.default.isWritableFile(atPath: target.deletingLastPathComponent().path) else { throw Failure("the folder holding the app is not writable; move it to Applications") }
            _ = try FileManager.default.replaceItemAt(target, withItemAt: staged)
            if relaunch {
                let p = Process(); p.executableURL = URL(fileURLWithPath: "/bin/sh")
                p.arguments = ["-c", "while kill -0 \"$1\" 2>/dev/null; do sleep 0.2; done; /usr/bin/open \"$2\"", "sh", String(ProcessInfo.processInfo.processIdentifier), target.path]
                try p.run()
            }
            NSApp.terminate(nil)
        } catch { status = "Install failed: \(error.localizedDescription)" }
    }
    private var timer: Timer?
    func schedule() {
        func check() { guard Prefs.shared.autoUpdate else { return }; Task { await self.checkEngine(); if self.ready == nil { await self.checkApp() } } }
        DispatchQueue.main.asyncAfter(deadline: .now() + 5) { check() }
        timer = Timer.scheduledTimer(withTimeInterval: 12 * 3600, repeats: true) { _ in MainActor.assumeIsolated { check() } }
    }
}
