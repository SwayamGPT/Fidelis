package com.fidelis.design

enum class Platform { ANDROID, WINDOWS }

private val BOTH = setOf(Platform.ANDROID, Platform.WINDOWS)
private val ANDROID = setOf(Platform.ANDROID)
private val WINDOWS = setOf(Platform.WINDOWS)

/** A visual style. Each has a light and a dark palette; [platforms] says where it is offered. */
enum class ThemeStyle(val label: String, val blurb: String, val platforms: Set<Platform>) {
    FIDELIS("Fidelis", "The original: warm near-black or warm white, coloured by the album cover.", BOTH),
    MINIMAL("Minimal", "Neutral, quiet surfaces, restrained colour, compact and clean.", BOTH),
    AMOLED("AMOLED", "True black (or pure white): crisp, high contrast, least light on OLED screens.", BOTH),
    GLASS("Glass", "Frosted translucent panels over the blurred cover and a soft gradient.", BOTH),
    MATERIAL_YOU("Material You", "Colours from your wallpaper, tonal surfaces, expressive rounded shapes.", ANDROID),
    SOFT("Soft", "Neumorphism: one tone, gently extruded cards and controls.", ANDROID),
    BRUTALIST("Brutalist", "Bold monospace type, square edges, thick outlines, loud contrast.", ANDROID),
    VIBRANT("Vibrant", "Rich colour gradients and translucent colourful cards, made for artwork.", ANDROID),
    FLUENT("Fluent", "Windows 11 style: layered Mica-like surfaces, your Windows accent colour, Segoe UI. " +
        "(Real Mica and Acrylic need window effects Compose Desktop can't use, so the look is recreated.)", WINDOWS),
    WINDOWS_CLASSIC("Windows", "Professional dark grey (or light grey) surfaces, muted borders, subtle accent.", WINDOWS),
    MODERN_MEDIA("Modern Media", "Immersive and artwork-led: huge covers, artwork-tinted surfaces, big controls.", WINDOWS),
    NEON("Neon", "Cyberpunk: deep navy, cyan and magenta, with glow only where it matters.", WINDOWS);

    fun availableOn(p: Platform) = p in platforms
    companion object {
        fun forPlatform(p: Platform) = entries.filter { it.availableOn(p) }
        /** Safe, forward-compatible parse: unknown names (e.g. from a newer version) give null. */
        fun parse(s: String?): ThemeStyle? = entries.firstOrNull { it.name == s }
    }
}

enum class ThemeMode(val label: String) {
    SYSTEM("Follow system"), LIGHT("Light"), DARK("Dark");
    /** Whether to draw dark; [systemDark] null (unknown) counts as dark. */
    fun dark(systemDark: Boolean?): Boolean = when (this) { DARK -> true; LIGHT -> false; SYSTEM -> systemDark ?: true }
    companion object { fun parse(s: String?) = entries.firstOrNull { it.name == s } }
}

enum class AccentMode(val label: String) {
    AUTOMATIC("From album art"), THEME("Theme default"), CUSTOM("Custom");
    companion object { fun parse(s: String?) = entries.firstOrNull { it.name == s } }
}

enum class FontRole { SYSTEM, SEGOE_VARIABLE, MONO }
enum class Elevation { FLAT, SOFT, GLOW, HARD }

/** Semantic colour roles. Screens use these, never raw palette values. */
data class Colors(
    val background: Int, val surface: Int, val surfaceRaised: Int, val surfaceOverlay: Int,
    val primary: Int, val onPrimary: Int, val primaryContainer: Int, val onPrimaryContainer: Int, val secondary: Int,
    val onBackground: Int, val onSurface: Int, val textSecondary: Int, val textTertiary: Int, val textDisabled: Int,
    val outline: Int, val divider: Int, val focus: Int,
    val success: Int, val warning: Int, val error: Int,
)

data class Typography(
    val font: FontRole, val headingFont: FontRole,
    /** CSS-style weights, 100–900. */
    val headingWeight: Int, val titleWeight: Int, val bodyWeight: Int,
    val scale: Float = 1f,
    /** Heading letter spacing, sp. */
    val tracking: Float = -0.3f,
)

/** Corner radii in dp; pill = fully rounded chips and buttons. */
data class Shapes(val small: Float, val medium: Float, val large: Float, val pill: Boolean = true)

/** dp. */
data class Spacing(val page: Float = 20f, val gap: Float = 12f, val card: Float = 16f, val row: Float = 56f)

data class Border(val width: Float = 0f, val color: Int = 0)

/** Capability flags; screens check these, never the style. */
data class Effects(
    val gradient: List<Int>? = null,
    val blurArtwork: Boolean = false,
    /** Opacity of the blurred cover drawn over the background (when [blurArtwork]). */
    val artworkAlpha: Float = 0f,
    val floatingNavigation: Boolean = false,
    /** Accent glow on the selected navigation item, the play button and progress only. */
    val glowAccent: Boolean = false,
    val softShadows: Boolean = false,
    val largeArtwork: Boolean = false,
) {
    val translucent get() = blurArtwork || gradient != null
}

/** Durations in ms. Only colour values animate; nothing is recreated. */
object Transitions {
    fun colour(reduceMotion: Boolean) = if (reduceMotion) 0 else 220
    fun accent(reduceMotion: Boolean) = if (reduceMotion) 0 else 200
    fun selection(reduceMotion: Boolean) = if (reduceMotion) 0 else 160
}

/** Android's wallpaper (dynamic) scheme, as Material 3 roles. */
data class DynamicScheme(
    val primary: Int, val primaryContainer: Int, val onPrimaryContainer: Int, val secondary: Int,
    val surface: Int, val surfaceContainer: Int, val surfaceContainerHigh: Int, val surfaceContainerHighest: Int,
    val onSurface: Int, val onSurfaceVariant: Int, val outline: Int, val outlineVariant: Int, val error: Int,
)

/** What only the platform or the playing track can supply. */
data class ThemeInputs(
    val accentMode: AccentMode = AccentMode.AUTOMATIC,
    val albumAccent: Int? = null,
    val customAccent: Int? = null,
    /** Windows accent colour (already normalised, opaque ARGB). */
    val systemAccent: Int? = null,
    val dynamicLight: DynamicScheme? = null,
    val dynamicDark: DynamicScheme? = null,
    val reduceTransparency: Boolean = false,
)

data class DesignTokens(
    val style: ThemeStyle, val platform: Platform, val dark: Boolean,
    val colors: Colors, val type: Typography, val shapes: Shapes, val spacing: Spacing,
    val elevation: Elevation, val border: Border, val effects: Effects,
    /** The accent before readability correction, and whether it was changed. */
    val requestedAccent: Int, val accentAdjusted: Boolean,
) {
    /** Opaque colours that can lie beneath a surface: background, gradient stops, and the extremes of a blurred cover. */
    val underlays: List<Int> get() = Underlays.of(colors.background, effects)
}

internal object Underlays {
    fun of(background: Int, e: Effects): List<Int> {
        val base = listOf(background) + (e.gradient ?: emptyList()).map { Colour.over(it, background) }
        if (!e.blurArtwork || e.artworkAlpha <= 0f) return base
        return base + base.flatMap { b -> listOf(Colour.WHITE, Colour.BLACK).map { Colour.over(Colour.withAlpha(it, e.artworkAlpha), b) } }
    }
}
