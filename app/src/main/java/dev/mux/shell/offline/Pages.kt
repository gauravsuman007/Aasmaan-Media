package dev.mux.shell.offline

import android.graphics.Bitmap
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.mux.shell.Details
import dev.mux.shell.DownloadState
import dev.mux.shell.LocalPart
import dev.mux.shell.player.PlayerActivity

/** Everything a downloaded title's page shows; the activity gathers it. */
data class TitleView(
    val title: String,
    val studio: String?,
    val creator: String?,
    val details: Details?,
    val seconds: Double?,
    val poster: Bitmap?,
    val backdrop: Bitmap?,
    val parts: List<LocalPart>,
    val sizeLabel: String,
    val state: DownloadState,
    val statusLine: String,
    val progress: Float?,
    val progressLabel: String?,
    val routeLine: String?,
    val routeNote: String?,
    val playable: Boolean,
    val resumeAt: Double?,
    val waitingForDetails: Boolean,
    /** Every copy of this title on the phone, last played first. */
    val sources: List<SourceRow> = emptyList(),
)

data class SourceRow(
    val origin: String,
    val quality: String?,
    val size: String,
    val name: String,
    val status: String,
    val lastPlayed: String?,
    val selected: Boolean,
    val onSelect: () -> Unit,
    val onPlay: (() -> Unit)?,
    val onPause: (() -> Unit)?,
    val onResume: (() -> Unit)?,
    val onDelete: () -> Unit,
)

data class PageAction(val label: String, val enabled: Boolean = true, val danger: Boolean = false, val onClick: () -> Unit)

private fun runtime(seconds: Double): String {
    val h = (seconds / 3600).toInt()
    val m = ((seconds % 3600) / 60).toInt()
    return if (h > 0) "${h}h ${m}m" else "${m}m"
}

