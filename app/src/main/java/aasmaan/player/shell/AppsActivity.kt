package aasmaan.player.shell

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.graphics.toColorInt
import androidx.lifecycle.lifecycleScope
import aasmaan.player.app
import aasmaan.player.web.MainActivity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** The multiplexer's apps as a native list: open one, hide or show it, or go to the multiplexer itself. */
class AppsActivity : ComponentActivity() {

    private var list by mutableStateOf<MuxAppList?>(null)
    private var failed by mutableStateOf(false)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        list = app.apps.cached()
        setContent {
            MaterialTheme(colorScheme = darkColorScheme(primary = Color(0xFFF59E0B))) {
                Surface(Modifier.fillMaxSize(), color = Color(0xFF0B0B0F)) {
                    Column(Modifier.fillMaxSize().safeDrawingPadding()) {
                        Box(Modifier.weight(1f)) { Content() }
                        BottomBar(BarTab.APPS) { openBarTab(it, BarTab.APPS) }
                    }
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        load()
    }

    private fun load() {
        lifecycleScope.launch {
            val found = withContext(Dispatchers.IO) { app.apps.fetch() }
            failed = found == null
            if (found != null) list = found
        }
    }

    /** Show [path] in the web view underneath. */
    private fun visit(path: String) {
        startActivity(
            Intent(this, MainActivity::class.java)
                .setData(Uri.parse(app.http.absolute(path)))
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
        )
        finish()
    }

    @Composable
    private fun Content() {
        var hidden by remember { mutableStateOf(app.apps.hidden) }
        var showHidden by remember { mutableStateOf(false) }
        fun set(slug: String, hide: Boolean) {
            app.apps.setHidden(slug, hide)
            hidden = app.apps.hidden
        }
        val all = list?.apps.orEmpty()
        val shown = all.filter { it.slug !in hidden }
        val put = all.filter { it.slug in hidden }

        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Apps", fontSize = 22.sp, fontWeight = FontWeight.Bold, color = Color.White)
            if (failed) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        if (all.isEmpty()) "Could not get the list of apps from the server." else "Could not reach the server. This is the last list it gave.",
                        color = Color(0xFFFFB74D), fontSize = 12.sp, modifier = Modifier.weight(1f),
                    )
                    TextButton(onClick = { load() }) { Text("Retry") }
                }
            }
            shown.forEach { one -> AppRow(one, "Hide", { visit("/app/${one.slug}/") }) { set(one.slug, true) } }
            if (put.isNotEmpty()) {
                Text(
                    "${if (showHidden) "▾" else "▸"} Hidden apps (${put.size})", color = Color(0xFFAAAAAA), fontSize = 14.sp,
                    modifier = Modifier.fillMaxWidth().clickable { showHidden = !showHidden }.padding(vertical = 10.dp),
                )
                if (showHidden) put.forEach { one -> AppRow(one, "Show", { visit("/app/${one.slug}/") }) { set(one.slug, false) } }
            }
            // Always here, even with no list: it is the way to the multiplexer's own pages.
            Row(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(Color(0xFF16161C)).clickable { visit("/apps") }.padding(14.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text(list?.name?.ifBlank { null } ?: "Multiplexer", color = Color.White, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
                    Text("The multiplexer's own page: sign out of apps, add or remove them", color = Color(0xFF999999), fontSize = 12.sp)
                }
                Text("›", color = Color(0xFF999999), fontSize = 22.sp)
            }
        }
    }

    @Composable
    private fun AppRow(one: MuxApp, action: String, onOpen: () -> Unit, onAction: () -> Unit) {
        val icon by produceState<Bitmap?>(null, one.slug) {
            value = withContext(Dispatchers.IO) {
                runCatching {
                    app.http.get("${app.http.base}/apps/icon/${one.slug}").use { r ->
                        if (!r.isSuccessful) null else r.body.bytes().let { BitmapFactory.decodeByteArray(it, 0, it.size) }
                    }
                }.getOrNull()
            }
        }
        val accent = one.color?.let { runCatching { Color(it.toColorInt()) }.getOrNull() } ?: Color(0xFF3F3F4A)
        Row(
            Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(Color(0xFF16161C)).clickable(onClick = onOpen).padding(12.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Box(Modifier.size(44.dp).clip(RoundedCornerShape(10.dp)).background(accent), contentAlignment = Alignment.Center) {
                val picture = icon
                if (picture != null) Image(picture.asImageBitmap(), null, Modifier.fillMaxSize().background(Color(0xFF1C1C22)))
                else Text(one.name.take(1).uppercase(), color = Color.White, fontSize = 20.sp, fontWeight = FontWeight.Black)
            }
            Column(Modifier.weight(1f)) {
                Text(one.name, color = Color.White, fontSize = 16.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(
                    listOfNotNull(if (one.signedIn) "Signed in" else null, one.description?.ifBlank { null }).joinToString(" · "),
                    color = Color(0xFF999999), fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
            }
            TextButton(onClick = onAction) { Text(action) }
        }
    }
}
