// The window: the web view, the Apps / Downloads / Settings bar under it, menus.
import AppKit
import SwiftUI
import WebKit
import UserNotifications

enum Tab { case web, apps, downloads, settings }

@MainActor final class ShellModel: ObservableObject {
    @Published var tab: Tab = .web
    @Published var toast = ""
    @Published var elementFullscreen = false
}

struct WebHolder: NSViewRepresentable {
    let view: WKWebView
    func makeNSView(context: Context) -> WKWebView { view }
    func updateNSView(_ v: WKWebView, context: Context) {}
}

struct ShellView: View {
    @ObservedObject var m: ShellModel
    let web: WebShell
    let offline: OfflineModel
    var body: some View {
        VStack(spacing: 0) {
            ZStack {
                // Always in the tree, so the page keeps its state behind the other screens.
                WebHolder(view: web.view).opacity(m.tab == .web ? 1 : 0).allowsHitTesting(m.tab == .web)
                switch m.tab {
                case .web: EmptyView()
                case .apps: AppsView()
                case .downloads: OfflineView(m: offline)
                case .settings: SettingsView()
                }
                if !m.toast.isEmpty { VStack { Spacer(); Text(m.toast).padding(10).background(.black.opacity(0.85), in: Capsule()).foregroundStyle(.white).padding() } }
            }
            if !Prefs.shared.muxUrl.isEmpty || m.tab != .settings {
                HStack(spacing: 0) {
                    bar("Apps", "square.grid.2x2", .apps) { AppDelegate.shared?.show(.apps) }
                    bar("Downloads", "arrow.down.circle", .downloads) { AppDelegate.shared?.show(.downloads) }
                    bar("Settings", "gearshape", .settings) { AppDelegate.shared?.show(.settings) }
                }.padding(6).background(Palette.c(0x0C0B0D)).overlay(alignment: .top) { Palette.border.opacity(0.5).frame(height: 1) }
            }
        }.background(Color.black).buttonStyle(ThemeButton()).tint(Palette.primary).environment(\.colorScheme, .dark)
    }
    private func bar(_ t: String, _ icon: String, _ tab: Tab, _ f: @escaping () -> Void) -> some View {
        Button(action: f) { HStack { Image(systemName: icon); Text(t) }.font(.system(size: 13, weight: .semibold)).frame(maxWidth: .infinity).padding(.vertical, 8).background(m.tab == tab ? Palette.primary.opacity(0.16) : .clear, in: RoundedRectangle(cornerRadius: 7)).contentShape(Rectangle()) }
            .buttonStyle(.plain).foregroundStyle(m.tab == tab ? Palette.primary : Palette.foreground)
    }
}

struct AppsView: View {
    @ObservedObject var apps = MuxApps.shared
    @State private var editing = false
    var body: some View {
        ScrollView {
            VStack(alignment: .leading) {
                HStack { Text("Apps").font(.title.bold()).foregroundStyle(Palette.strong); Spacer(); Button(editing ? "Done" : "Show / hide") { editing.toggle() } }
                if apps.list.isEmpty { Text("No app list yet. The multiplexer needs to be reachable and recent enough to give one.") }
                LazyVGrid(columns: [GridItem(.adaptive(minimum: 230), spacing: 14, alignment: .top)], spacing: 14) {
                    ForEach(apps.list.filter { editing || !apps.hidden.contains($0.slug) }) { a in
                        HStack(spacing: 12) {
                            Text(String(a.name.prefix(1))).font(.title2.bold()).foregroundStyle(.black).frame(width: 44, height: 44).background(Palette.hex(a.color) ?? Palette.primary, in: RoundedRectangle(cornerRadius: 10))
                            VStack(alignment: .leading) {
                                Text(a.name).font(.headline)
                                if let d = a.description { Text(d).font(.caption).lineLimit(2) }
                                Text(a.signedIn ? "Signed in" : "Not signed in").font(.caption2).foregroundStyle(Palette.mutedText)
                            }
                            Spacer()
                            if editing { Toggle("", isOn: Binding(get: { !apps.hidden.contains(a.slug) }, set: { apps.setHidden(a.slug, !$0) })).labelsHidden() }
                        }
                        .padding(12).background(Palette.muted, in: RoundedRectangle(cornerRadius: 10)).contentShape(Rectangle())
                        .onTapGesture { if !editing { AppDelegate.shared?.openPage(Http.shared.base + "/app/\(a.slug)/") } }
                    }
                }
            }.padding(20)
        }.frame(maxWidth: .infinity, maxHeight: .infinity).background(Palette.background).foregroundStyle(Palette.foreground).environment(\.colorScheme, .dark)
        .task { await apps.fetch() }
    }
}

