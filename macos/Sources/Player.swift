// The built-in player: libmpv with VideoToolbox decode, drawing into a Metal layer.
// The controls are SIBLINGS of the video view, never its parents.
import AppKit
import SwiftUI
import MediaPlayer
import IOKit.pwr_mgt

extension MetalLayer { func setEDR(_ v: Bool) { wantsExtendedDynamicRangeContent = v } }

/// MoltenVK asks for odd sizes while a window resizes; ignore those.
final class MetalLayer: CAMetalLayer {
    override var drawableSize: CGSize { get { super.drawableSize } set { if newValue.width > 1 && newValue.height > 1 { super.drawableSize = newValue } } }
    override var wantsExtendedDynamicRangeContent: Bool {
        get { super.wantsExtendedDynamicRangeContent }
        // Never `sync`: the main thread may be waiting on the engine that is calling this.
        set { if Thread.isMainThread { super.wantsExtendedDynamicRangeContent = newValue } else { DispatchQueue.main.async { self.setEDR(newValue) } } }
    }
}

final class VideoView: NSView {
    let metal = MetalLayer()
    override init(frame: NSRect) {
        super.init(frame: frame)
        metal.framebufferOnly = true
        metal.backgroundColor = NSColor.black.cgColor
        layer = metal; wantsLayer = true
    }
    required init?(coder: NSCoder) { fatalError() }
    override func layout() { super.layout(); resize() }
    override func viewDidChangeBackingProperties() { super.viewDidChangeBackingProperties(); resize() }
    private func resize() {
        let s = window?.backingScaleFactor ?? 2
        metal.contentsScale = s
        metal.drawableSize = CGSize(width: bounds.width * s, height: bounds.height * s)
    }
}

struct UpNext { var label: String; var title: String; var art: NSImage?; var request: PlayRequest }
struct NextCard: Decodable { var title: String?; var label: String?; var thumbnail: String?; var play: String? }

@MainActor final class PlayerModel: ObservableObject {
    @Published var title = ""; @Published var subtitle = ""; @Published var chips: [String] = []
    @Published var position = 0.0; @Published var duration = 0.0; @Published var buffered = 0.0
    @Published var paused = false; @Published var controls = true; @Published var locked = false
    @Published var routeText = ""; @Published var routeDirect = false; @Published var flash = ""; @Published var waiting = ""
    @Published var resumedAt: Double?; @Published var next: UpNext?; @Published var showNext = false
    @Published var art: NSImage?; @Published var hasFrame = false; @Published var partLabel = ""; @Published var volume = 100.0
    @Published var live = false; @Published var canDownload = false; @Published var canNext = false
}

@MainActor final class Player: NSObject, NSWindowDelegate {
    static var current: Player?
    let model = PlayerModel()
    private var req: PlayRequest
    private var mpv: Mpv?
    private let window: PlayerWindow
    private let video = VideoView(frame: .zero)
    private var routeId: String?
    private var fallbackIndex = -1
    private var index = 0
    private var durations: [Double]?
    private var pendingSeek: Double?
    private var timer: Timer?
    private var lastSave = Date()
    private var lastInput = Date()
    private var started = false
    private var loadedAt = Date()
    private var generation = 0
    private var aspect = 0
    private var zoom = 0.0, panX = 0.0, panY = 0.0, brightness = 0.0
    private var sleepAt: Date?, sleepEndOfFile = false
    private var assertion: IOPMAssertionID = 0
    private var mini = false, miniFrame = NSRect.zero
    private var nextAsked = false

    static func play(_ r: PlayRequest) {
        guard Engine.lib != nil else { Dialogs.info("The video engine could not be loaded", Engine.failure ?? ""); return }
        if let p = current { p.save(); p.replace(r) } else { current = Player(r) }
        current?.window.makeKeyAndOrderFront(nil); NSApp.activate(ignoringOtherApps: true)
    }

    private init(_ r: PlayRequest) {
        req = r
        window = PlayerWindow(contentRect: NSRect(x: 0, y: 0, width: 1100, height: 620), styleMask: [.titled, .closable, .resizable, .miniaturizable, .fullSizeContentView], backing: .buffered, defer: false)
        super.init()
        window.isReleasedWhenClosed = false
        window.titlebarAppearsTransparent = true; window.titleVisibility = .hidden
        window.backgroundColor = .black; window.collectionBehavior = [.fullScreenPrimary]
        window.sharingType = .readOnly
        window.delegate = self; window.player = self
        let root = NSView(frame: window.contentLayoutRect)
        video.frame = root.bounds; video.autoresizingMask = [.width, .height]
        let overlay = PlayerInput(rootView: PlayerControls(m: model, act: { [weak self] in self?.action($0) }))
        overlay.player = self; overlay.frame = root.bounds; overlay.autoresizingMask = [.width, .height]
        root.addSubview(video); root.addSubview(overlay)
        window.contentView = root
        window.center(); window.setFrameAutosaveName("player")
        window.makeFirstResponder(overlay)
        createEngine()
        begin()
        timer = Timer.scheduledTimer(withTimeInterval: 0.5, repeats: true) { [weak self] _ in MainActor.assumeIsolated { self?.tick() } }
        setupRemote()
    }

    private func createEngine() {
        let p = Prefs.shared
        let layer = Int(bitPattern: Unmanaged.passUnretained(video.metal).toOpaque())
        var o: [String: String] = [
            "wid": String(layer), "vo": "gpu-next", "gpu-api": "vulkan", "gpu-context": "moltenvk",
            "hwdec": p.hardwareDecoding ? "videotoolbox" : "no", "hwdec-codecs": "all",
            "keep-open": "no", "idle": "yes", "config": "no", "terminal": "no", "ytdl": "no",
            "target-colorspace-hint": "yes", "volume-max": "200", "cache": "yes", "demuxer-max-bytes": "150MiB",
            "input-default-bindings": "no", "input-vo-keyboard": "no", "osc": "no", "osd-level": "0",
            "sub-auto": "no", "save-position-on-quit": "no",
        ]
        if !p.audioLang.isEmpty { o["alang"] = p.audioLang }
        if !p.subLang.isEmpty { o["slang"] = p.subLang }
        mpv = Mpv(options: o)
        mpv?.onEvent = { [weak self] id, reason, error in MainActor.assumeIsolated { self?.event(id, reason, error) } }
        applySubtitleStyle()
    }

    private func replace(_ r: PlayRequest) {
        req = r; fallbackIndex = -1; durations = nil; routeId = nil; nextAsked = false
        model.next = nil; model.showNext = false; model.resumedAt = nil
        begin()
    }

    // MARK: starting

