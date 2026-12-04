package aasmaan.player

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

/** Lenient everywhere: pages are written by several apps at several versions. */
val MuxJson = Json {
    ignoreUnknownKeys = true
    explicitNulls = false
    encodeDefaults = true
    isLenient = true
    coerceInputValues = true
}

/**
 * What a page hands over to queue a download. It never carries a media URL:
 * [resolve] is asked for fresh ones when the transfer actually starts, so an
 * expiring debrid link or direct-play grant can never go stale in the queue.
 */
@Serializable
data class DownloadRequest(
    /** Filled in by the bridge from the calling page's `/app/<slug>/` when blank. */
    val app: String = "",
    val key: String,
    val title: String,
    val folder: List<String> = emptyList(),
    val poster: String? = null,
    val section: String? = null,
    val resolve: String,
    val meta: JsonObject = JsonObject(emptyMap()),
)

@Serializable
data class ResolvedPart(
    val url: String,
    val filename: String,
    val size: Long? = null,
    val duration: Double? = null,
    /** Request headers a direct source asked for. */
    val headers: Map<String, String> = emptyMap(),
    /** Set by an app whose downloads pick among sources: this one's name. */
    val label: String? = null,
    val release: String? = null,
    /** The same file straight from where it lives. */
    val direct: DirectRef? = null,
)

@Serializable
data class DirectRef(
    val url: String,
    val headers: Map<String, String> = emptyMap(),
    val label: String? = null,
    /** Take it even where "auto" would stay with the server (a cached debrid link). */
    val preferred: Boolean = false,
)

@Serializable
data class ResolveResponse(
    val parts: List<ResolvedPart>,
    val expires: Long? = null,
    /** The server is still producing the file (e.g. an HLS remux); poll the part URLs. */
    val prepare: Boolean = false,
    val subtitles: List<SubtitleTrack> = emptyList(),
    /** Where these files come from ("SomeTracker"), and the release's own name. */
    val origin: String? = null,
    val release: String? = null,
    /** Other sources for a one-file title, tried in order when `parts` refuses. */
    val alternates: List<ResolvedPart> = emptyList(),
)

enum class DownloadState { QUEUED, PREPARING, DOWNLOADING, PAUSED, NEEDS_LOGIN, ERROR, DONE }

@Serializable
data class Fact(val label: String, val value: String)

/**
 * What an app says about a title, kept WITH the download so it can be shown
 * with no connection. App-neutral: riven fills it from `/api/native/meta`,
 * and another app can do the same. Cast is names only.
 */
@Serializable
data class Details(
    val title: String = "",
    val description: String? = null,
    val date: String? = null,
    /** Seconds. */
    val runtime: Double? = null,
    val studio: String? = null,
    val network: String? = null,
    val rating: Double? = null,
    val imdbRating: Double? = null,
    val imdbVotes: Long? = null,
    val tags: List<String> = emptyList(),
    val cast: List<String> = emptyList(),
    val directors: List<String> = emptyList(),
    val poster: String? = null,
    val backdrop: String? = null,
    val facts: List<Fact> = emptyList(),
    /** Creators only. */
    val handle: String? = null,
    val verified: Boolean = false,
    val sites: Int? = null,
    /** App pages that are this title. */
    val pages: List<String> = emptyList(),
    /** A programme's whole episode list, downloaded or not. */
    val episodes: List<EpisodeInfo> = emptyList(),
)

@Serializable
data class EpisodeInfo(
    val season: Int,
    val episode: Int,
    val title: String? = null,
    val released: String? = null,
    val overview: String? = null,
)

/** The sidecar written next to every download. The filesystem is the source of truth. */
@Serializable
data class DownloadMeta(
    val id: String,
    val request: DownloadRequest,
    val appName: String = request.app,
    val appColor: String? = null,
    val state: DownloadState = DownloadState.QUEUED,
    val parts: List<LocalPart> = emptyList(),
    val subtitles: List<LocalSubtitle> = emptyList(),
    val error: String? = null,
    val createdAt: Long = System.currentTimeMillis(),
    val doneAt: Long? = null,
    /** How the bytes are being (or were) fetched: "Direct · host" or "Via server". */
    val route: String? = null,
    /** Why not direct, or what direct skips ("skips the VPN"). */
    val routeNote: String? = null,
    val details: Details? = null,
    /** The creator's profile, for downloads grouped by creator. */
    val creator: Details? = null,
    val origin: String? = null,
    val release: String? = null,
    /** When this source was last played; the title's sources are listed by it. */
    val lastPlayedAt: Long? = null,
    /** The app no longer offers these files: keep and play what is here, never replace it. */
    val superseded: Boolean = false,
    /** App pages this title was seen on, so the app can badge its posters. */
    val pages: List<String> = emptyList(),
    val bytesDone: Long = 0,
    val bytesTotal: Long = 0,
    /** The source whose bytes are here: a resume must not mix in another's. */
    val pinned: ResolvedPart? = null,
)

@Serializable
data class LocalPart(
    val filename: String,
    val size: Long? = null,
    val duration: Double? = null,
    val done: Boolean = false,
    /** Where the separately fetched end of the file (`<name>.tail`) begins. */
    val tailStart: Long? = null,
    /** A streaming download with enough saved to start playing as it arrives. */
    val segmented: Boolean = false,
)

@Serializable
data class LocalSubtitle(val filename: String, val label: String, val language: String? = null)

