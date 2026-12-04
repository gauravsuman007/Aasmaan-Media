package aasmaan.player.settings

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import aasmaan.player.app
import aasmaan.player.download.Storage
import aasmaan.player.web.MainActivity
import aasmaan.player.shell.BarTab
import aasmaan.player.shell.BottomBar
import aasmaan.player.shell.openBarTab
import aasmaan.player.update.Updater
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class SettingsActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val firstRun = intent.getBooleanExtra(EXTRA_FIRST_RUN, false)
        if (android.os.Build.VERSION.SDK_INT >= 33) {
            requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 1)
        }
        setContent {
            MaterialTheme(colorScheme = darkColorScheme(primary = Color(0xFFF59E0B))) {
                Surface(Modifier.fillMaxSize(), color = Color(0xFF0B0B0F)) {
                    Column(Modifier.fillMaxSize().safeDrawingPadding()) {
                        androidx.compose.foundation.layout.Box(Modifier.weight(1f)) { Content(firstRun) }
                        // Nothing to go to until the server is set up.
                        if (!firstRun) BottomBar(BarTab.SETTINGS) { openBarTab(it, BarTab.SETTINGS) }
                    }
                }
            }
        }
    }

    @Composable
    private fun Content(firstRun: Boolean) {
        val p = app.prefs
        val scope = rememberCoroutineScope()
        var url by remember { mutableStateOf(p.muxUrl) }
        var status by remember { mutableStateOf("") }
        var authUser by remember { mutableStateOf(p.authUser) }
        var authPass by remember { mutableStateOf(p.authPass) }
        var tick by remember { mutableStateOf(0) } // re-read prefs after a change

        val pickFolder = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
            if (uri != null) {
                contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
                )
                p.downloadTree = uri.toString()
                scope.launch(Dispatchers.IO) { app.downloads.rescan() }
                tick++
            }
        }

        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp)) {
            key(tick) {
                Text(if (firstRun) "Welcome to Aasmaan Media" else "Settings", fontSize = 24.sp, fontWeight = FontWeight.Bold, color = Color.White)
                Spacer(Modifier.height(16.dp))

                Header("Multiplexer")
                OutlinedTextField(url, { url = it }, label = { Text("Address (https://… when over the Internet)") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                Text("Password protection (HTTP auth) — leave blank if the server has none", color = Color(0xFF999999), fontSize = 12.sp, modifier = Modifier.padding(top = 8.dp))
                OutlinedTextField(authUser, { authUser = it }, label = { Text("Username") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(
                    authPass, { authPass = it }, label = { Text("Password") }, singleLine = true,
                    visualTransformation = androidx.compose.ui.text.input.PasswordVisualTransformation(),
                    keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(keyboardType = androidx.compose.ui.text.input.KeyboardType.Password),
                    modifier = Modifier.fillMaxWidth(),
                )
                if (url.trim().startsWith("http://") && authUser.isNotBlank() && !url.contains("192.168.") && !url.contains("10.") && !url.contains(".local")) {
                    Text("Over plain http the password crosses the Internet readable by anyone on the way. Use https.", color = Color(0xFFFFB74D), fontSize = 12.sp)
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Button(onClick = {
                        p.muxUrl = url
                        p.authUser = authUser.trim()
                        p.authPass = authPass
                        status = "Checking…"
                        scope.launch {
                            val code = withContext(Dispatchers.IO) { app.http.probeCode() }
                            val ok = code in 200..499 && code != 401 && code != 407
                            status = when {
                                ok -> "Connected"
                                code == 401 || code == 407 -> "Wrong username or password"
                                else -> "Could not reach it (saved anyway)"
                            }
                            if (ok && firstRun) {
                                startActivity(Intent(this@SettingsActivity, MainActivity::class.java))
                                finish()
                            }
                        }
                    }) { Text(if (firstRun) "Connect" else "Save") }
                    Text("  $status", color = Color(0xFFBBBBBB))
                }

                Header("Downloads")
                Text("Folder: ${Storage.rootLabel(this@SettingsActivity)}", color = Color.White)
                Text("Inside it: <App>/<section>/<title>/files", color = Color(0xFF999999), fontSize = 12.sp)
                Row {
                    TextButton(onClick = { pickFolder.launch(null) }) { Text("Choose folder") }
                    if (p.downloadTree != null) TextButton(onClick = { p.downloadTree = null; tick++ }) { Text("Use app storage") }
                    TextButton(onClick = { scope.launch(Dispatchers.IO) { app.downloads.rescan() } }) { Text("Rescan") }
                }
                Toggle("Wi-Fi only", p.wifiOnly) { p.wifiOnly = it; tick++ }
                Text(
                    if (p.downloadTree == null)
                        "Private: other apps cannot see downloads kept in app storage. Uninstalling the app deletes them."
                    else
                        "Hidden from galleries and media libraries, but a file manager or a player that browses folders can still open a folder you chose. Use app storage to keep them private.",
                    color = Color(0xFF999999), fontSize = 12.sp,
                )

                Header("Default player")
                listOf("builtin" to "Built-in player", "external" to "External app (chooser)", "web" to "The app's own web player").forEach { (k, label) ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        RadioButton(p.defaultPlayer == k, { p.defaultPlayer = k; tick++ })
                        Text(label, color = Color.White)
                    }
                }

                Header("YouTube videos")
                listOf("app" to "Play in this app", "youtube" to "Open in the YouTube app").forEach { (k, label) ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        RadioButton(p.youtubeMode == k, { p.youtubeMode = k; tick++ })
                        Text(label, color = Color.White)
                    }
                }

                Header("Video route")
                Text(
                    if (app.http.isRemote()) "You're reaching the server by an Internet address." else "You're reaching the server on your home network.",
                    color = Color(0xFF999999), fontSize = 12.sp,
                )
                listOf(
                    "auto" to "Automatic — straight from the source when away from home",
                    "direct" to "Always straight from the source when it allows it",
                    "server" to "Always through the server (normal routing)",
                ).forEach { (k, label) ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        RadioButton(p.routeMode == k, { p.routeMode = k; tick++ })
                        Text(label, color = Color.White)
                    }
                }
                Text("Direct skips your home connection and the VPN. You can switch per video from the player's route button.", color = Color(0xFF888888), fontSize = 12.sp)

                Header("Player")
                Toggle("Swipe left side for brightness", p.gestureBrightness) { p.gestureBrightness = it; tick++ }
                Toggle("Swipe right side for volume (and boost past 100%)", p.gestureVolume) { p.gestureVolume = it; tick++ }
                Toggle("Swipe sideways to seek", p.gestureSeek) { p.gestureSeek = it; tick++ }
                Toggle("Keep playing in the background", p.backgroundPlay) { p.backgroundPlay = it; tick++ }
                Toggle("Picture-in-picture when leaving", p.autoPip) { p.autoPip = it; tick++ }
                Toggle("Software audio for AC3 / DTS / TrueHD", p.ffmpegAudio) { p.ffmpegAudio = it; tick++ }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Double-tap seek: ${p.seekStepSec}s", color = Color.White, modifier = Modifier.weight(1f))
                    listOf(5, 10, 15, 30).forEach { s -> TextButton(onClick = { p.seekStepSec = s; tick++ }) { Text("$s") } }
                }
                var audioLang by remember { mutableStateOf(p.preferredAudioLang) }
                var subLang by remember { mutableStateOf(p.preferredSubLang) }
                OutlinedTextField(audioLang, { audioLang = it; p.preferredAudioLang = it.trim() }, label = { Text("Preferred audio language (e.g. en)") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(subLang, { subLang = it; p.preferredSubLang = it.trim() }, label = { Text("Preferred subtitle language") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                Text("Player changes apply to the next video.", color = Color(0xFF888888), fontSize = 12.sp)
                Header("About")
                Text("Aasmaan Media ${aasmaan.player.BuildConfigLite.VERSION}", color = Color.White)
                UpdateControls()
                Spacer(Modifier.height(40.dp))
            }
        }
    }

    @Composable
    private fun UpdateControls() {
        val scope = rememberCoroutineScope()
        var status by remember { mutableStateOf("") }
        var found by remember { mutableStateOf<Updater.Release?>(null) }
        var file by remember { mutableStateOf<java.io.File?>(null) }
        var busy by remember { mutableStateOf(false) }

        fun run(work: suspend () -> Unit) {
            busy = true
            scope.launch {
                runCatching { work() }.onFailure { status = "Update failed: ${it.message}" }
                busy = false
            }
        }

        fun install(f: java.io.File) {
            if (!Updater.install(this@SettingsActivity, f)) status = "Allow installs from this app, then tap Install again"
        }

        val blocked = Updater.blockedByAdmin(this@SettingsActivity)
        if (blocked) Text("Updates can't be installed here: blocked by your device administrator.", color = Color(0xFFFFB74D))
        val release = found
        val ready = file
        Button(enabled = !busy && !(blocked && release != null), onClick = {
            when {
                ready != null -> run { install(ready) }
                release != null -> run {
                    val f = withContext(Dispatchers.IO) { Updater.download(applicationContext, release) { status = "Downloading… $it%" } }
                    file = f
                    status = "Downloaded ${release.version}"
                    install(f)
                }
                else -> run {
                    status = "Checking…"
                    val latest = withContext(Dispatchers.IO) { Updater.latest() }
                    if (Updater.isNewer(latest.version, aasmaan.player.BuildConfigLite.VERSION) && latest.apk != null) {
                        found = latest
                        status = "Version ${latest.version} is available"
                    } else {
                        status = "You have the latest version"
                    }
                }
            }
        }) { Text(if (ready != null) "Install" else if (release != null) "Download and install" else "Check for updates") }
        if (status.isNotEmpty()) Text(status, color = Color(0xFFBBBBBB))
    }

    @Composable
    private fun key(k: Any, content: @Composable () -> Unit) = androidx.compose.runtime.key(k) { content() }

    @Composable
    private fun Header(text: String) {
        Spacer(Modifier.height(20.dp))
        Text(text, color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.Bold)
        Spacer(Modifier.height(6.dp))
    }

    @Composable
    private fun Toggle(label: String, value: Boolean, onChange: (Boolean) -> Unit) {
        Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(label, color = Color.White, modifier = Modifier.weight(1f))
            Switch(value, onChange)
        }
    }

    companion object {
        const val EXTRA_FIRST_RUN = "firstRun"
    }
}