    private var startAt: Double {
        if let s = req.startAt { return max(0, s) }
        let e = req.localKey.flatMap { ProgressStore.shared.get(req.app, $0) } ?? ProgressStore.shared.get(req.app, req.key)
        guard let e, !req.live, e.duration <= 0 || e.position < e.duration * 0.95 else { return 0 }
        return e.position > 5 ? e.position : 0
    }

    private func begin() {
        model.title = req.title; model.subtitle = req.subtitle ?? ""; model.chips = req.chips; model.live = req.live
        model.canDownload = req.download != nil && req.downloadId == nil
        model.canNext = !req.live && (req.nextUrl != nil || req.downloadId != nil)
        model.hasFrame = false; model.art = nil
        window.title = req.title
        if let poster = req.poster { Task { if let (d, _) = try? await Http.shared.data(poster) { model.art = NSImage(data: d) } } }
        if let d = req.downloadId { Downloads.shared.played(d); LiveReaders.hold(d) }
        let at = startAt
        if at > 5 { model.resumedAt = at; let g = generation; DispatchQueue.main.asyncAfter(deadline: .now() + 7) { if g + 1 == self.generation { self.model.resumedAt = nil } } }
        startWithRoute(at)
    }

    private var wantDirect: Bool {
        switch Prefs.shared.routeMode {
        case "server": return false
        case "direct": return true
        default: return Http.shared.isRemote || req.routes.contains { $0.id == "direct" && $0.preferred } || webLink != nil || req.ytId != nil
        }
    }
    private var webLink: WebLink? { req.parts.count == 1 ? WebLink.parse(Http.shared.absolute(req.parts[0].url)) : nil }
    private var needsLookup: Bool { !req.routes.contains { $0.id == "direct" } && (req.ytId != nil || req.directResolve != nil || webLink != nil) && req.downloadId == nil }

    private func startWithRoute(_ at: Double) {
        // YouTube has no server route to speak of: it is looked up here whatever the setting.
        if needsLookup && (wantDirect || req.ytId != nil) { lookupDirect { self.routeId = self.pickRoute(); self.load(at) } }
        else { routeId = pickRoute(); load(at) }
    }
    private func pickRoute() -> String? { req.routes.contains { $0.id == "direct" } && (wantDirect || req.ytId != nil) ? "direct" : nil }

    private func lookupDirect(_ then: @escaping () -> Void) {
        model.waiting = "Finding the direct source…"
        let r = req
        let g = generation
        Task {
            let found: DirectLookup
            if let yt = r.ytId, let b = r.ytBundles { found = await ScraperRuntime.shared.youtube(yt, b) }
            else if let web = webLink { found = await ScraperRuntime.shared.lookup(web, duration: r.parts.first?.duration) }
            else if let u = r.directResolve { found = await Http.shared.json(DirectLookup.self, u) ?? DirectLookup(route: nil, reason: "the direct link lookup failed") }
            else { found = DirectLookup(route: nil, reason: "no direct link") }
            guard g == generation, Player.current === self else { return }
            model.waiting = ""
            if let route = found.route { req.routes.removeAll { $0.id == "direct" }; req.routes.append(route) }
            else {
                req.directUnavailable = found.reason; req.directResolve = nil
                if let video = req.ytId, Prefs.shared.routeMode == "direct" || req.parts.allSatisfy({ $0.url.isEmpty }) { cannotPlayYouTube(video, found.reason ?? ""); return }
                if let why = found.reason { flash("Through the server: \(why)", 3) }
            }
            then()
        }
    }

    private var activeParts: [PlayPart] {
        if fallbackIndex >= 0 && fallbackIndex < req.fallbacks.count { return [PlayPart(url: req.fallbacks[fallbackIndex])] }
        return req.routes.first { $0.id == routeId }?.parts ?? req.parts
    }

    private func load(_ at: Double) {
        guard let mpv else { return }
        generation += 1
        started = false; loadedAt = Date()
        let parts = activeParts
        let known = parts.compactMap { $0.duration }
        durations = parts.count > 1 && known.count == parts.count ? known : nil
        var local = at
        index = 0
        if let d = durations { while index < d.count - 1 && local >= d[index] { local -= d[index]; index += 1 } }
        loadPart(parts, index, local)
        renderRoute()
        mpv.set("pause", "no")
    }

    private func loadPart(_ parts: [PlayPart], _ i: Int, _ at: Double) {
        guard let mpv, i < parts.count else { return }
        index = i
        let part = parts[i]
        model.partLabel = parts.count > 1 ? "File \(i + 1)/\(parts.count)" : ""
        var headers = req.headers.merging(part.headers) { $1 }
        var url = Http.shared.absolute(part.url)
        if url.hasPrefix("muxdl://") { let p = url.dropFirst(8).split(separator: "/"); url = Proxy.shared.growing(String(p[0]), Int(p[1]) ?? 0, "video") }
        else if url.hasPrefix("muxhls://") { url = Proxy.shared.segments(String(url.dropFirst(9))) }
        else if Http.shared.isMux(url) { url = Proxy.shared.wrap(url); headers = [:] }
        // Set per file. Commas separate entries in this list, so they are escaped.
        mpv.command(["change-list", "http-header-fields", "clr", ""])
        var agent = "AasmaanMedia/\(appVersion)"
        for (k, v) in headers {
            if k.lowercased() == "user-agent" { agent = v } else { mpv.command(["change-list", "http-header-fields", "append", "\(k): \(v)"]) }
        }
        mpv.set("user-agent", agent)
        // ClearKey (live-tv): ffmpeg takes one key.
        mpv.set("demuxer-lavf-o", req.clearKeys.values.first.map { "cenc_decryption_key=\($0)" } ?? "")
        pendingSeek = at > 0.5 && !req.live ? at : nil
        mpv.set("start", pendingSeek.map { String($0) } ?? "none")
        mpv.command(["loadfile", url, "replace"])
        audioPart = part.audioUrl
    }
    private var audioPart: String?

    private func event(_ id: Int32, _ reason: Int32, _ error: String?) {
        switch id {
        case 8: // file loaded
            if let a = audioPart { mpv?.command(["audio-add", Proxy.shared.wrap(Http.shared.absolute(a)), "select"]) }
            for s in req.subtitles { mpv?.command(["sub-add", subtitleURL(s.url), "auto", s.label, s.language ?? ""]) }
        case 21: // playback restarted: there is a picture
            started = true; model.hasFrame = true; model.waiting = ""
        case 7:
            if reason == 4 { failed(error ?? "playback failed") }
            else if reason == 0 { ended() }
        default: break
        }
    }
    private func subtitleURL(_ u: String) -> String { u.hasPrefix("file://") ? u : Proxy.shared.wrap(Http.shared.absolute(u)) }

