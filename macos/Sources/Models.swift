// The page contract, the same as the Android app's Models.kt.
import Foundation

/// Decodes with defaults, because pages are written by several apps at several versions.
extension KeyedDecodingContainer {
    func v<T: Decodable>(_ k: Key, _ d: T) -> T { (try? decodeIfPresent(T.self, forKey: k)).flatMap { $0 } ?? d }
    func o<T: Decodable>(_ k: Key) -> T? { (try? decodeIfPresent(T.self, forKey: k)).flatMap { $0 } }
}

struct DownloadRequest: Codable, Equatable {
    var app = "", key = "", title = ""
    var folder: [String] = []
    var poster: String?, section: String?
    var resolve = ""
    var meta: [String: JSON] = [:]
    enum CodingKeys: String, CodingKey { case app, key, title, folder, poster, section, resolve, meta }
    init() {}
    init(from d: Decoder) throws {
        let c = try d.container(keyedBy: CodingKeys.self)
        key = try c.decode(String.self, forKey: .key); title = try c.decode(String.self, forKey: .title)
        resolve = try c.decode(String.self, forKey: .resolve)
        app = c.v(.app, ""); folder = c.v(.folder, []); poster = c.o(.poster); section = c.o(.section); meta = c.v(.meta, [:])
    }
    func metaString(_ k: String) -> String? { meta[k]?.text }
}

enum JSON: Codable, Equatable {
    case string(String), number(Double), bool(Bool), object([String: JSON]), array([JSON]), null
    init(from d: Decoder) throws {
        let c = try d.singleValueContainer()
        if c.decodeNil() { self = .null }
        else if let v = try? c.decode(Bool.self) { self = .bool(v) }
        else if let v = try? c.decode(Double.self) { self = .number(v) }
        else if let v = try? c.decode(String.self) { self = .string(v) }
        else if let v = try? c.decode([JSON].self) { self = .array(v) }
        else { self = .object(try c.decode([String: JSON].self)) }
    }
    func encode(to e: Encoder) throws {
        var c = e.singleValueContainer()
        switch self {
        case .string(let v): try c.encode(v)
        case .number(let v): try c.encode(v)
        case .bool(let v): try c.encode(v)
        case .object(let v): try c.encode(v)
        case .array(let v): try c.encode(v)
        case .null: try c.encodeNil()
        }
    }
    var text: String? {
        switch self {
        case .string(let v): return v
        case .number(let v): return v == v.rounded() && abs(v) < 1e15 ? String(Int(v)) : String(v)
        case .bool(let v): return String(v)
        default: return nil
        }
    }
}

struct DirectRef: Codable, Equatable {
    var url = ""; var headers: [String: String] = [:]; var label: String?; var preferred = false
    enum CodingKeys: String, CodingKey { case url, headers, label, preferred }
    init(from d: Decoder) throws {
        let c = try d.container(keyedBy: CodingKeys.self)
        url = try c.decode(String.self, forKey: .url); headers = c.v(.headers, [:]); label = c.o(.label); preferred = c.v(.preferred, false)
    }
}

struct ResolvedPart: Codable, Equatable {
    var url = "", filename = ""; var size: Int64?; var duration: Double?; var headers: [String: String] = [:]
    var label: String?, release: String?; var direct: DirectRef?
    enum CodingKeys: String, CodingKey { case url, filename, size, duration, headers, label, release, direct }
    init(from d: Decoder) throws {
        let c = try d.container(keyedBy: CodingKeys.self)
        url = try c.decode(String.self, forKey: .url); filename = try c.decode(String.self, forKey: .filename)
        size = c.o(.size); duration = c.o(.duration); headers = c.v(.headers, [:]); label = c.o(.label); release = c.o(.release); direct = c.o(.direct)
    }
}

struct SubtitleTrack: Codable, Equatable { var url: String; var label: String; var language: String?; var mime: String? }

