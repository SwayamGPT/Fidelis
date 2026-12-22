package com.fidelis.design

import com.fidelis.design.Colour.argb

/** A style's hand-tuned palette before the accent is applied. */
internal data class Base(
    val background: Int, val surface: Int, val surfaceRaised: Int, val surfaceOverlay: Int,
    val text: Int, val textSecondary: Int, val textTertiary: Int, val textDisabled: Int,
    val outline: Int, val divider: Int,
    val success: Int, val warning: Int, val error: Int,
    val accent: Int, val secondary: Int? = null,
    val type: Typography, val shapes: Shapes, val spacing: Spacing = Spacing(),
    val elevation: Elevation = Elevation.FLAT, val border: Border = Border(), val effects: Effects = Effects(),
    /** Blend this much accent into background and surfaces (artwork-tinted styles). */
    val tint: Float = 0f,
)

private fun c(v: Long) = argb(v)
private fun a(rgb: Long, alpha: Float) = Colour.withAlpha(argb(rgb or 0xFF000000), alpha)

private val GOOD_D = c(0xFF4CD08A); private val WARN_D = c(0xFFF2B84B); private val BAD_D = c(0xFFFF7A72)
private val GOOD_L = c(0xFF19713F); private val WARN_L = c(0xFF845000); private val BAD_L = c(0xFFB3261E)

private val SYSTEM_TYPE = Typography(FontRole.SYSTEM, FontRole.SYSTEM, 800, 700, 400)
private val SEGOE = Typography(FontRole.SEGOE_VARIABLE, FontRole.SEGOE_VARIABLE, 600, 600, 400, tracking = 0f)