@Serializable
data class SubtitleTrack(
    val url: String,
    val label: String,
    val language: String? = null,
    /** text/vtt, application/x-subrip, text/x-ssa ... guessed from the URL when absent. */
    val mime: String? = null,
)

@Serializable
data class QualityOption(val label: String, val url: String)

@Serializable
data class PanelItem(val label: String, val note: String? = null, val start: Double? = null, val stop: Double? = null)

/** A plugin button from stremio-tv / live-tv: a labelled list, items optionally seekable. */
@Serializable
data class PlayerPanel(val id: String? = null, val label: String, val heading: String? = null, val items: List<PanelItem>)

/**
 * Another way to fetch the same title. `parts` in [PlayRequest] is always the
 * route THROUGH THE SERVER; a "direct" route fetches from the source itself
 * (the debrid CDN, the add-on's origin) and never crosses the home connection
 * or the VPN. Same files, same order, same lengths.
 */
@Serializable
data class RouteOption(
    val id: String,
    /** Shown in the player: "TorBox CDN", "some-site", … */
    val label: String,
    val parts: List<PlayPart>,
    /** Shown beside the label, e.g. "skips the VPN". */
    val note: String? = null,
    /** "Auto" takes this route even on the home network. */
    val preferred: Boolean = false,
)

@Serializable
data class PlaybackStatus(val playable: Boolean = true, val state: String = "", val message: String = "", val progress: Double? = null)

/** What a [PlayRequest.directResolve] URL answers. */
@Serializable
data class DirectLookup(val route: RouteOption? = null, val reason: String? = null)

@Serializable
data class PlayPart(
    val url: String,
    val duration: Double? = null,
    val title: String? = null,
    val mime: String? = null,
    /** The sound, when the source serves it apart from the picture (YouTube). */
    val audioUrl: String? = null,
    /** Per-part request headers (a direct source that wants a Referer, say). */
    val headers: Map<String, String> = emptyMap(),
)

/**
 * Everything the built-in player needs, from any app. Seconds are of the
 * WHOLE title when it has several parts (riven's `$lib/utils/parts` rule).
 */
@Serializable
data class PlayRequest(
    val app: String = "",
    val key: String = "",
    val title: String = "",
    val subtitle: String? = null,
    val poster: String? = null,
    val parts: List<PlayPart>,
    val startAt: Double? = null,
    val subtitles: List<SubtitleTrack> = emptyList(),
    val qualities: List<QualityOption> = emptyList(),
    val panels: List<PlayerPanel> = emptyList(),
    val chips: List<String> = emptyList(),
    val live: Boolean = false,
    /** "kid:key" hex pairs (live-tv ClearKey channels), DASH only. */
    val clearKeys: Map<String, String> = emptyMap(),
    val headers: Map<String, String> = emptyMap(),
    /** POSTed `[{key, position, duration, at}]` while playing and when leaving. */
    val progressUrl: String? = null,
    /** Answers what the next episode is; see `player/NextEpisode.kt`. */
    val nextUrl: String? = null,
    /** A YouTube video the phone looks up itself, with the script [ytBundles] lists. */
    val ytId: String? = null,
    val ytBundles: String? = null,
    /** Alternatives tried in order when the source fails to play. */
    val fallbacks: List<String> = emptyList(),
    /** Alternative routes, typically one "direct". See [RouteOption]. */
    val routes: List<RouteOption> = emptyList(),
    /**
     * A URL answering [DirectLookup], asked only when the player is about to
     * go direct (scraped videos: resolving means scraping the site again).
     */
    val directResolve: String? = null,
    /** Why there is no direct route, when there is none ("disabled in settings"). */
    val directUnavailable: String? = null,
    /**
     * Answers [PlaybackStatus] for `?part=N`: asked when playback fails or never
     * starts, so the viewer is told why instead of watching a spinner.
     */
    val statusUrl: String? = null,
    /** A downloaded source: its own resume position and "last played". */
    val localKey: String? = null,
    val downloadId: String? = null,
    /** When present the player offers "Download" for this title. */
    val download: DownloadRequest? = null,
)

@Serializable
data class ManifestSection(
    val id: String,
    val label: String,
    val groupBy: String? = null,
    val sort: String? = null,
)

@Serializable
data class ManifestAction(
    val id: String,
    val label: String,
    val builtin: String,
    val url: String? = null,
    val online: Boolean = false,
    val confirm: Boolean = false,
)

/** How an app wants its downloads shown offline. Only built-in actions: no app code runs offline. */
@Serializable
data class AppManifest(
    val app: String,
    val name: String = app,
    val color: String? = null,
    val sections: List<ManifestSection> = emptyList(),
    val actions: List<ManifestAction> = emptyList(),
    val progress: String? = null,
    /** A page the app requests when it opens, to keep this app's session from idling out. */
    val keepAlive: String? = null,
) {
    companion object {
        fun default(app: String, name: String = app) = AppManifest(
            app = app,
            name = name,
            sections = listOf(ManifestSection("all", "All", sort = "downloadedAt")),
            actions = listOf(
                ManifestAction("play", "Play", "play"),
                ManifestAction("resume", "Resume", "resume"),
                ManifestAction("external", "Open in player…", "external"),
                ManifestAction("delete", "Delete", "delete", confirm = true),
            ),
        )
    }
}

@Serializable
data class ProgressEntry(val app: String, val key: String, val position: Double, val duration: Double, val at: Long)