struct ResolveResponse: Decodable {
    var parts: [ResolvedPart]; var prepare: Bool; var subtitles: [SubtitleTrack]
    var origin: String?, release: String?; var alternates: [ResolvedPart]
    enum CodingKeys: String, CodingKey { case parts, prepare, subtitles, origin, release, alternates }
    init(from d: Decoder) throws {
        let c = try d.container(keyedBy: CodingKeys.self)
        parts = try c.decode([ResolvedPart].self, forKey: .parts); prepare = c.v(.prepare, false)
        subtitles = c.v(.subtitles, []); origin = c.o(.origin); release = c.o(.release); alternates = c.v(.alternates, [])
    }
}

enum DownloadState: String, Codable { case QUEUED, PREPARING, DOWNLOADING, PAUSED, NEEDS_LOGIN, ERROR, DONE }

struct Fact: Codable, Equatable { var label: String; var value: String }

struct EpisodeInfo: Codable, Equatable { var season: Int; var episode: Int; var title: String?; var released: String?; var overview: String? }

struct Details: Codable, Equatable {
    var title = ""; var description: String?, date: String?; var runtime: Double?
    var studio: String?, network: String?; var rating: Double?, imdbRating: Double?; var imdbVotes: Int64?
    var tags: [String] = [], cast: [String] = [], directors: [String] = []
    var poster: String?, backdrop: String?; var facts: [Fact] = []; var handle: String?; var verified = false; var sites: Int?
    var pages: [String] = []; var episodes: [EpisodeInfo] = []
    enum CodingKeys: String, CodingKey { case title, description, date, runtime, studio, network, rating, imdbRating, imdbVotes, tags, cast, directors, poster, backdrop, facts, handle, verified, sites, pages, episodes }
    init(from d: Decoder) throws {
        let c = try d.container(keyedBy: CodingKeys.self)
        title = c.v(.title, ""); description = c.o(.description); date = c.o(.date); runtime = c.o(.runtime); studio = c.o(.studio); network = c.o(.network)
        rating = c.o(.rating); imdbRating = c.o(.imdbRating); imdbVotes = c.o(.imdbVotes); tags = c.v(.tags, []); cast = c.v(.cast, []); directors = c.v(.directors, [])
        poster = c.o(.poster); backdrop = c.o(.backdrop); facts = c.v(.facts, []); handle = c.o(.handle); verified = c.v(.verified, false); sites = c.o(.sites)
        pages = c.v(.pages, []); episodes = c.v(.episodes, [])
    }
}

struct LocalPart: Codable, Equatable {
    var filename: String; var size: Int64?; var duration: Double?; var done = false; var tailStart: Int64?; var segmented = false
}
struct LocalSubtitle: Codable, Equatable { var filename: String; var label: String; var language: String? }

/// The sidecar written beside every download (`.muxmeta.json`, as on Android).
struct DownloadMeta: Codable, Equatable {
    var id: String; var request: DownloadRequest; var appName: String; var appColor: String?
    var state: DownloadState = .QUEUED; var parts: [LocalPart] = []; var subtitles: [LocalSubtitle] = []
    var error: String?; var createdAt: Int64 = nowMs(); var doneAt: Int64?
    var route: String?, routeNote: String?; var details: Details?, creator: Details?
    var origin: String?, release: String?; var lastPlayedAt: Int64?; var superseded = false
    var pages: [String] = []; var bytesDone: Int64 = 0; var bytesTotal: Int64 = 0; var pinned: ResolvedPart?
    init(id: String, request: DownloadRequest, appName: String? = nil) { self.id = id; self.request = request; self.appName = appName ?? request.app }
    enum CodingKeys: String, CodingKey { case id, request, appName, appColor, state, parts, subtitles, error, createdAt, doneAt, route, routeNote, details, creator, origin, release, lastPlayedAt, superseded, pages, bytesDone, bytesTotal, pinned }
    init(from d: Decoder) throws {
        let c = try d.container(keyedBy: CodingKeys.self)
        id = try c.decode(String.self, forKey: .id); request = try c.decode(DownloadRequest.self, forKey: .request)
        appName = c.v(.appName, request.app); appColor = c.o(.appColor); state = c.v(.state, .QUEUED); parts = c.v(.parts, []); subtitles = c.v(.subtitles, [])
        error = c.o(.error); createdAt = c.v(.createdAt, nowMs()); doneAt = c.o(.doneAt); route = c.o(.route); routeNote = c.o(.routeNote)
        details = c.o(.details); creator = c.o(.creator); origin = c.o(.origin); release = c.o(.release); lastPlayedAt = c.o(.lastPlayedAt)
        superseded = c.v(.superseded, false); pages = c.v(.pages, []); bytesDone = c.v(.bytesDone, 0); bytesTotal = c.v(.bytesTotal, 0); pinned = c.o(.pinned)
    }
}