internal object Catalogue {
    fun base(style: ThemeStyle, dark: Boolean, inputs: ThemeInputs): Base = when (style) {
        ThemeStyle.FIDELIS -> if (dark) Base(c(0xFF0B0B0D), c(0xFF16161A), c(0xFF202026), c(0xFF22222A),
                c(0xFFF2F2F4), c(0xFFA0A0AA), c(0xFF8E8E98), c(0xFF55555E), c(0xFF71717C), c(0xFF2A2A31),
                GOOD_D, WARN_D, BAD_D, accent = c(0xFFE0A050), type = SYSTEM_TYPE, shapes = Shapes(8f, 14f, 20f))
            else Base(c(0xFFF6F5F2), c(0xFFFFFFFF), c(0xFFEEECE8), c(0xFFFFFFFF),
                c(0xFF17171A), c(0xFF54545D), c(0xFF62626B), c(0xFFA3A3AB), c(0xFF83838D), c(0xFFDEDAD4),
                GOOD_L, WARN_L, BAD_L, accent = c(0xFFB06A1C), type = SYSTEM_TYPE, shapes = Shapes(8f, 14f, 20f))

        ThemeStyle.MINIMAL -> {
            val t = Typography(FontRole.SYSTEM, FontRole.SYSTEM, 500, 500, 400, tracking = -0.2f)
            val sh = Shapes(6f, 10f, 14f); val sp = Spacing(page = 24f, gap = 16f, card = 16f, row = 52f)
            if (dark) Base(c(0xFF121212), c(0xFF1A1A1A), c(0xFF222222), c(0xFF242424),
                c(0xFFEDEDED), c(0xFFA3A3A3), c(0xFF939393), c(0xFF5C5C5C), c(0xFF757575), c(0xFF262626),
                GOOD_D, WARN_D, BAD_D, accent = c(0xFF9DB7F5), type = t, shapes = sh, spacing = sp)
            else Base(c(0xFFFFFFFF), c(0xFFFAFAFA), c(0xFFF2F2F2), c(0xFFFFFFFF),
                c(0xFF111111), c(0xFF5E5E5E), c(0xFF696969), c(0xFFABABAB), c(0xFF8A8A8A), c(0xFFEBEBEB),
                GOOD_L, WARN_L, BAD_L, accent = c(0xFF2F5BD3), type = t, shapes = sh, spacing = sp)
        }

        ThemeStyle.AMOLED -> if (dark) Base(c(0xFF000000), c(0xFF0A0A0A), c(0xFF141414), c(0xFF161616),
                c(0xFFFFFFFF), c(0xFFB8B8B8), c(0xFFA0A0A0), c(0xFF5E5E5E), c(0xFF7A7A7A), c(0xFF262626),
                GOOD_D, WARN_D, BAD_D, accent = c(0xFF1DE9B6), type = SYSTEM_TYPE, shapes = Shapes(8f, 14f, 20f))
            else Base(c(0xFFFFFFFF), c(0xFFFFFFFF), c(0xFFF4F4F4), c(0xFFFFFFFF),
                c(0xFF000000), c(0xFF3A3A3A), c(0xFF4F4F4F), c(0xFFA0A0A0), c(0xFF000000), c(0xFFD6D6D6),
                GOOD_L, WARN_L, BAD_L, accent = c(0xFF0050E6), type = SYSTEM_TYPE, shapes = Shapes(8f, 14f, 20f),
                border = Border(1f, c(0xFF000000)))

        ThemeStyle.GLASS -> {
            val sh = Shapes(12f, 18f, 26f)
            if (dark) Base(c(0xFF0D0F1E), a(0xFFFFFF, 0.06f), a(0xFFFFFF, 0.10f), c(0xFF1E2133),
                c(0xFFF6F7FB), c(0xFFD8DBE6), c(0xFFCBCEDB), c(0xFF6E7186), c(0xFFA9ADC2), a(0xFFFFFF, 0.16f),
                c(0xFF7EEDB4), c(0xFFFFD27A), c(0xFFFFB4AE), accent = c(0xFF8AB4FF), type = SYSTEM_TYPE, shapes = sh,
                border = Border(1f, a(0xFFFFFF, 0.16f)),
                effects = Effects(gradient = listOf(c(0xFF1B1F3B), c(0xFF33193F), c(0xFF0E2A3A)), blurArtwork = true, artworkAlpha = 0.10f, floatingNavigation = true))
            else Base(c(0xFFEEF1F8), a(0xFFFFFF, 0.55f), a(0xFFFFFF, 0.78f), c(0xFFFFFFFF),
                c(0xFF141726), c(0xFF363A50), c(0xFF40445A), c(0xFF9A9EB0), c(0xFF5A5E73), a(0xFFFFFF, 0.9f),
                c(0xFF0E5A30), c(0xFF6A4000), c(0xFF961D16), accent = c(0xFF3D5AFE), type = SYSTEM_TYPE, shapes = sh,
                border = Border(1f, a(0xFFFFFF, 0.85f)),
                effects = Effects(gradient = listOf(c(0xFFDCE5FF), c(0xFFF4E2FF), c(0xFFDDF6F0)), blurArtwork = true, artworkAlpha = 0.12f, floatingNavigation = true))
        }

        ThemeStyle.MATERIAL_YOU -> {
            val d = (if (dark) inputs.dynamicDark else inputs.dynamicLight) ?: if (dark) M3_DARK else M3_LIGHT
            Base(d.surface, d.surfaceContainer, d.surfaceContainerHigh, d.surfaceContainerHighest,
                d.onSurface, d.onSurfaceVariant, d.onSurfaceVariant, Colour.over(Colour.withAlpha(d.onSurface, 0.38f), d.surface), d.outline, d.outlineVariant,
                if (dark) GOOD_D else GOOD_L, if (dark) WARN_D else WARN_L, d.error, accent = d.primary, secondary = d.secondary,
                type = Typography(FontRole.SYSTEM, FontRole.SYSTEM, 600, 500, 400, tracking = 0f), shapes = Shapes(12f, 20f, 28f),
                spacing = Spacing(page = 16f))
        }

        ThemeStyle.SOFT -> {
            val sh = Shapes(14f, 20f, 28f); val t = Typography(FontRole.SYSTEM, FontRole.SYSTEM, 700, 600, 400)
            if (dark) Base(c(0xFF25282E), c(0xFF25282E), c(0xFF2C2F36), c(0xFF2C2F36),
                c(0xFFE6E8EE), c(0xFFADB1BB), c(0xFF9EA2AC), c(0xFF5F636C), c(0xFF80848E), c(0xFF33373E),
                GOOD_D, WARN_D, BAD_D, accent = c(0xFF7FA7FF), type = t, shapes = sh, elevation = Elevation.SOFT, effects = Effects(softShadows = true))
            else Base(c(0xFFE6E9EF), c(0xFFE6E9EF), c(0xFFEEF1F6), c(0xFFF2F4F8),
                c(0xFF262A33), c(0xFF4E5462), c(0xFF575D6B), c(0xFFA0A6B3), c(0xFF767C8B), c(0xFFD2D7E0),
                GOOD_L, WARN_L, BAD_L, accent = c(0xFF4A63E0), type = t, shapes = sh, elevation = Elevation.SOFT, effects = Effects(softShadows = true))
        }

        ThemeStyle.BRUTALIST -> {
            val t = Typography(FontRole.MONO, FontRole.MONO, 900, 800, 500, tracking = 0f); val sh = Shapes(0f, 0f, 0f, pill = false)
            if (dark) Base(c(0xFF0A0A0A), c(0xFF111111), c(0xFF1C1C1C), c(0xFF141414),
                c(0xFFFFFFFF), c(0xFFD4D4D4), c(0xFFBDBDBD), c(0xFF6B6B6B), c(0xFFFFFFFF), c(0xFF3A3A3A),
                c(0xFF00E676), c(0xFFFFE600), c(0xFFFF5A50), accent = c(0xFFFFE600), type = t, shapes = sh,
                elevation = Elevation.HARD, border = Border(2f, c(0xFFFFFFFF)))
            else Base(c(0xFFFFFFFF), c(0xFFFFFFFF), c(0xFFF0F0F0), c(0xFFFFFFFF),
                c(0xFF000000), c(0xFF1F1F1F), c(0xFF3D3D3D), c(0xFF9E9E9E), c(0xFF000000), c(0xFF000000),
                c(0xFF00703A), c(0xFF7A5200), c(0xFFC8001A), accent = c(0xFFCC2E00), type = t, shapes = sh,
                elevation = Elevation.HARD, border = Border(2f, c(0xFF000000)))
        }

        ThemeStyle.VIBRANT -> {
            val sh = Shapes(14f, 20f, 28f)
            if (dark) Base(c(0xFF140A2E), a(0x000000, 0.28f), a(0x000000, 0.40f), c(0xFF23123F),
                c(0xFFFFFFFF), c(0xFFDCCFF5), c(0xFFCBBDE8), c(0xFF7E6FA0), c(0xFFA894D0), a(0xFFFFFF, 0.14f),
                GOOD_D, WARN_D, c(0xFFFF9A93), accent = c(0xFFFF6AD5), type = SYSTEM_TYPE, shapes = sh,
                effects = Effects(gradient = listOf(c(0xFF2A0E5A), c(0xFF5E1159), c(0xFF0E3F5E)), largeArtwork = true))
            else Base(c(0xFFFFF0F7), a(0xFFFFFF, 0.62f), a(0xFFFFFF, 0.82f), c(0xFFFFFFFF),
                c(0xFF1E1030), c(0xFF4A3664), c(0xFF554270), c(0xFFA898C0), c(0xFF77659A), a(0xFFFFFF, 0.9f),
                GOOD_L, WARN_L, BAD_L, accent = c(0xFFC2185B), type = SYSTEM_TYPE, shapes = sh,
                effects = Effects(gradient = listOf(c(0xFFFFD6EA), c(0xFFE2DBFF), c(0xFFCFF2FF)), largeArtwork = true))
        }

        ThemeStyle.FLUENT -> {
            val sh = Shapes(4f, 8f, 8f); val sp = Spacing(page = 24f, gap = 8f, card = 16f, row = 48f)
            if (dark) Base(c(0xFF202020), c(0xFF2B2B2B), c(0xFF323232), c(0xFF2C2C2C),
                c(0xFFFFFFFF), c(0xFFC5C5C5), c(0xFFADADAD), c(0xFF5D5D5D), c(0xFF8A8A8A), c(0xFF3A3A3A),
                GOOD_D, WARN_D, BAD_D, accent = inputs.systemAccent ?: c(0xFF60CDFF), type = SEGOE, shapes = sh, spacing = sp,
                border = Border(1f, a(0xFFFFFF, 0.08f)), effects = Effects(gradient = listOf(c(0xFF202020), c(0xFF25252D), c(0xFF1F2226))))
            else Base(c(0xFFF3F3F3), c(0xFFFBFBFB), c(0xFFFFFFFF), c(0xFFF9F9F9),
                c(0xFF1A1A1A), c(0xFF5D5D5D), c(0xFF616161), c(0xFFA0A0A0), c(0xFF8A8A8A), c(0xFFE5E5E5),
                GOOD_L, WARN_L, BAD_L, accent = inputs.systemAccent ?: c(0xFF005FB8), type = SEGOE, shapes = sh, spacing = sp,
                border = Border(1f, a(0x000000, 0.06f)), effects = Effects(gradient = listOf(c(0xFFF3F3F3), c(0xFFEEF0F6), c(0xFFF2F0F3))))
        }

        ThemeStyle.WINDOWS_CLASSIC -> {
            val sh = Shapes(4f, 6f, 8f); val sp = Spacing(page = 24f, gap = 8f, card = 14f, row = 44f)
            if (dark) Base(c(0xFF202020), c(0xFF2B2B2B), c(0xFF333333), c(0xFF2B2B2B),
                c(0xFFFFFFFF), c(0xFFC8C8C8), c(0xFFABABAB), c(0xFF5D5D5D), c(0xFF8A8A8A), c(0xFF3D3D3D),
                GOOD_D, WARN_D, BAD_D, accent = c(0xFF7AAEDC), type = SEGOE, shapes = sh, spacing = sp, border = Border(1f, c(0xFF3D3D3D)))
            else Base(c(0xFFF3F3F3), c(0xFFFFFFFF), c(0xFFF9F9F9), c(0xFFFFFFFF),
                c(0xFF1B1B1B), c(0xFF5A5A5A), c(0xFF606060), c(0xFFA0A0A0), c(0xFF8A8A8A), c(0xFFE0E0E0),
                GOOD_L, WARN_L, BAD_L, accent = c(0xFF2B6CB0), type = SEGOE, shapes = sh, spacing = sp, border = Border(1f, c(0xFFE0E0E0)))
        }

        ThemeStyle.MODERN_MEDIA -> {
            val sh = Shapes(6f, 8f, 12f); val sp = Spacing(page = 32f, gap = 16f, card = 16f, row = 56f)
            val t = Typography(FontRole.SYSTEM, FontRole.SYSTEM, 900, 700, 400, scale = 1.08f, tracking = -0.6f)
            val e = Effects(largeArtwork = true)
            if (dark) Base(c(0xFF121212), c(0xFF181818), c(0xFF242424), c(0xFF282828),
                c(0xFFFFFFFF), c(0xFFB3B3B3), c(0xFFA0A0A0), c(0xFF535353), c(0xFF7C7C7C), c(0xFF2A2A2A),
                GOOD_D, WARN_D, BAD_D, accent = c(0xFF50E3A4), type = t, shapes = sh, spacing = sp, effects = e, tint = 0.07f)
            else Base(c(0xFFFAFAFA), c(0xFFFFFFFF), c(0xFFF0F0F0), c(0xFFFFFFFF),
                c(0xFF0F0F0F), c(0xFF535353), c(0xFF5E5E5E), c(0xFFA3A3A3), c(0xFF787878), c(0xFFE6E6E6),
                GOOD_L, WARN_L, BAD_L, accent = c(0xFF0F8A5F), type = t, shapes = sh, spacing = sp, effects = e, tint = 0.05f)
        }

        ThemeStyle.NEON -> {
            val sh = Shapes(6f, 10f, 14f); val t = Typography(FontRole.SYSTEM, FontRole.MONO, 800, 700, 400, tracking = 0.5f)
            if (dark) Base(c(0xFF0A0B1E), c(0xFF12142E), c(0xFF1A1C3D), c(0xFF161838),
                c(0xFFEAF6FF), c(0xFFAFBEE4), c(0xFF9FADD6), c(0xFF4C5580), c(0xFF7884BD), c(0xFF252A55),
                c(0xFF39FFB0), c(0xFFFFE36E), c(0xFFFF6B9A), accent = c(0xFF00F0FF), secondary = c(0xFFFF2BD6), type = t, shapes = sh,
                elevation = Elevation.GLOW, border = Border(1f, c(0xFF2B3170)),
                effects = Effects(gradient = listOf(c(0xFF0A0B1E), c(0xFF180B2E), c(0xFF0A182E)), glowAccent = true, floatingNavigation = true))
            else Base(c(0xFFF4F1FF), c(0xFFFFFFFF), c(0xFFEEEAFF), c(0xFFFFFFFF),
                c(0xFF15122E), c(0xFF484370), c(0xFF524D79), c(0xFFA7A2C8), c(0xFF7A74A6), c(0xFFE0DAFF),
                GOOD_L, WARN_L, c(0xFFB0004F), accent = c(0xFFB0007A), secondary = c(0xFF007C91), type = t, shapes = sh,
                elevation = Elevation.GLOW, border = Border(1f, c(0xFFD6CCFF)),
                effects = Effects(gradient = listOf(c(0xFFF4F1FF), c(0xFFFBEFFF), c(0xFFEAF7FF)), glowAccent = true, floatingNavigation = true))
        }
    }

