package com.fidelis.player.ui.theme

import android.app.ActivityManager
import android.app.WallpaperManager
import android.content.Context
import android.content.res.Configuration
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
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
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.fidelis.design.AccentMode
import com.fidelis.design.DesignTokens
import com.fidelis.design.DynamicScheme
import com.fidelis.design.Elevation
import com.fidelis.design.FontRole
import com.fidelis.design.Platform
import com.fidelis.design.PreviewSample
import com.fidelis.design.ThemeInputs
import com.fidelis.design.ThemePrefs
import com.fidelis.design.ThemeStyle
import com.fidelis.design.Tokens
import com.fidelis.design.Transitions

/**
 * Android renderer of the Fidelis Design System (`:design`): turns tokens into Material 3
 * colours, type and shapes, and keeps the theme in step with the phone (dark mode, wallpaper
 * colours, animation setting). Theme state is UI only: nothing here touches playback.
 */
object ThemeState {
    var prefs by mutableStateOf(ThemePrefs())
    var systemDark by mutableStateOf(true)
    var dynamicLight by mutableStateOf<DynamicScheme?>(null)
    var dynamicDark by mutableStateOf<DynamicScheme?>(null)
    /** The playing track's cover accent; changes only when the track changes. */
    var albumAccent by mutableStateOf<Int?>(null)
    var systemReduceMotion by mutableStateOf(false)
    var lowRam by mutableStateOf(false)

    val dark get() = prefs.mode.dark(systemDark)
    val reduceMotion get() = prefs.reduceMotion || systemReduceMotion

    private fun inputs(album: Int?) = ThemeInputs(prefs.accentMode, album, prefs.customAccent, null, dynamicLight, dynamicDark, prefs.reduceTransparency)

    val tokens: DesignTokens by derivedStateOf {
        Tokens.safe(prefs.style, Platform.ANDROID, dark, inputs(albumAccent)) { android.util.Log.w("Fidelis", it) }
    }

    /** Deterministic preview tokens for the theme gallery: fixed sample accent, no player state. */
    fun preview(style: ThemeStyle, dark: Boolean): DesignTokens = Tokens.of(style, Platform.ANDROID, dark,
        ThemeInputs(if (prefs.accentMode == AccentMode.CUSTOM) AccentMode.CUSTOM else AccentMode.AUTOMATIC, PreviewSample.ACCENT, prefs.customAccent, null, dynamicLight, dynamicDark))
}

/** Saved choice and system inputs. */
object ThemeSettings {
    private fun store(ctx: Context) = ctx.getSharedPreferences("ui", Context.MODE_PRIVATE)
    private var wallpaperListener: WallpaperManager.OnColorsChangedListener? = null

    fun load(ctx: Context) {
        val p = store(ctx)
        val m = ThemePrefs().toMap().keys.associateWith { k -> runCatching { p.getString(k, null) }.getOrNull() }
        ThemeState.prefs = ThemePrefs.fromMap(m, Platform.ANDROID, legacyBlack = runCatching { p.getBoolean("black", false) }.getOrDefault(false))
        refreshSystem(ctx)
        if (wallpaperListener == null) {
            val app = ctx.applicationContext
            val l = WallpaperManager.OnColorsChangedListener { _, _ -> refreshSystem(app) }
            runCatching { WallpaperManager.getInstance(app).addOnColorsChangedListener(l, Handler(Looper.getMainLooper())); wallpaperListener = l }
        }
    }

    fun save(ctx: Context, prefs: ThemePrefs) {
        ThemeState.prefs = prefs
        store(ctx).edit().apply { prefs.toMap().forEach { (k, v) -> putString(k, v) } }.apply()
    }