    private func ended() {
        let parts = activeParts
        if sleepEndOfFile { sleepEndOfFile = false; flash("Sleep timer: paused", 4); window.close(); return }
        if index + 1 < parts.count { loadPart(parts, index + 1, 0); return }
        if req.live { load(0); return }
        save(ended: true)
        if model.next != nil { playNext() } else if model.canNext { Task { await fetchNext(); if model.next != nil { playNext() } else { window.close() } } } else { window.close() }
    }

    private func failed(_ why: String) {
        let pos = position > 1 ? position : startAt
        if position > 1 { save() }
        if routeId != nil {
            routeId = nil
            if let video = req.ytId, Prefs.shared.routeMode == "direct" { cannotPlayYouTube(video, why); return }
            flash("Direct stream failed — playing through the server", 3); load(pos); return
        }
        let g = generation
        Task {
            if let s = await status(), !s.playable { if g == generation { problem(s, pos) }; return }
            guard g == generation else { return }
            if fallbackIndex + 1 < req.fallbacks.count {
                fallbackIndex += 1
                flash("Source failed, trying another (\(fallbackIndex + 1)/\(req.fallbacks.count))", 3); load(pos); return
            }
            switch Dialogs.choose("Can't play this", why, ["Retry", "Open in…", "Close"]) {
            case 0: fallbackIndex = -1; load(pos)
            case 1: ExternalPlayer.open(req, at: pos); window.close()
            default: window.close()
            }
        }
    }
    private func cannotPlayYouTube(_ video: String, _ why: String) {
        model.waiting = ""
        let extra = Prefs.shared.routeMode == "direct" ? "\n\nPlaying through your server is off (Settings, Video route)." : ""
        switch Dialogs.choose("Can't play this video here", "No playable link could be got for it.\n\n\(why)\(extra)", ["Open in YouTube", "Retry", "Close"]) {
        case 0: ExternalPlayer.youtube(video); window.close()
        case 1: req.directUnavailable = nil; startWithRoute(startAt)
        default: window.close()
        }
    }
    private func status() async -> PlaybackStatus? {
        guard let u = req.statusUrl else { return nil }
        return await Http.shared.json(PlaybackStatus.self, u + (u.contains("?") ? "&" : "?") + "part=\(index)")
    }
    private func problem(_ s: PlaybackStatus, _ pos: Double) {
        if Dialogs.choose(s.state == "recaching" ? "Being fetched again" : "Can't play this", s.message, ["Retry", "Close"]) == 0 { load(pos) } else { window.close() }
    }

    // MARK: time

    private func offset(_ i: Int) -> Double { durations?.prefix(i).reduce(0, +) ?? 0 }
    var position: Double { offset(index) + (mpv?.double("time-pos") ?? 0) }
    var total: Double { durations?.reduce(0, +) ?? mpv?.double("duration") ?? 0 }
    func seek(to t: Double) {
        guard let mpv else { return }
        var local = max(0, t)
        if let d = durations {
            var i = 0
            while i < d.count - 1 && local >= d[i] { local -= d[i]; i += 1 }
            if i != index { loadPart(activeParts, i, local); return }
        }
        mpv.command(["seek", String(local), "absolute+exact"])
    }
    func seek(by d: Double) { seek(to: position + d); flash(d > 0 ? "+\(Int(d))s" : "\(Int(d))s") }

    private func tick() {
        guard let mpv else { return }
        model.position = position; model.duration = total
        model.buffered = offset(index) + (mpv.double("demuxer-cache-time") ?? 0)
        model.paused = mpv.flag("pause"); model.volume = mpv.double("volume") ?? 100
        if model.controls && !model.paused && Date().timeIntervalSince(lastInput) > 3.5 { model.controls = false; NSCursor.setHiddenUntilMouseMoves(true) }
        if Date().timeIntervalSince(lastSave) > 10 && !model.paused { save() }
        if let s = sleepAt, Date() > s { sleepAt = nil; mpv.set("pause", "yes"); flash("Sleep timer: paused", 4) }
        keepAwake(!model.paused)
        // Told why, instead of watching a spinner.
        if !started && Date().timeIntervalSince(loadedAt) > 12 && req.statusUrl != nil {
            loadedAt = Date(); let g = generation
            Task { if let s = await status(), g == generation, !started { if !s.playable { problem(s, startAt) } else if !s.message.isEmpty { model.waiting = s.message } } }
        }
        renderDownloadWait()
        if model.canNext && total > 90 && position > total - 60 && !nextAsked { Task { await fetchNext() } }
        model.showNext = model.next != nil && total > 0 && position > total - 45
        updateNowPlaying()
    }

    private func renderDownloadWait() {
        guard let id = req.downloadId, let e = Downloads.shared.get(id), e.meta.state != .DONE, mpv?.flag("paused-for-cache") == true || !started else { if req.downloadId != nil { model.waiting = "" }; return }
        let live = Downloads.shared.live[id]
        let total = live?.total ?? e.meta.bytesTotal
        let pct = total > 0 ? " (\((live?.done ?? e.meta.bytesDone) * 100 / total)%)" : ""
        switch e.meta.state {
        case .PAUSED: model.waiting = "Download paused\(pct)\nResume it from Downloads"
        case .ERROR, .NEEDS_LOGIN: model.waiting = "Download stopped\(pct)\n\(e.meta.error ?? "")"
        case .QUEUED: model.waiting = "Waiting for the download to start\(pct)"
        default: model.waiting = "Waiting for the download\(pct)" + (live.map { "\n" + $0.speed } ?? "")
        }
    }

    func save(ended: Bool = false) {
        lastSave = Date()
        guard !req.live, !req.key.isEmpty, started else { return }
        let d = total, p = ended && d > 0 ? d : position
        guard p >= 1 else { return }
        let e = ProgressEntry(app: req.app, key: req.key, position: p.rounded(.down), duration: d.rounded(.down), at: nowMs())
        ProgressStore.shared.put(e, req.progressUrl)
        if let k = req.localKey { var l = e; l.key = k; ProgressStore.shared.put(l, nil) }
    }

    // MARK: next episode

