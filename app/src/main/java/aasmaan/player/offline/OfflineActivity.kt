package aasmaan.player.offline

import android.content.Intent
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.border
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.graphics.Brush
import aasmaan.player.download.Enricher
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Bundle
import android.os.StatFs
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.ScrollableTabRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.graphics.toColorInt
import androidx.lifecycle.lifecycleScope
import aasmaan.player.AppManifest
import aasmaan.player.DownloadState
import aasmaan.player.ManifestAction
import aasmaan.player.PlayRequest
import aasmaan.player.app
import aasmaan.player.download.DownloadStore
import aasmaan.player.download.DownloadWorker
import aasmaan.player.download.LocalPlayback
import aasmaan.player.download.Sources
import aasmaan.player.download.Storage
import aasmaan.player.player.ExternalPlayer
import aasmaan.player.player.PlayerActivity
import aasmaan.player.shell.BarTab
import aasmaan.player.shell.BottomBar
import aasmaan.player.shell.openBarTab
import aasmaan.player.lock.LockPad
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import aasmaan.player.web.MainActivity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * Downloads, per app, with each app's own sections and actions (its cached
 * manifest). Works with no network: nothing here asks a server anything
 * unless the user picks an action marked "online".
 */
class OfflineActivity : ComponentActivity() {

