package aasmaan.player.offline

import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.horizontalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import aasmaan.player.Details
import aasmaan.player.download.Sources

/** Stremio TV's own colours (its `html.ts`). The accent is the viewer's choice there. */
private object Tv {
    val Background = Color(0xFF000000)
    val Text = Color(0xFFFFFFFF)
    val Soft = Color(0xFFD2D2D2)
    val Muted = Color(0xFF808080)
    val Row = Color(0xFF0C0C0C)
    val RowLine = Color(0xFF1C1C1C)
    val Thumb = Color(0xFF161616)
    val Pill = Color(0xFF0E0E0E)
    val PillLine = Color(0xFF2A2A2A)
    val PillText = Color(0xFFB3B3B3)
    val DefaultAccent = Color(0xFFE50914)
}

private val Done = Color(0xFF10B981)
private val Going = Color(0xFFF59E0B)

/**
 * A poster's download status: a bar along its bottom edge, with the
 * percentage or "On this device" written above it.
 */
@Composable
fun PosterBar(status: Sources.Status, modifier: Modifier, small: Boolean = false) {
    Column(modifier.fillMaxWidth().background(Brush.verticalGradient(listOf(Color.Transparent, Color(0xE6000000))))) {
        Text(
            if (status.complete) "✓ ${status.label}" else status.label,
            color = Color.White, fontSize = if (small) 10.sp else 12.sp, fontWeight = FontWeight.Bold, textAlign = TextAlign.Center,
            maxLines = 1, overflow = TextOverflow.Ellipsis,
            modifier = Modifier.fillMaxWidth().padding(start = 4.dp, end = 4.dp, top = if (small) 8.dp else 16.dp, bottom = 3.dp),
        )
        Box(Modifier.fillMaxWidth().height(if (small) 4.dp else 6.dp).background(Color(0x47FFFFFF))) {
            Box(Modifier.fillMaxWidth(status.fraction.coerceIn(0f, 1f)).height(if (small) 4.dp else 6.dp).background(if (status.complete) Done else Going))
        }
    }
}

/** The page's pill buttons: the main one filled with the accent, the others glassy. */
@Composable
private fun TvButton(label: String, accent: Color, modifier: Modifier = Modifier, primary: Boolean = false, danger: Boolean = false, enabled: Boolean = true, onClick: () -> Unit) {
    Text(
        label,
        color = if (primary) Color.White else if (danger) Color(0xFFFF8A8A) else if (enabled) Color(0xFFF2F2F2) else Tv.Muted,
        fontSize = 14.sp, fontWeight = FontWeight.Bold, textAlign = TextAlign.Center, maxLines = 1, overflow = TextOverflow.Ellipsis,
        modifier = modifier.clip(CircleShape).background(if (primary) accent else Color(0x1AFFFFFF))
            .clickable(enabled = enabled, onClick = onClick).padding(horizontal = 18.dp, vertical = 12.dp),
    )
}

/** The main button takes a row; the rest share rows equally, as the page does on a phone. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ActionRows(actions: List<PageAction>, accent: Color, primary: @Composable () -> Unit = {}) {
    FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        primary()
        actions.forEach { TvButton(it.label, accent, Modifier.weight(1f), danger = it.danger, enabled = it.enabled, onClick = it.onClick) }
    }
}

@Composable
private fun Chip(label: String) {
    Text(
        label, color = Tv.Text, fontSize = 12.sp,
        modifier = Modifier.border(1.dp, Color(0x4DFFFFFF), CircleShape).background(Color(0x1AFFFFFF), CircleShape).padding(horizontal = 11.dp, vertical = 4.dp),
    )
}

/** A pill-ended download bar with what it says above it. */
@Composable
private fun StatusBar(label: String, status: Sources.Status) {
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(5.dp)) {
        Text("$label · ${if (status.complete) "✓ " else ""}${status.label}", color = Tv.Soft, fontSize = 12.sp)
        Box(Modifier.fillMaxWidth().height(5.dp).clip(CircleShape).background(Color(0x4DFFFFFF))) {
            Box(Modifier.fillMaxWidth(status.fraction.coerceIn(0f, 1f)).height(5.dp).background(if (status.complete) Done else Going))
        }
    }
}