struct PlayPart: Codable, Equatable {
    var url: String; var duration: Double?; var title: String?; var mime: String?; var audioUrl: String?; var headers: [String: String] = [:]
    init(url: String, duration: Double? = nil, title: String? = nil, mime: String? = nil, audioUrl: String? = nil, headers: [String: String] = [:]) {
        self.url = url; self.duration = duration; self.title = title; self.mime = mime; self.audioUrl = audioUrl; self.headers = headers
    }
    enum CodingKeys: String, CodingKey { case url, duration, title, mime, audioUrl, headers }
    init(from d: Decoder) throws {
        let c = try d.container(keyedBy: CodingKeys.self)
        url = try c.decode(String.self, forKey: .url); duration = c.o(.duration); title = c.o(.title); mime = c.o(.mime); audioUrl = c.o(.audioUrl); headers = c.v(.headers, [:])
    }
}

struct QualityOption: Codable { var label: String; var url: String }
struct PanelItem: Codable { var label: String; var note: String?; var start: Double?; var stop: Double? }
struct PlayerPanel: Codable { var id: String?; var label: String; var heading: String?; var items: [PanelItem] }

struct RouteOption: Codable {
    var id: String; var label: String; var parts: [PlayPart]; var note: String?; var preferred = false
    init(id: String, label: String, parts: [PlayPart], note: String? = nil, preferred: Bool = false) { self.id = id; self.label = label; self.parts = parts; self.note = note; self.preferred = preferred }
    enum CodingKeys: String, CodingKey { case id, label, parts, note, preferred }
    init(from d: Decoder) throws {
        let c = try d.container(keyedBy: CodingKeys.self)
        id = try c.decode(String.self, forKey: .id); label = c.v(.label, ""); parts = try c.decode([PlayPart].self, forKey: .parts); note = c.o(.note); preferred = c.v(.preferred, false)
    }
}

struct PlaybackStatus: Decodable {
    var playable: Bool; var state: String; var message: String; var progress: Double?
    enum CodingKeys: String, CodingKey { case playable, state, message, progress }
    init(from d: Decoder) throws {
        let c = try d.container(keyedBy: CodingKeys.self)
        playable = c.v(.playable, true); state = c.v(.state, ""); message = c.v(.message, ""); progress = c.o(.progress)
    }
}

struct DirectLookup: Decodable { var route: RouteOption?; var reason: String? }

