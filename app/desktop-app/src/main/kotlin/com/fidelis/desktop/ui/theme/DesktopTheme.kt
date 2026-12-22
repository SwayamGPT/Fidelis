package com.fidelis.desktop.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.platform.SystemFont
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.fidelis.design.AccentMode
import com.fidelis.design.DesignTokens
import com.fidelis.design.Elevation
import com.fidelis.design.FontRole
import com.fidelis.design.Platform
import com.fidelis.design.PreviewSample
import com.fidelis.design.ThemeInputs
import com.fidelis.design.ThemePrefs
import com.fidelis.design.ThemeStyle
import com.fidelis.design.Tokens
import com.fidelis.design.Transitions
import com.fidelis.design.WindowsAccent

/**
 * Windows renderer of the Fidelis Design System (`:design`). Reads the Windows light/dark setting
 * and accent colour from the registry (optional inputs: anything missing falls back), resolves
 * Segoe UI Variable with fallbacks, and maps tokens to Material 3. UI state only: nothing here
 * touches playback.
 */
object ThemeState {
    private val store = java.util.prefs.Preferences.userRoot().node("fidelis/ui")
    var prefs by mutableStateOf(load())
        private set
    var systemDark by mutableStateOf<Boolean?>(WindowsSystem.appsUseDark())
    var systemAccent by mutableStateOf(WindowsSystem.accent())
    /** The playing track's cover accent; changes only when the track changes. */
    var albumAccent by mutableStateOf<Int?>(null)

    val dark get() = prefs.mode.dark(systemDark)

    val tokens: DesignTokens by derivedStateOf {
        Tokens.safe(prefs.style, Platform.WINDOWS, dark,
            ThemeInputs(prefs.accentMode, albumAccent, prefs.customAccent, systemAccent, reduceTransparency = prefs.reduceTransparency)) { System.err.println(it) }
    }

    /** Deterministic preview tokens for the gallery (fixed sample accent; no player state). */
    fun preview(style: ThemeStyle, dark: Boolean) = Tokens.of(style, Platform.WINDOWS, dark,
        ThemeInputs(if (prefs.accentMode == AccentMode.CUSTOM) AccentMode.CUSTOM else AccentMode.AUTOMATIC, PreviewSample.ACCENT, prefs.customAccent, systemAccent))

    fun save(p: ThemePrefs) {
        prefs = p
        p.toMap().forEach { (k, v) -> store.put(k, v) }
        runCatching { store.flush() }
    }

    private fun load(): ThemePrefs {
        val m = ThemePrefs().toMap().keys.associateWith { store.get(it, null) }
        return ThemePrefs.fromMap(m, Platform.WINDOWS, legacyBlack = store.getBoolean("black", false))
    }

    /** Re-reads the Windows setting and accent (polled while the app runs, so changes apply live). */
    fun refreshSystem() {
        WindowsSystem.appsUseDark().let { if (it != systemDark) systemDark = it }
        WindowsSystem.accent().let { if (it != systemAccent) systemAccent = it }
    }

    init {
        Thread({ while (true) { Thread.sleep(5000); runCatching { refreshSystem() } } }, "fidelis-theme-watch").apply { isDaemon = true; start() }
    }
}

/** Optional Windows inputs. Every read is guarded: other systems, missing keys or denied access give null. */
object WindowsSystem {
    private val isWindows = System.getProperty("os.name").orEmpty().lowercase().contains("win")

    private fun dword(path: String, name: String): Int? = if (!isWindows) null else runCatching {
        val hk = com.sun.jna.platform.win32.WinReg.HKEY_CURRENT_USER
        if (com.sun.jna.platform.win32.Advapi32Util.registryValueExists(hk, path, name)) com.sun.jna.platform.win32.Advapi32Util.registryGetIntValue(hk, path, name) else null
    }.getOrNull()

    fun appsUseDark(): Boolean? = dword("Software\\Microsoft\\Windows\\CurrentVersion\\Themes\\Personalize", "AppsUseLightTheme")?.let { it == 0 }

    fun accent(): Int? = dword("Software\\Microsoft\\Windows\\DWM", "AccentColor")?.let(WindowsAccent::fromAccentColor)
        ?: dword("Software\\Microsoft\\Windows\\DWM", "ColorizationColor")?.let(WindowsAccent::fromColorization)
}

/** Fonts: Segoe UI Variable, then Segoe UI, then the default; a family is used only if its regular and bold weights exist. */
object Fonts {
    private val installed: Set<String> by lazy {
        runCatching { java.awt.GraphicsEnvironment.getLocalGraphicsEnvironment().availableFontFamilyNames.toSet() }.getOrDefault(emptySet())
    }
    private fun hasWeights(name: String) = name in installed && runCatching {
        val mgr = org.jetbrains.skia.FontMgr.default
        listOf(org.jetbrains.skia.FontStyle.NORMAL, org.jetbrains.skia.FontStyle.BOLD).all { st -> mgr.matchFamilyStyle(name, st)?.familyName.equals(name, ignoreCase = true) }
    }.getOrDefault(false)