struct SettingsView: View {
    @ObservedObject var updater = Updater.shared
    @State private var url = Prefs.shared.muxUrl
    @State private var user = Prefs.shared.authUser
    @State private var pass = Prefs.shared.authPass
    @State private var status = ""
    @State private var tick = 0
    private let p = Prefs.shared
    private func bind<T>(_ get: @escaping () -> T, _ set: @escaping (T) -> Void) -> Binding<T> { Binding(get: { _ = tick; return get() }, set: { set($0); tick += 1 }) }
    private func toggle(_ t: String, _ k: ReferenceWritableKeyPath<Prefs, Bool>) -> some View { row(t, bind({ p[keyPath: k] }, { p[keyPath: k] = $0 })) }
    /// Label on the left, switch at the right edge.
    private func row(_ t: String, _ on: Binding<Bool>) -> some View {
        HStack { Text(t); Spacer(); Toggle(t, isOn: on).labelsHidden().toggleStyle(.switch) }
    }
    private func choice<C: View>(_ t: String, _ value: Binding<String>, @ViewBuilder _ options: () -> C) -> some View {
        HStack { Text(t); Spacer(); Picker(t, selection: value, content: options).labelsHidden().fixedSize() }
    }
    private func note(_ t: String) -> some View { Text(t).font(.caption).foregroundStyle(Palette.mutedText).fixedSize(horizontal: false, vertical: true) }
    private var firstRun: Bool { p.muxUrl.isEmpty }

    var body: some View {
        ScrollView {
            VStack(spacing: 16) {
                VStack(spacing: 6) {
                    Text(firstRun ? "Welcome to Aasmaan Media" : "Settings").font(.system(size: 26, weight: .bold)).foregroundStyle(Palette.strong)
                    if firstRun { note("Enter your server's address to get started.") }
                }.padding(.top, firstRun ? 24 : 4)
                server
                downloads
                playback
                about
            }
            .frame(maxWidth: 600).padding(20).frame(maxWidth: .infinity)
        }
        .background(Palette.background).foregroundStyle(Palette.foreground)
    }

    private var server: some View {
        Panel(title: "Server") {
            ThemeField(label: "Address", prompt: "https://… over the Internet", text: $url, submit: connect)
            note("Password protection (HTTP auth): leave blank if the server has none.")
            ThemeField(label: "Username", prompt: "Optional", text: $user, submit: connect)
            ThemeField(label: "Password", prompt: "Optional", text: $pass, secure: true, submit: connect)
            if url.hasPrefix("http://") && !user.isEmpty { Text("Over plain http the password crosses the Internet readable by anyone on the way. Use https.").font(.caption).foregroundStyle(.orange) }
            HStack(spacing: 12) { Button(p.muxUrl.isEmpty ? "Connect" : "Save", action: connect).buttonStyle(ThemeButton(primary: true)); Text(status) }
        }
    }

    private var downloads: some View {
        Panel(title: "Downloads") {
            let _ = tick
            Text("Folder: \(Downloads.shared.root.path)").textSelection(.enabled)
            note("Inside it: <App>/<section>/<title>/files")
            HStack {
                Button("Choose folder") { let o = NSOpenPanel(); o.canChooseDirectories = true; o.canChooseFiles = false; o.canCreateDirectories = true; if o.runModal() == .OK { p.downloadFolder = o.url?.path; Downloads.shared.rescan(); tick += 1 } }
                if p.downloadFolder != nil { Button("Use app storage") { p.downloadFolder = nil; Downloads.shared.rescan(); tick += 1 } }
                Button("Rescan") { Downloads.shared.rescan() }
            }
            row("Unmetered networks only (not on hotspots or Low Data Mode)", bind({ p.unmeteredOnly }, { p.unmeteredOnly = $0; Downloads.shared.networkChanged() }))
        }
    }

