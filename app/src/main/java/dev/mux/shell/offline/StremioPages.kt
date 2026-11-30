package dev.mux.shell.offline

import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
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
import dev.mux.shell.Details
import dev.mux.shell.download.Sources

/** Stremio TV's own colours (its `html.ts`). */
private object Tv {
    val Background = Color(0xFF141414)
    val Text = Color(0xFFFFFFFF)
    val Soft = Color(0xFFD2D2D2)
    val Muted = Color(0xFF808080)
    val Row = Color(0xFF1F1F1F)
    val Accent = Color(0xFFE50914)
    val Rating = Color(0xFFF5C518)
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

/** The primary button is white and the others are glassy, as on the web page. */
@Composable
private fun TvButton(label: String, primary: Boolean = false, danger: Boolean = false, enabled: Boolean = true, onClick: () -> Unit) {
    Text(
        label,
        color = if (primary) Color.Black else if (danger) Color(0xFFFF8A8A) else if (enabled) Tv.Text else Tv.Muted,
        fontSize = 14.sp, fontWeight = FontWeight.Bold,
        modifier = Modifier.clip(RoundedCornerShape(6.dp)).background(if (primary) Color.White else Color(0x40808080))
            .clickable(enabled = enabled, onClick = onClick).padding(horizontal = 18.dp, vertical = 11.dp),
    )
}

@Composable
private fun Chip(label: String, color: Color = Tv.Soft) {
    Text(label, color = color, fontSize = 12.sp, modifier = Modifier.border(1.dp, color.copy(alpha = 0.45f), RoundedCornerShape(20.dp)).padding(horizontal = 10.dp, vertical = 3.dp))
}

/** The title page's billboard: the backdrop with the name, facts, synopsis and buttons over its foot. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Hero(title: String, details: Details?, art: Bitmap?, onBack: () -> Unit, below: @Composable () -> Unit) {
    Box(Modifier.fillMaxWidth().heightIn(min = 420.dp)) {
        if (art != null) {
            Box(Modifier.matchParentSize()) {
                Image(art.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop, alignment = Alignment.TopCenter)
                Box(Modifier.fillMaxSize().background(Brush.horizontalGradient(listOf(Color(0xCC141414), Color.Transparent))))
                Box(Modifier.fillMaxSize().background(Brush.verticalGradient(0f to Color.Transparent, 0.35f to Color(0x33141414), 1f to Tv.Background)))
            }
        }
        Text("‹ Downloads", color = Tv.Text, fontSize = 14.sp, modifier = Modifier.clickable(onClick = onBack).padding(16.dp))
        Column(Modifier.align(Alignment.BottomStart).padding(start = 20.dp, end = 20.dp, top = 150.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(title, color = Tv.Text, fontSize = 30.sp, lineHeight = 34.sp, fontWeight = FontWeight.ExtraBold)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                details?.imdbRating?.let { Chip("%.1f IMDb".format(it), Tv.Rating) }
                details?.date?.let { Chip(it) }
                details?.facts?.firstOrNull { it.label == "Runtime" }?.let { Chip(it.value) }
                details?.tags?.take(3)?.takeIf { it.isNotEmpty() }?.let { Chip(it.joinToString(" · ")) }
            }
            details?.description?.let { Text(it, color = Tv.Soft, fontSize = 14.sp, lineHeight = 20.sp, maxLines = 6, overflow = TextOverflow.Ellipsis, modifier = Modifier.fillMaxWidth(0.95f)) }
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
    rows.forEach { (label, value) ->
        Row(Modifier.padding(vertical = 2.dp)) {
            Text(label, color = Tv.Muted, fontSize = 13.sp, modifier = Modifier.width(80.dp))
            Text(value, color = Tv.Soft, fontSize = 13.sp, modifier = Modifier.weight(1f))
        }
    }
}

/** A downloaded film's page. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun StremioMoviePage(
    v: TitleView,
    status: Sources.Status,
    actions: List<PageAction>,
    onBack: () -> Unit,
    onPlay: (fromStart: Boolean) -> Unit,
) {
    Column(Modifier.fillMaxSize().background(Tv.Background).verticalScroll(rememberScrollState())) {
        Hero(v.title, v.details, v.backdrop ?: v.poster, onBack) {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (v.playable) {
                    val resume = v.resumeAt
                    TvButton(if (resume != null) "▶  Resume ${dev.mux.shell.player.PlayerActivity.fmt(resume)}" else "▶  Play", primary = true) { onPlay(false) }
                    if (resume != null) TvButton("Start again") { onPlay(true) }
                }
                actions.forEach { TvButton(it.label, danger = it.danger, enabled = it.enabled, onClick = it.onClick) }
            }
        }
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                Box(Modifier.width(120.dp).aspectRatio(2f / 3f).clip(RoundedCornerShape(8.dp))) {
                    Art(v.poster, v.title, Modifier.fillMaxSize())
                    PosterBar(status, Modifier.align(Alignment.BottomCenter))
                }
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(v.statusLine.ifBlank { "Downloading" }, color = Tv.Soft, fontSize = 13.sp)
                    v.progressLabel?.let { Text(it, color = Tv.Muted, fontSize = 12.sp) }
                    if (v.sizeLabel.isNotBlank()) Text(v.sizeLabel, color = Tv.Muted, fontSize = 12.sp)
                    v.routeLine?.let { Text(it, color = Tv.Muted, fontSize = 12.sp) }
                    v.routeNote?.let { Text(it, color = Tv.Muted, fontSize = 11.sp) }
                }
            }
            Facts(v.details)
            if (v.sources.size > 1) v.sources.forEach { SourceCard(it) }
            Spacer(Modifier.height(24.dp))
        }
    }
}

data class SeasonView(val number: Int, val status: Sources.Status, val count: Int) {
    val label get() = if (number == 0) "Specials" else "Season $number"
}

data class EpisodeView(
    val id: String,
    val number: Int,
    val name: String,
    val released: String?,
    val overview: String?,
    val picture: Bitmap?,
    val status: Sources.Status,
    /** Size, speed, or what went wrong. */
    val note: String,
    val watched: Float?,
    val onPlay: (() -> Unit)?,
    val onPause: (() -> Unit)?,
    val onResume: (() -> Unit)?,
    val onDelete: () -> Unit,
)

