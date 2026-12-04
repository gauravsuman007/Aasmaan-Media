// The downloads screen: what is on this Mac, drawn from the sidecars, with no network needed.
import SwiftUI
import AppKit

enum Palette {
    static func c(_ h: UInt32) -> Color { Color(.sRGB, red: Double(h >> 16 & 255) / 255, green: Double(h >> 8 & 255) / 255, blue: Double(h & 255) / 255) }
    static let background = c(0x121113), foreground = c(0xC1C1C1), strong = c(0xF2F2F2), primary = c(0xE78A53), muted = c(0x222222)
    static let panel = c(0x1B1A1D), control = c(0x2B292E), field = c(0x0E0D0F), border = c(0x4A474F)
    static let hint = c(0x6A6770), mutedText = c(0x888888), danger = c(0xF87171), imdb = c(0xF5C518), ofAccent = c(0x38BDF8)
    static func hex(_ s: String?) -> Color? { guard let s, s.hasPrefix("#"), s.count == 7, let v = UInt32(s.dropFirst(), radix: 16) else { return nil }; return c(v) }
}

let activeStates: [DownloadState] = [.QUEUED, .PREPARING, .DOWNLOADING]
let stoppedStates: [DownloadState] = [.PAUSED, .ERROR, .NEEDS_LOGIN]

struct PosterBar: View {
    let s: Sources.Status
    var body: some View {
        VStack(spacing: 2) {
            Text(s.complete ? "✓ \(s.label)" : s.label).font(.system(size: 10, weight: .bold)).foregroundStyle(.white)
            GeometryReader { g in ZStack(alignment: .leading) { Color.white.opacity(0.28); (s.complete ? Palette.c(0x10B981) : Palette.c(0xF59E0B)).frame(width: g.size.width * s.fraction) } }.frame(height: 5)
        }.padding(.top, 12).background(LinearGradient(colors: [.clear, .black.opacity(0.9)], startPoint: .top, endPoint: .bottom))
    }
}

struct Art: View {
    let image: NSImage?; let label: String
    var body: some View {
        Color.clear.overlay {
            if let image { Image(nsImage: image).resizable().scaledToFill() }
            else { ZStack { Palette.muted; Text(label).multilineTextAlignment(.center).padding(8).foregroundStyle(Palette.mutedText) } }
        }.clipped()
    }
}

@MainActor final class OfflineModel: ObservableObject {
    @Published var app: String? // nil = All
    @Published var section = ""
    @Published var title: String? // a download id
    @Published var show: String?
    @Published var creator: String?
    @Published var online = false
    @Published var season: Int?
    private var images: [String: NSImage] = [:]
    private var version = -1
    func art(_ list: [Downloads.Entry], _ name: String) -> NSImage? {
        if version != Downloads.shared.artVersion { images = [:]; version = Downloads.shared.artVersion }
        for e in list {
            let key = e.id + name
            if let i = images[key] { return i }
            if let i = Downloads.shared.art(e, name) { images[key] = i; return i }
        }
        return nil
    }
    func check() { Task { online = await Http.shared.reachable(); if online { Downloads.shared.enrichAll(); ProgressStore.shared.sync() } } }
}

struct OfflineView: View {
    @ObservedObject var m: OfflineModel
    @ObservedObject var store = Downloads.shared
    @ObservedObject var manifests = Manifests.shared
    @ObservedObject var locks = AppLocks.shared
    @State private var pin = ""
    @State private var pinError = ""

    private var slugs: [String] { var seen = Set<String>(); return store.all.map { $0.meta.request.app }.filter { seen.insert($0).inserted }.sorted() }
    private func name(_ s: String) -> String { manifests.all[s]?.name ?? store.all.first { $0.meta.request.app == s }?.meta.appName ?? s }
    private var locked: Set<String> { Set(slugs.filter { locks.isLocked($0) }) }
    private var unlocked: [Downloads.Entry] { store.all.filter { !locked.contains($0.meta.request.app) } }
    private func showOf(_ e: Downloads.Entry) -> String { e.meta.request.app + "|" + (e.meta.request.metaString("show") ?? e.meta.request.key) }
    private func titleOf(_ e: Downloads.Entry) -> String { let t = e.meta.details?.title ?? ""; return t.isEmpty ? e.meta.request.title : t }
    private func creatorName(_ e: Downloads.Entry) -> String { let t = e.meta.creator?.title ?? ""; return !t.isEmpty ? t : e.meta.request.metaString("performer") ?? e.meta.request.metaString("site") ?? "Unknown creator" }
    private func status(_ f: [Downloads.Entry]) -> Sources.Status { Sources.status(f.map { store.progressOf($0) }) }
    private func number(_ e: Downloads.Entry, _ k: String) -> Int { e.meta.request.metaString(k).flatMap { Int($0) } ?? 0 }