    private var playback: some View {
        Panel(title: "Playback") {
                choice("Default player", bind({ p.defaultPlayer }, { p.defaultPlayer = $0 })) { Text("Built-in player").tag("builtin"); Text("External app (VLC, IINA)").tag("external"); Text("The app's own web player").tag("web") }
                choice("YouTube videos", bind({ p.youtubeMode }, { p.youtubeMode = $0 })) { Text("Play in this app").tag("app"); Text("Open on youtube.com").tag("youtube") }
                note(Http.shared.isRemote ? "You're reaching the server by an Internet address." : "You're reaching the server on your home network.")
                choice("Video route", bind({ p.routeMode }, { p.routeMode = $0 })) { Text("Automatic: straight from the source when away").tag("auto"); Text("Always straight from the source when it allows").tag("direct"); Text("Always through the server").tag("server") }
                note("Direct skips your home connection and the VPN. You can switch per video from the player's route button.")
                toggle("Hardware video decoding (VideoToolbox)", \.hardwareDecoding)
                toggle("Swipe left half for brightness", \.gestureBrightness)
                toggle("Swipe right half for volume (up to 200%)", \.gestureVolume)
                toggle("Swipe sideways to seek", \.gestureSeek)
                toggle("Keep playing when minimised", \.backgroundPlay)
                toggle("Float on top when you switch away", \.autoPip)
                HStack { Text("Skip step: \(p.seekStep)s"); Spacer(); Stepper("Skip step", value: bind({ p.seekStep }, { p.seekStep = $0 }), in: 5...60, step: 5).labelsHidden() }
                ThemeField(label: "Preferred audio language", prompt: "e.g. en", text: bind({ p.audioLang }, { p.audioLang = $0.trimmingCharacters(in: .whitespaces) }))
                ThemeField(label: "Preferred subtitle language", prompt: "e.g. en", text: bind({ p.subLang }, { p.subLang = $0.trimmingCharacters(in: .whitespaces) }))
                note("Player changes apply to the next video. Keys: space, ←/→, ↑/↓, F full screen, P floating, L lock, +/− zoom, 0 reset.")
                    }
    }

    private var about: some View {
        Panel(title: "About") {
                Text("Aasmaan Media \(appVersion) · video engine \(Engine.lib?.version ?? "unavailable")")
                toggle("Check for updates automatically", \.autoUpdate)
                HStack {
                    Button(updater.ready == nil ? "Check for updates" : "Install and restart") { if updater.ready == nil { Task { await updater.checkEngine(); await updater.checkApp() } } else { updater.install() } }.disabled(updater.busy)
                    Text(updater.status)
                }
                if !updater.engineStatus.isEmpty { note(updater.engineStatus) }
        }
    }
    private func connect() {
        var a = url.trimmingCharacters(in: .whitespaces)
        if !a.isEmpty && !a.contains("://") { a = "http://" + a }
        let first = p.muxUrl.isEmpty
        p.muxUrl = a; p.authUser = user.trimmingCharacters(in: .whitespaces); p.authPass = pass; url = p.muxUrl
        status = "Checking…"
        Task {
            let code = await Http.shared.probeCode()
            status = (200..<400).contains(code) ? "Connected" : code == 401 || code == 407 ? "Wrong username or password" : "Could not reach it (saved anyway)"
            if (200..<400).contains(code) { AppDelegate.shared?.goOnline(); MuxApps.shared.refreshSessions() }
            else if first { AppDelegate.shared?.web?.load() }
        }
    }
}

@MainActor final class AppDelegate: NSObject, NSApplicationDelegate, NSWindowDelegate, UNUserNotificationCenterDelegate {
    static var shared: AppDelegate?
    let model = ShellModel()
    let offline = OfflineModel()
    var web: WebShell?
    var window: NSWindow!