/** A downloaded programme: its page, its seasons as posters, and the chosen season's episodes. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun StremioShowPage(
    title: String,
    details: Details?,
    poster: Bitmap?,
    backdrop: Bitmap?,
    status: Sources.Status,
    seasons: List<SeasonView>,
    showing: Int,
    onSeason: (Int) -> Unit,
    episodes: List<EpisodeView>,
    showActions: List<PageAction>,
    seasonActions: List<PageAction>,
    onBack: () -> Unit,
) {
    Column(Modifier.fillMaxSize().background(Tv.Background).verticalScroll(rememberScrollState())) {
        Hero(title, details, backdrop ?: poster, onBack) {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                showActions.forEach { TvButton(it.label, danger = it.danger, enabled = it.enabled, onClick = it.onClick) }
            }
        }
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(14.dp), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.width(110.dp).aspectRatio(2f / 3f).clip(RoundedCornerShape(8.dp))) {
                    Art(poster, title, Modifier.fillMaxSize())
                    PosterBar(status, Modifier.align(Alignment.BottomCenter))
                }
                Column(Modifier.weight(1f)) { Facts(details) }
            }

            Text("Episodes", color = Tv.Text, fontSize = 20.sp, fontWeight = FontWeight.Bold)
            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                seasons.forEach { season ->
                    val on = season.number == showing
                    Column(Modifier.width(104.dp).clickable { onSeason(season.number) }, horizontalAlignment = Alignment.CenterHorizontally) {
                        Box(
                            Modifier.fillMaxWidth().aspectRatio(2f / 3f).clip(RoundedCornerShape(8.dp))
                                .border(if (on) 3.dp else 0.dp, if (on) Tv.Accent else Color.Transparent, RoundedCornerShape(8.dp)),
                        ) {
                            // Programmes come with no season artwork: the poster, numbered.
                            Art(poster, season.label, Modifier.fillMaxSize())
                            Text(
                                if (season.number == 0) "SP" else "S${season.number}", color = Color.White, fontSize = 15.sp, fontWeight = FontWeight.Black,
                                modifier = Modifier.align(Alignment.TopStart).padding(6.dp).clip(RoundedCornerShape(5.dp)).background(Color(0xD9000000)).padding(horizontal = 7.dp, vertical = 2.dp),
                            )
                            PosterBar(season.status, Modifier.align(Alignment.BottomCenter), small = true)
                        }
                        Text(season.label, color = if (on) Tv.Text else Tv.Muted, fontSize = 13.sp, fontWeight = if (on) FontWeight.Bold else FontWeight.Normal, modifier = Modifier.padding(top = 5.dp))
                        Text("${season.count} episode${if (season.count == 1) "" else "s"}", color = Tv.Muted, fontSize = 11.sp)
                    }
                }
            }
            if (seasonActions.isNotEmpty()) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    seasonActions.forEach { TvButton(it.label, danger = it.danger, enabled = it.enabled, onClick = it.onClick) }
                }
            }

            episodes.forEach { episode -> EpisodeRow(episode) }
            Spacer(Modifier.height(24.dp))
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun EpisodeRow(e: EpisodeView) {
    Column(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).background(Tv.Row)
            .clickable(enabled = e.onPlay != null) { e.onPlay?.invoke() }.padding(10.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Box(Modifier.width(136.dp).aspectRatio(16f / 9f).clip(RoundedCornerShape(6.dp))) {
                Art(e.picture, "E${e.number}", Modifier.fillMaxSize())
                PosterBar(e.status, Modifier.align(Alignment.BottomCenter), small = true)
            }
            Column(Modifier.weight(1f)) {
                Text(listOfNotNull(if (e.number > 0) "Episode ${e.number}" else "Special", e.released).joinToString(" · ").uppercase(), color = Tv.Muted, fontSize = 10.sp)
                Text(e.name, color = Tv.Text, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, maxLines = 2, overflow = TextOverflow.Ellipsis)
                if (e.note.isNotBlank()) Text(e.note, color = Tv.Muted, fontSize = 11.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                e.watched?.let {
                    Box(Modifier.padding(top = 5.dp).width(90.dp).height(3.dp).background(Color(0x4DFFFFFF))) {
                        Box(Modifier.fillMaxWidth(it).height(3.dp).background(Tv.Accent))
                    }
                }
            }
        }
        e.overview?.let { Text(it, color = Tv.Muted, fontSize = 12.sp, lineHeight = 17.sp, maxLines = 3, overflow = TextOverflow.Ellipsis) }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            e.onPlay?.let { TvButton("▶  Play", primary = true, onClick = it) }
            e.onPause?.let { TvButton("⏸  Pause", onClick = it) }
            e.onResume?.let { TvButton("▶  Resume download", onClick = it) }
            TvButton("Delete", danger = true, onClick = e.onDelete)
        }
    }
}