    var body: some View {
        Group {
            if let id = m.title, let e = unlocked.first(where: { $0.id == id }) { titlePage(e) }
            else if let show = m.show, case let eps = unlocked.filter({ store.isEpisode($0) && showOf($0) == show }), !eps.isEmpty { showPage(eps) }
            else if let c = m.creator, case let list = unlocked.filter({ $0.meta.request.section == "onlyfans" && creatorName($0) == c }), !list.isEmpty { creatorPage(c, list) }
            else { shelf }
        }
        .frame(maxWidth: .infinity, maxHeight: .infinity).background(Palette.background).foregroundStyle(Palette.foreground).environment(\.colorScheme, .dark)
        .onAppear { m.check() }
        .onContinuousHover { _ in m.app.map { locks.touch($0) } }
    }

    private var shelf: some View {
        VStack(alignment: .leading, spacing: 10) {
            HStack {
                VStack(alignment: .leading) {
                    Text("Downloads").font(.title.bold()).foregroundStyle(Palette.strong)
                    Text(m.online ? "Online" : "Offline · showing what is on this Mac").font(.caption).foregroundStyle(m.online ? Palette.c(0x7BD88F) : Palette.mutedText)
                }
                Spacer()
                let running = unlocked.filter { activeStates.contains($0.meta.state) }
                let stopped = unlocked.filter { stoppedStates.contains($0.meta.state) && !$0.meta.superseded }
                if !running.isEmpty { Button("Pause all (\(running.count))") { running.forEach { store.pause($0.id) } } }
                if !stopped.isEmpty { Button("Resume all (\(stopped.count))") { stopped.forEach { store.resume($0.id) } } }
                if m.online { Button("Go online") { AppDelegate.shared?.goOnline() } } else { Button("Retry") { m.check() } }
                Button("Rescan folder") { store.rescan() }
                Button("Show in Finder") { NSWorkspace.shared.open(store.root) }
            }
            if store.all.isEmpty { Spacer(); Text("Nothing downloaded yet.\nUse Download on any title in an app.").multilineTextAlignment(.center).frame(maxWidth: .infinity); Spacer() }
            else {
                ScrollView(.horizontal) { HStack {
                    ForEach(slugs, id: \.self) { s in chip(name(s), m.app == s, Palette.hex(manifests.all[s]?.color)) { m.app = s; m.section = ""; pin = ""; pinError = "" } }
                    chip("All", m.app == nil, nil) { m.app = nil }
                } }
                if let a = m.app, locked.contains(a) { lockPad(a) }
                else {
                    if m.app == nil && !locked.isEmpty { Text("\(locked.map(name).sorted().joined(separator: ", ")) downloads are locked. Open that tab to unlock.").font(.caption) }
                    grid
                }
            }
            let used = store.all.reduce(Int64(0)) { $0 + LocalPlayback.sizeOf($1) }
            let free = (try? store.root.resourceValues(forKeys: [.volumeAvailableCapacityForImportantUsageKey]).volumeAvailableCapacityForImportantUsage) ?? 0
            Text("\(humanBytes(used)) downloaded · \(humanBytes(free)) free · \(store.root.path)").font(.caption).foregroundStyle(Palette.mutedText)
        }.padding(16)
    }
    private func chip(_ t: String, _ on: Bool, _ color: Color?, _ f: @escaping () -> Void) -> some View {
        Button(action: f) { HStack(spacing: 6) { if let color { Circle().fill(color).frame(width: 8, height: 8) }; Text(t) }.padding(.horizontal, 12).padding(.vertical, 5).background(on ? Palette.primary.opacity(0.35) : Palette.control, in: Capsule()).overlay(Capsule().strokeBorder(on ? Palette.primary : Palette.border)).contentShape(Capsule()) }.buttonStyle(.plain)
    }
    private func lockPad(_ app: String) -> some View {
        VStack(spacing: 12) {
            Image(systemName: "lock.fill").font(.largeTitle)
            Text("\(name(app)) downloads are locked")
            ThemeField(label: "", prompt: "PIN", text: $pin, secure: true, submit: { submit(app) }).frame(width: 200)
            Button("Unlock") { submit(app) }.buttonStyle(ThemeButton(primary: true))
            Text(pinError).foregroundStyle(Palette.danger)
        }.frame(maxWidth: .infinity, maxHeight: .infinity)
    }
    private func submit(_ app: String) { let p = pin; pin = ""; Task { pinError = await locks.unlock(app, p) ?? "" } }