    /** Material 3 baseline (used when the phone gives no wallpaper colours, and in tests). */
    val M3_DARK = DynamicScheme(c(0xFFD0BCFF), c(0xFF4F378B), c(0xFFEADDFF), c(0xFFCCC2DC),
        c(0xFF141218), c(0xFF211F26), c(0xFF2B2930), c(0xFF36343B), c(0xFFE6E0E9), c(0xFFCAC4D0), c(0xFF938F99), c(0xFF49454F), c(0xFFF2B8B5))
    val M3_LIGHT = DynamicScheme(c(0xFF6750A4), c(0xFFEADDFF), c(0xFF21005D), c(0xFF625B71),
        c(0xFFFEF7FF), c(0xFFF3EDF7), c(0xFFECE6F0), c(0xFFE6E0E9), c(0xFF1D1B20), c(0xFF49454F), c(0xFF79747E), c(0xFFCAC4D0), c(0xFFB3261E))
}

object Tokens {
    /**
     * The complete token set for [style] in light or dark on [platform]. A style not offered on
     * the platform falls back to Fidelis. Accents (album, custom, system) are corrected until text
     * and controls in them stay readable on every surface they can appear on.
     */
    fun of(style: ThemeStyle, platform: Platform, dark: Boolean, inputs: ThemeInputs = ThemeInputs()): DesignTokens {
        val st = if (style.availableOn(platform)) style else ThemeStyle.FIDELIS
        val b = Catalogue.base(st, dark, inputs)
        val requested = when (inputs.accentMode) {
            AccentMode.CUSTOM -> inputs.customAccent ?: b.accent
            AccentMode.AUTOMATIC -> inputs.albumAccent ?: b.accent
            AccentMode.THEME -> b.accent
        }.let(Colour::opaque)

        // Artwork-tinted styles blend the accent into the background and surfaces.
        fun tinted(x: Int) = if (b.tint > 0f && Colour.isOpaque(x)) Colour.lerp(x, requested, b.tint) else x
        var effects = b.effects
        var background = tinted(b.background)
        var surface = tinted(b.surface); var raised = tinted(b.surfaceRaised); val overlay = Colour.over(b.surfaceOverlay, background)
        if (inputs.reduceTransparency) {
            // Solid surfaces over the middle of what lies beneath; no blurred cover.
            val mid = Underlays.of(background, effects.copy(blurArtwork = false)).let { it[it.size / 2] }
            surface = Colour.over(surface, mid); raised = Colour.over(raised, mid)
            effects = effects.copy(blurArtwork = false, artworkAlpha = 0f)
        }
        val under = Underlays.of(background, effects)
        val cards = (listOf(surface, raised)).flatMap { s -> under.map { Colour.over(s, it) } } + overlay

        // Accent as text on the background (4.5:1) and as a control on cards (3:1).
        var primary = Colour.ensureContrast(requested, under, 4.5)
        primary = Colour.ensureContrast(primary, cards, 3.0)
        val container = Colour.withAlpha(primary, if (dark) 0.20f else 0.14f)
        val containerUnder = (listOf(surface, raised)).flatMap { s -> under.map { u -> Colour.over(container, Colour.over(s, u)) } }
        val onContainer = Colour.ensureContrast(primary, containerUnder, 4.5)
        val secondary = Colour.ensureContrast(b.secondary ?: primary, under, 3.0)

        val colors = Colors(
            background = background, surface = surface, surfaceRaised = raised, surfaceOverlay = overlay,
            primary = primary, onPrimary = Colour.onColour(primary), primaryContainer = container, onPrimaryContainer = onContainer, secondary = secondary,
            onBackground = b.text, onSurface = b.text, textSecondary = b.textSecondary, textTertiary = b.textTertiary, textDisabled = b.textDisabled,
            outline = b.outline, divider = b.divider, focus = primary,
            success = b.success, warning = b.warning, error = b.error,
        )
        return DesignTokens(st, platform, dark, colors, b.type, b.shapes, b.spacing, b.elevation, b.border, effects,
            requestedAccent = requested, accentAdjusted = primary != requested)
    }

    /** A token set that passes [ThemeValidator], or Fidelis when the requested one does not (production guard). */
    fun safe(style: ThemeStyle, platform: Platform, dark: Boolean, inputs: ThemeInputs = ThemeInputs(), log: (String) -> Unit = {}): DesignTokens {
        val t = of(style, platform, dark, inputs)
        val problems = ThemeValidator.validate(t)
        if (problems.isEmpty()) return t
        log("Theme ${t.style} ${if (dark) "dark" else "light"} failed validation, using Fidelis: ${problems.take(3).joinToString("; ")}")
        return of(ThemeStyle.FIDELIS, platform, dark, inputs.copy(dynamicDark = null, dynamicLight = null))
    }
}