/**
 * Riven's title page: a banner (or the box cover as a faint wash) fading into
 * the background, the poster, the title block, tags, the buttons, the files
 * and the cast -- in that order and in its colours.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun TitlePage(
    v: TitleView,
    actions: List<PageAction>,
    onBack: () -> Unit,
    onPlay: (fromStart: Boolean) -> Unit,
    onPlayFrom: (seconds: Double) -> Unit,
) {
    var castOpen by rememberSaveable(v.title) { mutableStateOf(false) }
    val d = v.details

    BoxWithConstraints(Modifier.fillMaxSize().background(Palette.Background)) {
        val wide = maxWidth >= 700.dp
        val cardWidth = 96.dp
        val perRow = (((maxWidth - 48.dp) + 16.dp) / (cardWidth + 16.dp)).toInt().coerceAtLeast(2)

        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
            Box {
                val art = v.backdrop ?: v.poster
                if (art != null) {
                    Box(Modifier.fillMaxWidth().height(if (v.backdrop != null) 300.dp else 360.dp)) {
                        Image(
                            art.asImageBitmap(), null,
                            Modifier.fillMaxSize().alpha(if (v.backdrop != null) 0.6f else 0.3f),
                            contentScale = ContentScale.Crop,
                            alignment = Alignment.TopCenter,
                        )
                        Box(Modifier.fillMaxSize().background(Brush.verticalGradient(listOf(Color.Transparent, Color.Transparent, Palette.Background))))
                    }
                }

                Column(Modifier.padding(horizontal = 24.dp)) {
                    Text("‹ Downloads", color = Palette.Foreground, fontSize = 14.sp, modifier = Modifier.clickable(onClick = onBack).padding(vertical = 14.dp))

                    val posterView: @Composable () -> Unit = {
                        Art(v.poster, v.title, Modifier.width(224.dp).aspectRatio(2f / 3f).shadow(24.dp, RoundedCornerShape(16.dp)).clip(RoundedCornerShape(16.dp)))
                    }
                    val info: @Composable () -> Unit = {
                        Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
                            Text(v.title, color = Palette.Strong, fontSize = 30.sp, lineHeight = 36.sp, fontWeight = FontWeight.Black)

                            FlowRow(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp), itemVerticalAlignment = Alignment.CenterVertically) {
                                v.studio?.let { Text(it, color = Palette.Strong, fontSize = 14.sp, fontWeight = FontWeight.SemiBold) }
                                v.creator?.takeIf { it != v.studio }?.let { Text(it, color = Palette.Strong, fontSize = 14.sp, fontWeight = FontWeight.SemiBold) }
                                d?.date?.let { Text(it, color = Palette.MutedForeground, fontSize = 14.sp) }
                                v.seconds?.let { Text(runtime(it), color = Palette.MutedForeground, fontSize = 14.sp) }
                                d?.imdbRating?.let { rating ->
                                    Text(
                                        "IMDb %.1f".format(rating) + (d.imdbVotes?.let { " (${if (it >= 1000) "%.1fk".format(it / 1000.0) else it.toString()})" } ?: ""),
                                        color = Color.Black, fontSize = 12.sp, fontWeight = FontWeight.Bold,
                                        modifier = Modifier.clip(RoundedCornerShape(6.dp)).background(Palette.Imdb).padding(horizontal = 6.dp, vertical = 2.dp),
                                    )
                                }
                                d?.rating?.let { Text("★ %.1f".format(it), color = Palette.Primary, fontSize = 14.sp) }
                            }

                            if (v.parts.size > 1) {
                                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Pill("${v.parts.size} files", mono = true)
                                    Pill(v.sizeLabel, mono = true)
                                    v.seconds?.let { Pill(runtime(it), mono = true) }
                                }
                            }

                            d?.description?.let { Text(it, color = Palette.MutedForeground, fontSize = 15.sp, lineHeight = 24.sp) }

                            if (!d?.tags.isNullOrEmpty()) {
                                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                    d!!.tags.take(20).forEach { Pill(it) }
                                }
                            }

                            FlowRow(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                if (v.playable) {
                                    val resume = v.resumeAt
                                    PageButton(if (resume != null) "▷  Resume ${PlayerActivity.fmt(resume)}" else "▷  Play", filled = true) { onPlay(false) }
                                    if (resume != null) PageButton("↺  Start over") { onPlay(true) }
                                }
                                actions.forEach { a ->
                                    PageButton(a.label, tint = if (a.danger) Palette.Danger else Palette.Foreground, enabled = a.enabled, onClick = a.onClick)
                                }
                            }

                            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Text(v.statusLine, color = Palette.MutedForeground, fontSize = 13.sp)
                                v.progress?.let { LinearProgressIndicator(progress = { it }, color = Palette.Primary, modifier = Modifier.fillMaxWidth()) }
                                v.progressLabel?.let { Text(it, color = Palette.MutedForeground, fontSize = 12.sp, fontFamily = FontFamily.Monospace) }
                                v.routeLine?.let { Text(it, color = if (it.startsWith("Direct")) Color(0xFF7BD88F) else Palette.MutedForeground, fontSize = 12.sp) }
                                v.routeNote?.let { Text(it, color = Palette.MutedForeground, fontSize = 11.sp) }
                                if (v.waitingForDetails) Text("Details arrive the next time the server is reachable.", color = Palette.MutedForeground, fontSize = 12.sp)
                            }
                        }
                    }

                    if (wide) Row(horizontalArrangement = Arrangement.spacedBy(32.dp)) { posterView(); Box(Modifier.weight(1f)) { info() } }
                    else Column(verticalArrangement = Arrangement.spacedBy(32.dp)) { posterView(); info() }
                }
            }

            Column(Modifier.padding(24.dp), verticalArrangement = Arrangement.spacedBy(36.dp)) {
                if (v.sources.isNotEmpty()) {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            "SOURCES · ${v.sources.size}", color = Palette.Primary, fontSize = 12.sp,
                            fontFamily = FontFamily.Monospace, fontWeight = FontWeight.SemiBold, letterSpacing = 1.sp,
                        )
                        v.sources.forEach { source -> SourceCard(source) }
                    }
                }

                if (v.parts.isNotEmpty()) {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            "FILES · ${v.parts.size} · ${v.sizeLabel}", color = Palette.Primary, fontSize = 12.sp,
                            fontFamily = FontFamily.Monospace, fontWeight = FontWeight.SemiBold, letterSpacing = 1.sp,
                        )
                        var start: Double? = 0.0
                        v.parts.forEachIndexed { i, part ->
                            val from = start
                            start = if (from != null && part.duration != null) from + part.duration else null
                            val can = v.playable && from != null && (part.done || v.state == DownloadState.DONE || i == 0)
                            Row(
                                Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).background(Palette.Muted.copy(alpha = 0.5f))
                                    .clickable(enabled = can) { onPlayFrom(from!!) }.padding(12.dp),
                                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
                            ) {
                                Text("${i + 1}", color = Palette.Primary, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold, fontSize = 14.sp)
                                Column(Modifier.weight(1f)) {
                                    Text(part.filename.substringBeforeLast('.'), color = Palette.Foreground, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    Text(part.filename, color = Palette.MutedForeground, fontSize = 11.sp, fontFamily = FontFamily.Monospace, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                                part.duration?.let { Text(PlayerActivity.fmt(it), color = Palette.MutedForeground, fontSize = 11.sp, fontFamily = FontFamily.Monospace) }
                                part.size?.let { Pill(dev.mux.shell.download.DownloadWorker.human(it), mono = true) }
                            }
                        }
                    }
                }

                if (!d?.directors.isNullOrEmpty() || !d?.facts.isNullOrEmpty()) {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Heading("Details")
                        if (!d!!.directors.isEmpty()) FactLine(if (d.directors.size == 1) "Director" else "Directors", d.directors.joinToString(", "))
                        d.facts.forEach { FactLine(it.label, it.value) }
                    }
                }

                // Names only: no performer pictures are kept. The cards are the ones riven draws without a photo.
                if (!d?.cast.isNullOrEmpty()) {
                    Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                            Heading("Cast")
                            if (d!!.cast.size > perRow) {
                                Text(
                                    if (castOpen) "Show less" else "Show all ${d.cast.size}", color = Palette.MutedForeground, fontSize = 12.sp,
                                    fontFamily = FontFamily.Monospace, modifier = Modifier.clickable { castOpen = !castOpen }.padding(6.dp),
                                )
                            }
                        }
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(16.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                            (if (castOpen) d!!.cast else d!!.cast.take(perRow)).forEach { name ->
                                Column(Modifier.width(cardWidth), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                    Box(
                                        Modifier.fillMaxWidth().aspectRatio(2f / 3f).clip(RoundedCornerShape(10.dp)).background(Palette.Muted)
                                            .border(1.dp, Palette.Border, RoundedCornerShape(10.dp)),
                                        contentAlignment = Alignment.Center,
                                    ) { Text(initials(name), color = Palette.MutedForeground, fontSize = 18.sp, fontWeight = FontWeight.SemiBold) }
                                    Text(name, color = Palette.Foreground, fontSize = 12.sp, lineHeight = 15.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                }
                            }
                        }
                    }
                }
                Spacer(Modifier.height(24.dp))
            }
        }
    }
}

/** One copy: where it came from, how big, and what can be done with it. The selected one drives the page. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SourceCard(s: SourceRow) {
    val shape = RoundedCornerShape(12.dp)
    Column(
        Modifier.fillMaxWidth().clip(shape).background(Palette.Muted.copy(alpha = if (s.selected) 0.8f else 0.4f))
            .border(1.dp, if (s.selected) Palette.Primary else Color.Transparent, shape)
            .clickable(onClick = s.onSelect).padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp), itemVerticalAlignment = Alignment.CenterVertically) {
            Text(
                s.origin, color = Palette.OnPrimary, fontSize = 12.sp, fontWeight = FontWeight.Bold,
                modifier = Modifier.clip(RoundedCornerShape(20.dp)).background(Palette.Primary).padding(horizontal = 10.dp, vertical = 3.dp),
            )
            s.quality?.let { Pill(it, mono = true) }
            if (s.size.isNotBlank()) Pill(s.size, mono = true)
            s.lastPlayed?.let { Text(it, color = Palette.Primary, fontSize = 11.sp) }
        }
        Text(s.name, color = Palette.Foreground, fontSize = 12.sp, fontFamily = FontFamily.Monospace, maxLines = 2, overflow = TextOverflow.Ellipsis)
        Text(s.status, color = Palette.MutedForeground, fontSize = 12.sp)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            s.onPlay?.let { PageButton("▷  Play", filled = true, onClick = it) }
            s.onPause?.let { PageButton("⏸  Pause", onClick = it) }
            s.onResume?.let { PageButton("▶  Resume", onClick = it) }
            PageButton("Delete", tint = Palette.Danger, onClick = s.onDelete)
        }
    }
}

@Composable
private fun Heading(text: String) = Text(text, color = Palette.Strong, fontSize = 22.sp, fontWeight = FontWeight.Bold)

@Composable
private fun FactLine(label: String, value: String) {
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(label, color = Palette.MutedForeground, fontSize = 13.sp)
        Text(value, color = Palette.Foreground, fontSize = 13.sp)
    }
}

/**
 * The OnlyFans performer page's header card: the banner at its own 3:1, only
 * the round picture lifted into it, then name, handle, clamped bio, counts and
 * links, with the filter pills along the bottom of the card.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun CreatorHeader(
    name: String,
    profile: Details?,
    banner: Bitmap?,
    avatar: Bitmap?,
    tabs: List<Pair<String, String>>,
    tab: String,
    onTab: (String) -> Unit,
) {
    var bioOpen by rememberSaveable(name) { mutableStateOf(false) }
    val links = LocalUriHandler.current
    val counts = listOf("Posts", "Photos", "Videos", "Likes")
    val shape = RoundedCornerShape(16.dp)

    Column(Modifier.fillMaxWidth().clip(shape).background(Palette.OfSurface).border(1.dp, Palette.OfLine, shape)) {
        if (banner != null) Image(banner.asImageBitmap(), null, Modifier.fillMaxWidth().aspectRatio(3f), contentScale = ContentScale.Crop)

        Column(Modifier.padding(20.dp)) {
            // The picture rises into the banner; the text never does.
            Box(
                Modifier.height(if (banner != null) 72.dp else 128.dp),
            ) {
                Art(
                    avatar, initials(name),
                    Modifier.offset(y = if (banner != null) (-76).dp else 0.dp).size(128.dp)
                        .clip(CircleShape).border(BorderStroke(4.dp, Palette.OfSurface), CircleShape),
                )
            }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(name, color = Palette.Strong, fontSize = 28.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f, fill = false))
                if (profile?.verified == true) {
                    Box(Modifier.size(20.dp).clip(CircleShape).background(Palette.OfAccent), contentAlignment = Alignment.Center) {
                        Text("✓", color = Color.Black, fontSize = 12.sp, fontWeight = FontWeight.Black)
                    }
                }
            }
            listOfNotNull(profile?.handle?.let { "@$it" }, profile?.sites?.let { "$it ${if (it == 1) "site" else "sites"}" })
                .joinToString(" · ").ifBlank { null }?.let { Text(it, color = Palette.OfMuted, fontSize = 13.sp, modifier = Modifier.padding(top = 4.dp)) }

            profile?.description?.let { bio ->
                Text(
                    bio, color = Palette.Strong, fontSize = 14.sp, lineHeight = 21.sp,
                    maxLines = if (bioOpen) Int.MAX_VALUE else 3, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 10.dp),
                )
                Text(
                    if (bioOpen) "less" else "more", color = Palette.OfAccent, fontSize = 12.sp,
                    modifier = Modifier.padding(top = 8.dp).clip(RoundedCornerShape(20.dp)).border(1.dp, Palette.OfLine, RoundedCornerShape(20.dp))
                        .clickable { bioOpen = !bioOpen }.padding(horizontal = 12.dp, vertical = 4.dp),
                )
            }

            val stats = profile?.facts.orEmpty().filter { it.label in counts }
            if (stats.isNotEmpty()) {
                FlowRow(Modifier.padding(top = 12.dp), horizontalArrangement = Arrangement.spacedBy(20.dp)) {
                    stats.forEach { fact ->
                        Row(horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                            Text(fact.value, color = Palette.Strong, fontSize = 12.sp, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Medium)
                            Text(fact.label.lowercase(), color = Palette.OfMuted, fontSize = 12.sp)
                        }
                    }
                }
            }
            val rest = profile?.facts.orEmpty().filterNot { it.label in counts }
            if (rest.isNotEmpty()) {
                FlowRow(Modifier.padding(top = 10.dp), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                    rest.forEach { fact ->
                        val isLink = fact.value.startsWith("https://")
                        Text(
                            fact.value.removePrefix("https://"), color = if (isLink) Palette.OfAccent else Palette.OfMuted, fontSize = 12.sp,
                            modifier = Modifier.clickable(enabled = isLink) { runCatching { links.openUri(fact.value) } },
                        )
                    }
                }
            }
        }

        Box(Modifier.fillMaxWidth().height(1.dp).background(Palette.OfLine))
        FlowRow(Modifier.padding(horizontal = 20.dp, vertical = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            tabs.forEach { (id, label) ->
                val on = id == tab
                Text(
                    label, color = if (on) Color.Black else Palette.OfMuted, fontSize = 13.sp, fontWeight = if (on) FontWeight.SemiBold else FontWeight.Normal,
                    modifier = Modifier.clip(RoundedCornerShape(20.dp)).background(if (on) Palette.OfAccent else Color.Transparent)
                        .border(1.dp, if (on) Palette.OfAccent else Palette.OfLine, RoundedCornerShape(20.dp))
                        .clickable { onTab(id) }.padding(horizontal = 16.dp, vertical = 6.dp),
                )
            }
        }
    }
}
