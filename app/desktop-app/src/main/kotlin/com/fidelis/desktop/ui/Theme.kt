package com.fidelis.desktop.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.addPathNodes
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** Same palette as the phone: near-black, the accent from the playing album's cover. */
object Fx {
    /** AMOLED: pure black backgrounds (a setting). Read in composition, so switching recomposes. */
    var black by androidx.compose.runtime.mutableStateOf(false)
    val Bg get() = if (black) Color.Black else Color(0xFF0B0B0D)
    val Surface get() = if (black) Color(0xFF0C0C0E) else Color(0xFF16161A)
    val SurfaceHigh get() = if (black) Color(0xFF17171B) else Color(0xFF202026)
    val Line = Color(0xFF2A2A31)
    val Text = Color(0xFFF2F2F4)
    val TextDim = Color(0xFFA0A0AA)
    val TextFaint = Color(0xFF6C6C76)
    val Good = Color(0xFF4CD08A)
    val Warn = Color(0xFFF2B84B)
    val Bad = Color(0xFFFF6B6B)
    val DefaultAccent = Color(0xFFE0A050)
}

private val type = Typography(
    displaySmall = TextStyle(fontSize = 40.sp, fontWeight = FontWeight.Black, letterSpacing = (-0.6).sp),
    headlineMedium = TextStyle(fontSize = 30.sp, fontWeight = FontWeight.ExtraBold, letterSpacing = (-0.4).sp),
    headlineSmall = TextStyle(fontSize = 24.sp, fontWeight = FontWeight.Bold),
    titleLarge = TextStyle(fontSize = 20.sp, fontWeight = FontWeight.Bold),
    titleMedium = TextStyle(fontSize = 16.sp, fontWeight = FontWeight.SemiBold),
    titleSmall = TextStyle(fontSize = 14.sp, fontWeight = FontWeight.SemiBold),
    bodyLarge = TextStyle(fontSize = 15.sp),
    bodyMedium = TextStyle(fontSize = 14.sp),
    bodySmall = TextStyle(fontSize = 12.5.sp),
    labelLarge = TextStyle(fontSize = 14.sp, fontWeight = FontWeight.SemiBold),
    labelMedium = TextStyle(fontSize = 12.sp, fontWeight = FontWeight.SemiBold),
    labelSmall = TextStyle(fontSize = 10.5.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.1.sp),
)

@Composable
fun FidelisTheme(accent: Color, content: @Composable () -> Unit) {
    val a by animateColorAsState(accent, tween(600))
    MaterialTheme(
        colorScheme = darkColorScheme(
            primary = a, onPrimary = Fx.Bg, primaryContainer = a.copy(alpha = 0.18f), onPrimaryContainer = a,
            secondary = a, secondaryContainer = Fx.SurfaceHigh, onSecondaryContainer = Fx.Text,
            background = Fx.Bg, onBackground = Fx.Text, surface = Fx.Bg, onSurface = Fx.Text,
            surfaceVariant = Fx.Surface, onSurfaceVariant = Fx.TextDim, surfaceContainer = Fx.Surface,
            surfaceContainerHigh = Fx.SurfaceHigh, surfaceContainerHighest = Fx.SurfaceHigh, surfaceContainerLow = Fx.Surface,
            outline = Fx.Line, outlineVariant = Fx.Line, error = Fx.Bad, errorContainer = Fx.Bad.copy(alpha = 0.18f), onErrorContainer = Fx.Bad,
        ),
        typography = type, content = content,
    )
}

@Composable
fun Pill(text: String, color: Color = Fx.TextDim, filled: Boolean = false) {
    Text(text, style = MaterialTheme.typography.labelMedium, color = if (filled) Fx.Bg else color, maxLines = 1,
        modifier = Modifier.background(if (filled) color else color.copy(alpha = 0.14f), RoundedCornerShape(50)).padding(horizontal = 9.dp, vertical = 3.dp))
}

/** Material Symbols paths for icons not in material-icons-core. */
object FIcons {
    private fun icon(name: String, vararg paths: String) = ImageVector.Builder(name, 24.dp, 24.dp, 24f, 24f).apply {
        paths.forEach { addPath(addPathNodes(it), fill = SolidColor(Color.White)) }
    }.build()