    /** Dark mode, wallpaper colours and the animation setting, read again (configuration or wallpaper changed). */
    fun refreshSystem(ctx: Context) {
        ThemeState.systemDark = isNight(ctx.resources.configuration.uiMode)
        ThemeState.dynamicDark = runCatching { dynamicDarkColorScheme(ctx).toDynamic() }.getOrNull()
        ThemeState.dynamicLight = runCatching { dynamicLightColorScheme(ctx).toDynamic() }.getOrNull()
        ThemeState.systemReduceMotion = runCatching { Settings.Global.getFloat(ctx.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f }.getOrDefault(false)
        ThemeState.lowRam = runCatching { ctx.getSystemService(ActivityManager::class.java).isLowRamDevice }.getOrDefault(false)
    }

    /** Whether the configuration's uiMode is night. */
    fun isNight(uiMode: Int) = (uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES

    private fun androidx.compose.material3.ColorScheme.toDynamic() = DynamicScheme(
        primary.toArgb(), primaryContainer.toArgb(), onPrimaryContainer.toArgb(), secondary.toArgb(),
        surface.toArgb(), surfaceContainer.toArgb(), surfaceContainerHigh.toArgb(), surfaceContainerHighest.toArgb(),
        onSurface.toArgb(), onSurfaceVariant.toArgb(), outline.toArgb(), outlineVariant.toArgb(), error.toArgb())
}

/** Semantic colours as Compose colours. */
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

private val defaultTokens = Tokens.of(ThemeStyle.FIDELIS, Platform.ANDROID, true)
val LocalFx = compositionLocalOf { FxTheme(defaultTokens, FxColors.of(defaultTokens)) }

/** The current theme, for screens: semantic colours [c] and tokens [t]. */
object Fx {
    val c: FxColors @Composable @ReadOnlyComposable get() = LocalFx.current.c
    val t: DesignTokens @Composable @ReadOnlyComposable get() = LocalFx.current.t

    /** A rounded shape of nominal radius [r] dp, scaled to the style (square in Brutalist). */
    @Composable @ReadOnlyComposable
    fun shape(r: Int): Shape = shapeFor(LocalFx.current.t, r)
    val pill: Shape @Composable @ReadOnlyComposable get() = if (LocalFx.current.t.shapes.pill) RoundedCornerShape(50) else RectangleShape

    fun shapeFor(t: DesignTokens, r: Int): Shape {
        val k = t.shapes.medium / 14f
        return if (k <= 0f) RectangleShape else RoundedCornerShape((r * k).dp)
    }
}

/** A card in the current style: flat, outlined, frosted, soft-extruded or hard-shadowed. */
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
    if (t.elevation == Elevation.SOFT) m = m.border(1.dp, Brush.linearGradient(listOf(Color.White.copy(alpha = if (t.dark) 0.06f else 0.8f), Color.Transparent)), shape)
    else if (t.border.width > 0f) m = m.border(t.border.width.dp, Color(t.border.color), shape)
    return m
}

/** Accent glow (glow styles only) for the play button, progress and the selected item. */
@Composable
fun Modifier.fxGlow(shape: Shape = RoundedCornerShape(50)): Modifier =
    if (Fx.t.effects.glowAccent) this.shadow(14.dp, shape, ambientColor = Fx.c.primary, spotColor = Fx.c.primary) else this

/** The app backdrop: flat colour or the style's gradient. */
@Composable
fun Modifier.fxBackground(): Modifier {
    val g = Fx.t.effects.gradient
    return if (g != null) this.background(Fx.c.background).background(Brush.linearGradient(g.map { Color(it) })) else this.background(Fx.c.background)
}

fun fontFamily(r: FontRole): FontFamily = when (r) { FontRole.MONO -> FontFamily.Monospace; else -> FontFamily.Default }

private fun typography(t: DesignTokens): androidx.compose.material3.Typography {
    val ty = t.type; val f = fontFamily(ty.font); val hf = fontFamily(ty.headingFont)
    val h = FontWeight(ty.headingWeight); val ti = FontWeight(ty.titleWeight); val b = FontWeight(ty.bodyWeight)
    val s = ty.scale; val tr = ty.tracking.sp
    return androidx.compose.material3.Typography(
        displaySmall = TextStyle(fontFamily = hf, fontSize = (34 * s).sp, fontWeight = h, letterSpacing = tr),
        headlineMedium = TextStyle(fontFamily = hf, fontSize = (28 * s).sp, fontWeight = h, letterSpacing = tr),
        headlineSmall = TextStyle(fontFamily = hf, fontSize = (22 * s).sp, fontWeight = h),
        titleLarge = TextStyle(fontFamily = hf, fontSize = (20 * s).sp, fontWeight = ti),
        titleMedium = TextStyle(fontFamily = f, fontSize = (16 * s).sp, fontWeight = ti),
        titleSmall = TextStyle(fontFamily = f, fontSize = (14 * s).sp, fontWeight = ti),
        bodyLarge = TextStyle(fontFamily = f, fontSize = (16 * s).sp, fontWeight = b),
        bodyMedium = TextStyle(fontFamily = f, fontSize = (14 * s).sp, fontWeight = b),
        bodySmall = TextStyle(fontFamily = f, fontSize = (12.5f * s).sp, fontWeight = b),
        labelLarge = TextStyle(fontFamily = f, fontSize = (14 * s).sp, fontWeight = FontWeight.SemiBold),
        labelMedium = TextStyle(fontFamily = f, fontSize = (12 * s).sp, fontWeight = FontWeight.SemiBold, letterSpacing = 0.3.sp),
        labelSmall = TextStyle(fontFamily = f, fontSize = (10.5f * s).sp, fontWeight = FontWeight.Bold, letterSpacing = 1.1.sp),
    )
}

@Composable
private fun anim(c: Color, ms: Int): Color = animateColorAsState(c, tween(ms), label = "fx").value

/** Animates only colour values (transition policy); layout and state are untouched. */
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
    outline = c.outline, outlineVariant = c.divider, error = c.error,
) else lightColorScheme(
    primary = c.primary, onPrimary = c.onPrimary, primaryContainer = c.primaryContainer, onPrimaryContainer = c.onPrimaryContainer,
    secondary = c.secondary, secondaryContainer = c.surfaceRaised, onSecondaryContainer = c.onSurface,
    background = c.background, onBackground = c.onSurface, surface = c.background, onSurface = c.onSurface,
    surfaceVariant = c.surface, onSurfaceVariant = c.textSecondary, surfaceContainer = c.surfaceOverlay,
    surfaceContainerHigh = c.surfaceOverlay, surfaceContainerHighest = c.surfaceOverlay, surfaceContainerLow = c.surface,
    outline = c.outline, outlineVariant = c.divider, error = c.error,
)

private fun corner(t: DesignTokens, r: Int) = RoundedCornerShape((r * t.shapes.medium / 14f).coerceAtLeast(0f).dp)

@Composable
fun FidelisTheme(content: @Composable () -> Unit) {
    val t = ThemeState.tokens
    val c = animated(FxColors.of(t), ThemeState.reduceMotion)
    CompositionLocalProvider(LocalFx provides FxTheme(t, c)) {
        MaterialTheme(colorScheme = scheme(c, t.dark), typography = typography(t),
            shapes = androidx.compose.material3.Shapes(
                extraSmall = corner(t, 6), small = corner(t, 10), medium = corner(t, 14), large = corner(t, 20), extraLarge = corner(t, 28)),
        ) {
            // Default text and icon colour for everything not given one explicitly (no Surface needed).
            CompositionLocalProvider(androidx.compose.material3.LocalContentColor provides c.onSurface, content = content)
        }
    }
}