    private func fetchNext() async {
        nextAsked = true
        let g = generation
        var found = await onlineNext()
        if found == nil { found = downloadedNext() }
        if g == generation { model.next = found }
    }
    private func onlineNext() async -> UpNext? {
        guard let url = req.nextUrl else { return nil }
        let at = mountResolver(url)
        guard let card = await Http.shared.json(NextCard.self, url), let play = card.play, !play.isEmpty else { return nil }
        let full = at(play)
        guard var r = await Http.shared.json(PlayRequest.self, full + (full.contains("?") ? "&" : "?") + "native=1") else { return nil }
        r.app = req.app
        r.poster = r.poster.map(at)
        r.parts = r.parts.map { var p = $0; p.url = at(p.url); return p }
        r.routes = r.routes.map { var x = $0; x.parts = x.parts.map { var p = $0; p.url = at(p.url); return p }; return x }
        r.fallbacks = r.fallbacks.map(at); r.progressUrl = r.progressUrl.map(at); r.nextUrl = r.nextUrl.map(at)
        if var d = r.download { d.app = req.app; d.resolve = at(d.resolve); d.poster = d.poster.map(at); r.download = d }
        r.startAt = r.startAt ?? 0
        // A copy on this Mac is what plays.
        if let d = r.download, let copy = Downloads.shared.versions(r.app, d.key).first(where: LocalPlayback.playable), var local = LocalPlayback.request(copy, fromStart: true) { local.nextUrl = r.nextUrl; r = local }
        var art: NSImage?
        if let t = card.thumbnail, !t.isEmpty, let (d, _) = try? await Http.shared.data(at(t)) { art = NSImage(data: d) }
        return UpNext(label: card.label ?? "", title: card.title ?? "", art: art, request: r)
    }
    private func downloadedNext() -> UpNext? {
        guard let id = req.downloadId, let here = Downloads.shared.get(id) else { return nil }
        func n(_ e: Downloads.Entry, _ k: String) -> Int? { e.meta.request.metaString(k).flatMap { Int($0) } }
        guard let show = here.meta.request.metaString("show"), let s = n(here, "season"), let ep = n(here, "episode") else { return nil }
        let others = Downloads.shared.forApp(req.app).filter { $0.meta.request.metaString("show") == show && LocalPlayback.playable($0) }
        guard let e = others.first(where: { n($0, "season") == s && n($0, "episode") == ep + 1 }) ?? others.first(where: { n($0, "season") == s + 1 && n($0, "episode") == 1 }),
              let r = LocalPlayback.request(e, fromStart: true) else { return nil }
        return UpNext(label: "S\(n(e, "season") ?? 0):E\(n(e, "episode") ?? 0)", title: e.meta.request.metaString("episodeTitle") ?? e.meta.request.title, art: Downloads.shared.art(e, "thumbnail"), request: r)
    }
    private func playNext() { guard let n = model.next else { return }; save(); replace(n.request) }

    // MARK: actions and menus

    func touched() { lastInput = Date(); if !model.controls { model.controls = true } }

    func action(_ a: PlayerAction) {
        touched()
        if model.locked && a != .lock { return }
        switch a {
        case .toggle: mpv?.command(["cycle", "pause"]); save()
        case .back: window.close()
        case .rewind: seek(by: -Double(Prefs.shared.seekStep))
        case .forward: seek(by: Double(Prefs.shared.seekStep))
        case .seek(let f): seek(to: f * total)
        case .volume(let v): mpv?.set("volume", max(0, min(200, v)))
        case .prev: if index > 0 { loadPart(activeParts, index - 1, 0) } else { seek(to: 0) }
        case .next: if index + 1 < activeParts.count { loadPart(activeParts, index + 1, 0) } else { Task { if model.next == nil { await fetchNext() }; if model.next != nil { playNext() } else { flash("No next episode") } } }
        case .fullscreen: window.toggleFullScreen(nil)
        case .pip: toggleMini()
        case .lock: model.locked.toggle(); flash(model.locked ? "Controls locked (press L to unlock)" : "Unlocked", 2)
        case .startOver: model.resumedAt = nil; seek(to: 0)
        case .playNext: playNext()
        case .dismissNext: model.next = nil; model.showNext = false
        case .download:
            if let d = req.download { Downloads.shared.enqueue(d); model.canDownload = false; flash("Download queued", 2) }
        case .goLive: mpv?.command(["seek", "100", "absolute-percent"])
        case .menuAudio: popup(trackMenu("audio", "aid"))
        case .menuSubtitles:
            let m = trackMenu("sub", "sid"); m.addItem(.separator()); m.addItem(sub("Subtitle style", styleMenu())); popup(m)
        case .menuQuality: popup(qualityMenu())
        case .menuRoute: popup(routeMenu())
        case .menuSpeed: popup(speedMenu())
        case .menuMore: popup(moreMenu())
        case .menuPanels: popup(panelMenu())
        }
    }

    private func popup(_ m: NSMenu) { lastInput = Date().addingTimeInterval(60); m.popUp(positioning: nil, at: window.mouseLocationOutsideOfEventStream, in: window.contentView); lastInput = Date() }
    private func item(_ t: String, on: Bool = false, enabled: Bool = true, _ run: @escaping () -> Void) -> NSMenuItem {
        let i = ClosureItem(t, run); i.state = on ? .on : .off
        if !enabled { i.action = nil }
        return i
    }
    private func sub(_ t: String, _ m: NSMenu) -> NSMenuItem { let i = NSMenuItem(title: t, action: nil, keyEquivalent: ""); i.submenu = m; return i }