    val Play = icon("play", "M8,5v14l11,-7z")
    val Pause = icon("pause", "M6,19h4V5H6v14zm8,-14v14h4V5h-4z")
    val Next = icon("next", "M6,18l8.5,-6L6,6v12zM16,6v12h2V6h-2z")
    val Prev = icon("prev", "M6,6h2v12H6zm3.5,6l8.5,6V6z")
    val Repeat = icon("repeat", "M7,7h10v3l4,-4 -4,-4v3H5v6h2V7zm10,10H7v-3l-4,4 4,4v-3h12v-6h-2v4z")
    val RepeatOne = icon("repeat1", "M7,7h10v3l4,-4 -4,-4v3H5v6h2V7zm10,10H7v-3l-4,4 4,4v-3h12v-6h-2v4zm-4,-2V9h-1l-2,1v1h1.5v4H13z")
    val Library = icon("library", "M20,2H8c-1.1,0 -2,0.9 -2,2v12c0,1.1 0.9,2 2,2h12c1.1,0 2,-0.9 2,-2V4c0,-1.1 -0.9,-2 -2,-2zm-2,5h-3v5.5c0,1.38 -1.12,2.5 -2.5,2.5S10,13.88 10,12.5s1.12,-2.5 2.5,-2.5c0.57,0 1.08,0.19 1.5,0.51V5h4v2zM4,6H2v14c0,1.1 0.9,2 2,2h14v-2H4V6z")
    val Download = icon("download", "M19,9h-4V3H9v6H5l7,7 7,-7zM5,18v2h14v-2H5z")
    val NowPlaying = icon("eq", "M10,20h4V4h-4v16zm-6,0h4v-8H4v8zM16,9v11h4V9h-4z")
    val Disc = icon("disc", "M12,2C6.48,2 2,6.48 2,12s4.48,10 10,10 10,-4.48 10,-10S17.52,2 12,2zm0,14.5c-2.49,0 -4.5,-2.01 -4.5,-4.5S9.51,7.5 12,7.5s4.5,2.01 4.5,4.5 -2.01,4.5 -4.5,4.5zm0,-5.5c-0.55,0 -1,0.45 -1,1s0.45,1 1,1 1,-0.45 1,-1 -0.45,-1 -1,-1z")
    val Wave = icon("wave", "M7,18h2V6H7v12zm4,4h2V2h-2v20zm-8,-8h2v-4H3v4zm12,4h2V6h-2v12zm4,-8v4h2v-4h-2z")
    val Tune = icon("tune", "M3,17v2h6v-2H3zM3,5v2h10V5H3zm10,16v-2h8v-2h-8v-2h-2v6h2zM7,9v2H3v2h4v2h2V9H7zm14,4v-2H11v2h10zm-6,-4h2V7h4V5h-4V3h-2v6z")
    val Spotify = icon("stream", "M12,3c-4.97,0 -9,4.03 -9,9s4.03,9 9,9 9,-4.03 9,-9 -4.03,-9 -9,-9zm4.1,13.1c-0.15,0.25 -0.48,0.33 -0.73,0.18 -2,-1.22 -4.52,-1.5 -7.48,-0.82 -0.29,0.07 -0.57,-0.11 -0.64,-0.4 -0.07,-0.29 0.11,-0.57 0.4,-0.64 3.25,-0.74 6.03,-0.42 8.27,0.95 0.25,0.15 0.33,0.48 0.18,0.73zm1.05,-2.33c-0.19,0.31 -0.6,0.41 -0.91,0.22 -2.29,-1.41 -5.78,-1.81 -8.49,-0.99 -0.35,0.1 -0.72,-0.09 -0.82,-0.44 -0.1,-0.35 0.09,-0.72 0.44,-0.82 3.09,-0.94 6.94,-0.48 9.56,1.13 0.31,0.19 0.41,0.6 0.22,0.9zm0.09,-2.43c-2.75,-1.63 -7.28,-1.78 -9.9,-0.98 -0.42,0.13 -0.87,-0.11 -0.99,-0.53 -0.13,-0.42 0.11,-0.87 0.53,-0.99 3.01,-0.91 8.01,-0.74 11.17,1.14 0.38,0.22 0.5,0.71 0.28,1.09 -0.22,0.38 -0.71,0.5 -1.09,0.27z")
    val Shuffle = icon("shuffle", "M10.59,9.17L5.41,4 4,5.41l5.17,5.17 1.42,-1.41zM14.5,4l2.04,2.04L4,18.59 5.41,20 17.96,7.46 20,9.5V4h-5.5zm0.33,9.41l-1.41,1.41 3.13,3.13L14.5,20H20v-5.5l-2.04,2.04 -3.13,-3.13z")
    val Queue = icon("queue", "M15,6H3v2h12V6zm0,4H3v2h12v-2zM3,16h8v-2H3v2zM17,6v8.18C16.69,14.07 16.35,14 16,14c-1.66,0 -3,1.34 -3,3s1.34,3 3,3 3,-1.34 3,-3V8h3V6h-5z")
    val Timer = icon("timer", "M15,1H9v2h6V1zm-4,13h2V8h-2v6zm8.03,-6.61l1.42,-1.42c-0.43,-0.51 -0.9,-0.99 -1.41,-1.41l-1.42,1.42C16.07,4.74 14.12,4 12,4c-4.97,0 -9,4.03 -9,9s4.02,9 9,9 9,-4.03 9,-9c0,-2.12 -0.74,-4.07 -1.97,-5.61zM12,20c-3.87,0 -7,-3.13 -7,-7s3.13,-7 7,-7 7,3.13 7,7 -3.13,7 -7,7z")
    val Delete = icon("delete", "M6,19c0,1.1 0.9,2 2,2h8c1.1,0 2,-0.9 2,-2V7H6v12zM19,4h-3.5l-1,-1h-5l-1,1H5v2h14V4z")
}
