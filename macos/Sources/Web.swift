// The multiplexer in a web view, unchanged, plus `window.MuxNative`.
// The pages call it synchronously, so it travels over `prompt()`.
import AppKit
import WebKit
import SwiftUI

let bridgeScript = """
(() => {
  const call = (m, ...a) => { const r = window.prompt("__muxnative__", JSON.stringify({ m, a })); return r === null ? null : JSON.parse(r).v; };
  const names = ["version","capabilities","enqueue","status","cancel","pause","resume","openOffline","downloads","playDownload","playLocal","badges","play","openExternal","defaultPlayer","registerApp","notify","alert","openSettings"];
  const n = {};
  for (const m of names) n[m] = (...a) => call(m, ...a);
  Object.defineProperty(window, "MuxNative", { value: Object.freeze(n) });
  const style = () => { if (document.getElementById("shell-no-launcher")) return; const s = document.createElement("style"); s.id = "shell-no-launcher"; s.textContent = "#mux-launcher{display:none!important}"; (document.head || document.documentElement).appendChild(s); };
  document.addEventListener("DOMContentLoaded", style);
  const log = (e) => { const m = String(e && (e.message || e.reason && e.reason.message || e.reason) || ""); if (/Failed to fetch dynamically imported module|Importing a module script failed|Failed to load module script/.test(m)) window.prompt("__muxnative__", JSON.stringify({ m: "__broken", a: [] })); };
  addEventListener("error", log); addEventListener("unhandledrejection", log);
})();
"""