    /** The first candidate that is installed with both weights, or null. */
    fun pick(candidates: List<String>): String? = candidates.firstOrNull(::hasWeights)

    private val segoe by lazy {
        pick(listOf("Segoe UI Variable Text", "Segoe UI Variable", "Segoe UI"))?.let { n ->
            @OptIn(androidx.compose.ui.text.ExperimentalTextApi::class)
            FontFamily(listOf(FontWeight.Light, FontWeight.Normal, FontWeight.Medium, FontWeight.SemiBold, FontWeight.Bold, FontWeight.Black).map { SystemFont(n, it) })
        } ?: FontFamily.Default
    }

    fun family(r: FontRole): FontFamily = when (r) { FontRole.MONO -> FontFamily.Monospace; FontRole.SEGOE_VARIABLE -> segoe; FontRole.SYSTEM -> FontFamily.Default }
}

@Immutable
data class FxColors(
    val background: Color, val surface: Color, val surfaceRaised: Color, val surfaceOverlay: Color,
    val primary: Color, val onPrimary: Color, val primaryContainer: Color, val onPrimaryContainer: Color, val secondary: Color,
    val onSurface: Color, val textSecondary: Color, val textTertiary: Color, val textDisabled: Color,
    val outline: Color, val divider: Color, val focus: Color, val success: Color, val warning: Color, val error: Color,
) {
    companion object {
        fun of(t: DesignTokens) = with(t.colors) {
            FxColors(Color(background), Color(surface), Color(surfaceRaised), Color(surfaceOverlay),
                Color(primary), Color(onPrimary), Color(primaryContainer), Color(onPrimaryContainer), Color(secondary),
                Color(onSurface), Color(textSecondary), Color(textTertiary), Color(textDisabled),
                Color(outline), Color(divider), Color(focus), Color(success), Color(warning), Color(error))
        }
    }
}

@Immutable
class FxTheme(val t: DesignTokens, val c: FxColors)

private val defaultTokens = Tokens.of(ThemeStyle.FIDELIS, Platform.WINDOWS, true)
val LocalFx = compositionLocalOf { FxTheme(defaultTokens, FxColors.of(defaultTokens)) }

/** The current theme for screens: semantic colours [c] and tokens [t]. */
object Fx {
    val c: FxColors @Composable @ReadOnlyComposable get() = LocalFx.current.c
    val t: DesignTokens @Composable @ReadOnlyComposable get() = LocalFx.current.t

    @Composable @ReadOnlyComposable
    fun shape(r: Int): Shape = shapeFor(LocalFx.current.t, r)
    val pill: Shape @Composable @ReadOnlyComposable get() = if (LocalFx.current.t.shapes.pill) RoundedCornerShape(50) else RectangleShape

    fun shapeFor(t: DesignTokens, r: Int): Shape {
        val k = t.shapes.medium / 14f
        return if (k <= 0f) RectangleShape else RoundedCornerShape((r * k).dp)
    }
}

/** A card in the current style. */
@Composable
fun Modifier.fxCard(shape: Shape = Fx.shape(16), high: Boolean = false, overlay: Boolean = false): Modifier {
    val t = Fx.t; val c = Fx.c
    var m = this
    when (t.elevation) {
        Elevation.SOFT -> m = m.shadow(10.dp, shape, ambientColor = if (t.dark) Color.Black else Color(0xFFA3B1C6), spotColor = if (t.dark) Color.Black else Color(0xFFA3B1C6))
        Elevation.HARD -> { val ink = c.onSurface; m = m.drawBehind { drawRect(ink, topLeft = Offset(4.dp.toPx(), 4.dp.toPx()), size = size) } }
        else -> {}
    }
    // overlay: floating over arbitrary content (toasts, tooltips): always opaque, so it stays readable.
    m = m.background(when { overlay -> c.surfaceOverlay; high -> c.surfaceRaised; else -> c.surface }, shape)
    if (t.border.width > 0f) m = m.border(t.border.width.dp, Color(t.border.color), shape)
    return m
}

/** Accent glow for glow styles (Neon): the play button, progress and the selected item only. */
@Composable
fun Modifier.fxGlow(shape: Shape = RoundedCornerShape(50)): Modifier =
    if (Fx.t.effects.glowAccent) this.shadow(16.dp, shape, ambientColor = Fx.c.primary, spotColor = Fx.c.primary) else this

@Composable
fun Modifier.fxBackground(): Modifier {
    val g = Fx.t.effects.gradient
    return if (g != null) this.background(Fx.c.background).background(Brush.linearGradient(g.map { Color(it) })) else this.background(Fx.c.background)
}