struct PlayRequest: Decodable {
    var app = "", key = "", title = ""; var subtitle: String?, poster: String?; var parts: [PlayPart]; var startAt: Double?
    var subtitles: [SubtitleTrack] = []; var qualities: [QualityOption] = []; var panels: [PlayerPanel] = []; var chips: [String] = []
    var live = false; var clearKeys: [String: String] = [:]; var headers: [String: String] = [:]
    var progressUrl: String?, nextUrl: String?, ytId: String?, ytBundles: String?; var fallbacks: [String] = []
    var routes: [RouteOption] = []; var directResolve: String?, directUnavailable: String?, statusUrl: String?
    var localKey: String?, downloadId: String?; var download: DownloadRequest?
    init(parts: [PlayPart]) { self.parts = parts }
    enum CodingKeys: String, CodingKey { case app, key, title, subtitle, poster, parts, startAt, subtitles, qualities, panels, chips, live, clearKeys, headers, progressUrl, nextUrl, ytId, ytBundles, fallbacks, routes, directResolve, directUnavailable, statusUrl, localKey, downloadId, download }
    init(from d: Decoder) throws {
        let c = try d.container(keyedBy: CodingKeys.self)
        parts = try c.decode([PlayPart].self, forKey: .parts)
        app = c.v(.app, ""); key = c.v(.key, ""); title = c.v(.title, ""); subtitle = c.o(.subtitle); poster = c.o(.poster); startAt = c.o(.startAt)
        subtitles = c.v(.subtitles, []); qualities = c.v(.qualities, []); panels = c.v(.panels, []); chips = c.v(.chips, []); live = c.v(.live, false)
        clearKeys = c.v(.clearKeys, [:]); headers = c.v(.headers, [:]); progressUrl = c.o(.progressUrl); nextUrl = c.o(.nextUrl); ytId = c.o(.ytId); ytBundles = c.o(.ytBundles)
        fallbacks = c.v(.fallbacks, []); routes = c.v(.routes, []); directResolve = c.o(.directResolve); directUnavailable = c.o(.directUnavailable); statusUrl = c.o(.statusUrl)
        localKey = c.o(.localKey); downloadId = c.o(.downloadId); download = c.o(.download)
    }
}

struct ManifestSection: Codable, Equatable { var id: String; var label: String; var groupBy: String?; var sort: String? }
struct ManifestAction: Codable, Equatable {
    var id: String; var label: String; var builtin: String; var url: String?; var online = false; var confirm = false
    init(_ id: String, _ label: String, _ builtin: String, confirm: Bool = false) { self.id = id; self.label = label; self.builtin = builtin; self.confirm = confirm }
    enum CodingKeys: String, CodingKey { case id, label, builtin, url, online, confirm }
    init(from d: Decoder) throws {
        let c = try d.container(keyedBy: CodingKeys.self)
        id = try c.decode(String.self, forKey: .id); label = try c.decode(String.self, forKey: .label); builtin = try c.decode(String.self, forKey: .builtin)
        url = c.o(.url); online = c.v(.online, false); confirm = c.v(.confirm, false)
    }
}
struct AppManifest: Codable, Equatable {
    var app = "", name = ""; var color: String?; var sections: [ManifestSection] = []; var actions: [ManifestAction] = []; var progress: String?, keepAlive: String?
    init(app: String, name: String) {
        self.app = app; self.name = name; sections = [ManifestSection(id: "all", label: "All", sort: "downloadedAt")]
        actions = [ManifestAction("play", "Play", "play"), ManifestAction("resume", "Resume", "resume"), ManifestAction("external", "Open in player…", "external"), ManifestAction("delete", "Delete", "delete", confirm: true)]
    }
    enum CodingKeys: String, CodingKey { case app, name, color, sections, actions, progress, keepAlive }
    init(from d: Decoder) throws {
        let c = try d.container(keyedBy: CodingKeys.self)
        app = c.v(.app, ""); name = c.v(.name, app); color = c.o(.color); sections = c.v(.sections, []); actions = c.v(.actions, []); progress = c.o(.progress); keepAlive = c.o(.keepAlive)
    }
}
struct ProgressEntry: Codable, Equatable { var app: String; var key: String; var position: Double; var duration: Double; var at: Int64 }

func nowMs() -> Int64 { Int64(Date().timeIntervalSince1970 * 1000) }
func decode<T: Decodable>(_ t: T.Type, _ data: Data) -> T? { try? JSONDecoder().decode(t, from: data) }
func encodeString<T: Encodable>(_ v: T) -> String {
    let e = JSONEncoder(); e.outputFormatting = [.withoutEscapingSlashes]
    return (try? String(data: e.encode(v), encoding: .utf8)) ?? ""
}
