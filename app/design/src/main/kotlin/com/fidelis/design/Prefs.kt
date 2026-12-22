package com.fidelis.design

/**
 * The saved appearance choice. Stored as strings by each platform (Android SharedPreferences,
 * Windows Preferences), separately: nothing is synced between devices.
 */
data class ThemePrefs(
    val style: ThemeStyle = ThemeStyle.FIDELIS,
    val mode: ThemeMode = ThemeMode.SYSTEM,
    val accentMode: AccentMode = AccentMode.AUTOMATIC,
    val customAccent: Int = 0xFFE0A050.toInt(),
    val reduceMotion: Boolean = false,
    val reduceTransparency: Boolean = false,
) {
    fun toMap(): Map<String, String> = mapOf(
        "theme_v" to VERSION.toString(), "style" to style.name, "mode" to mode.name, "accent_mode" to accentMode.name,
        "accent" to "%08X".format(customAccent), "reduce_motion" to reduceMotion.toString(), "reduce_transparency" to reduceTransparency.toString(),
    )

    companion object {
        const val VERSION = 1

        /**
         * Reads saved values for [platform]. Unknown or invalid values (for example a style
         * saved by a newer version, or one not offered here) give the safe defaults; unknown keys
         * are ignored. Before version 1 the only setting was "pure black" ([legacyBlack]), which
         * becomes AMOLED dark.
         */
        fun fromMap(m: Map<String, String?>, platform: Platform, legacyBlack: Boolean = false): ThemePrefs {
            if (m["theme_v"] == null) return if (legacyBlack) ThemePrefs(style = ThemeStyle.AMOLED, mode = ThemeMode.DARK) else ThemePrefs()
            val style = ThemeStyle.parse(m["style"])?.takeIf { it.availableOn(platform) } ?: ThemeStyle.FIDELIS
            return ThemePrefs(
                style = style,
                mode = ThemeMode.parse(m["mode"]) ?: ThemeMode.SYSTEM,
                accentMode = AccentMode.parse(m["accent_mode"]) ?: AccentMode.AUTOMATIC,
                customAccent = m["accent"]?.toLongOrNull(16)?.takeIf { it in 0..0xFFFFFFFFL }?.toInt()?.let(Colour::opaque) ?: 0xFFE0A050.toInt(),
                reduceMotion = m["reduce_motion"]?.toBooleanStrictOrNull() ?: false,
                reduceTransparency = m["reduce_transparency"]?.toBooleanStrictOrNull() ?: false,
            )
        }
    }
}

/** Windows stores its accent in two formats; both become opaque ARGB. */
object WindowsAccent {
    /** DWM `AccentColor`: a DWORD laid out 0xAABBGGRR. */
    fun fromAccentColor(dword: Int): Int = Colour.of(dword and 0xFF, (dword shr 8) and 0xFF, (dword shr 16) and 0xFF)
    /** DWM `ColorizationColor`: 0xAARRGGBB (alpha ignored). */
    fun fromColorization(dword: Int): Int = Colour.opaque(dword)
}

/** Fixed sample content for theme previews, so tiles look the same whatever is playing. */
object PreviewSample {
    const val TITLE = "Midnight Signal"
    const val ARTIST = "The Quiet Hours"
    const val ALBUM = "Long Exposure"
    const val ACCENT = 0xFFE0A050.toInt()
    /** Colours of the generated sample cover (a diagonal gradient with a circle), dark to light. */
    val COVER = listOf(0xFF1E3A5F.toInt(), 0xFFE0A050.toInt(), 0xFFF3D9A4.toInt())
    const val PROGRESS = 0.38f
}
