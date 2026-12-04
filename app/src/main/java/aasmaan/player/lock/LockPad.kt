package aasmaan.player.lock

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private val Ink = Color(0xFFE8E8EF)
private val Quiet = Color(0xFF8B8B96)

/** The web app's lock screen and number pad, over one section only. */
@Composable
fun LockPad(slug: String, name: String, locks: AppLocks, onUnlocked: () -> Unit) {
    var digits by remember(slug) { mutableStateOf("") }
    var message by remember(slug) { mutableStateOf("") }
    var busy by remember(slug) { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    fun press(digit: String) {
        if (busy || digits.length >= 4) return
        digits += digit
        if (digits.length < 4) return
        busy = true
        message = ""
        scope.launch {
            val error = withContext(Dispatchers.Default) { locks.unlock(slug, digits) }
            busy = false
            digits = ""
            if (error == null) onUnlocked() else message = error
        }
    }

    Column(
        Modifier.fillMaxSize().background(Color(0xFF0B0B0F)).verticalScroll(rememberScrollState()).padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text("Locked", color = Ink, fontSize = 24.sp, fontWeight = FontWeight.Bold)
        Text("Enter your $name code to see these downloads.", color = Quiet, fontSize = 14.sp)
        Row(Modifier.padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            repeat(4) { slot ->
                val filled = digits.length > slot
                Box(Modifier.size(14.dp).clip(CircleShape).background(if (filled) Ink else Color.Transparent).border(1.dp, if (filled) Ink else Color(0xFF3A3A45), CircleShape))
            }
        }
        Text(message, color = Color(0xFFF87171), fontSize = 13.sp, modifier = Modifier.height(20.dp))
        listOf(listOf("1", "2", "3"), listOf("4", "5", "6"), listOf("7", "8", "9"), listOf("", "0", "⌫")).forEach { row ->
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                row.forEach { key ->
                    if (key.isEmpty()) Spacer(Modifier.width(64.dp))
                    else Box(
                        Modifier.width(64.dp).height(52.dp).clip(RoundedCornerShape(12.dp)).background(Color(0xFF14141A))
                            .border(1.dp, Color(0xFF26262F), RoundedCornerShape(12.dp))
                            .clickable(enabled = !busy) {
                                if (key == "⌫") { digits = digits.dropLast(1); message = "" } else press(key)
                            },
                        contentAlignment = Alignment.Center,
                    ) { Text(key, color = if (busy) Quiet else Ink, fontSize = 19.sp, fontWeight = FontWeight.SemiBold) }
                }
            }
        }
    }
}