/** The title page's billboard: the backdrop fading to black, with the name, facts, synopsis and buttons. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Hero(title: String, details: Details?, art: Bitmap?, onBack: () -> Unit, below: @Composable () -> Unit) {
    Box(Modifier.fillMaxWidth().heightIn(min = 420.dp)) {
        if (art != null) {
            Box(Modifier.matchParentSize()) {
                Image(art.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop, alignment = Alignment.TopCenter)
                Box(Modifier.fillMaxSize().background(Brush.verticalGradient(0f to Color(0x40000000), 0.45f to Color(0xB3000000), 0.9f to Tv.Background)))
            }
        }
        Text("‹ Downloads", color = Tv.Text, fontSize = 14.sp, modifier = Modifier.clickable(onClick = onBack).padding(16.dp))
        Column(
            Modifier.align(Alignment.BottomStart).fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 150.dp, bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(title, color = Tv.Text, fontSize = 30.sp, lineHeight = 34.sp, fontWeight = FontWeight.ExtraBold)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                details?.date?.let { Chip(it) }
                details?.facts?.firstOrNull { it.label == "Runtime" }?.let { Chip(it.value) }
                details?.tags?.take(3)?.takeIf { it.isNotEmpty() }?.let { Chip(it.joinToString(" · ")) }
                details?.imdbRating?.let { Chip("%.1f IMDb".format(it)) }
            }
            details?.description?.let { Text(it, color = Tv.Soft, fontSize = 15.sp, lineHeight = 22.sp) }
            below()
        }
    }
}

@Composable
private fun Facts(details: Details?) {
    val rows = buildList {
        if (!details?.directors.isNullOrEmpty()) add("Director" to details!!.directors.joinToString(", "))
        if (!details?.cast.isNullOrEmpty()) add("Cast" to details!!.cast.take(6).joinToString(", "))
        details?.facts?.filterNot { it.label == "Runtime" }?.forEach { add(it.label to it.value) }
    }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        rows.forEach { (label, value) ->
            Row {
                Text(label, color = Tv.Muted, fontSize = 13.sp, modifier = Modifier.width(78.dp))
                Text(value, color = Tv.Soft, fontSize = 13.sp, lineHeight = 19.sp, modifier = Modifier.weight(1f))
            }
        }
    }
}

/** A downloaded film's page. */
@Composable
fun StremioMoviePage(
    v: TitleView,
    status: Sources.Status,
    accent: Color?,
    actions: List<PageAction>,
    onBack: () -> Unit,
    onPlay: (fromStart: Boolean) -> Unit,
) {
    val tint = accent ?: Tv.DefaultAccent
    Column(Modifier.fillMaxSize().background(Tv.Background).verticalScroll(rememberScrollState())) {
        Hero(v.title, v.details, v.backdrop ?: v.poster, onBack) {
            val resume = v.resumeAt
            val all = listOfNotNull(if (v.playable && resume != null) PageAction("Start again") { onPlay(true) } else null) + actions
            ActionRows(all, tint) {
                if (v.playable) {
                    TvButton(
                        if (resume != null) "▶  Resume ${aasmaan.player.player.PlayerActivity.fmt(resume)}" else "▶  Play",
                        tint, Modifier.fillMaxWidth(), primary = true,
                    ) { onPlay(false) }
                }
            }
            StatusBar("Download", status)
        }
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            Facts(v.details)
            val lines = listOfNotNull(
                v.statusLine.ifBlank { null }, v.progressLabel, v.sizeLabel.ifBlank { null }, v.routeLine, v.routeNote,
            )
            lines.forEach { Text(it, color = Tv.Muted, fontSize = 12.sp) }
            if (v.sources.size > 1) v.sources.forEach { SourceCard(it) }
            Spacer(Modifier.height(24.dp))
        }
    }
}

/** A season in the picker. [status] is null when nothing of it was downloaded. */
data class SeasonView(val number: Int, val status: Sources.Status?) {
    val label get() = if (number == 0) "Specials" else "Season $number"
}

/** An episode row. One that was never downloaded has no [status] and can do nothing. */
data class EpisodeView(
    val id: String,
    val number: Int,
    val name: String,
    val released: String?,
    val overview: String?,
    val picture: Bitmap? = null,
    val status: Sources.Status? = null,
    /** Size, speed, or what went wrong. */
    val note: String = "",
    val watched: Float? = null,
    val onPlay: (() -> Unit)? = null,
    val onPause: (() -> Unit)? = null,
    val onResume: (() -> Unit)? = null,
    val onDelete: (() -> Unit)? = null,
)

