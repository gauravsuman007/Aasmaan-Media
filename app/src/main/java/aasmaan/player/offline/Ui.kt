package aasmaan.player.offline

import android.graphics.Bitmap
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * The web pages' own look, so a downloaded title reads like the page it came
 * from: riven's "darkmatter" theme (its oklch values as sRGB) for titles, and
 * the OnlyFans add-on's accent and surfaces for creators.
 */
object Palette {
    val Background = Color(0xFF121113)
    val Foreground = Color(0xFFC1C1C1)
    val Strong = Color(0xFFF2F2F2)
    val Primary = Color(0xFFE78A53)
    val OnPrimary = Color(0xFF121113)
    val Muted = Color(0xFF222222)
    val MutedForeground = Color(0xFF888888)
    val Border = Color(0xFF3A3A3F)
    val Danger = Color(0xFFF87171)
    val Imdb = Color(0xFFF5C518)

    val OfSurface = Color(0xFF141417)
    val OfAccent = Color(0xFF38BDF8)
    val OfLine = Color(0x1AFFFFFF)
    val OfMuted = Color(0xFFA1A1AA)

    val scheme = darkColorScheme(
        primary = Primary, onPrimary = OnPrimary, background = Background, surface = Background,
        onBackground = Foreground, onSurface = Foreground,
    )
}

/** Artwork, or a tile with the title on it: a download is never a blank. */
@Composable
fun Art(bitmap: Bitmap?, label: String, modifier: Modifier) {
    Box(modifier.background(Palette.Muted)) {
        if (bitmap != null) Image(bitmap.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
        else Text(
            label, color = Palette.MutedForeground, fontWeight = FontWeight.Bold, fontSize = 13.sp, textAlign = TextAlign.Center,
            modifier = Modifier.align(Alignment.Center).padding(8.dp),
        )
    }
}

fun initials(name: String): String =
    name.split(' ').filter { it.isNotBlank() }.take(2).joinToString("") { it.first().uppercase() }

/** The pages' button: filled for the main action, outlined for the rest. */
@Composable
fun PageButton(label: String, filled: Boolean = false, tint: Color = Palette.Foreground, enabled: Boolean = true, onClick: () -> Unit) {
    val shape = RoundedCornerShape(10.dp)
    Row(
        Modifier
            .clip(shape)
            .background(if (filled) Palette.Primary else Color(0xCC1C1B1E))
            .border(BorderStroke(1.dp, if (filled) Palette.Primary else Palette.Border), shape)
            .clickable(enabled = enabled, onClick = onClick)
            .height(44.dp)
            .padding(horizontal = 18.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center,
    ) {
        Text(
            label,
            color = when {
                !enabled -> Palette.MutedForeground
                filled -> Palette.OnPrimary
                else -> tint
            },
            fontSize = 14.sp, fontWeight = FontWeight.SemiBold,
        )
    }
}

/** An outline badge, as riven draws tags and file facts. */
@Composable
fun Pill(label: String, mono: Boolean = false) {
    val shape = RoundedCornerShape(20.dp)
    Text(
        label, color = Palette.Foreground, fontSize = 12.sp, fontFamily = if (mono) FontFamily.Monospace else FontFamily.Default,
        modifier = Modifier.border(BorderStroke(1.dp, Palette.Border), shape).padding(horizontal = 12.dp, vertical = 4.dp),
    )
}

/** The round pause / resume control over a poster. */
@Composable
fun RoundControl(symbol: String, modifier: Modifier = Modifier, onClick: () -> Unit) {
    Box(
        modifier.size(40.dp).clip(CircleShape).background(Color(0xD9000000)).border(1.dp, Color(0x55FFFFFF), CircleShape).clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) { Text(symbol, color = Color.White, fontSize = 15.sp, fontWeight = FontWeight.Bold) }
}
