package com.fidelis.player.ui.theme

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp

/** Fidelis: near-black, album-art accent. */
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
    displaySmall = TextStyle(fontSize = 34.sp, fontWeight = FontWeight.Black, letterSpacing = (-0.5).sp),
    headlineMedium = TextStyle(fontSize = 28.sp, fontWeight = FontWeight.ExtraBold, letterSpacing = (-0.4).sp),
    headlineSmall = TextStyle(fontSize = 22.sp, fontWeight = FontWeight.Bold, letterSpacing = (-0.2).sp),
    titleLarge = TextStyle(fontSize = 20.sp, fontWeight = FontWeight.Bold),
    titleMedium = TextStyle(fontSize = 16.sp, fontWeight = FontWeight.SemiBold),
    titleSmall = TextStyle(fontSize = 14.sp, fontWeight = FontWeight.SemiBold),
    bodyLarge = TextStyle(fontSize = 16.sp),
    bodyMedium = TextStyle(fontSize = 14.sp),
    bodySmall = TextStyle(fontSize = 12.5.sp),
    labelLarge = TextStyle(fontSize = 14.sp, fontWeight = FontWeight.SemiBold),
    labelMedium = TextStyle(fontSize = 12.sp, fontWeight = FontWeight.SemiBold, letterSpacing = 0.3.sp),
    labelSmall = TextStyle(fontSize = 10.5.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.1.sp),
)

@Composable
fun FidelisTheme(accent: Color, content: @Composable () -> Unit) {
    val a by animateColorAsState(accent, tween(600), label = "accent")
    MaterialTheme(
        colorScheme = darkColorScheme(
            primary = a, onPrimary = Color(0xFF0B0B0D), primaryContainer = a.copy(alpha = 0.18f), onPrimaryContainer = a,
            secondary = a, secondaryContainer = Fx.SurfaceHigh, onSecondaryContainer = Fx.Text,
            background = Fx.Bg, onBackground = Fx.Text, surface = Fx.Bg, onSurface = Fx.Text,
            surfaceVariant = Fx.Surface, onSurfaceVariant = Fx.TextDim, surfaceContainer = Fx.Surface,
            surfaceContainerHigh = Fx.SurfaceHigh, surfaceContainerHighest = Fx.SurfaceHigh, surfaceContainerLow = Fx.Surface,
            outline = Fx.Line, outlineVariant = Fx.Line, error = Fx.Bad,
        ),
        typography = type, content = content,
    )
}