    private var sections: [ManifestSection] { m.app.map { manifests.resolved($0, name($0)).sections } ?? [] }
    private var shown: [Downloads.Entry] {
        let secs = sections
        let sec = secs.first { $0.id == m.section } ?? secs.first
        let known = Set(secs.map { $0.id })
        var list = unlocked.filter { m.app == nil || $0.meta.request.app == m.app }
        if let sec, secs.count > 1 { list = list.filter { e in (e.meta.request.section.flatMap { known.contains($0) ? $0 : nil } ?? secs[0].id) == sec.id } }
        return sec?.sort == "title" ? list.sorted { titleOf($0).lowercased() < titleOf($1).lowercased() } : list.sorted { $0.meta.createdAt > $1.meta.createdAt }
    }
    private let columns = [GridItem(.adaptive(minimum: 150, maximum: 200), spacing: 14, alignment: .top)]
    private var grid: some View {
        VStack(alignment: .leading) {
            let secs = sections
            if secs.count > 1 { HStack { ForEach(secs, id: \.id) { s in chip(s.label, (m.section.isEmpty ? secs[0].id : m.section) == s.id, nil) { m.section = s.id } } } }
            ScrollView {
                LazyVGrid(columns: columns, spacing: 18) {
                    if (m.section.isEmpty ? secs.first?.id : m.section) == "onlyfans" {
                        let creators = Dictionary(grouping: shown, by: creatorName).sorted { $0.key.lowercased() < $1.key.lowercased() }
                        ForEach(creators, id: \.key) { c, list in creatorTile(c, list) }
                    } else {
                        ForEach(cards, id: \.id) { card in card }
                    }
                }.padding(.top, 6)
            }
        }
    }
    /// One card per film, however many sources it has, and one per programme.
    private var cards: [Card] {
        let wanted = Set(shown.map { $0.id }), position = Dictionary(shown.enumerated().map { ($1.id, $0) }, uniquingKeysWith: { a, _ in a })
        let groups = store.titles(unlocked).filter { g in g.contains { wanted.contains($0.id) } }.sorted { a, b in a.compactMap { position[$0.id] }.min() ?? .max < b.compactMap { position[$0.id] }.min() ?? .max }
        var seen = Set<String>()
        return groups.compactMap { g in
            let first = g[0]
            if !store.isEpisode(first) {
                let focus = g.first { activeStates.contains($0.meta.state) } ?? first
                let best = g.first { $0.meta.state == .DONE } ?? focus
                let under = [focus.meta.details?.studio ?? focus.meta.request.metaString("source") ?? focus.meta.request.metaString("site"), focus.meta.details?.date.map { String($0.prefix(4)) }].compactMap { $0 }.joined(separator: " · ")
                return Card(id: first.id, image: m.art([focus], "poster"), title: titleOf(focus), under: under, status: status([best]), files: [focus], sources: g.count) { m.title = first.id }
            }
            let show = showOf(first)
            if !seen.insert(show).inserted { return nil }
            let files = unlocked.filter { store.isEpisode($0) && showOf($0) == show }
            let seasons = Set(files.map { number($0, "season") }).count
            return Card(id: "show:" + show, image: m.art(files, "poster"), title: showName(files), under: "\(seasons) season\(seasons == 1 ? "" : "s") · \(files.count) episode\(files.count == 1 ? "" : "s")", status: status(files), files: files, sources: 1) { m.show = show; m.season = nil }
        }
    }
    private func showName(_ f: [Downloads.Entry]) -> String { f.compactMap { $0.meta.details?.title }.first { !$0.isEmpty } ?? f[0].meta.request.metaString("showTitle") ?? f[0].meta.request.title }