    private struct Track: Decodable {
        var id: Int; var type: String; var title: String?; var lang: String?; var codec: String?; var selected: Bool?
        var channels: Int?; var h: Int?; var bitrate: Int?
        enum CodingKeys: String, CodingKey { case id, type, title, lang, codec, selected, channels = "demux-channel-count", h = "demux-h", bitrate = "demux-bitrate" }
    }
    private func tracks(_ type: String) -> [Track] {
        (mpv?.string("track-list").flatMap { decode([Track].self, Data($0.utf8)) } ?? []).filter { $0.type == type }
    }
    private func label(_ t: Track) -> String {
        var p: [String] = []
        if let h = t.h { p.append("\(h)p") }
        if let l = t.lang { p.append(Locale.current.localizedString(forLanguageCode: l) ?? l) }
        if let x = t.title { p.append(x) }
        if let c = t.channels { p.append(c == 6 ? "5.1" : c == 8 ? "7.1" : "\(c)ch") }
        if let c = t.codec { p.append(c.uppercased()) }
        if let b = t.bitrate, t.type == "video" { p.append(String(format: "%.1f Mbps", Double(b) / 1e6)) }
        return p.isEmpty ? "Track \(t.id)" : p.joined(separator: " · ")
    }
    private func trackMenu(_ type: String, _ prop: String) -> NSMenu {
        let m = NSMenu(); let list = tracks(type)
        if type == "sub" { m.addItem(item("Off", on: !list.contains { $0.selected == true }) { self.mpv?.set(prop, "no") }) }
        for t in list { m.addItem(item(label(t), on: t.selected == true) { self.mpv?.set(prop, String(t.id)) }) }
        if list.isEmpty { m.addItem(item("None in this video", enabled: false) {}) }
        return m
    }
    private func qualityMenu() -> NSMenu {
        let m = tracks("video").count > 1 ? trackMenu("video", "vid") : NSMenu()
        for q in req.qualities { m.addItem(item("Source: \(q.label)") { let at = self.position; self.req.parts = [PlayPart(url: q.url)]; self.routeId = nil; self.load(at) }) }
        if m.items.isEmpty { m.addItem(item(tracks("video").first.map { "Only one quality: " + label($0) } ?? "Only one quality", enabled: false) {}) }
        return m
    }
    private func renderRoute() {
        if let id = req.downloadId {
            let e = Downloads.shared.get(id)
            model.routeDirect = false
            model.routeText = e?.meta.state == .DONE ? "On this Mac" : (e?.meta.route.map(Sources.routeText) ?? "Downloading")
        } else if let r = req.routes.first(where: { $0.id == routeId }) {
            model.routeDirect = true
            model.routeText = "⚡ " + Sources.routeText("Direct · \(r.label)") + (r.note.map { " · \($0)" } ?? "")
        } else { model.routeDirect = false; model.routeText = "⌂ Via server" }
    }
    private func routeMenu() -> NSMenu {
        let m = NSMenu()
        if let id = req.downloadId {
            let e = Downloads.shared.get(id)
            m.addItem(item(e?.meta.state == .DONE ? "Playing a downloaded file from this Mac" : "Download: \(e?.meta.route.map(Sources.routeText) ?? "starting")" + (e?.meta.routeNote.map { " (\($0))" } ?? ""), enabled: false) {})
            return m
        }
        let direct = req.routes.first { $0.id == "direct" }
        let title = direct.map { "Direct from \(Sources.routeText($0.label)) — skips your home connection" + ($0.note.map { " — \($0)" } ?? "") }
            ?? (needsLookup ? "Direct from the source" : "Direct — not available: \(req.directUnavailable ?? "this source can only be fetched by the server")")
        m.addItem(item(title, on: routeId != nil, enabled: direct != nil || needsLookup) {
            let at = self.position; self.save()
            if direct != nil { self.routeId = "direct"; self.load(at > 1 ? at : self.startAt) }
            else { self.lookupDirect { if self.req.routes.contains(where: { $0.id == "direct" }) { self.routeId = "direct"; self.load(at > 1 ? at : self.startAt) } } }
        })
        m.addItem(item("Through the server — " + (Http.shared.isRemote ? "uses your home upload bandwidth (and the VPN, if routed)" : "normal routing on your home network"), on: routeId == nil) {
            let at = self.position; self.save(); self.routeId = nil; self.load(at > 1 ? at : self.startAt)
        })
        return m
    }
    private func speedMenu() -> NSMenu {
        let m = NSMenu(); let now = mpv?.double("speed") ?? 1
        for s in [0.25, 0.5, 0.75, 1, 1.25, 1.5, 1.75, 2, 2.5, 3] { m.addItem(item("\(s)×", on: abs(now - s) < 0.01) { self.mpv?.set("speed", s) }) }
        return m
    }
    private func styleMenu() -> NSMenu {
        let m = NSMenu(), p = Prefs.shared
        func add(_ t: String, on: Bool = false, _ f: @escaping () -> Void) { m.addItem(item(t, on: on) { f(); self.applySubtitleStyle() }) }
        add("Bigger") { p.subtitleScale = min(3, p.subtitleScale + 0.15) }
        add("Smaller") { p.subtitleScale = max(0.4, p.subtitleScale - 0.15) }
        add("Background", on: p.subtitleBackground) { p.subtitleBackground.toggle() }
        add("Move up") { p.subtitleBottom = min(0.6, p.subtitleBottom + 0.04) }
        add("Move down") { p.subtitleBottom = max(0, p.subtitleBottom - 0.04) }
        add("Reset") { p.subtitleScale = 1; p.subtitleBottom = 0.08; p.subtitleBackground = false }
        return m
    }
    private func applySubtitleStyle() {
        let p = Prefs.shared
        mpv?.set("sub-scale", p.subtitleScale)
        mpv?.set("sub-pos", 100 - p.subtitleBottom * 100 + 4)
        mpv?.set("sub-border-style", p.subtitleBackground ? "background-box" : "outline-and-shadow")
        mpv?.set("sub-back-color", p.subtitleBackground ? "#B0000000" : "#00000000")
    }
    private static let aspects = ["Fit", "Crop", "Stretch", "16:9", "4:3"]
    private func setAspect(_ i: Int) {
        aspect = i
        mpv?.set("keepaspect", i == 2 ? "no" : "yes")
        mpv?.set("panscan", i == 1 ? 1.0 : 0)
        mpv?.set("video-aspect-override", i == 3 ? "16:9" : i == 4 ? "4:3" : "no")
    }
    private func moreMenu() -> NSMenu {
        let m = NSMenu()
        let a = NSMenu(); for (i, n) in Player.aspects.enumerated() { a.addItem(item(n, on: aspect == i) { self.setAspect(i) }) }
        m.addItem(sub("Aspect", a))
        m.addItem(item("Reset zoom") { self.resetZoom() })
        let boost = NSMenu(); let af = mpv?.string("af") ?? ""
        for db in [0, 2, 4, 6, 8, 10] { boost.addItem(item(db == 0 ? "Off" : "+\(db) dB", on: db == 0 ? !af.contains("volume") : af.contains("\(db)dB")) { self.mpv?.set("af", db == 0 ? "" : "lavfi=[volume=\(db)dB]") }) }
        m.addItem(sub("Audio boost", boost))
        let sleep = NSMenu()
        sleep.addItem(item("Off", on: sleepAt == nil && !sleepEndOfFile) { self.sleepAt = nil; self.sleepEndOfFile = false })
        for n in [15, 30, 45, 60, 90] { sleep.addItem(item("\(n) min") { self.sleepAt = Date().addingTimeInterval(Double(n) * 60); self.sleepEndOfFile = false; self.flash("Pausing in \(n) min", 2) }) }
        sleep.addItem(item("End of current file", on: sleepEndOfFile) { self.sleepEndOfFile = true; self.sleepAt = nil })
        m.addItem(sub(sleepAt.map { "Sleep timer: \(Int($0.timeIntervalSinceNow / 60) + 1) min" } ?? "Sleep timer", sleep))
        m.addItem(item("Keep playing when minimised", on: Prefs.shared.backgroundPlay) { Prefs.shared.backgroundPlay.toggle() })
        m.addItem(item("Open in…") {
            if let id = self.req.downloadId, Downloads.shared.get(id)?.meta.state != .DONE { self.flash("Another player can open this once the download has finished", 3); return }
            self.mpv?.set("pause", "yes"); ExternalPlayer.open(self.req, at: self.position)
        })
        m.addItem(item("Stats for nerds") { self.stats() })
        return m
    }
    private func panelMenu() -> NSMenu {
        let m = NSMenu()
        for panel in req.panels {
            let s = NSMenu()
            if let h = panel.heading { s.addItem(item(h, enabled: false) {}) }
            for i in panel.items { s.addItem(item(i.label + (i.note.map { "  —  \($0)" } ?? ""), enabled: i.start != nil) { self.seek(to: i.start ?? 0) }) }
            m.addItem(sub(panel.label, s))
        }
        return m
    }
    var hasPanels: Bool { !req.panels.isEmpty }
    private func stats() {
        guard let mpv else { return }
        let lines = [
            "Video: \(tracks("video").first { $0.selected == true }.map(label) ?? "-")",
            "Size: \(mpv.string("width") ?? "?")×\(mpv.string("height") ?? "?")  \(mpv.double("container-fps").map { String(format: "%.2f fps", $0) } ?? "")",
            "Hardware decode: \(mpv.string("hwdec-current") ?? "no")",
            "Pixel format: \(mpv.string("video-params/hw-pixelformat") ?? mpv.string("video-params/pixelformat") ?? "-")",
            "Colour: \(mpv.string("video-params/primaries") ?? "-") / \(mpv.string("video-params/gamma") ?? "-")",
            "Audio: \(tracks("audio").first { $0.selected == true }.map(label) ?? "-")",
            "Dropped frames: \(mpv.string("frame-drop-count") ?? "0") (decoder \(mpv.string("decoder-frame-drop-count") ?? "0"))",
            "Buffered: \(clock(mpv.double("demuxer-cache-duration") ?? 0))",
            "Route: " + (req.routes.first { $0.id == routeId }.map { "direct from \(Sources.routeText($0.label))" } ?? "through the server"),
            "Engine: \(mpv.lib.version) · \(mpv.string("mpv-version") ?? "")",
        ]
        Dialogs.info("Stats", lines.joined(separator: "\n"))
    }

