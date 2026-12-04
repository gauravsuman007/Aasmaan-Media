package aasmaan.player.player

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import aasmaan.player.App
import aasmaan.player.MuxJson
import aasmaan.player.PlayRequest
import aasmaan.player.download.Enricher
import aasmaan.player.download.LocalPlayback
import aasmaan.player.net.MuxHttp
import kotlinx.serialization.Serializable

/** What a [PlayRequest.nextUrl] answers; all empty after the last episode. */
@Serializable
data class NextCard(
    val title: String = "",
    val label: String = "",
    val thumbnail: String = "",
    /** The episode's play address; with `native=1` it answers a PlayRequest. */
    val play: String = "",
)

/** The episode after the one playing, ready to start. */
class UpNext(val label: String, val title: String, val art: Bitmap?, val request: PlayRequest)

/**
 * App-relative addresses made absolute. Behind the multiplexer an app's pages
 * leave out their `/app/<slug>` mount, which is taken from [from], an address
 * already resolved for this app.
 */
fun resolver(http: MuxHttp, from: String): (String) -> String {
    val mount = Regex("/app/[^/?]+").find(from.substringBefore('?'))?.value.orEmpty()
    return { url ->
        when {
            url.contains("://") -> url
            url.startsWith("/app/") -> http.absolute(url)
            else -> http.absolute(mount + if (url.startsWith("/")) url else "/$url")
        }
    }
}

/** Blocking: call off the main thread. */
object NextEpisode {
    fun bitmap(app: App, url: String?): Bitmap? = url?.takeIf { it.isNotBlank() }?.let {
        runCatching {
            app.http.get(it).use { r -> if (r.isSuccessful) r.body.bytes().let { b -> BitmapFactory.decodeByteArray(b, 0, b.size) } else null }
        }.getOrNull()
    }

    private fun text(app: App, url: String): String? = runCatching {
        app.http.get(url).use { r -> if (!r.isSuccessful || MuxHttp.looksLikeLoginPage(r)) null else r.body.string() }
    }.getOrNull()

    /** From the server, which picks the source; else the next downloaded copy. */
    fun find(app: App, now: PlayRequest): UpNext? = online(app, now) ?: downloaded(app, now)

    private fun online(app: App, now: PlayRequest): UpNext? {
        val url = now.nextUrl ?: return null
        val at = resolver(app.http, url)
        val card = runCatching { MuxJson.decodeFromString(NextCard.serializer(), text(app, url)!!) }.getOrNull() ?: return null
        if (card.play.isBlank()) return null
        val play = at(card.play)
        val body = text(app, "$play${if ('?' in play) '&' else '?'}native=1") ?: return null
        val raw = runCatching { MuxJson.decodeFromString(PlayRequest.serializer(), body) }.getOrNull() ?: return null
        val r = raw.copy(
            app = now.app,
            poster = raw.poster?.let(at),
            parts = raw.parts.map { it.copy(url = at(it.url)) },
            routes = raw.routes.map { rt -> rt.copy(parts = rt.parts.map { it.copy(url = at(it.url)) }) },
            fallbacks = raw.fallbacks.map(at),
            progressUrl = raw.progressUrl?.let(at),
            nextUrl = raw.nextUrl?.let(at),
            download = raw.download?.let { d -> d.copy(app = now.app, resolve = at(d.resolve), poster = d.poster?.let(at)) },
            // The position kept for a programme belongs to the episode just left.
            startAt = raw.startAt ?: 0.0,
        )
        // A copy on this phone is what plays.
        val copy = r.download?.let { d -> app.downloads.versions(r.app, d.key).firstOrNull(LocalPlayback::playable) }
        val local = copy?.let { LocalPlayback.request(app, it, fromStart = true) }?.copy(nextUrl = r.nextUrl)
        return UpNext(card.label, card.title, bitmap(app, card.thumbnail.takeIf { it.isNotBlank() }?.let(at)), local ?: r)
    }

    /** With no server: the episode right after this download, if it is here. */
    private fun downloaded(app: App, now: PlayRequest): UpNext? {
        val here = now.downloadId?.let { app.downloads.get(it) } ?: return null
        fun number(e: aasmaan.player.download.DownloadStore.Entry, key: String) = Enricher.meta(e, key)?.toIntOrNull()
        val show = Enricher.meta(here, "show") ?: return null
        val season = number(here, "season") ?: return null
        val episode = number(here, "episode") ?: return null
        val others = app.downloads.forApp(now.app).filter { Enricher.meta(it, "show") == show && LocalPlayback.playable(it) }
        val next = others.firstOrNull { number(it, "season") == season && number(it, "episode") == episode + 1 }
            ?: others.firstOrNull { number(it, "season") == season + 1 && number(it, "episode") == 1 }
            ?: return null
        val request = LocalPlayback.request(app, next, fromStart = true) ?: return null
        return UpNext(
            "S${number(next, "season")}:E${number(next, "episode")}",
            Enricher.meta(next, "episodeTitle") ?: next.meta.request.title,
            bitmap(app, Enricher.meta(next, "thumbnail")),
            request,
        )
    }
}