    func applicationDidFinishLaunching(_ n: Notification) {
        AppDelegate.shared = self
        Proxy.shared.start()
        let shell = WebShell(); web = shell
        shell.onToast = { [weak self] t in self?.toast(t) }
        window = NSWindow(contentRect: NSRect(x: 0, y: 0, width: 1200, height: 800), styleMask: [.titled, .closable, .miniaturizable, .resizable], backing: .buffered, defer: false)
        window.title = "Aasmaan Media"; window.isReleasedWhenClosed = false; window.delegate = self
        window.appearance = NSAppearance(named: .darkAqua)
        window.contentView = NSHostingView(rootView: ShellView(m: model, web: shell, offline: offline))
        window.minSize = NSSize(width: 720, height: 480)
        window.center(); window.setFrameAutosaveName("main")
        menus()
        window.makeKeyAndOrderFront(nil)
        NSApp.activate(ignoringOtherApps: true)
        UNUserNotificationCenter.current().delegate = self
        UNUserNotificationCenter.current().requestAuthorization(options: [.alert]) { _, _ in }
        Downloads.shared.start()
        if Prefs.shared.muxUrl.isEmpty { model.tab = .settings } else { shell.start(); MuxApps.shared.refreshSessions() }
        Updater.shared.schedule()
        SelfTest.runIfAsked()
    }
    func applicationShouldTerminateAfterLastWindowClosed(_ s: NSApplication) -> Bool { false }
    func applicationShouldHandleReopen(_ s: NSApplication, hasVisibleWindows v: Bool) -> Bool { window.makeKeyAndOrderFront(nil); return true }
    func applicationDidBecomeActive(_ n: Notification) { MuxApps.shared.refreshSessions(); web?.syncHiddenApps() }
    func applicationWillTerminate(_ n: Notification) { Player.current?.save() }
    nonisolated func userNotificationCenter(_ c: UNUserNotificationCenter, didReceive r: UNNotificationResponse) async { await MainActor.run { AppDelegate.shared?.show(.downloads) } }

    func toast(_ t: String) { model.toast = t; DispatchQueue.main.asyncAfter(deadline: .now() + 2.5) { if self.model.toast == t { self.model.toast = "" } } }
    func show(_ tab: Tab, app: String? = nil, offline isOffline: Bool = false) {
        model.tab = tab
        if tab == .downloads { if let app { offline.app = app }; offline.title = nil; offline.show = nil; offline.creator = nil; offline.online = !isOffline; offline.check() }
        window.makeKeyAndOrderFront(nil)
    }
    func goOnline() { model.tab = .web; if web?.view.url == nil { web?.load() } else { web?.view.reload() } }
    func openPage(_ url: String) { model.tab = .web; web?.load(url) }

    private func menus() {
        let main = NSMenu()
        func menu(_ title: String, _ items: [NSMenuItem]) {
            let root = NSMenuItem(), m = NSMenu(title: title)
            items.forEach(m.addItem); root.submenu = m; main.addItem(root)
        }
        func std(_ t: String, _ a: Selector, _ k: String, _ mods: NSEvent.ModifierFlags = .command) -> NSMenuItem { let i = NSMenuItem(title: t, action: a, keyEquivalent: k); i.keyEquivalentModifierMask = mods; return i }
        func own(_ t: String, _ k: String, _ f: @escaping () -> Void) -> NSMenuItem { let i = ClosureItem(t, f); i.keyEquivalent = k; return i }
        menu("Aasmaan Media", [own("Check for Updates…", "") { self.show(.settings); Task { await Updater.shared.checkEngine(); await Updater.shared.checkApp() } },
            own("Settings…", ",") { self.show(.settings) }, .separator(), std("Hide Aasmaan Media", #selector(NSApplication.hide(_:)), "h"), std("Quit Aasmaan Media", #selector(NSApplication.terminate(_:)), "q")])
        menu("Edit", [std("Undo", Selector(("undo:")), "z"), std("Redo", Selector(("redo:")), "z", [.command, .shift]), .separator(), std("Cut", #selector(NSText.cut(_:)), "x"), std("Copy", #selector(NSText.copy(_:)), "c"), std("Paste", #selector(NSText.paste(_:)), "v"), std("Select All", #selector(NSText.selectAll(_:)), "a")])
        menu("Go", [own("Back", "[") { if self.model.tab != .web { self.model.tab = .web } else { self.web?.back() } }, own("Reload", "r") { self.model.tab = .web; self.web?.view.reload() }, own("Home", "H") { self.openPage(Http.shared.base + "/") }, .separator(),
            own("Apps", "1") { self.show(.apps) }, own("Downloads", "2") { self.show(.downloads) }])
        menu("Window", [std("Minimize", #selector(NSWindow.performMiniaturize(_:)), "m"), std("Close", #selector(NSWindow.performClose(_:)), "w"), std("Enter Full Screen", #selector(NSWindow.toggleFullScreen(_:)), "f", [.command, .control])])
        NSApp.mainMenu = main
    }
}

@main struct Main {
    @MainActor static func main() {
        let app = NSApplication.shared
        let delegate = AppDelegate()
        app.delegate = delegate
        app.setActivationPolicy(.regular)
        withExtendedLifetime(delegate) { app.run() }
    }
}