private fun typography(t: DesignTokens): androidx.compose.material3.Typography {
    val ty = t.type; val f = Fonts.family(ty.font); val hf = Fonts.family(ty.headingFont)
    val h = FontWeight(ty.headingWeight); val ti = FontWeight(ty.titleWeight); val b = FontWeight(ty.bodyWeight)
    val s = ty.scale; val tr = ty.tracking.sp
    return androidx.compose.material3.Typography(
        displaySmall = TextStyle(fontFamily = hf, fontSize = (40 * s).sp, fontWeight = h, letterSpacing = tr),
        headlineMedium = TextStyle(fontFamily = hf, fontSize = (30 * s).sp, fontWeight = h, letterSpacing = tr),
        headlineSmall = TextStyle(fontFamily = hf, fontSize = (24 * s).sp, fontWeight = h),
        titleLarge = TextStyle(fontFamily = hf, fontSize = (20 * s).sp, fontWeight = ti),
        titleMedium = TextStyle(fontFamily = f, fontSize = (16 * s).sp, fontWeight = ti),
        titleSmall = TextStyle(fontFamily = f, fontSize = (14 * s).sp, fontWeight = ti),
        bodyLarge = TextStyle(fontFamily = f, fontSize = (15 * s).sp, fontWeight = b),
        bodyMedium = TextStyle(fontFamily = f, fontSize = (14 * s).sp, fontWeight = b),
        bodySmall = TextStyle(fontFamily = f, fontSize = (12.5f * s).sp, fontWeight = b),
        labelLarge = TextStyle(fontFamily = f, fontSize = (14 * s).sp, fontWeight = FontWeight.SemiBold),
        labelMedium = TextStyle(fontFamily = f, fontSize = (12 * s).sp, fontWeight = FontWeight.SemiBold),
        labelSmall = TextStyle(fontFamily = f, fontSize = (10.5f * s).sp, fontWeight = FontWeight.Bold, letterSpacing = 1.1.sp),
    )
}

@Composable
private fun anim(c: Color, ms: Int): Color = animateColorAsState(c, tween(ms), label = "fx").value

@Composable
private fun animated(x: FxColors, reduceMotion: Boolean): FxColors {
    val d = Transitions.colour(reduceMotion); val a = Transitions.accent(reduceMotion)
    return FxColors(anim(x.background, d), anim(x.surface, d), anim(x.surfaceRaised, d), anim(x.surfaceOverlay, d),
        anim(x.primary, a), anim(x.onPrimary, a), anim(x.primaryContainer, a), anim(x.onPrimaryContainer, a), anim(x.secondary, a),
        anim(x.onSurface, d), anim(x.textSecondary, d), anim(x.textTertiary, d), anim(x.textDisabled, d),
        anim(x.outline, d), anim(x.divider, d), anim(x.focus, a), anim(x.success, d), anim(x.warning, d), anim(x.error, d))
}

private fun scheme(c: FxColors, dark: Boolean) = if (dark) darkColorScheme(
    primary = c.primary, onPrimary = c.onPrimary, primaryContainer = c.primaryContainer, onPrimaryContainer = c.onPrimaryContainer,
    secondary = c.secondary, secondaryContainer = c.surfaceRaised, onSecondaryContainer = c.onSurface,
    background = c.background, onBackground = c.onSurface, surface = c.background, onSurface = c.onSurface,
    surfaceVariant = c.surface, onSurfaceVariant = c.textSecondary, surfaceContainer = c.surfaceOverlay,
    surfaceContainerHigh = c.surfaceOverlay, surfaceContainerHighest = c.surfaceOverlay, surfaceContainerLow = c.surface,
    outline = c.outline, outlineVariant = c.divider, error = c.error, errorContainer = c.error.copy(alpha = 0.18f), onErrorContainer = c.error,
) else lightColorScheme(
    primary = c.primary, onPrimary = c.onPrimary, primaryContainer = c.primaryContainer, onPrimaryContainer = c.onPrimaryContainer,
    secondary = c.secondary, secondaryContainer = c.surfaceRaised, onSecondaryContainer = c.onSurface,
    background = c.background, onBackground = c.onSurface, surface = c.background, onSurface = c.onSurface,
    surfaceVariant = c.surface, onSurfaceVariant = c.textSecondary, surfaceContainer = c.surfaceOverlay,
    surfaceContainerHigh = c.surfaceOverlay, surfaceContainerHighest = c.surfaceOverlay, surfaceContainerLow = c.surface,
    outline = c.outline, outlineVariant = c.divider, error = c.error, errorContainer = c.error.copy(alpha = 0.14f), onErrorContainer = c.error,
)

private fun corner(t: DesignTokens, r: Int) = RoundedCornerShape((r * t.shapes.medium / 14f).coerceAtLeast(0f).dp)

/** Applies [tokens] (default: the saved theme) to [content]. Colour changes animate; nothing is recreated. */
@Composable
fun FidelisTheme(tokens: DesignTokens = ThemeState.tokens, content: @Composable () -> Unit) {
    val c = animated(FxColors.of(tokens), ThemeState.prefs.reduceMotion)
    CompositionLocalProvider(LocalFx provides FxTheme(tokens, c)) {
        MaterialTheme(colorScheme = scheme(c, tokens.dark), typography = typography(tokens),
            shapes = androidx.compose.material3.Shapes(corner(tokens, 6), corner(tokens, 10), corner(tokens, 14), corner(tokens, 20), corner(tokens, 28)),
        ) {
            // Default text and icon colour for everything not given one explicitly (no Surface needed).
            CompositionLocalProvider(androidx.compose.material3.LocalContentColor provides c.onSurface, content = content)
        }
    }
}