    private var online by mutableStateOf(false)
    /** Moved to look at the locks again: on a timer, on coming back, and on unlocking. */
    private var lockTick by mutableStateOf(0)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val startApp = intent.getStringExtra(EXTRA_APP)
        val fromStart = intent.getBooleanExtra(EXTRA_FROM_START, false)
        lifecycleScope.launch(Dispatchers.IO) { app.downloads.rescan() }
        checkOnline()
        setContent {
            MaterialTheme(colorScheme = Palette.scheme) {
                Surface(Modifier.fillMaxSize(), color = Palette.Background) {
                    // Background to the edges, content clear of the system bars.
                    Column(Modifier.fillMaxSize().safeDrawingPadding()) {
                        Box(Modifier.weight(1f)) { Screen(startApp, fromStart) }
                        BottomBar(BarTab.DOWNLOADS) { openBarTab(it, BarTab.DOWNLOADS) }
                    }
                }
            }
        }
    }

    private fun checkOnline() {
        lifecycleScope.launch {
            online = withContext(Dispatchers.IO) { app.http.reachable() }
            // The lock may have been set or changed since the app last asked.
            if (online) {
                withContext(Dispatchers.IO) { app.locks.refresh(app.downloads.all.value.map { it.meta.request.app }.toSet()) }
                lockTick++
                app.apps.refreshSessions()
            }
            // Fill in anything that was queued or made while the server was away.
            if (online) app.downloads.enrichAll()
        }
    }

    override fun onResume() {
        super.onResume()
        lockTick++
        checkOnline()
    }

    // ---------------------------------------------------------------------------

    @OptIn(ExperimentalFoundationApi::class, androidx.compose.material3.ExperimentalMaterial3Api::class)
    @Composable
    private fun Screen(startApp: String?, fromStart: Boolean) {
        val entries by app.downloads.all.collectAsState()
        val manifests by app.manifests.all.collectAsState()
        val live by app.downloads.live.collectAsState()
        val art by app.downloads.artVersion.collectAsState()

        val appsWithDownloads = entries.map { it.meta.request.app to it.meta.appName }.distinctBy { it.first }
        val tabs = appsWithDownloads + ("" to "All")
        var tab by rememberSaveable { mutableStateOf(tabs.indexOfFirst { it.first == startApp }.coerceAtLeast(0)) }
        if (tab >= tabs.size) tab = 0
        val currentApp = tabs.getOrNull(tab)?.first ?: ""
        LaunchedEffect(Unit) { while (true) { kotlinx.coroutines.delay(5_000); lockTick++ } }
        // Apps whose downloads are locked now. Nothing of theirs is drawn below.
        val locked = lockTick.let { appsWithDownloads.map { it.first }.filter { app.locks.isLocked(it) }.toSet() }
        val unlocked = entries.filterNot { it.meta.request.app in locked }
        // Using a section keeps it unlocked.
        val inView by rememberUpdatedState(if (currentApp.isEmpty()) appsWithDownloads.map { it.first } else listOf(currentApp))
        val touches = Modifier.pointerInput(Unit) {
            awaitPointerEventScope {
                while (true) {
                    awaitPointerEvent(PointerEventPass.Initial)
                    inView.forEach { app.locks.touch(it) }
                }
            }
        }
        val manifest: AppManifest? = if (currentApp.isEmpty()) null else app.manifests.resolved(currentApp, tabs[tab].second)
        var section by rememberSaveable(currentApp) { mutableStateOf(manifest?.sections?.firstOrNull()?.id) }
        var openId by rememberSaveable { mutableStateOf<String?>(null) }
        var creator by rememberSaveable { mutableStateOf<String?>(null) }
        var confirm by remember { mutableStateOf<Pair<DownloadStore.Entry, ManifestAction>?>(null) }
        var openShow by rememberSaveable { mutableStateOf<String?>(null) }
        var confirmMany by remember { mutableStateOf<Pair<String, List<DownloadStore.Entry>>?>(null) }

        confirmMany?.takeIf { (_, files) -> files.none { it.meta.request.app in locked } }?.let { (what, files) ->
            AlertDialog(
                onDismissRequest = { confirmMany = null },
                title = { Text("Delete") },
                text = { Text("$what — this removes ${files.size} episode${if (files.size == 1) "" else "s"} from the phone.") },
                confirmButton = { TextButton(onClick = {
                    confirmMany = null
                    lifecycleScope.launch(Dispatchers.IO) { files.forEach { app.downloads.delete(it.meta.id) } }
                }) { Text("Delete") } },
                dismissButton = { TextButton(onClick = { confirmMany = null }) { Text("Cancel") } },
            )
        }

        confirm?.takeIf { it.first.meta.request.app !in locked }?.let { (e, a) ->
            AlertDialog(
                onDismissRequest = { confirm = null },
                title = { Text(a.label) },
                text = { Text("\"${titleOf(e)}\" (${LocalPlayback.originOf(e)}) — this removes this source's files from the phone.") },
                confirmButton = { TextButton(onClick = {
                    confirm = null
                    val rest = app.downloads.sourcesOf(e.meta.id).filter { it.meta.id != e.meta.id }
                    if (a.builtin == "delete") openId = rest.firstOrNull()?.meta?.id
                    run(e, a)
                }) { Text(a.label) } },
                dismissButton = { TextButton(onClick = { confirm = null }) { Text("Cancel") } },
            )
        }

        // One title, everything about it. The page follows the chosen source.
        val first = openId?.let { id -> unlocked.firstOrNull { it.meta.id == id } }
        if (first != null) {
            val group = app.downloads.sourcesOf(first.meta.id).ifEmpty { listOf(first) }
            var chosen by rememberSaveable(openId) { mutableStateOf<String?>(null) }
            val opened = group.firstOrNull { it.meta.id == chosen } ?: group.first()
            BackHandler { openId = null }
            Box(Modifier.fillMaxSize().then(touches)) {
                Detail(opened, group, live, art, onBack = { openId = null }, onChoose = { chosen = it.meta.id }) { e, a ->
                    if (a.confirm) confirm = e to a else run(e, a)
                }
            }
            return
        }

        // One programme: its seasons and episodes.
        val episodes = openShow?.let { wanted -> unlocked.filter { app.downloads.isEpisode(it) && showOf(it) == wanted } }
        if (!episodes.isNullOrEmpty()) {
            BackHandler { openShow = null }
            Box(Modifier.fillMaxSize().then(touches)) {
                Show(episodes, live, art, onBack = { openShow = null }, onDeleteMany = { what, files -> confirmMany = what to files }) { e ->
                    confirm = e to ManifestAction("delete", "Delete from phone", "delete", confirm = true)
                }
            }
            return
        }

        // One creator's downloads.
        val byCreator = creator?.let { name -> unlocked.filter { it.meta.request.section == "onlyfans" && creatorName(it) == name } }
        if (!byCreator.isNullOrEmpty()) {
            BackHandler { creator = null }
            Box(Modifier.fillMaxSize().then(touches)) {
                CreatorScreen(creator!!, byCreator, live, art, onBack = { creator = null }) { openId = it.meta.id }
            }
            return
        }

        Column(Modifier.fillMaxSize().then(touches)) {
            Row(Modifier.fillMaxWidth().padding(16.dp, 16.dp, 8.dp, 4.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Downloads", fontSize = 22.sp, fontWeight = FontWeight.Bold, color = Color.White)
                    Text(
                        if (online) "Online" else "Offline · showing what is on this phone",
                        fontSize = 12.sp, color = if (online) Color(0xFF7BD88F) else Color(0xFFBBBBBB),
                    )
                }
                if (online && fromStart) TextButton(onClick = {
                    startActivity(Intent(this@OfflineActivity, MainActivity::class.java).putExtra(MainActivity.EXTRA_RELOAD, true).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP))
                    finish()
                }) { Text("Go online") }
                if (!online) TextButton(onClick = { checkOnline() }) { Text("Retry") }
            }
            val running = unlocked.count { it.meta.state in ACTIVE }
            val stopped = unlocked.count { it.meta.state in STOPPED && !it.meta.superseded }
            if (running > 0 || stopped > 0) {
                Row(Modifier.padding(horizontal = 16.dp, vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    if (running > 0) PageButton("⏸  Pause all ($running)") {
                        if (locked.isEmpty()) app.downloads.pauseAll() else unlocked.filter { it.meta.state in ACTIVE }.forEach { app.downloads.pause(it.meta.id) }
                    }
                    if (stopped > 0) PageButton("▶  Resume all ($stopped)") {
                        if (locked.isEmpty()) app.downloads.resumeAll()
                        else unlocked.filter { it.meta.state in STOPPED && !it.meta.superseded }.forEach { app.downloads.start(it.meta.id, now = true) }
                    }
                }
            }

            if (entries.isEmpty()) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text("Nothing downloaded yet.\nUse Download on any title in an app.", color = Color(0xFFAAAAAA), fontSize = 15.sp)
                }
                return@Column
            }

            ScrollableTabRow(selectedTabIndex = tab, edgePadding = 12.dp, containerColor = Color.Transparent) {
                tabs.forEachIndexed { i, (slug, name) ->
                    val color = manifests[slug]?.color?.let { runCatching { Color(it.toColorInt()) }.getOrNull() }
                    Tab(selected = tab == i, onClick = { tab = i }, text = {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            if (color != null) Box(Modifier.width(8.dp).height(8.dp).clip(RoundedCornerShape(4.dp)).background(color))
                            if (color != null) Spacer(Modifier.width(6.dp))
                            Text(manifests[slug]?.name ?: name)
                        }
                    })
                }
            }

            if (currentApp in locked) {
                val name = manifests[currentApp]?.name ?: tabs[tab].second
                Box(Modifier.weight(1f)) { LockPad(currentApp, name, app.locks) { lockTick++ } }
                return@Column
            }
            if (currentApp.isEmpty() && locked.isNotEmpty()) {
                val names = locked.joinToString(", ") { slug -> manifests[slug]?.name ?: tabs.first { it.first == slug }.second }
                Text(
                    "$names downloads are locked. Open that tab to unlock.", color = Color(0xFFAAAAAA), fontSize = 12.sp,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
                )
            }

            val sections = manifest?.sections.orEmpty()
            if (sections.size > 1) {
                LazyRow(Modifier.padding(horizontal = 12.dp, vertical = 6.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    items(sections) { s ->
                        FilterChip(selected = section == s.id, onClick = { section = s.id }, label = { Text(s.label) })
                    }
                }
            }

            val sec = sections.firstOrNull { it.id == section } ?: sections.firstOrNull()
            val known = sections.map { it.id }.toSet()
            val shown = unlocked
                .filter { currentApp.isEmpty() || it.meta.request.app == currentApp }
                .filter { e ->
                    if (sec == null || sections.size <= 1) true
                    // A section this manifest does not list (web links) belongs to the first.
                    else (e.meta.request.section?.takeIf { it in known } ?: sections.first().id) == sec.id
                }
                .let { list ->
                    if (sec?.sort == "title") list.sortedBy { titleOf(it).lowercase() } else list.sortedByDescending { it.meta.createdAt }
                }

            LazyVerticalGrid(
                columns = GridCells.Adaptive(130.dp),
                modifier = Modifier.weight(1f).padding(horizontal = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                if (sec?.id == "onlyfans") {
                    // By creator: one tile each, opening their downloads.
                    val creators = shown.groupBy { creatorName(it) }.toSortedMap(String.CASE_INSENSITIVE_ORDER).toList()
                    items(creators, key = { it.first }) { (name, list) -> CreatorTile(name, list, art) { creator = name } }
                } else {
                    // One card per film, however many sources it has, and one per programme, however many episodes.
                    items(shelfOf(shown, unlocked), key = { it.key }) { item ->
                        if (item.show != null) ShowCard(item.files, live, art) { openShow = item.show }
                        else {
                            val e = focusOf(item.files)
                            Card(e, item.files, art, item.files.size) { openId = item.files.first().meta.id }
                        }
                    }
                }
            }
            StorageLine()
        }
    }

    private class ShelfItem(val key: String, val files: List<DownloadStore.Entry>, val show: String? = null)

    private fun showOf(e: DownloadStore.Entry) = e.meta.request.app + "|" + (Enricher.meta(e, "show") ?: e.meta.request.key)

    private fun shelfOf(shown: List<DownloadStore.Entry>, all: List<DownloadStore.Entry>): List<ShelfItem> {
        val seen = HashSet<String>()
        return titlesOf(shown, all).mapNotNull { g ->
            val first = g.first()
            if (!app.downloads.isEpisode(first)) return@mapNotNull ShelfItem(first.meta.id, g)
            val show = showOf(first)
            if (!seen.add(show)) null
            else ShelfItem("show:$show", all.filter { app.downloads.isEpisode(it) && showOf(it) == show }, show)
        }
    }

    private fun statusOf(files: List<DownloadStore.Entry>, live: Map<String, aasmaan.player.download.Live>) =
        Sources.status(files.map { app.downloads.progressOf(it, live[it.meta.id]) })

    private fun showName(files: List<DownloadStore.Entry>) =
        files.firstNotNullOfOrNull { it.meta.details?.title?.ifBlank { null } } ?: Enricher.meta(files.first(), "showTitle") ?: files.first().meta.request.title

    @Composable
    private fun ShowCard(files: List<DownloadStore.Entry>, live: Map<String, aasmaan.player.download.Live>, art: Int, onClick: () -> Unit) {
        val poster = artwork(files, Enricher.POSTER, art)
        val name = showName(files)
        Column(Modifier.clickable(onClick = onClick)) {
            Box(Modifier.fillMaxWidth().aspectRatio(2f / 3f).clip(RoundedCornerShape(8.dp))) {
                Art(poster, name, Modifier.fillMaxSize())
                PosterBar(statusOf(files, live), Modifier.align(Alignment.BottomCenter))
                GroupControl(files, Modifier.align(Alignment.TopEnd).padding(6.dp))
            }
            Text(name, color = Color.White, fontSize = 13.sp, maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 4.dp))
            val seasons = files.map { number(it, "season") }.distinct().size
            Text("$seasons season${if (seasons == 1) "" else "s"} · ${files.size} episode${if (files.size == 1) "" else "s"}", color = Color(0xFF999999), fontSize = 11.sp, maxLines = 1)
        }
    }

    /** Pause everything running in a group; otherwise resume what stopped. */
    @Composable
    private fun GroupControl(files: List<DownloadStore.Entry>, modifier: Modifier) {
        val running = files.filter { it.meta.state in ACTIVE }
        val stopped = files.filter { it.meta.state in STOPPED }
        when {
            running.isNotEmpty() -> RoundControl("⏸", modifier) { running.forEach { app.downloads.pause(it.meta.id) } }
            stopped.isNotEmpty() -> RoundControl("▶", modifier) { stopped.forEach { app.downloads.start(it.meta.id, now = true) } }
        }
    }

    private fun number(e: DownloadStore.Entry, key: String) = Enricher.meta(e, key)?.toIntOrNull() ?: 0

    private fun groupActions(files: List<DownloadStore.Entry>, what: String): List<PageAction> = buildList {
        val running = files.filter { it.meta.state in ACTIVE }
        val stopped = files.filter { it.meta.state in STOPPED }
        if (running.isNotEmpty()) add(PageAction("⏸  Pause $what") { running.forEach { app.downloads.pause(it.meta.id) } })
        if (stopped.isNotEmpty()) add(PageAction("▶  Resume $what") { stopped.forEach { app.downloads.start(it.meta.id, now = true) } })
    }

    @Composable
    private fun Show(
        files: List<DownloadStore.Entry>,
        live: Map<String, aasmaan.player.download.Live>,
        art: Int,
        onBack: () -> Unit,
        onDeleteMany: (String, List<DownloadStore.Entry>) -> Unit,
        onDelete: (DownloadStore.Entry) -> Unit,
    ) {
        val seasons = files.groupBy { number(it, "season") }
        // The whole programme, from whichever download has the fullest list.
        val details = files.mapNotNull { it.meta.details }.maxByOrNull { it.episodes.size }
        val listed = details?.episodes.orEmpty().groupBy { it.season }
        // Specials last.
        val order = (seasons.keys + listed.keys).sortedBy { if (it == 0) Int.MAX_VALUE else it }
        var chosen by rememberSaveable(showOf(files.first())) { mutableStateOf<Int?>(null) }
        val showing = chosen?.takeIf { it in order } ?: order.firstOrNull { it in seasons } ?: order.first()
        val name = showName(files)
        val season = seasons[showing].orEmpty().sortedBy { number(it, "episode") }

        val saved = season.map { e ->
            val now = live[e.meta.id]
            val picture = artwork(listOf(e), Enricher.THUMBNAIL, art)
            val watched = LocalPlayback.progressOf(app, e)?.takeIf { it.duration > 0 }?.let { (it.position / it.duration).toFloat().coerceIn(0f, 1f) }
            val done = now?.done ?: e.meta.bytesDone
            val note = when (e.meta.state) {
                DownloadState.DONE -> listOfNotNull(LocalPlayback.sizeOf(e).takeIf { it > 0 }?.let(DownloadWorker::human), e.meta.origin).joinToString(" · ")
                DownloadState.DOWNLOADING -> listOfNotNull(
                    done.takeIf { it > 0 }?.let(DownloadWorker::human), now?.speed()?.ifBlank { null }, e.meta.route?.let(Sources::routeText),
                ).joinToString(" · ")
                else -> listOfNotNull(stateLabel(e), e.meta.error?.takeIf { e.meta.state == DownloadState.QUEUED }).joinToString(" · ")
            }
            val episode = number(e, "episode")
            val info = listed[showing]?.firstOrNull { it.episode == episode }
            EpisodeView(
                id = e.meta.id,
                number = episode,
                name = Enricher.meta(e, "episodeTitle") ?: info?.title ?: e.meta.request.title,
                released = Enricher.meta(e, "released") ?: info?.released,
                overview = Enricher.meta(e, "overview") ?: info?.overview,
                picture = picture,
                status = statusOf(listOf(e), live),
                note = note,
                watched = watched,
                onPlay = if (LocalPlayback.playable(e)) ({ primary(e) }) else null,
                onPause = if (e.meta.state in ACTIVE) ({ app.downloads.pause(e.meta.id) }) else null,
                onResume = if (e.meta.state in STOPPED) ({ app.downloads.start(e.meta.id, now = true) }) else null,
                onDelete = { onDelete(e) },
            )
        }
        val have = saved.map { it.number }.toSet()
        val missing = listed[showing].orEmpty().filter { it.episode !in have }.map {
            EpisodeView(
                id = "missing:$showing:${it.episode}", number = it.episode, name = it.title ?: "Episode ${it.episode}",
                released = it.released, overview = it.overview,
            )
        }
        val rows = (saved + missing).sortedBy { it.number }
        val seasonViews = order.map { n -> SeasonView(n, seasons[n]?.let { statusOf(it, live) }) }
        val seasonName = seasonViews.first { it.number == showing }.label

        StremioShowPage(
            title = name,
            details = details,
            backdrop = artwork(files, Enricher.BACKDROP, art, 1) ?: artwork(files, Enricher.POSTER, art, 1),
            status = statusOf(files, live),
            accent = accentOf(files.first()),
            seasons = seasonViews,
            showing = showing,
            onSeason = { chosen = it },
            episodes = rows,
            showActions = groupActions(files, "all") + PageAction("Delete show", danger = true) { onDeleteMany(name, files) },
            seasonActions = if (season.isEmpty()) emptyList()
            else groupActions(season, "season") + PageAction("Delete ${seasonName.lowercase()}", danger = true) { onDeleteMany("$name, $seasonName", season) },
            onBack = onBack,
        )
    }

    /** The colour an app registered for itself (Stremio TV sends the viewer's accent). */
    private fun accentOf(e: DownloadStore.Entry): Color? =
        app.manifests.get(e.meta.request.app)?.color?.let { runCatching { Color(it.toColorInt()) }.getOrNull() }

    /** The titles with a source in [shown], each with ALL its sources, newest activity first. */
    private fun titlesOf(shown: List<DownloadStore.Entry>, all: List<DownloadStore.Entry>): List<List<DownloadStore.Entry>> {
        val wanted = shown.map { it.meta.id }.toSet()
        val position = shown.mapIndexed { i, e -> e.meta.id to i }.toMap()
        return app.downloads.titles(all)
            .filter { g -> g.any { it.meta.id in wanted } }
            .sortedBy { g -> g.minOf { position[it.meta.id] ?: Int.MAX_VALUE } }
    }

    /** The source a card speaks for: one that is downloading, else the last played. */
    private fun focusOf(g: List<DownloadStore.Entry>) = g.firstOrNull { it.meta.state in ACTIVE } ?: g.first()

    private fun titleOf(e: DownloadStore.Entry) = e.meta.details?.title?.ifBlank { null } ?: e.meta.request.title

    private fun creatorName(e: DownloadStore.Entry): String =
        e.meta.creator?.title?.ifBlank { null } ?: Enricher.meta(e, "performer") ?: Enricher.meta(e, "site") ?: "Unknown creator"

    /** A stored image beside the first download that has it; re-read when [art] moves. */
    @Composable
    private fun artwork(candidates: List<DownloadStore.Entry>, name: String, art: Int, sample: Int = 2): Bitmap? {
        val bitmap by produceState<Bitmap?>(null, candidates.firstOrNull()?.meta?.id, name, art) {
            value = withContext(Dispatchers.IO) { candidates.firstNotNullOfOrNull { loadImage(it, name, sample) } }
        }
        return bitmap
    }

    @Composable
    private fun Card(e: DownloadStore.Entry, group: List<DownloadStore.Entry>, art: Int, sources: Int = 1, onClick: () -> Unit) {
        val poster = artwork(listOf(e), Enricher.POSTER, art)
        val live by app.downloads.live.collectAsState()
        // Several sources of a title are as done as the best of them.
        val shown = group.firstOrNull { it.meta.state == DownloadState.DONE } ?: e
        Column(Modifier.clickable(onClick = onClick)) {
            Box(Modifier.fillMaxWidth().aspectRatio(2f / 3f).clip(RoundedCornerShape(8.dp))) {
                Art(poster, titleOf(e), Modifier.fillMaxSize())
                PosterBar(statusOf(listOf(shown), live), Modifier.align(Alignment.BottomCenter))
                TransferControl(e, Modifier.align(Alignment.TopEnd).padding(6.dp))
                // How many sources this title has.
                if (sources > 1) {
                    Box(Modifier.align(Alignment.TopStart).padding(6.dp).size(28.dp).clip(CircleShape).background(Palette.Primary), contentAlignment = Alignment.Center) {
                        Text("$sources", color = Palette.OnPrimary, fontSize = 14.sp, fontWeight = FontWeight.Black)
                    }
                }
            }
            Text(titleOf(e), color = Color.White, fontSize = 13.sp, maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 4.dp))
            val under = listOfNotNull(
                e.meta.details?.studio ?: Enricher.meta(e, "source") ?: Enricher.meta(e, "site"),
                e.meta.details?.date?.take(4),
            ).joinToString(" · ")
            if (under.isNotBlank()) Text(under, color = Color(0xFF999999), fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }

    /** The add-on's account card: a round picture with the name under it. */
    @Composable
    private fun CreatorTile(name: String, list: List<DownloadStore.Entry>, art: Int, onClick: () -> Unit) {
        val picture = artwork(list, Enricher.CREATOR, art) ?: artwork(list, Enricher.POSTER, art)
        Column(Modifier.clickable(onClick = onClick), horizontalAlignment = Alignment.CenterHorizontally) {
            Art(picture, initials(name), Modifier.fillMaxWidth().aspectRatio(1f).clip(CircleShape).border(1.dp, Palette.OfLine, CircleShape))
            Text(name, color = Color.White, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth().padding(top = 8.dp))
            val busy = list.count { it.meta.state != DownloadState.DONE }
            Text("${list.size} download${if (list.size == 1) "" else "s"}" + if (busy > 0) " · $busy in progress" else "", color = Palette.OfMuted, fontSize = 11.sp, textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth())
        }
    }

    @Composable
    private fun CreatorScreen(
        name: String,
        list: List<DownloadStore.Entry>,
        live: Map<String, aasmaan.player.download.Live>,
        art: Int,
        onBack: () -> Unit,
        onOpen: (DownloadStore.Entry) -> Unit,
    ) {
        val profile = list.firstNotNullOfOrNull { it.meta.creator }
        val banner = artwork(list, Enricher.CREATOR_BANNER, art, 1)
        val avatar = artwork(list, Enricher.CREATOR, art, 1)
        var tab by rememberSaveable(name) { mutableStateOf("all") }
        val busy = list.count { it.meta.state != DownloadState.DONE }
        val shown = list
            .filter { tab == "all" || (tab == "done") == (it.meta.state == DownloadState.DONE) }
            .sortedByDescending { it.meta.createdAt }

        LazyVerticalGrid(
            columns = GridCells.Adaptive(170.dp),
            modifier = Modifier.fillMaxSize().padding(horizontal = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            item(span = { GridItemSpan(maxLineSpan) }) {
                Column {
                    Text("‹ Downloads", color = Palette.Foreground, fontSize = 14.sp, modifier = Modifier.clickable(onClick = onBack).padding(vertical = 14.dp))
                    CreatorHeader(
                        name, profile, banner, avatar,
                        tabs = listOfNotNull(
                            "all" to "All ${list.size}",
                            "done" to "Downloaded ${list.size - busy}",
                            if (busy > 0) "busy" to "In progress $busy" else null,
                        ),
                        tab = tab, onTab = { tab = it },
                    )
                    val running = list.filter { it.meta.state in ACTIVE }
                    val stopped = list.filter { it.meta.state in STOPPED }
                    if (running.isNotEmpty() || stopped.isNotEmpty()) {
                        Row(Modifier.padding(top = 12.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            if (running.isNotEmpty()) PageButton("⏸  Pause these") { running.forEach { app.downloads.pause(it.meta.id) } }
                            if (stopped.isNotEmpty()) PageButton("▶  Resume these") { stopped.forEach { app.downloads.start(it.meta.id, now = true) } }
                        }
                    }
                }
            }
            items(shown, key = { it.meta.id }) { e -> VideoTile(e, live[e.meta.id], art, onDetails = { onOpen(e) }) }
        }
    }

    /** The performer page's video tile: the picture, a play mark, the length. Tap plays; ⋮ opens the details. */
    @Composable
    private fun VideoTile(e: DownloadStore.Entry, live: aasmaan.player.download.Live?, art: Int, onDetails: () -> Unit) {
        val picture = artwork(listOf(e), Enricher.POSTER, art)
        val playable = LocalPlayback.playable(e)
        Column {
            Box(Modifier.fillMaxWidth().aspectRatio(1.6f).clip(RoundedCornerShape(6.dp)).clickable { if (playable) primary(e) else onDetails() }) {
                Art(picture, titleOf(e), Modifier.fillMaxSize())
                if (playable) Text("▶", color = Color(0xD9FFFFFF), fontSize = 30.sp, modifier = Modifier.align(Alignment.Center))
                val seconds = e.meta.parts.sumOf { it.duration ?: 0.0 }
                if (seconds > 0) Text(
                    PlayerActivity.fmt(seconds), color = Color.White, fontSize = 10.sp,
                    modifier = Modifier.align(Alignment.TopStart).padding(6.dp).clip(RoundedCornerShape(4.dp)).background(Color(0xBF000000)).padding(horizontal = 6.dp, vertical = 2.dp),
                )
                TransferControl(e, Modifier.align(Alignment.TopEnd).padding(6.dp))
                PosterBar(statusOf(listOf(e), if (live != null) mapOf(e.meta.id to live) else emptyMap()), Modifier.align(Alignment.BottomCenter), small = true)
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(titleOf(e), color = Color.White, fontSize = 12.sp, maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f).clickable(onClick = onDetails).padding(top = 4.dp))
                Text("⋮", color = Palette.OfMuted, fontSize = 20.sp, modifier = Modifier.clickable(onClick = onDetails).padding(horizontal = 8.dp, vertical = 4.dp))
            }
        }
    }

    /** Pause while it runs, resume when it has stopped; nothing once complete. */
    @Composable
    private fun TransferControl(e: DownloadStore.Entry, modifier: Modifier) {
        when {
            e.meta.state in ACTIVE -> RoundControl("⏸", modifier) { app.downloads.pause(e.meta.id) }
            e.meta.state in STOPPED && !e.meta.superseded -> RoundControl("▶", modifier) { app.downloads.start(e.meta.id, now = true) }
        }
    }

    @Composable
    private fun Detail(
        e: DownloadStore.Entry,
        group: List<DownloadStore.Entry>,
        liveAll: Map<String, aasmaan.player.download.Live>,
        art: Int,
        onBack: () -> Unit,
        onChoose: (DownloadStore.Entry) -> Unit,
        actOn: (DownloadStore.Entry, ManifestAction) -> Unit,
    ) {
        val live = liveAll[e.meta.id]
        fun act(a: ManifestAction) = actOn(e, a)
        // The title's description comes from whichever source has it (a web video has none).
        val d = e.meta.details ?: group.firstNotNullOfOrNull { it.meta.details }
        val dated = group.firstOrNull { it.meta.details != null } ?: e
        val rows = group.map { s ->
            val l = liveAll[s.meta.id]
            val speed = if (s.meta.state == DownloadState.DOWNLOADING) l?.speed().orEmpty() else ""
            SourceRow(
                origin = LocalPlayback.originOf(s),
                quality = LocalPlayback.qualityOf(s),
                size = LocalPlayback.sizeOf(s).takeIf { it > 0 }?.let(DownloadWorker::human).orEmpty(),
                name = s.meta.release ?: s.meta.parts.firstOrNull()?.filename ?: s.meta.request.title,
                status = listOfNotNull(
                    LocalPlayback.stateOf(s, l?.done ?: s.meta.bytesDone),
                    if (s.meta.parts.size > 1) "${s.meta.parts.size} files" else null,
                    speed.ifBlank { null },
                    s.meta.error?.takeIf { s.meta.state == DownloadState.ERROR },
                ).joinToString(" · "),
                lastPlayed = s.meta.lastPlayedAt?.let { "played " + android.text.format.DateUtils.getRelativeTimeSpanString(it) },
                selected = s.meta.id == e.meta.id,
                onSelect = { onChoose(s) },
                onPlay = if (LocalPlayback.playable(s)) ({ onChoose(s); actOn(s, ManifestAction("resume", "Play", "resume")) }) else null,
                onPause = if (s.meta.state in ACTIVE) ({ app.downloads.pause(s.meta.id) }) else null,
                onResume = if (s.meta.state in STOPPED && !s.meta.superseded) ({ app.downloads.start(s.meta.id, now = true) }) else null,
                onDelete = { actOn(s, ManifestAction("delete", "Delete from phone", "delete", confirm = true)) },
            )
        }
        val manifest = app.manifests.resolved(e.meta.request.app, e.meta.appName)
        val progress = LocalPlayback.progressOf(app, e)
        val size = e.meta.parts.sumOf { it.size ?: 0L }
        val done = live?.done ?: e.meta.bytesDone
        val total = live?.total ?: e.meta.bytesTotal
        val finished = e.meta.state == DownloadState.DONE
        val speed = if (e.meta.state == DownloadState.DOWNLOADING) live?.speed().orEmpty() else ""

        val view = TitleView(
            title = titleOf(dated),
            sources = rows,
            studio = listOfNotNull(d?.studio ?: Enricher.meta(e, "source") ?: Enricher.meta(e, "site"), d?.network).joinToString(" · ").ifBlank { null },
            creator = e.meta.creator?.title ?: Enricher.meta(e, "performer"),
            details = d,
            seconds = d?.runtime ?: e.meta.parts.sumOf { it.duration ?: 0.0 }.takeIf { it > 0 },
            poster = artwork(listOf(dated) + group, Enricher.POSTER, art, 1),
            backdrop = artwork(listOf(dated) + group, Enricher.BACKDROP, art, 1),
            parts = e.meta.parts,
            sizeLabel = if (size > 0) DownloadWorker.human(size) else "",
            state = e.meta.state,
            statusLine = if (finished) "Downloaded to this phone and ready to play." else stateLabel(e),
            progress = if (!finished && total > 0) (done.toFloat() / total).coerceIn(0f, 1f) else null,
            progressLabel = if (!finished && total > 0) "${DownloadWorker.human(done)} of ${DownloadWorker.human(total)} · ${done * 100 / total}%" + if (speed.isNotBlank()) " · $speed" else "" else null,
            routeLine = e.meta.route?.let(aasmaan.player.download.Sources::routeText),
            routeNote = e.meta.routeNote?.takeIf { !finished },
            playable = LocalPlayback.playable(e),
            resumeAt = progress?.position?.takeIf { it > 30 && (progress.duration <= 0 || it < progress.duration * 0.95) },
            waitingForDetails = d == null && group.any { Enricher.titleUrl(it.meta.request) != null },
        )

        // Pause/resume first, then the app's own actions (Play is the main button above).
        val actions = buildList {
            when {
                e.meta.state in ACTIVE -> add(PageAction("⏸  Pause") { act(ManifestAction("_pause", "Pause download", "pause")) })
                e.meta.state in STOPPED && !e.meta.superseded -> add(PageAction("▶  Resume download") { act(ManifestAction("_resume", "Resume download", "continue")) })
            }
            if (Enricher.meta(e, "kind") != null) add(PageAction("Delete", danger = true) { act(ManifestAction("delete", "Delete from phone", "delete", confirm = true)) })
            manifest.actions.filterNot { it.builtin in setOf("play", "resume", "delete") }.forEach { a ->
                val disabled = a.online && !online
                add(PageAction(a.label + if (disabled) " (offline)" else "", !disabled, a.builtin == "delete") { act(a) })
            }
            if (finished && Enricher.meta(e, "kind") == null) add(PageAction("Download the current version too", online) { act(ManifestAction("_version", "Download the current version too", "version", online = true)) })
        }

        if (Enricher.meta(e, "kind") != null) {
            StremioMoviePage(view, statusOf(listOf(e), liveAll), accentOf(e), actions, onBack) { fromStart ->
                act(ManifestAction("resume", "Play", if (fromStart || view.resumeAt == null) "play" else "resume"))
            }
            return
        }

        TitlePage(
            view, actions, onBack,
            onPlay = { fromStart ->
                act(ManifestAction("resume", "Play", if (fromStart || view.resumeAt == null) "play" else "resume"))
            },
            onPlayFrom = { seconds ->
                lifecycleScope.launch { localRequest(e, fromStart = false)?.let { PlayerActivity.start(this@OfflineActivity, it.copy(startAt = seconds)) } }
            },
        )
    }

    private fun stateLabel(e: DownloadStore.Entry) = when (e.meta.state) {
        DownloadState.QUEUED -> if (app.prefs.wifiOnly) "Waiting for Wi-Fi" else "Queued"
        DownloadState.PREPARING -> "Server is preparing…"
        DownloadState.DOWNLOADING -> "Downloading"
        DownloadState.PAUSED -> "Paused"
        DownloadState.NEEDS_LOGIN -> "Sign in to ${e.meta.appName}"
        DownloadState.ERROR -> "Failed: ${e.meta.error ?: ""}"
        DownloadState.DONE -> ""
    }

    @Composable
    private fun StorageLine() {
        val text by produceState("", Unit) {
            value = withContext(Dispatchers.IO) {
                val used = app.downloads.all.value.sumOf { it.meta.parts.sumOf { p -> p.size ?: 0L } }
                val free = runCatching { StatFs(getExternalFilesDir(null)!!.path).availableBytes }.getOrDefault(0L)
                "${DownloadWorker.human(used)} downloaded · ${DownloadWorker.human(free)} free · ${Storage.rootLabel(this@OfflineActivity)}"
            }
        }
        Row(Modifier.fillMaxWidth().padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(text, color = Color(0xFF888888), fontSize = 11.sp, modifier = Modifier.weight(1f))
            TextButton(onClick = { lifecycleScope.launch(Dispatchers.IO) { app.downloads.rescan() } }) { Text("Rescan folder") }
        }
    }

    // ---- actions ---------------------------------------------------------------

    private fun primary(e: DownloadStore.Entry) {
        if (e.meta.state != DownloadState.DONE) {
            if (e.meta.state in setOf(DownloadState.PAUSED, DownloadState.ERROR, DownloadState.NEEDS_LOGIN, DownloadState.QUEUED)) app.downloads.start(e.meta.id, now = true)
            // Play what has arrived; the player waits at the end of it.
            if (!LocalPlayback.playable(e)) return
        }
        val p = app.progress.get(e.meta.request.app, e.meta.request.key)
        run(e, ManifestAction("resume", "Resume", if (p != null && p.position > 30) "resume" else "play"))
    }

    private fun run(e: DownloadStore.Entry, a: ManifestAction) {
        when (a.builtin) {
            "play" -> lifecycleScope.launch { localRequest(e, fromStart = true)?.let { PlayerActivity.start(this@OfflineActivity, it) } }
            "resume" -> lifecycleScope.launch { localRequest(e, fromStart = false)?.let { PlayerActivity.start(this@OfflineActivity, it) } }
            "external" -> lifecycleScope.launch { localRequest(e, fromStart = false)?.let { ExternalPlayer.open(this@OfflineActivity, it) } }
            "delete" -> lifecycleScope.launch(Dispatchers.IO) { app.downloads.delete(e.meta.id) }
            "pause" -> app.downloads.pause(e.meta.id)
            "version" -> lifecycleScope.launch {
                val message = withContext(Dispatchers.IO) {
                    runCatching { if (app.downloads.addVersion(e)) "Downloading another version" else "You already have the current version" }
                        .getOrElse { "Could not check: ${it.message}" }
                }
                android.widget.Toast.makeText(this@OfflineActivity, message, android.widget.Toast.LENGTH_LONG).show()
            }
            // Carry on from the bytes already here ("redownload" starts over).
            "continue" -> app.downloads.start(e.meta.id, now = true)
            "redownload" -> {
                app.downloads.update(e.meta.id) { it.copy(state = DownloadState.QUEUED, error = null, parts = it.parts.map { p -> p.copy(done = false) }) }
                app.downloads.start(e.meta.id)
            }
            "openUrl" -> {
                val raw = a.url?.let { template(it, e) } ?: return
                val path = if (raw.contains("://") || raw.startsWith("/app/")) raw else "/app/${e.meta.request.app}${if (raw.startsWith("/")) "" else "/"}$raw"
                startActivity(
                    Intent(this, MainActivity::class.java)
                        .setData(Uri.parse(app.http.absolute(path)))
                        .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
                )
            }
        }
    }

    private fun metaValue(e: DownloadStore.Entry, path: String): String? {
        val key = path.removePrefix("meta.")
        return (e.meta.request.meta[key] as? JsonPrimitive)?.contentOrNull
    }

    private fun template(t: String, e: DownloadStore.Entry): String =
        Regex("\\{([a-zA-Z0-9_.]+)\\}").replace(t) { m ->
            when (val k = m.groupValues[1]) {
                "key" -> e.meta.request.key
                "title" -> Uri.encode(e.meta.request.title)
                else -> metaValue(e, k) ?: ""
            }
        }

    private suspend fun localRequest(e: DownloadStore.Entry, fromStart: Boolean): PlayRequest? = withContext(Dispatchers.IO) {
        LocalPlayback.request(app, e, fromStart)
    }

    private fun loadImage(e: DownloadStore.Entry, name: String, sample: Int): Bitmap? = runCatching {
        val dir = app.downloads.dirOf(e) ?: return null
        val file = Enricher.image(dir, name) ?: return null
        val options = BitmapFactory.Options().apply { inSampleSize = sample }
        contentResolver.openInputStream(file.uri)!!.use { BitmapFactory.decodeStream(it, null, options) }
    }.getOrNull()

    companion object {
        private val ACTIVE = setOf(DownloadState.QUEUED, DownloadState.PREPARING, DownloadState.DOWNLOADING)
        private val STOPPED = setOf(DownloadState.PAUSED, DownloadState.ERROR, DownloadState.NEEDS_LOGIN)

        const val EXTRA_APP = "app"
        const val EXTRA_FROM_START = "fromStart"
    }
}