let badgeScript = #"""
(() => {
  if (window.__aasmaanBadges || !window.MuxNative) return;
  window.__aasmaanBadges = true;
  const strip = (p) => p.replace(/^\/app\/[\w-]+/, "").replace(/^\/s\/[^\/]+/, "");
  const draw = () => {
    let list = [];
    try { list = JSON.parse(MuxNative.badges() || "[]"); } catch (e) { return; }
    const byPage = new Map(), byKey = new Map();
    for (const d of list) { if (d.key) byKey.set(d.key, d); for (const p of d.pages) if (!byPage.has(p) || d.done) byPage.set(p, d); }
    const wanted = new Map();
    const want = (img, d) => { const box = img && img.parentElement; if (box) wanted.set(box, d); };
    for (const a of document.querySelectorAll("a[href]")) { let path; try { path = strip(new URL(a.href, location.href).pathname); } catch (e) { continue; } const d = byPage.get(path); if (d) want(a.querySelector("img"), d); }
    for (const box of document.querySelectorAll("[data-aasmaan-key]")) { const d = byKey.get(box.getAttribute("data-aasmaan-key")); if (d) wanted.set(box, d); }
    const here = byPage.get(strip(location.pathname));
    if (here) want([...document.querySelectorAll("img")].find((i) => i.offsetWidth >= 90 && i.offsetHeight > i.offsetWidth * 1.2), here);
    for (const old of document.querySelectorAll(".aasmaan-dl")) if (!wanted.has(old.parentElement)) old.remove();
    for (const [box, d] of wanted) {
      let tag = box.querySelector(":scope > .aasmaan-dl");
      if (!tag) {
        if (getComputedStyle(box).position === "static") box.style.position = "relative";
        if (getComputedStyle(box).display === "inline") box.style.display = "inline-block";
        tag = document.createElement("span"); tag.className = "aasmaan-dl";
        tag.style.cssText = "position:absolute;left:0;right:0;bottom:0;z-index:30;pointer-events:none;display:block;margin:0;padding:14px 0 0 0;background:linear-gradient(transparent,rgba(0,0,0,.9));text-align:center";
        const words = document.createElement("span");
        words.style.cssText = "display:block;margin:0;padding:0 4px 3px;font:700 10px/14px system-ui,sans-serif;color:#fff;text-shadow:0 1px 2px #000;white-space:nowrap;overflow:hidden;text-overflow:ellipsis";
        const track = document.createElement("span"); track.style.cssText = "display:block;height:5px;margin:0;padding:0;background:rgba(255,255,255,.28)";
        const fill = document.createElement("span"); fill.style.cssText = "display:block;height:5px;margin:0;padding:0";
        track.appendChild(fill); tag.appendChild(words); tag.appendChild(track); box.appendChild(tag);
      }
      const words = tag.firstChild, fill = tag.lastChild.firstChild;
      const text = d.done ? "✓ " + d.label : d.label;
      if (words.textContent !== text) words.textContent = text;
      fill.style.width = Math.round(d.fraction * 100) + "%";
      fill.style.background = d.done ? "#10b981" : "#f59e0b";
    }
  };
  draw();
  setInterval(() => { if (!document.hidden) draw(); }, 1500);
})();
"""#

@MainActor enum Dialogs {
    static func choose(_ title: String, _ text: String, _ buttons: [String]) -> Int {
        let a = NSAlert(); a.messageText = title; a.informativeText = text
        buttons.forEach { a.addButton(withTitle: $0) }
        return a.runModal().rawValue - NSApplication.ModalResponse.alertFirstButtonReturn.rawValue
    }
    static func info(_ title: String, _ text: String) { _ = choose(title, text, ["OK"]) }
    static func credentials(_ title: String, _ text: String) -> (String, String)? {
        let a = NSAlert(); a.messageText = title; a.informativeText = text
        let box = NSView(frame: NSRect(x: 0, y: 0, width: 260, height: 56))
        let user = NSTextField(frame: NSRect(x: 0, y: 30, width: 260, height: 24)); user.placeholderString = "Username"; user.stringValue = Prefs.shared.authUser
        let pass = NSSecureTextField(frame: NSRect(x: 0, y: 0, width: 260, height: 24)); pass.placeholderString = "Password"
        box.addSubview(user); box.addSubview(pass); a.accessoryView = box
        a.addButton(withTitle: "Sign in"); a.addButton(withTitle: "Cancel")
        a.window.initialFirstResponder = user
        return a.runModal() == .alertFirstButtonReturn ? (user.stringValue.trimmingCharacters(in: .whitespaces), pass.stringValue) : nil
    }
}

@MainActor final class WebShell: NSObject, WKNavigationDelegate, WKUIDelegate {
    let view: WKWebView
    private var lastHeal = Date.distantPast
    private var authTries = 0
    private var painted = false
    private var watch = 0
    var onToast: ((String) -> Void)?

    override init() {
        let c = WKWebViewConfiguration()
        c.websiteDataStore = .default()
        c.mediaTypesRequiringUserActionForPlayback = []
        c.preferences.isElementFullscreenEnabled = true
        c.applicationNameForUserAgent = "Version/18.0 Safari/605.1.15 MuxShell/\(appVersion)"
        c.userContentController.addUserScript(WKUserScript(source: bridgeScript, injectionTime: .atDocumentStart, forMainFrameOnly: true))
        view = WKWebView(frame: .zero, configuration: c)
        super.init()
        view.navigationDelegate = self; view.uiDelegate = self
        view.allowsBackForwardNavigationGestures = true
        // A fresh start after every update, so nothing cached by the old build lingers.
        if Prefs.shared.blob("cacheVersion") != appVersion { clearCache(); Prefs.shared.setBlob("cacheVersion", appVersion) }
    }
    private func clearCache(_ then: @escaping () -> Void = {}) {
        let types: Set<String> = [WKWebsiteDataTypeDiskCache, WKWebsiteDataTypeMemoryCache, WKWebsiteDataTypeFetchCache, WKWebsiteDataTypeServiceWorkerRegistrations]
        WKWebsiteDataStore.default().removeData(ofTypes: types, modifiedSince: .distantPast, completionHandler: then)
    }

    func load(_ url: String? = nil) {
        guard let u = URL(string: url ?? Prefs.shared.muxUrl + "/") else { return }
        view.load(URLRequest(url: u))
    }
    func start() {
        Task {
            let code = await Http.shared.probeCode()
            // 401: the server is there and wants a password; the page load asks for it.
            if !(200..<500).contains(code) { AppDelegate.shared?.show(.downloads, offline: true) } else { load() }
        }
    }
    func back() {
        // The page first: an open web player is an overlay, not a history entry.
        var answered = false
        func proceed(_ consumed: Bool) { if answered { return }; answered = true; if !consumed && view.canGoBack { view.goBack() } }
        DispatchQueue.main.asyncAfter(deadline: .now() + 0.7) { proceed(false) }
        view.evaluateJavaScript("!!(window.__aasmaanBack && window.__aasmaanBack())") { r, _ in proceed(r as? Bool == true) }
    }
    func playerClosed() { view.evaluateJavaScript("window.dispatchEvent(new Event('focus'))", completionHandler: nil) }
    var slug: String? {
        guard let u = view.url, Http.shared.isMux(u) else { return nil }
        let s = u.path.split(separator: "/").map(String.init)
        return s.count >= 2 && s[0] == "app" ? s[1] : nil
    }

    // MARK: navigation

    func webView(_ w: WKWebView, didStartProvisionalNavigation n: WKNavigation!) {
        painted = false; watch += 1
        let mine = watch
        DispatchQueue.main.asyncAfter(deadline: .now() + 20) { [weak self] in
            guard let self, mine == self.watch, !self.painted else { return }
            switch Dialogs.choose("The server isn't answering", "The page has not loaded after 20 seconds.", ["Retry", "Downloads", "Keep waiting"]) {
            case 0: self.view.stopLoading(); self.load(self.view.url?.absoluteString)
            case 1: AppDelegate.shared?.show(.downloads)
            default: break
            }
        }
    }
    func webView(_ w: WKWebView, didCommit n: WKNavigation!) { painted = true }
    func webView(_ w: WKWebView, didFinish n: WKNavigation!) {
        painted = true; authTries = 0
        guard Http.shared.isMux(w.url) else { return }
        w.evaluateJavaScript(badgeScript, completionHandler: nil)
        syncHiddenApps()
        Downloads.shared.resumeAllWaiting()
        ProgressStore.shared.sync()
    }
    func webView(_ w: WKWebView, didFailProvisionalNavigation n: WKNavigation!, withError e: Error) {
        painted = true
        let code = (e as NSError).code
        if code != NSURLErrorCancelled && (e as NSError).domain == NSURLErrorDomain && code != NSURLErrorUserCancelledAuthentication { AppDelegate.shared?.show(.downloads, offline: true) }
    }
    func webViewWebContentProcessDidTerminate(_ w: WKWebView) { w.reload() }
    func webView(_ w: WKWebView, decidePolicyFor a: WKNavigationAction) async -> WKNavigationActionPolicy {
        guard let u = a.request.url else { return .cancel }
        if u.scheme == "about" || u.scheme == "blob" || u.scheme == "data" { return .allow }
        if u.scheme == "http" || u.scheme == "https" {
            if Http.shared.isMux(u) || a.targetFrame?.isMainFrame == false { return .allow }
            NSWorkspace.shared.open(u); return .cancel
        }
        // Other schemes leave the app only on a click, never by a script.
        if a.navigationType == .linkActivated && ["mailto", "magnet", "vlc", "iina", "stremio"].contains(u.scheme ?? "") { NSWorkspace.shared.open(u) }
        return .cancel
    }
    func webView(_ w: WKWebView, createWebViewWith c: WKWebViewConfiguration, for a: WKNavigationAction, windowFeatures f: WKWindowFeatures) -> WKWebView? {
        if let u = a.request.url { if Http.shared.isMux(u) { w.load(a.request) } else if u.scheme == "http" || u.scheme == "https" { NSWorkspace.shared.open(u) } }
        return nil
    }
    /// Basic auth from the reverse proxy: the saved pair once, then ask. The server's host only.
    func webView(_ w: WKWebView, respondTo ch: URLAuthenticationChallenge) async -> (URLSession.AuthChallengeDisposition, URLCredential?) {
        let space = ch.protectionSpace
        guard space.authenticationMethod == NSURLAuthenticationMethodHTTPBasic || space.authenticationMethod == NSURLAuthenticationMethodDefault else { return (.performDefaultHandling, nil) }
        let ours = space.host.lowercased() == URL(string: Prefs.shared.muxUrl)?.host?.lowercased()
        if ours && !Prefs.shared.authUser.isEmpty && authTries < 1 { authTries += 1; return (.useCredential, URLCredential(user: Prefs.shared.authUser, password: Prefs.shared.authPass, persistence: .forSession)) }
        guard let (u, p) = Dialogs.credentials("Sign in to \(space.host)", space.realm ?? "") else { return (.cancelAuthenticationChallenge, nil) }
        if ours { Prefs.shared.authUser = u; Prefs.shared.authPass = p; authTries = 1 }
        return (.useCredential, URLCredential(user: u, password: p, persistence: .forSession))
    }

    func webView(_ w: WKWebView, runJavaScriptAlertPanelWithMessage m: String, initiatedByFrame f: WKFrameInfo) async { Dialogs.info(m, "") }
    func webView(_ w: WKWebView, runJavaScriptConfirmPanelWithMessage m: String, initiatedByFrame f: WKFrameInfo) async -> Bool { Dialogs.choose(m, "", ["OK", "Cancel"]) == 0 }
    func webView(_ w: WKWebView, runOpenPanelWith p: WKOpenPanelParameters, initiatedByFrame f: WKFrameInfo) async -> [URL]? {
        let panel = NSOpenPanel(); panel.allowsMultipleSelection = p.allowsMultipleSelection
        return panel.runModal() == .OK ? panel.urls : nil
    }
    func webView(_ w: WKWebView, runJavaScriptTextInputPanelWithPrompt prompt: String, defaultText: String?, initiatedByFrame f: WKFrameInfo, completionHandler: @escaping (String?) -> Void) {
        guard prompt == "__muxnative__" else {
            let a = NSAlert(); a.messageText = prompt
            let t = NSTextField(frame: NSRect(x: 0, y: 0, width: 260, height: 24)); t.stringValue = defaultText ?? ""; a.accessoryView = t
            a.addButton(withTitle: "OK"); a.addButton(withTitle: "Cancel")
            completionHandler(a.runModal() == .alertFirstButtonReturn ? t.stringValue : nil); return
        }
        // Only the multiplexer's own origin, in the main frame.
        let o = f.securityOrigin
        let origin = URL(string: "\(o.protocol)://\(o.host)" + (o.port > 0 ? ":\(o.port)" : ""))
        guard f.isMainFrame, Http.shared.isMux(origin), let d = defaultText?.data(using: .utf8),
              let q = (try? JSONSerialization.jsonObject(with: d)) as? [String: Any], let m = q["m"] as? String else { completionHandler(nil); return }
        let value = Bridge(shell: self).call(m, q["a"] as? [Any] ?? [])
        let out = (try? JSONSerialization.data(withJSONObject: ["v": value ?? NSNull()])) ?? Data()
        completionHandler(String(decoding: out, as: UTF8.self))
    }

    func heal() {
        guard Date().timeIntervalSince(lastHeal) > 60 else { return }
        lastHeal = Date()
        clearCache { self.view.evaluateJavaScript("(async()=>{for(const r of await navigator.serviceWorker?.getRegistrations()??[])await r.unregister();for(const k of await window.caches?.keys()??[])await caches.delete(k);location.reload()})()", completionHandler: nil) }
    }

    /// One list of hidden apps for the native Apps screen and the web picker.
    func syncHiddenApps() {
        guard Http.shared.isMux(view.url) else { return }
        let apps = MuxApps.shared
        if apps.hiddenDirty {
            let onPicker = view.url?.path.trimmingCharacters(in: CharacterSet(charactersIn: "/")) == "apps"
            view.evaluateJavaScript("(()=>{try{var k=\"mux.device.v1\";var s=JSON.parse(localStorage.getItem(k)||\"{}\");s.hidden=\(encodeString(apps.hidden.sorted()));localStorage.setItem(k,JSON.stringify(s));return true}catch(e){return false}})()") { r, _ in
                if r as? Bool == true { apps.hiddenDirty = false; if onPicker { self.view.reload() } }
            }
        } else {
            view.evaluateJavaScript("(()=>{try{return JSON.parse(localStorage.getItem(\"mux.device.v1\")||\"{}\").hidden||null}catch(e){return null}})()") { r, _ in
                if let s = r as? [String] { apps.adoptHidden(s) }
            }
        }
    }
}

/// `window.MuxNative`: a request may only name the app whose page is calling.
@MainActor struct Bridge {
    let shell: WebShell
    private var caller: String? { shell.slug }
    private func appOk(_ a: String) -> Bool { caller == nil || caller == a }
    private func prefixed(_ u: String) -> String {
        if u.contains("://") { return u }
        guard let c = caller else { return Http.shared.absolute(u) }
        return Http.shared.absolute(u.hasPrefix("/app/") ? u : "/app/\(c)" + (u.hasPrefix("/") ? "" : "/") + u)
    }
    private func normalise(_ r: DownloadRequest) -> DownloadRequest? {
        var out = r
        if out.app.isEmpty { out.app = caller ?? "app" }
        guard appOk(out.app) else { return nil }
        out.resolve = prefixed(out.resolve); out.poster = out.poster.map(prefixed)
        return out
    }
    private func parsePlay(_ s: String) -> PlayRequest? {
        guard var r = decode(PlayRequest.self, Data(s.utf8)) else { return nil }
        if r.app.isEmpty { r.app = caller ?? "" }
        guard appOk(r.app) else { return nil }
        func part(_ p: PlayPart) -> PlayPart { var x = p; x.url = p.url.isEmpty ? "" : prefixed(p.url); x.audioUrl = p.audioUrl.map(prefixed); return x }
        r.poster = r.poster.map(prefixed); r.parts = r.parts.map(part)
        // A page may not name files on this Mac.
        if (r.parts + r.routes.flatMap { $0.parts }).contains(where: { !$0.url.isEmpty && !$0.url.hasPrefix("http://") && !$0.url.hasPrefix("https://") }) { return nil }
        r.subtitles = r.subtitles.map { var x = $0; x.url = prefixed($0.url); return x }
        r.qualities = r.qualities.map { var x = $0; x.url = prefixed($0.url); return x }
        r.fallbacks = r.fallbacks.map(prefixed); r.directResolve = r.directResolve.map(prefixed); r.statusUrl = r.statusUrl.map(prefixed)
        r.routes = r.routes.map { var x = $0; x.parts = x.parts.map(part); return x }
        r.progressUrl = r.progressUrl.map(prefixed); r.nextUrl = r.nextUrl.map(prefixed); r.ytBundles = r.ytBundles.map(prefixed)
        r.localKey = nil; r.downloadId = nil
        r.download = r.download.flatMap { d in var x = d; if x.app.isEmpty { x.app = r.app }; return normalise(x) }
        return r
    }
    private var currentPage: String? { Sources.titlePage(shell.view.url?.path) }

    private func playCopies(_ app: String, _ key: String, _ startAt: Double?, _ progressUrl: String?) -> Bool {
        if key.isEmpty { return false }
        let store = Downloads.shared
        var all = store.versions(app, key)
        if key.hasPrefix("media:") {
            let pages = Set(["/details/riven/\(key.dropFirst(6))", currentPage].compactMap { $0 })
            all = store.titles().filter { g in g[0].meta.request.app == app && g.contains { $0.meta.request.key == key || !store.pagesOf($0).isDisjoint(with: pages) } }.flatMap { $0 }
        }
        let copies = store.ordered(all).filter(LocalPlayback.playable)
        if copies.isEmpty { return false }
        if let p = currentPage { copies.forEach { store.seenOn($0.id, p) } }
        // After the page has its answer: a dialog or the player must not run inside prompt().
        DispatchQueue.main.async {
            var pick = 0
            if copies.count > 1 { pick = Dialogs.choose("Play which source?", "", copies.map { LocalPlayback.describe($0) } + ["Cancel"]) }
            guard pick < copies.count, let e = store.get(copies[pick].id), var r = LocalPlayback.request(e, fromStart: false) else { return }
            if e.meta.state == .QUEUED { store.resume(e.id) }
            r.startAt = copies.count > 1 && startAt != 0 ? nil : startAt
            r.progressUrl = e.meta.request.key == key ? (progressUrl ?? r.progressUrl) : nil
            if Prefs.shared.defaultPlayer == "external" && e.meta.state == .DONE { ExternalPlayer.open(r) } else { Player.play(r) }
        }
        return true
    }

    private func rows(_ list: [Downloads.Entry], full: Bool) -> String {
        let store = Downloads.shared
        let out: [[String: Any]] = list.map { e in
            let m = e.meta, now = store.live[e.id]
            var o: [String: Any] = ["id": m.id, "key": m.request.key, "title": m.request.title, "state": m.state.rawValue.lowercased(), "done": now?.done ?? m.bytesDone, "total": now?.total ?? m.bytesTotal]
            if let x = m.error { o["error"] = x }
            if full {
                o["speed"] = now?.rate ?? 0; o["playable"] = LocalPlayback.playable(e); o["files"] = m.parts.count
                o["section"] = m.request.section ?? ""; o["addedAt"] = m.createdAt
                if let x = m.route { o["route"] = Sources.routeText(x) }
                if let x = m.request.poster { o["poster"] = x }
                if let x = m.request.metaString("page") { o["page"] = x }
                if let x = m.request.metaString("site") { o["group"] = x }
                if let s = ProgressStore.shared.get(m.request.app, m.request.key) { o["position"] = s.position; o["duration"] = s.duration }
            }
            return o
        }
        return json(out)
    }
    private func json(_ o: Any) -> String { String(decoding: (try? JSONSerialization.data(withJSONObject: o)) ?? Data("[]".utf8), as: UTF8.self) }

    private func badges() -> String {
        let store = Downloads.shared
        let mine = store.all.filter { (caller == nil || $0.meta.request.app == caller) && !($0.meta.superseded && $0.meta.state != .DONE) }
        func badge(_ files: [Downloads.Entry], _ pages: [String], _ key: String?) -> [String: Any] {
            let s = Sources.status(files.map { store.progressOf($0) })
            var o: [String: Any] = ["done": s.complete, "fraction": s.fraction, "label": s.label, "pages": pages]
            if let key { o["key"] = key }
            return o
        }
        var out: [[String: Any]] = []
        let episodes = mine.filter { store.isEpisode($0) }
        for g in store.titles(mine.filter { !store.isEpisode($0) }) {
            out.append(badge([g.first { $0.meta.state == .DONE } ?? g[0]], Array(Set(g.flatMap { store.pagesOf($0) })), nil))
        }
        for (_, files) in Dictionary(grouping: episodes, by: { $0.meta.request.app + "|" + store.posterPages($0).sorted().joined(separator: ",") }) { out.append(badge(files, Array(store.posterPages(files[0])), nil)) }
        for e in episodes { out.append(badge([e], [], e.meta.request.key)) }
        return json(out)
    }

    func call(_ m: String, _ a: [Any]) -> Any? {
        func s(_ i: Int) -> String { i < a.count ? a[i] as? String ?? "" : "" }
        let store = Downloads.shared
        func owned(_ id: String) -> Bool { store.get(id).map { appOk($0.meta.request.app) } ?? false }
        switch m {
        case "version": return 1
        case "capabilities": return "[\"download\",\"play\",\"external\",\"offline\",\"pip\",\"subtitles\",\"quality\",\"clearkey\",\"bottombar\",\"audiourl\",\"ytlookup\"]"
        case "enqueue":
            let t = s(0).trimmingCharacters(in: .whitespacesAndNewlines), d = Data(t.utf8)
            let list = t.hasPrefix("[") ? decode([DownloadRequest].self, d) : decode(DownloadRequest.self, d).map { [$0] }
            guard let list else { return "" }
            let ids = list.compactMap(normalise).map { store.enqueue($0) }
            if ids.count == 1, let p = currentPage { store.seenOn(ids[0], p) }
            shell.onToast?((ids.count == 1 ? "Download queued" : "\(ids.count) downloads queued") + (Prefs.shared.unmeteredOnly ? " (unmetered networks only)" : ""))
            return json(ids)
        case "status": return appOk(s(0)) ? rows(store.forApp(s(0)), full: false) : "[]"
        case "downloads": return appOk(s(0)) ? rows(store.forApp(s(0)), full: true) : "[]"
        case "cancel": if owned(s(0)) { store.delete(s(0)) }; return nil
        case "pause": if owned(s(0)) { store.pause(s(0)) }; return nil
        case "resume": if owned(s(0)) { store.resume(s(0)) }; return nil
        case "openOffline":
            let slug = s(0).isEmpty ? caller : s(0)
            DispatchQueue.main.async {
                AppDelegate.shared?.show(.downloads, app: slug)
                // An app's /downloads page is only a doorway: step it off the history.
                if shell.view.url?.path.hasSuffix("/downloads") == true && shell.view.canGoBack { shell.view.goBack() }
            }
            return nil
        case "playDownload":
            guard owned(s(0)), let e = store.get(s(0)), LocalPlayback.playable(e), let r = LocalPlayback.request(e, fromStart: false) else { return false }
            if e.meta.state == .QUEUED { store.resume(e.id) }
            DispatchQueue.main.async { Player.play(r) }
            return true
        case "playLocal":
            let at = a.count > 2 ? (a[2] as? NSNumber)?.doubleValue ?? -1 : -1
            return appOk(s(0)) && playCopies(s(0), s(1), at >= 0 ? at : nil, Manifests.shared.all[s(0)]?.progress)
        case "badges": return badges()
        case "play":
            guard let r = parsePlay(s(0)) else { return false }
            if let d = r.download, playCopies(d.app, d.key, r.startAt, r.progressUrl) { return true }
            DispatchQueue.main.async {
                if let v = r.ytId { if Prefs.shared.youtubeMode == "youtube" { ExternalPlayer.youtube(v) } else { Player.play(r) } }
                else if Prefs.shared.defaultPlayer == "external" { ExternalPlayer.open(r) } else { Player.play(r) }
            }
            return true
        case "openExternal":
            guard let r = parsePlay(s(0)) else { return false }
            DispatchQueue.main.async { ExternalPlayer.open(r) }
            return true
        case "defaultPlayer": return Prefs.shared.defaultPlayer
        case "registerApp":
            guard var man = decode(AppManifest.self, Data(s(0).utf8)) else { return nil }
            if man.app.isEmpty { man.app = caller ?? "app" }
            if appOk(man.app) { man.progress = man.progress.map(prefixed); man.keepAlive = man.keepAlive.map(prefixed); Manifests.shared.register(man); store.adopt(man.app) }
            return nil
        case "notify": shell.onToast?(String(s(0).prefix(120))); return nil
        case "alert": let t = String(s(0).prefix(200)), x = String(s(1).prefix(600)); DispatchQueue.main.async { Dialogs.info(t, x) }; return nil
        case "openSettings": DispatchQueue.main.async { AppDelegate.shared?.show(.settings) }; return nil
        case "__broken": shell.heal(); return nil
        default: return nil
        }
    }
}