/** A downloaded programme, laid out like its Stremio TV page: the billboard, season pills, then episodes. */
@Composable
fun StremioShowPage(
    title: String,
    details: Details?,
    backdrop: Bitmap?,
    status: Sources.Status,
    accent: Color?,
    seasons: List<SeasonView>,
    showing: Int,
    onSeason: (Int) -> Unit,
    episodes: List<EpisodeView>,
    showActions: List<PageAction>,
    seasonActions: List<PageAction>,
    onBack: () -> Unit,
) {
    val tint = accent ?: Tv.DefaultAccent
    Column(Modifier.fillMaxSize().background(Tv.Background).verticalScroll(rememberScrollState())) {
        Hero(title, details, backdrop, onBack) {
            ActionRows(showActions, tint)
            StatusBar("All downloads", status)
        }
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Facts(details)
            Text("Episodes", color = Tv.Text, fontSize = 20.sp, fontWeight = FontWeight.Bold, modifier = Modifier.padding(top = 6.dp))
            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                seasons.forEach { season -> SeasonPill(season, season.number == showing, tint) { onSeason(season.number) } }
            }
            val chosen = seasons.firstOrNull { it.number == showing }
            chosen?.status?.let { StatusBar(chosen.label, it) }
            if (seasonActions.isNotEmpty()) ActionRows(seasonActions, tint)
            BoxWithConstraints(Modifier.fillMaxWidth()) {
                val wide = maxWidth >= 600.dp
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    episodes.forEach { episode -> EpisodeRow(episode, tint, wide) }
                }
            }
            Spacer(Modifier.height(24.dp))
        }
    }
}

/** The page's season pill, carrying how much of the season's downloads has arrived. */
@Composable
private fun SeasonPill(season: SeasonView, on: Boolean, accent: Color, onClick: () -> Unit) {
    val status = season.status
    Text(
        season.label + when {
            status == null -> ""
            status.complete -> "  ✓"
            else -> "  ${(status.fraction * 100).toInt()}%"
        },
        color = if (on) Color.White else if (status == null) Color(0xFF666666) else Tv.PillText,
        fontSize = 13.sp, fontWeight = if (on) FontWeight.Bold else FontWeight.SemiBold,
        modifier = Modifier.clip(CircleShape).background(if (on) accent else Tv.Pill)
            .border(1.dp, if (on) accent else Tv.PillLine, CircleShape)
            .clickable(onClick = onClick).padding(horizontal = 16.dp, vertical = 10.dp),
    )
}

@Composable
private fun EpisodeArt(e: EpisodeView, accent: Color, modifier: Modifier) {
    Box(modifier.aspectRatio(16f / 9f).clip(RoundedCornerShape(10.dp)).background(Tv.Thumb)) {
        val status = e.status
        if (status == null) {
            Text("Not downloaded", color = Tv.Soft, fontSize = 13.sp, fontWeight = FontWeight.Bold, modifier = Modifier.align(Alignment.Center))
        } else {
            Art(e.picture, "E${e.number}", Modifier.fillMaxSize())
            Column(Modifier.align(Alignment.BottomCenter)) {
                // How far through it was watched, above the download bar.
                e.watched?.let {
                    Box(Modifier.fillMaxWidth().height(3.dp).background(Color(0x4DFFFFFF))) {
                        Box(Modifier.fillMaxWidth(it).height(3.dp).background(accent))
                    }
                }
                PosterBar(status, Modifier, small = true)
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun EpisodeText(e: EpisodeView, accent: Color, modifier: Modifier) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(listOfNotNull(if (e.number > 0) "Episode ${e.number}" else "Special", e.released).joinToString(" · ").uppercase(), color = Tv.Muted, fontSize = 11.sp)
        Text(e.name, color = Tv.Text, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
        e.overview?.let { Text(it, color = Tv.Muted, fontSize = 13.sp, lineHeight = 18.sp, maxLines = 4, overflow = TextOverflow.Ellipsis) }
        if (e.note.isNotBlank()) Text(e.note, color = Tv.Soft, fontSize = 11.sp)
        if (e.status != null) {
            FlowRow(Modifier.padding(top = 6.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                e.onPlay?.let { TvButton("▶  Play", accent, primary = true, onClick = it) }
                e.onPause?.let { TvButton("⏸  Pause", accent, onClick = it) }
                e.onResume?.let { TvButton("▶  Resume download", accent, onClick = it) }
                e.onDelete?.let { TvButton("Delete", accent, danger = true, onClick = it) }
            }
        }
    }
}

@Composable
private fun EpisodeRow(e: EpisodeView, accent: Color, wide: Boolean) {
    val here = e.watched != null && e.watched < 0.96f
    val frame = Modifier.fillMaxWidth()
        // Not on this phone: the whole row is dimmed, picture and words alike.
        .alpha(if (e.status == null) 0.4f else 1f)
        .clip(RoundedCornerShape(14.dp)).background(Tv.Row)
        .border(1.dp, if (here) accent else Tv.RowLine, RoundedCornerShape(14.dp))
        .clickable(enabled = e.onPlay != null) { e.onPlay?.invoke() }
        .padding(12.dp)
    if (wide) {
        Row(frame, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            EpisodeArt(e, accent, Modifier.width(190.dp))
            EpisodeText(e, accent, Modifier.weight(1f))
        }
    } else {
        Column(frame, verticalArrangement = Arrangement.spacedBy(10.dp)) {
            EpisodeArt(e, accent, Modifier.fillMaxWidth())
            EpisodeText(e, accent, Modifier.fillMaxWidth())
        }
    }
}
