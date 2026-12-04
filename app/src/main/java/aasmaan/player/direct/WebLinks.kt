package aasmaan.player.direct

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/**
 * A web link as the server hands it out: its own `resolve` route, which names
 * the scraper and the row. That is everything needed to resolve it HERE
 * instead, with nothing new asked of the server's player pages.
 */
data class WebLink(
    val scraper: String,
    val rid: String,
    val type: String,
    val id: String,
    val title: String,
    val season: Int?,
    val episode: Int?,
    /** The plugin's list of app bundles, beside the resolve route. */
    val bundles: HttpUrl,
)

object WebLinks {
    fun parse(url: String): WebLink? {
        val u = url.toHttpUrlOrNull() ?: return null
        val path = u.pathSegments
        if (path.size < 3 || path[path.size - 3] != "plugin" || path[path.size - 2] != "web-links") return null
        if (path.last() != "resolve" && path.last() != "resolve.m3u8") return null
        fun q(name: String) = u.queryParameter(name).orEmpty()
        if (q("scraper").isEmpty() || q("rid").isEmpty()) return null
        return WebLink(
            q("scraper"), q("rid"), q("type"), q("id"), q("title"),
            u.queryParameter("season")?.toIntOrNull(), u.queryParameter("episode")?.toIntOrNull(),
            u.newBuilder().query(null).setPathSegment(path.size - 1, "app").build(),
        )
    }
}