    struct Card: View, Identifiable {
        let id: String; let image: NSImage?; let title: String; let under: String; let status: Sources.Status; let files: [Downloads.Entry]; let sources: Int; let open: () -> Void
        var body: some View {
            VStack(alignment: .leading, spacing: 4) {
                Art(image: image, label: title).aspectRatio(2 / 3, contentMode: .fit)
                    .overlay(alignment: .bottom) { PosterBar(s: status) }
                    .overlay(alignment: .topTrailing) { Transport(files: files).padding(6) }
                    .overlay(alignment: .topLeading) { if sources > 1 { Text("\(sources)").font(.headline).foregroundStyle(.black).frame(width: 26, height: 26).background(Palette.primary, in: Circle()).padding(6) } }
                    .clipShape(RoundedRectangle(cornerRadius: 8))
                Text(title).lineLimit(2).foregroundStyle(Palette.strong)
                if !under.isEmpty { Text(under).font(.caption).foregroundStyle(Palette.mutedText).lineLimit(1) }
            }.contentShape(Rectangle()).onTapGesture(perform: open)
        }
    }
    /// Pause everything running in a group; otherwise resume what stopped.
    struct Transport: View {
        let files: [Downloads.Entry]
        var body: some View {
            let running = files.filter { activeStates.contains($0.meta.state) }, stopped = files.filter { stoppedStates.contains($0.meta.state) && !$0.meta.superseded }
            if !running.isEmpty || !stopped.isEmpty {
                Button { running.isEmpty ? stopped.forEach { Downloads.shared.resume($0.id) } : running.forEach { Downloads.shared.pause($0.id) } } label: {
                    Image(systemName: running.isEmpty ? "play.fill" : "pause.fill").foregroundStyle(.white).frame(width: 34, height: 34).background(.black.opacity(0.85), in: Circle())
                }.buttonStyle(.plain)
            }
        }
    }

    // MARK: pages

    private func back(_ f: @escaping () -> Void) -> some View { Button("‹ Downloads", action: f) }
    private func hero(_ image: NSImage?) -> some View {
        Group { if let image { Color.clear.frame(height: 260).overlay { Image(nsImage: image).resizable().scaledToFill().opacity(0.6) }.clipped() } }
    }
    private func play(_ e: Downloads.Entry, fromStart: Bool) {
        guard let r = LocalPlayback.request(e, fromStart: fromStart) else { return }
        if e.meta.state == .QUEUED { store.resume(e.id) }
        if Prefs.shared.defaultPlayer == "external" && e.meta.state == .DONE { ExternalPlayer.open(r) } else { Player.play(r) }
    }
    private func confirmDelete(_ what: String, _ files: [Downloads.Entry]) {
        if Dialogs.choose("Delete", "Delete \(what) from this Mac? This cannot be undone.", ["Delete", "Cancel"]) == 0 { files.forEach { store.delete($0.id) } }
    }
    private func stateLabel(_ e: Downloads.Entry) -> String {
        switch e.meta.state {
        case .QUEUED: return Prefs.shared.unmeteredOnly ? "Waiting for an unmetered network or its turn" : "Queued"
        case .PREPARING: return "Server is preparing…"
        case .DOWNLOADING: return "Downloading"
        case .PAUSED: return "Paused"
        case .NEEDS_LOGIN: return "Sign in to \(e.meta.appName)"
        case .ERROR: return "Failed: \(e.meta.error ?? "")"
        case .DONE: return "Downloaded to this Mac and ready to play."
        }
    }
    @ViewBuilder private func actions(_ e: Downloads.Entry) -> some View {
        if activeStates.contains(e.meta.state) { Button("Pause") { store.pause(e.id) } }
        if stoppedStates.contains(e.meta.state) && !e.meta.superseded { Button("Resume download") { store.resume(e.id) } }
        if e.meta.state == .DONE {
            Button("Open in…") { if let r = LocalPlayback.request(e, fromStart: false) { ExternalPlayer.open(r) } }
            Button("Show in Finder") { if let p = e.meta.parts.first { NSWorkspace.shared.activateFileViewerSelecting([store.dirOf(e).appendingPathComponent(p.filename)]) } }
            if e.meta.request.metaString("kind") == nil {
                Button("Download the current version too") {
                    Task { do { let added = try await store.addVersion(e); Dialogs.info(added ? "Downloading another version" : "You already have the current version", "") } catch { Dialogs.info("Could not check", error.localizedDescription) } }
                }.disabled(!m.online)
            }
        }
        // The app's own offline actions: built-ins and links, never app code.
        ForEach(manifests.resolved(e.meta.request.app, e.meta.appName).actions.filter { $0.builtin == "open" && $0.url != nil }, id: \.id) { a in
            Button(a.label) { if a.confirm && Dialogs.choose(a.label, "", ["OK", "Cancel"]) != 0 { return }; AppDelegate.shared?.openPage(Http.shared.absolute(a.url!)) }.disabled(a.online && !m.online)
        }
        Button("Delete from this Mac", role: .destructive) { confirmDelete("\"\(titleOf(e))\"", [e]) }
    }

