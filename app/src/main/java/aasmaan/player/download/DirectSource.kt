package aasmaan.player.download

import aasmaan.player.App
import aasmaan.player.DirectLookup
import aasmaan.player.DownloadRequest
import aasmaan.player.MuxJson
import aasmaan.player.PlayRequest
import aasmaan.player.ResolveResponse
import aasmaan.player.ResolvedPart
import aasmaan.player.net.MuxHttp

/**
 * The same files straight from where they live (the debrid CDN, a web
 * source), so a download does not cross the home connection.
 *
 * NOTHING NEW IS ASKED OF THE SERVER: the addresses come from the endpoints
 * the player already uses -- a library title's play request carries a
 * "direct" route, and a scraped video has the direct-source lookup.
 */
object DirectSource {
    data class Result(val parts: List<ResolvedPart>?, val label: String?, val note: String?)

    fun lookupUrl(resolve: String): String? = when {
        "/api/native/download/media/" in resolve -> resolve.replace("/api/native/download/media/", "/api/native/play/media/")
        "/api/native/download/direct?" in resolve -> resolve.replace("/api/native/download/direct?", "/api/native/direct-source?")
        else -> null
    }

    /** Direct only when the Video route setting would play it direct too. */
    fun wanted(app: App): Boolean = when (app.prefs.routeMode) {
        "server" -> false
        "direct" -> true
        else -> app.http.isRemote()
    }

    /** [server] supplies names, sizes and order; only the addresses are swapped. */
    fun find(app: App, request: DownloadRequest, server: ResolveResponse): Result {
        if (!wanted(app)) return Result(null, null, "your Video route setting")
        val url = lookupUrl(request.resolve) ?: return Result(null, null, "this app offers no direct link")
        return runCatching {
            app.http.get(url, mapOf("Accept" to "application/json")).use { r ->
                if (!r.isSuccessful || MuxHttp.looksLikeLoginPage(r)) return Result(null, null, "the direct link lookup failed")
                val body = r.body.string()
                val (route, reason) = if ("/api/native/play/media/" in url) {
                    val play = runCatching { MuxJson.decodeFromString(PlayRequest.serializer(), body) }.getOrNull()
                    play?.routes?.firstOrNull { it.id == "direct" } to play?.directUnavailable
                } else {
                    val found = MuxJson.decodeFromString(DirectLookup.serializer(), body)
                    found.route to found.reason
                }
                if (route == null || route.parts.size != server.parts.size) {
                    Result(null, null, reason ?: "no direct link for this title")
                } else {
                    Result(server.parts.mapIndexed { i, p -> p.copy(url = route.parts[i].url, headers = route.parts[i].headers) }, route.label, route.note)
                }
            }
        }.getOrElse { Result(null, null, "the direct link lookup failed") }
    }
}