    // MARK: gestures

    func flash(_ s: String, _ seconds: Double = 0.9) {
        model.flash = s
        DispatchQueue.main.asyncAfter(deadline: .now() + seconds) { if self.model.flash == s { self.model.flash = "" } }
    }
    func zoomBy(_ d: Double) {
        zoom = max(0, min(log2(6), zoom + d))
        if zoom < 0.04 { panX = 0; panY = 0 }
        mpv?.set("video-zoom", zoom < 0.04 ? 0 : zoom); applyPan()
        flash(zoom < 0.04 ? "Fit" : "\(Int(pow(2, zoom) * 100))%")
    }
    var zoomed: Bool { zoom > 0.04 }
    func pan(_ dx: Double, _ dy: Double) {
        let scale = pow(2, zoom)
        let limit = max(0, (scale - 1) / 2 / scale)
        panX = max(-limit, min(limit, panX + dx / Double(max(1, video.bounds.width)) / scale))
        panY = max(-limit, min(limit, panY + dy / Double(max(1, video.bounds.height)) / scale))
        applyPan()
    }
    private func applyPan() { mpv?.set("video-pan-x", panX); mpv?.set("video-pan-y", panY) }
    func resetZoom() { zoom = 0; panX = 0; panY = 0; mpv?.set("video-zoom", 0); applyPan() }
    func changeVolume(_ d: Double) { let v = max(0, min(200, (mpv?.double("volume") ?? 100) + d)); mpv?.set("volume", v); flash("Volume \(Int(v))%") }
    func changeBrightness(_ d: Double) { brightness = max(-60, min(40, brightness + d)); mpv?.set("brightness", brightness.rounded()); flash("Brightness \(Int(brightness.rounded()) + 100)%") }
    func hold(_ down: Bool) { mpv?.set("speed", down ? 2.0 : 1.0); model.flash = down ? "2×" : "" }

    // MARK: window

    private func toggleMini() {
        if window.styleMask.contains(.fullScreen) { window.toggleFullScreen(nil); return }
        mini.toggle()
        if mini {
            miniFrame = window.frame
            let screen = window.screen?.visibleFrame ?? .zero
            window.level = .floating; window.collectionBehavior = [.canJoinAllSpaces, .fullScreenAuxiliary]
            window.setFrame(NSRect(x: screen.maxX - 500, y: screen.minY + 20, width: 480, height: 270), display: true, animate: true)
        } else {
            window.level = .normal; window.collectionBehavior = [.fullScreenPrimary]
            window.setFrame(miniFrame, display: true, animate: true)
        }
    }
    func windowDidMiniaturize(_ n: Notification) { if !Prefs.shared.backgroundPlay { mpv?.set("pause", "yes") } }
    func windowDidResignKey(_ n: Notification) { if Prefs.shared.autoPip && !mini && mpv?.flag("pause") == false && !window.styleMask.contains(.fullScreen) && NSApp.modalWindow == nil { toggleMini() } }
    func windowWillClose(_ n: Notification) {
        save()
        timer?.invalidate(); keepAwake(false)
        generation += 1
        mpv?.command(["stop"]); mpv?.close(); mpv = nil
        LiveReaders.releaseAll()
        MPNowPlayingInfoCenter.default().nowPlayingInfo = nil
        MPNowPlayingInfoCenter.default().playbackState = .stopped
        Player.current = nil
        AppDelegate.shared?.web?.playerClosed()
    }

    private func keepAwake(_ on: Bool) {
        if on && assertion == 0 { IOPMAssertionCreateWithName(kIOPMAssertionTypePreventUserIdleDisplaySleep as CFString, IOPMAssertionLevel(kIOPMAssertionLevelOn), "Playing video" as CFString, &assertion) }
        else if !on && assertion != 0 { IOPMAssertionRelease(assertion); assertion = 0 }
    }
    private static var remoteReady = false
    private func setupRemote() {
        guard !Player.remoteReady else { return }
        Player.remoteReady = true
        let c = MPRemoteCommandCenter.shared()
        func on(_ cmd: MPRemoteCommand, _ a: PlayerAction) { cmd.addTarget { _ in DispatchQueue.main.async { Player.current?.action(a) }; return .success } }
        on(c.togglePlayPauseCommand, .toggle); on(c.playCommand, .toggle); on(c.pauseCommand, .toggle)
        on(c.nextTrackCommand, .next); on(c.previousTrackCommand, .prev)
        on(c.skipForwardCommand, .forward); on(c.skipBackwardCommand, .rewind)
    }
    private func updateNowPlaying() {
        MPNowPlayingInfoCenter.default().nowPlayingInfo = [
            MPMediaItemPropertyTitle: req.title, MPMediaItemPropertyArtist: req.subtitle ?? "",
            MPMediaItemPropertyPlaybackDuration: model.duration, MPNowPlayingInfoPropertyElapsedPlaybackTime: model.position,
            MPNowPlayingInfoPropertyPlaybackRate: model.paused ? 0.0 : 1.0,
        ]
        MPNowPlayingInfoCenter.default().playbackState = model.paused ? .paused : .playing
    }