    private func titlePage(_ e: Downloads.Entry) -> some View {
        let sources = store.sourcesOf(e.id)
        let src = sources.first { activeStates.contains($0.meta.state) } ?? sources.first ?? e
        let d = sources.compactMap { $0.meta.details }.first
        let resume = LocalPlayback.progressOf(src)?.position
        let facts = [d?.studio, src.meta.request.metaString("performer"), d?.date, d?.runtime.map { clock($0) }, d?.imdbRating.map { String(format: "IMDb %.1f", $0) }, d?.rating.map { String(format: "★ %.1f", $0) }].compactMap { $0 }
        return ScrollView {
            VStack(alignment: .leading, spacing: 14) {
                back { m.title = nil }
                hero(m.art(sources, "backdrop"))
                HStack(alignment: .top, spacing: 28) {
                    Art(image: m.art(sources, "poster"), label: titleOf(e)).frame(width: 220, height: 330).overlay(alignment: .bottom) { PosterBar(s: status([src])) }.clipShape(RoundedRectangle(cornerRadius: 8))
                    VStack(alignment: .leading, spacing: 10) {
                        Text(titleOf(e)).font(.system(size: 30, weight: .black)).foregroundStyle(Palette.strong).textSelection(.enabled)
                        Text(facts.joined(separator: "  ·  ")).font(.callout)
                        if let t = d?.description { Text(t).foregroundStyle(Palette.mutedText).textSelection(.enabled) }
                        if let tags = d?.tags, !tags.isEmpty { Text(tags.joined(separator: " · ")).font(.caption) }
                        HStack {
                            if LocalPlayback.playable(src) {
                                Button(resume.map { $0 > 30 ? "Resume \(clock($0))" : "Play" } ?? "Play") { play(src, fromStart: false) }.buttonStyle(ThemeButton(primary: true))
                                if (resume ?? 0) > 30 { Button("Start over") { play(src, fromStart: true) } }
                            }
                        }
                        HStack { actions(src) }
                        Text(stateLabel(src)).font(.callout).foregroundStyle(Palette.mutedText)
                        if let l = store.live[src.id] { Text("\(humanBytes(l.done)) of \(humanBytes(l.total)) · \(l.speed)").font(.caption.monospaced()) }
                        else if src.meta.state != .DONE, let x = src.meta.error { Text(x).font(.caption) }
                        if let r = src.meta.route { Text(Sources.routeText(r)).font(.caption).foregroundStyle(r.hasPrefix("Direct") ? Palette.c(0x7BD88F) : Palette.mutedText) }
                        if let n = src.meta.routeNote { Text(n).font(.caption2).foregroundStyle(Palette.mutedText) }
                        if d == nil { Text("Details arrive the next time the server is reachable.").font(.caption) }
                    }
                }
                if let d, !d.cast.isEmpty || !d.directors.isEmpty || !d.facts.isEmpty {
                    if !d.cast.isEmpty { Text("Cast: " + d.cast.joined(separator: ", ")) }
                    if !d.directors.isEmpty { Text("Directed by " + d.directors.joined(separator: ", ")) }
                    ForEach(d.facts, id: \.label) { f in Text("\(f.label): \(f.value)").font(.callout) }
                }
                if sources.count > 1 {
                    Text("Sources on this Mac").font(.title2.bold()).foregroundStyle(Palette.strong)
                    ForEach(sources) { s in
                        HStack {
                            Text(LocalPlayback.describe(s)).font(.callout)
                            Spacer()
                            if LocalPlayback.playable(s) { Button("Play") { play(s, fromStart: false) } }
                            Transport(files: [s])
                            Button("Delete", role: .destructive) { confirmDelete("this source", [s]) }
                        }.padding(10).background(Palette.muted, in: RoundedRectangle(cornerRadius: 8))
                    }
                }
                if src.meta.parts.count > 1 {
                    Text("Files").font(.title2.bold()).foregroundStyle(Palette.strong)
                    ForEach(src.meta.parts, id: \.filename) { p in Text("\(p.done || src.meta.state == .DONE ? "✓" : "…") \(p.filename)  \(p.size.map(humanBytes) ?? "")").font(.callout) }
                }
            }.padding(20)
        }
    }

