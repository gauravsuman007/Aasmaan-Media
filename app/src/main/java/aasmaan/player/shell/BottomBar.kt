package aasmaan.player.shell

import android.app.Activity
import android.content.Intent
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import aasmaan.player.offline.OfflineActivity
import aasmaan.player.settings.SettingsActivity
import kotlin.math.cos
import kotlin.math.sin

/** The app's own places. They belong to the phone app, not to any server app. */
enum class BarTab(val label: String) { APPS("Apps"), DOWNLOADS("Downloads"), SETTINGS("Settings") }

private val Selected = Color(0xFFF59E0B)
private val Idle = Color(0xFFB8B8C0)

@Composable
fun BottomBar(current: BarTab?, onSelect: (BarTab) -> Unit) {
    Column(Modifier.fillMaxWidth().background(Color(0xFF101014))) {
        Box(Modifier.fillMaxWidth().height(1.dp).background(Color(0xFF26262F)))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
            BarTab.entries.forEach { tab ->
                val tint = if (tab == current) Selected else Idle
                Column(
                    Modifier.weight(1f).clickable(role = Role.Tab) { onSelect(tab) }.padding(vertical = 7.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Canvas(Modifier.size(22.dp)) { icon(tab, tint) }
                    Text(tab.label, color = tint, fontSize = 11.sp, fontWeight = if (tab == current) FontWeight.Bold else FontWeight.Medium)
                }
            }
        }
    }
}

private fun DrawScope.icon(tab: BarTab, tint: Color) {
    val w = size.width
    val line = w * 0.09f
    fun stroke(x1: Float, y1: Float, x2: Float, y2: Float) =
        drawLine(tint, Offset(w * x1, w * y1), Offset(w * x2, w * y2), line, StrokeCap.Round)
    when (tab) {
        BarTab.APPS -> for (x in listOf(0.12f, 0.57f)) for (y in listOf(0.12f, 0.57f)) {
            drawRoundRect(tint, Offset(w * x, w * y), Size(w * 0.31f, w * 0.31f), CornerRadius(w * 0.07f), style = Stroke(line))
        }
        BarTab.DOWNLOADS -> {
            stroke(0.5f, 0.12f, 0.5f, 0.62f)
            stroke(0.28f, 0.42f, 0.5f, 0.64f)
            stroke(0.72f, 0.42f, 0.5f, 0.64f)
            stroke(0.16f, 0.86f, 0.84f, 0.86f)
        }
        BarTab.SETTINGS -> {
            drawCircle(tint, w * 0.27f, style = Stroke(line))
            drawCircle(tint, w * 0.08f)
            for (i in 0 until 8) {
                val a = Math.PI * i / 4
                stroke(
                    0.5f + 0.29f * cos(a).toFloat(), 0.5f + 0.29f * sin(a).toFloat(),
                    0.5f + 0.41f * cos(a).toFloat(), 0.5f + 0.41f * sin(a).toFloat(),
                )
            }
        }
    }
}

/**
 * Move between the bar's places. They replace one another rather than pile up,
 * so Back from any of them returns to the web page underneath. [appSlug] opens
 * Downloads on that app's tab.
 */
fun Activity.openBarTab(tab: BarTab, current: BarTab?, appSlug: String? = null) {
    if (tab == current) return
    val target = when (tab) {
        BarTab.APPS -> AppsActivity::class.java
        BarTab.DOWNLOADS -> OfflineActivity::class.java
        BarTab.SETTINGS -> SettingsActivity::class.java
    }
    val intent = Intent(this, target).addFlags(Intent.FLAG_ACTIVITY_NO_ANIMATION)
    if (appSlug != null && tab == BarTab.DOWNLOADS) intent.putExtra(OfflineActivity.EXTRA_APP, appSlug)
    startActivity(intent)
    if (current != null) finish()
}