    /// Test hook: what the engine is really doing.
    func report() -> String {
        guard let mpv else { return "no engine" }
        return "pos=\(String(format: "%.1f", position)) dur=\(String(format: "%.1f", total)) hwdec=\(mpv.string("hwdec-current") ?? "-") vo=\(mpv.string("current-vo") ?? "-") size=\(mpv.string("width") ?? "-")x\(mpv.string("height") ?? "-") drops=\(mpv.string("frame-drop-count") ?? "-") acodec=\(mpv.string("audio-codec-name") ?? "-") track=\(mpv.string("current-tracks/audio/codec") ?? "-") vcodec=\(mpv.string("current-tracks/video/codec") ?? "-") file=\(mpv.string("filename") ?? "-") ao=\(mpv.string("current-ao") ?? "-") out=\(mpv.string("audio-out-params/format") ?? "-") route=\(model.routeText)"
    }
}

final class ClosureItem: NSMenuItem {
    private let run: () -> Void
    init(_ title: String, _ run: @escaping () -> Void) { self.run = run; super.init(title: title, action: #selector(go), keyEquivalent: ""); target = self }
    required init(coder: NSCoder) { fatalError() }
    @objc private func go() { run() }
}

final class PlayerWindow: NSWindow { weak var player: Player? }

enum PlayerAction: Equatable {
    case toggle, back, rewind, forward, seek(Double), volume(Double), prev, next, fullscreen, pip, lock, startOver, playNext, dismissNext, download, goLive
    case menuAudio, menuSubtitles, menuQuality, menuRoute, menuSpeed, menuMore, menuPanels
}

/// Mouse, trackpad and keys. Trackpad pinch zooms; two fingers pan a zoomed picture;
/// unzoomed, a sideways swipe seeks, left half brightness, right half volume.
final class PlayerInput: NSHostingView<PlayerControls> {
    weak var player: Player?
    private var press: DispatchWorkItem?, holding = false
    private var swipeSeek = 0.0, axis = 0
    override var acceptsFirstResponder: Bool { true }
    override func updateTrackingAreas() {
        super.updateTrackingAreas()
        trackingAreas.forEach(removeTrackingArea)
        addTrackingArea(NSTrackingArea(rect: bounds, options: [.mouseMoved, .activeAlways, .inVisibleRect], owner: self))
    }
    override func mouseMoved(with e: NSEvent) { player?.touched(); super.mouseMoved(with: e) }
    private func onBackground(_ e: NSEvent) -> Bool {
        guard let m = player?.model else { return false }
        let p = convert(e.locationInWindow, from: nil)
        let fromTop = isFlipped ? p.y : bounds.height - p.y
        return !m.controls || m.locked || (fromTop > 90 && fromTop < bounds.height - 130)
    }
    override func mouseDown(with e: NSEvent) {
        guard onBackground(e), let player else { super.mouseDown(with: e); return }
        if e.clickCount == 2 { player.action(.fullscreen); return }
        let w = DispatchWorkItem { [weak self] in self?.holding = true; self?.player?.hold(true) }
        press = w
        DispatchQueue.main.asyncAfter(deadline: .now() + 0.5, execute: w)
    }
    override func mouseUp(with e: NSEvent) {
        press?.cancel()
        if holding { holding = false; player?.hold(false) }
        else if press != nil && e.clickCount == 1 { player?.action(.toggle) }
        else { super.mouseUp(with: e) }
        press = nil
    }
    override func magnify(with e: NSEvent) { if player?.model.locked == false { player?.zoomBy(Double(e.magnification) * 1.4) } }
    override func scrollWheel(with e: NSEvent) {
        guard let player, !player.model.locked else { return }
        let p = Prefs.shared
        let dx = Double(e.scrollingDeltaX), dy = Double(e.scrollingDeltaY)
        if player.zoomed { player.pan(dx, dy); return }
        if e.phase == .began { axis = 0; swipeSeek = 0 }
        if axis == 0 && (abs(dx) > 2 || abs(dy) > 2) { axis = abs(dx) > abs(dy) ? 1 : 2 }
        if !e.momentumPhase.isEmpty { return }
        if axis == 1 && p.gestureSeek {
            swipeSeek -= dx / 4
            if abs(swipeSeek) >= 5 { player.seek(by: (swipeSeek / 5).rounded(.towardZero) * 5); swipeSeek = 0 }
        } else if axis == 2 {
            let x = convert(e.locationInWindow, from: nil).x
            let d = (e.isDirectionInvertedFromDevice ? -dy : dy) * (e.hasPreciseScrollingDeltas ? 0.4 : 4)
            if x < bounds.width / 2 { if p.gestureBrightness { player.changeBrightness(d / 2) } } else if p.gestureVolume { player.changeVolume(d) }
        }
        if e.phase.isEmpty { axis = 0 }
    }
    override func keyDown(with e: NSEvent) {
        guard let player else { return }
        if e.charactersIgnoringModifiers == "l" { player.action(.lock); return }
        if player.model.locked { return }
        switch e.keyCode {
        case 49: player.action(.toggle)
        case 123: player.action(.rewind)
        case 124: player.action(.forward)
        case 126: player.changeVolume(5)
        case 125: player.changeVolume(-5)
        case 53: if window?.styleMask.contains(.fullScreen) == true { player.action(.fullscreen) } else { player.action(.back) }
        default:
            switch e.charactersIgnoringModifiers {
            case "f": player.action(.fullscreen)
            case "p": player.action(.pip)
            case "n": player.action(.next)
            case "a": player.action(.menuAudio)
            case "s": player.action(.menuSubtitles)
            case "+", "=": player.zoomBy(0.15)
            case "-": player.zoomBy(-0.15)
            case "0": player.resetZoom()
            default: super.keyDown(with: e)
            }
        }
    }
}

struct PlayerControls: View {
    @ObservedObject var m: PlayerModel
    let act: (PlayerAction) -> Void
    private func icon(_ n: String, _ a: PlayerAction, _ help: String, size: CGFloat = 16) -> some View {
        Button { act(a) } label: { Image(systemName: n).font(.system(size: size)).frame(width: size + 16, height: size + 14).contentShape(Rectangle()) }.buttonStyle(.plain).help(help).accessibilityLabel(help)
    }
    private func text(_ t: String, _ a: PlayerAction) -> some View { Button(t) { act(a) }.buttonStyle(.plain).padding(.horizontal, 8).padding(.vertical, 4).background(Color.white.opacity(0.12), in: Capsule()) }
    var body: some View {
        ZStack {
            Color.clear
            if !m.hasFrame, let a = m.art { Image(nsImage: a).resizable().scaledToFit().allowsHitTesting(false) }
            if !m.hasFrame && m.waiting.isEmpty { ProgressView().controlSize(.large) }
            if !m.waiting.isEmpty { Text(m.waiting).multilineTextAlignment(.center).padding(14).background(.black.opacity(0.7), in: RoundedRectangle(cornerRadius: 10)) }
            if !m.flash.isEmpty { Text(m.flash).font(.title2.bold()).padding(12).background(.black.opacity(0.65), in: Capsule()).offset(y: -80) }
            if m.controls && !m.locked { VStack(spacing: 0) { top; Spacer(); bottom } }
            VStack { Spacer(); HStack {
                if let r = m.resumedAt { text("Resumed at \(clock(r)) · Start over", .startOver) }
                Spacer()
                if m.showNext, let n = m.next { upNext(n) }
            }.padding(.horizontal, 20).padding(.bottom, 130) }
        }.foregroundStyle(.white).environment(\.colorScheme, .dark)
    }
    private var top: some View {
        HStack(spacing: 10) {
            icon("chevron.left", .back, "Back")
            VStack(alignment: .leading, spacing: 2) {
                Text(m.title).font(.headline).lineLimit(1)
                HStack(spacing: 6) {
                    if !m.subtitle.isEmpty { Text(m.subtitle) }
                    if !m.partLabel.isEmpty { Text(m.partLabel) }
                    ForEach(m.chips, id: \.self) { Text($0).padding(.horizontal, 6).background(Color.white.opacity(0.15), in: Capsule()) }
                }.font(.caption).opacity(0.8)
            }
            Spacer()
            Button(m.routeText) { act(.menuRoute) }.buttonStyle(.plain).foregroundStyle(m.routeDirect ? Color(red: 0.48, green: 0.85, blue: 0.56) : .white).padding(.horizontal, 10).padding(.vertical, 5).background(Color.white.opacity(0.12), in: Capsule())
            if m.canDownload { text("Download", .download) }
            icon("pip", .pip, "Floating window")
            icon("lock", .lock, "Lock controls")
        }
        .padding(.horizontal, 16).padding(.top, 32).padding(.bottom, 20)
        .background(LinearGradient(colors: [.black.opacity(0.75), .clear], startPoint: .top, endPoint: .bottom))
    }
    private var bottom: some View {
        VStack(spacing: 8) {
            HStack(spacing: 10) {
                Text(m.live ? "LIVE" : clock(m.position)).font(.caption.monospacedDigit())
                Slider(value: Binding(get: { m.duration > 0 ? min(1, m.position / m.duration) : 0 }, set: { act(.seek($0)) }), in: 0...1).disabled(m.duration <= 0)
                if m.live { text("Go to live", .goLive) } else { Text(clock(m.duration)).font(.caption.monospacedDigit()) }
            }
            HStack(spacing: 6) {
                icon("backward.end.fill", .prev, "Previous")
                icon("gobackward", .rewind, "Back")
                icon(m.paused ? "play.fill" : "pause.fill", .toggle, m.paused ? "Play" : "Pause", size: 24)
                icon("goforward", .forward, "Forward")
                icon("forward.end.fill", .next, "Next")
                Image(systemName: "speaker.wave.2.fill").padding(.leading, 8)
                Slider(value: Binding(get: { m.volume }, set: { act(.volume($0)) }), in: 0...200).frame(width: 110)
                Spacer()
                text("Audio", .menuAudio); text("Subtitles", .menuSubtitles); text("Quality", .menuQuality); text("Speed", .menuSpeed)
                if Player.current?.hasPanels == true { text("Info", .menuPanels) }
                icon("ellipsis.circle", .menuMore, "More")
                icon("arrow.up.left.and.arrow.down.right", .fullscreen, "Full screen")
            }
        }
        .padding(16)
        .background(LinearGradient(colors: [.clear, .black.opacity(0.8)], startPoint: .top, endPoint: .bottom))
    }
    private func upNext(_ n: UpNext) -> some View {
        HStack(spacing: 10) {
            if let a = n.art { Image(nsImage: a).resizable().scaledToFill().frame(width: 120, height: 68).clipped().cornerRadius(6) }
            VStack(alignment: .leading) {
                Text("Next episode · \(n.label)").font(.caption).opacity(0.7)
                Text(n.title).lineLimit(1)
                HStack { text("Play now", .playNext); text("Dismiss", .dismissNext) }
            }
        }.padding(10).background(.black.opacity(0.8), in: RoundedRectangle(cornerRadius: 10))
    }
}

/// Other players get a typed file or URL each time, never a playlist file.
@MainActor enum ExternalPlayer {
    static func open(_ r: PlayRequest, at: Double = 0) {
        guard let first = r.parts.first else { return }
        var url = Http.shared.absolute(first.url)
        if url.hasPrefix("muxdl://") || url.hasPrefix("muxhls://") { Dialogs.info("Not yet", "Another player can open this once the download has finished"); return }
        url = Http.shared.withUserInfo(url)
        let apps = ["org.videolan.vlc", "com.colliderli.iina", "io.mpv"].compactMap { NSWorkspace.shared.urlForApplication(withBundleIdentifier: $0) }
        guard !apps.isEmpty else { Dialogs.info("No external player found", "Install VLC or IINA, or use the built-in player."); return }
        let names = apps.map { $0.deletingPathExtension().lastPathComponent }
        let pick = apps.count == 1 ? 0 : Dialogs.choose("Open in…", r.title, names + ["Cancel"])
        guard pick < apps.count else { return }
        let all = r.parts.map { URL(string: Http.shared.withUserInfo(Http.shared.absolute($0.url))) }.compactMap { $0 }
        NSWorkspace.shared.open(all.isEmpty ? [URL(string: url)!] : all, withApplicationAt: apps[pick], configuration: NSWorkspace.OpenConfiguration())
    }
    static func youtube(_ id: String) { if let u = URL(string: "https://www.youtube.com/watch?v=\(id.addingPercentEncoding(withAllowedCharacters: .alphanumerics.union(.init(charactersIn: "-_"))) ?? "")") { NSWorkspace.shared.open(u) } }
}