    private func showPage(_ files: [Downloads.Entry]) -> some View {
        let seasons = Dictionary(grouping: files) { number($0, "season") }
        let d = files.compactMap { $0.meta.details }.max { $0.episodes.count < $1.episodes.count }
        let listed = Dictionary(grouping: d?.episodes ?? []) { $0.season }
        let order = Set(seasons.keys).union(listed.keys).sorted { ($0 == 0 ? Int.max : $0) < ($1 == 0 ? Int.max : $1) }
        let showing = m.season.flatMap { order.contains($0) ? $0 : nil } ?? order.first { seasons[$0] != nil } ?? order.first ?? 0
        let here = (seasons[showing] ?? []).sorted { number($0, "episode") < number($1, "episode") }
        let have = Set(here.map { number($0, "episode") })
        let rows: [(Int, Downloads.Entry?, EpisodeInfo?)] = (here.map { e in (number(e, "episode"), e, listed[showing]?.first { $0.episode == number(e, "episode") }) }
            + (listed[showing] ?? []).filter { !have.contains($0.episode) }.map { ($0.episode, nil, $0) }).sorted { $0.0 < $1.0 }
        let accent = Palette.hex(manifests.all[files[0].meta.request.app]?.color) ?? Palette.primary
        let name = showName(files)
        let seasonName = showing == 0 ? "Specials" : "Season \(showing)"
        return ScrollView {
            LazyVStack(alignment: .leading, spacing: 14) {
                back { m.show = nil }
                hero(m.art(files, "backdrop") ?? m.art(files, "poster"))
                Text(name).font(.system(size: 30, weight: .black)).foregroundStyle(Palette.strong)
                PosterBar(s: status(files)).frame(maxWidth: 320)
                if let t = d?.description { Text(t).foregroundStyle(Palette.mutedText) }
                HStack {
                    Transport(files: files)
                    Button("Delete show", role: .destructive) { confirmDelete(name, files) }
                    if !here.isEmpty { Button("Delete \(seasonName.lowercased())", role: .destructive) { confirmDelete("\(name), \(seasonName)", here) } }
                }
                ScrollView(.horizontal) { HStack { ForEach(order, id: \.self) { n in chip(n == 0 ? "Specials" : "Season \(n)", n == showing, accent) { m.season = n } } } }
                ForEach(rows, id: \.0) { num, e, info in
                    HStack(alignment: .top, spacing: 14) {
                        Art(image: e.flatMap { m.art([$0], "thumbnail") }, label: "E\(num)").frame(width: 190, height: 107)
                            .overlay(alignment: .bottom) { if let e { PosterBar(s: status([e])) } }.clipShape(RoundedRectangle(cornerRadius: 6))
                        VStack(alignment: .leading, spacing: 4) {
                            Text("\(num). \(e?.meta.request.metaString("episodeTitle") ?? info?.title ?? e?.meta.request.title ?? "Episode \(num)")").font(.headline).foregroundStyle(Palette.strong)
                            if let r = e?.meta.request.metaString("released") ?? info?.released { Text(r).font(.caption) }
                            if let o = e?.meta.request.metaString("overview") ?? info?.overview { Text(o).font(.callout).lineLimit(3).foregroundStyle(Palette.mutedText) }
                            if let e {
                                Text([e.meta.state == .DONE ? humanBytes(LocalPlayback.sizeOf(e)) : stateLabel(e), store.live[e.id]?.speed, e.meta.route.map(Sources.routeText)].compactMap { $0 }.filter { !$0.isEmpty }.joined(separator: " · ")).font(.caption)
                                if let p = LocalPlayback.progressOf(e), p.duration > 0 { ProgressView(value: min(1, p.position / p.duration)).frame(maxWidth: 200).tint(accent) }
                            } else { Text("Not downloaded").font(.caption) }
                        }
                        Spacer()
                        if let e {
                            if LocalPlayback.playable(e) { Button("Play") { play(e, fromStart: false) } }
                            Transport(files: [e])
                            Button("Delete", role: .destructive) { confirmDelete("this episode", [e]) }
                        }
                    }.opacity(e == nil ? 0.45 : 1)
                }
            }.padding(20)
        }
    }

    private func creatorTile(_ c: String, _ list: [Downloads.Entry]) -> some View {
        let busy = list.filter { $0.meta.state != .DONE }.count
        return VStack {
            Art(image: m.art(list, "creator") ?? m.art(list, "poster"), label: c.split(separator: " ").prefix(2).compactMap { $0.first }.map(String.init).joined().uppercased())
                .aspectRatio(1, contentMode: .fit).clipShape(Circle())
            Text(c).lineLimit(1)
            Text("\(list.count) download\(list.count == 1 ? "" : "s")" + (busy > 0 ? " · \(busy) in progress" : "")).font(.caption).foregroundStyle(Palette.mutedText)
        }.contentShape(Rectangle()).onTapGesture { m.creator = c }
    }
    private func creatorPage(_ c: String, _ list: [Downloads.Entry]) -> some View {
        let profile = list.compactMap { $0.meta.creator }.first
        return ScrollView {
            VStack(alignment: .leading, spacing: 14) {
                back { m.creator = nil }
                hero(m.art(list, "creator-banner"))
                HStack(spacing: 14) {
                    Art(image: m.art(list, "creator"), label: c).frame(width: 96, height: 96).clipShape(Circle())
                    VStack(alignment: .leading) {
                        HStack { Text(c).font(.title.bold()); if profile?.verified == true { Image(systemName: "checkmark.seal.fill").foregroundStyle(Palette.ofAccent) } }
                        if let h = profile?.handle { Text("@\(h)").foregroundStyle(Palette.mutedText) }
                        if let t = profile?.description { Text(t).font(.callout) }
                    }
                }
                LazyVGrid(columns: [GridItem(.adaptive(minimum: 220), spacing: 14, alignment: .top)], spacing: 14) {
                    ForEach(list) { e in
                        VStack(alignment: .leading) {
                            Art(image: m.art([e], "poster"), label: titleOf(e)).aspectRatio(16 / 9, contentMode: .fit)
                                .overlay(alignment: .bottom) { PosterBar(s: status([e])) }.overlay(alignment: .topTrailing) { Transport(files: [e]).padding(6) }
                                .clipShape(RoundedRectangle(cornerRadius: 8)).onTapGesture { if LocalPlayback.playable(e) { play(e, fromStart: false) } else { m.title = e.id } }
                            HStack { Text(titleOf(e)).lineLimit(2); Spacer(); Button { m.title = e.id } label: { Image(systemName: "ellipsis") }.buttonStyle(.plain) }
                        }
                    }
                }
            }.padding(20)
        }
    }
}
