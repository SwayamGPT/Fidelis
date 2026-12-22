package com.fidelis.design

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class ThemeMatrixTest {
    private val hostileAccents = listOf(
        0xFFFFFF00.toInt(), 0xFF000000.toInt(), 0xFFFFFFFF.toInt(), 0xFF808080.toInt(), 0xFF0000FF.toInt(), 0xFFFF00FF.toInt(), 0xFF00FFFF.toInt(),
    )

    private fun combos() = Platform.entries.flatMap { p -> ThemeStyle.forPlatform(p).flatMap { s -> listOf(true, false).map { Triple(p, s, it) } } }

    @Test fun eightStylesPerPlatformMakeThirtyTwoCombinations() {
        assertEquals(8, ThemeStyle.forPlatform(Platform.ANDROID).size)
        assertEquals(8, ThemeStyle.forPlatform(Platform.WINDOWS).size)
        assertEquals(32, combos().size)
        assertEquals(ThemeStyle.FIDELIS, ThemePrefs().style)
    }

    @Test fun everyCombinationPassesValidationWithEveryAccentKind() {
        val problems = mutableListOf<String>()
        for ((p, s, dark) in combos()) {
            val inputs = buildList {
                add(ThemeInputs(AccentMode.THEME))
                add(ThemeInputs(AccentMode.AUTOMATIC))
                hostileAccents.forEach { add(ThemeInputs(AccentMode.AUTOMATIC, albumAccent = it)); add(ThemeInputs(AccentMode.CUSTOM, customAccent = it)) }
                add(ThemeInputs(AccentMode.THEME, systemAccent = 0xFFFFB900.toInt()))
                add(ThemeInputs(AccentMode.AUTOMATIC, albumAccent = 0xFFE0A050.toInt(), reduceTransparency = true))
            }
            for (i in inputs) problems += ThemeValidator.validate(Tokens.of(s, p, dark, i))
        }
        assertTrue(problems.distinct().take(2000).joinToString("\n"), problems.isEmpty())
    }

    @Test fun stylesKeepTheirIdentity() {
        val brut = Tokens.of(ThemeStyle.BRUTALIST, Platform.ANDROID, true)
        assertEquals(0f, brut.shapes.medium); assertFalse(brut.shapes.pill); assertEquals(FontRole.MONO, brut.type.font)
        assertTrue(Tokens.of(ThemeStyle.GLASS, Platform.WINDOWS, false).effects.blurArtwork)
        assertEquals(0xFF000000.toInt(), Tokens.of(ThemeStyle.AMOLED, Platform.ANDROID, true).colors.background)
        assertEquals(0xFFFFFFFF.toInt(), Tokens.of(ThemeStyle.AMOLED, Platform.ANDROID, false).colors.background)
        assertTrue(Tokens.of(ThemeStyle.NEON, Platform.WINDOWS, true).effects.glowAccent)
        assertEquals(FontRole.SEGOE_VARIABLE, Tokens.of(ThemeStyle.FLUENT, Platform.WINDOWS, true).type.font)
        // Fidelis dark keeps the original look.
        val f = Tokens.of(ThemeStyle.FIDELIS, Platform.ANDROID, true, ThemeInputs(AccentMode.THEME))
        assertEquals(0xFF0B0B0D.toInt(), f.colors.background); assertEquals(0xFFE0A050.toInt(), f.colors.primary)
    }

    @Test fun platformOnlyStylesFallBackToFidelis() {
        assertEquals(ThemeStyle.FIDELIS, Tokens.of(ThemeStyle.FLUENT, Platform.ANDROID, true).style)
        assertEquals(ThemeStyle.FIDELIS, Tokens.of(ThemeStyle.MATERIAL_YOU, Platform.WINDOWS, true).style)
        assertEquals(ThemeStyle.GLASS, Tokens.of(ThemeStyle.GLASS, Platform.WINDOWS, true).style)
    }

    @Test fun accentFollowsModeAndIsCorrectedOnlyWhenNeeded() {
        val album = 0xFF3FA7D6.toInt()
        assertEquals(album, Tokens.of(ThemeStyle.FIDELIS, Platform.ANDROID, true, ThemeInputs(AccentMode.AUTOMATIC, albumAccent = album)).colors.primary)
        assertEquals(0xFFE0A050.toInt(), Tokens.of(ThemeStyle.FIDELIS, Platform.ANDROID, true, ThemeInputs(AccentMode.THEME, albumAccent = album)).colors.primary)
        val yellowOnWhite = Tokens.of(ThemeStyle.MINIMAL, Platform.ANDROID, false, ThemeInputs(AccentMode.CUSTOM, customAccent = 0xFFFFFF00.toInt()))
        assertTrue(yellowOnWhite.accentAdjusted)
        assertTrue(Colour.contrast(yellowOnWhite.colors.primary, yellowOnWhite.colors.background) >= 4.5)
        // Fluent uses the Windows accent as its theme accent.
        assertEquals(0xFF005A9E.toInt(), Tokens.of(ThemeStyle.FLUENT, Platform.WINDOWS, false, ThemeInputs(AccentMode.THEME, systemAccent = 0xFF005A9E.toInt())).colors.primary)
    }

    @Test fun reduceTransparencyMakesSurfacesSolidAndDropsTheBlur() {
        val t = Tokens.of(ThemeStyle.GLASS, Platform.ANDROID, true, ThemeInputs(reduceTransparency = true))
        assertTrue(Colour.isOpaque(t.colors.surface)); assertTrue(Colour.isOpaque(t.colors.surfaceRaised)); assertFalse(t.effects.blurArtwork)
    }

    @Test fun validatorCatchesUnreadableThemes() {
        val good = Tokens.of(ThemeStyle.FIDELIS, Platform.ANDROID, true)
        val bad = good.copy(colors = good.colors.copy(textSecondary = 0xFF202020.toInt()))
        assertTrue(ThemeValidator.validate(bad).any { "secondary text" in it })
        assertTrue(ThemeValidator.validate(good.copy(colors = good.colors.copy(surfaceOverlay = 0x80FFFFFF.toInt()))).any { "opaque" in it })
        assertTrue(ThemeValidator.validate(good.copy(style = ThemeStyle.FLUENT)).any { "not offered" in it })
        // A broken wallpaper scheme makes Material You fall back to Fidelis instead of shipping unreadable text.
        val broken = Catalogue.M3_DARK.copy(onSurface = 0xFF141218.toInt(), onSurfaceVariant = 0xFF141218.toInt())
        assertEquals(ThemeStyle.FIDELIS, Tokens.safe(ThemeStyle.MATERIAL_YOU, Platform.ANDROID, true, ThemeInputs(dynamicDark = broken)).style)
    }
}

class ColourTest {
    @Test fun wcagContrastMatchesKnownValues() {
        assertEquals(21.0, Colour.contrast(Colour.BLACK, Colour.WHITE), 0.01)
        assertEquals(1.0, Colour.contrast(Colour.WHITE, Colour.WHITE), 0.01)
        assertEquals(4.54, Colour.contrast(0xFF767676.toInt(), Colour.WHITE), 0.02)
    }

    @Test fun translucentColoursAreCompositedFirst() {
        val half = Colour.over(0x80FFFFFF.toInt(), Colour.BLACK)
        assertTrue(Colour.red(half) in 127..129)
        assertEquals(Colour.contrast(half, Colour.BLACK), Colour.contrast(0x80FFFFFF.toInt(), Colour.BLACK), 1e-9)
    }

    @Test fun ensureContrastMovesTheLeastNeeded() {
        val fixed = Colour.ensureContrast(0xFFFFFF00.toInt(), listOf(Colour.WHITE), 4.5)
        assertTrue(Colour.contrast(fixed, Colour.WHITE) >= 4.5)
        assertTrue("stays yellowish", Colour.red(fixed) > Colour.blue(fixed))
        assertEquals(0xFF3FA7D6.toInt(), Colour.ensureContrast(0xFF3FA7D6.toInt(), listOf(0xFF0B0B0D.toInt()), 4.5))
        for (c in listOf(0xFF777777, 0xFF0000FF, 0xFFFF0000, 0xFF00FF00)) assertTrue(Colour.contrast(Colour.onColour(c.toInt()), c.toInt()) >= 4.5)
    }
}

class PrefsTest {
    @Test fun roundTripsAndToleratesBadValues() {
        val p = ThemePrefs(ThemeStyle.NEON, ThemeMode.LIGHT, AccentMode.CUSTOM, 0xFF123456.toInt(), reduceMotion = true, reduceTransparency = true)
        assertEquals(p, ThemePrefs.fromMap(p.toMap(), Platform.WINDOWS))
        // A style from a newer version, a garbage mode, and a style not offered on Android: safe defaults.
        val odd = mapOf("theme_v" to "7", "style" to "HOLOGRAM", "mode" to "sideways", "accent" to "zz", "reduce_motion" to "maybe", "future_key" to "x")
        assertEquals(ThemePrefs(), ThemePrefs.fromMap(odd, Platform.ANDROID))
        assertEquals(ThemeStyle.FIDELIS, ThemePrefs.fromMap(p.toMap(), Platform.ANDROID).style)
    }

    @Test fun migratesTheOldPureBlackSwitch() {
        assertEquals(ThemePrefs(style = ThemeStyle.AMOLED, mode = ThemeMode.DARK), ThemePrefs.fromMap(emptyMap(), Platform.ANDROID, legacyBlack = true))
        assertEquals(ThemePrefs(), ThemePrefs.fromMap(emptyMap(), Platform.WINDOWS, legacyBlack = false))
        assertTrue(ThemeMode.SYSTEM.dark(null)); assertFalse(ThemeMode.SYSTEM.dark(false)); assertTrue(ThemeMode.DARK.dark(false))
    }

    @Test fun windowsAccentFormatsNormalise() {
        // Windows blue #0078D4 as AccentColor (0xAABBGGRR) and as ColorizationColor (0xAARRGGBB, translucent).
        assertEquals(0xFF0078D4.toInt(), WindowsAccent.fromAccentColor(0xFFD47800.toInt()))
        assertEquals(0xFF0078D4.toInt(), WindowsAccent.fromColorization(0xC40078D4.toInt()))
    }

    @Test fun reduceMotionMakesTransitionsImmediate() {
        assertEquals(0, Transitions.colour(true)); assertEquals(0, Transitions.accent(true)); assertTrue(Transitions.colour(false) in 180..250)
    }
}

/** The design module stays free of UI toolkits, platform APIs and audio code, and so do the theme renderers. */
class DesignBoundaryTest {
    private val forbiddenInDesign = listOf("androidx.", "android.", "java.awt", "javax.swing", "com.sun.jna", "org.jetbrains.skia", "com.fidelis.audio", "com.fidelis.playback", "com.fidelis.player", "com.fidelis.desktop")

    @Test fun designImportsNothingPlatformSpecific() {
        val src = File("src/main/kotlin").walk().filter { it.extension == "kt" }.toList()
        assertTrue(src.isNotEmpty())
        val bad = src.flatMap { f -> f.readLines().filter { l -> l.startsWith("import ") && forbiddenInDesign.any { l.contains(it) } }.map { "${f.name}: $it" } }
        assertTrue(bad.joinToString("\n"), bad.isEmpty())
        val build = File("build.gradle.kts").readText()
        assertFalse("design depends on no other module", build.contains("project("))
    }

    @Test fun screensNeverReplaceASurfaceColoursOpacity() {
        // Translucent styles (Glass, Vibrant) define surfaces as e.g. white at 6 %: copy(alpha = 0.85)
        // would turn that into a near-white panel. Multiply instead (surface.alpha * x), or use fxCard.
        val bad = Regex("""Fx\.c\.(surface|surfaceRaised|surfaceOverlay)\.copy\(alpha = (?![^)]*\.alpha \*)""")
        val hits = listOf(File("../android-app/src/main/kotlin"), File("../desktop-app/src/main/kotlin")).flatMap { d ->
            d.walk().filter { it.extension == "kt" }.flatMap { f -> f.readLines().mapIndexedNotNull { i, l -> if (bad.containsMatchIn(l)) "${f.name}:${i + 1}" else null } }.toList()
        }
        assertTrue(hits.joinToString(), hits.isEmpty())
    }

    private fun screenSources() = listOf(File("../android-app/src/main/kotlin"), File("../desktop-app/src/main/kotlin")).flatMap { d ->
        d.walk().filter { it.extension == "kt" && !it.path.contains("/theme/") }.toList()
    }

    @Test fun menusDialogsAndSheetsAreOpaque() {
        // A translucent surface (Glass, Vibrant) under a menu or dialog lets the page show through its text.
        val call = Regex("""(AlertDialog|DropdownMenu|ModalBottomSheet)\(""")
        val bad = Regex("""containerColor = Fx\.c\.(surface|surfaceRaised)\b""")
        val hits = screenSources().flatMap { f ->
            val lines = f.readLines()
            lines.indices.filter { i -> call.containsMatchIn(lines[i]) && (i..minOf(i + 8, lines.lastIndex)).any { bad.containsMatchIn(lines[it]) } }.map { "${f.name}:${it + 1}" }
        }
        assertTrue(hits.joinToString(), hits.isEmpty())
    }

    @Test fun screensUseTokensNotLiterals() {
        // Colours and corner radii come from the theme, so every style (square Brutalist, light modes) applies.
        val hits = screenSources().flatMap { f ->
            f.readLines().mapIndexedNotNull { i, l -> if (Regex("""(?<![A-Za-z])Color\(0x[0-9A-Fa-f]{8}\)|RoundedCornerShape\(""").containsMatchIn(l)) "${f.name}:${i + 1}" else null }
        }
        assertTrue(hits.joinToString(), hits.isEmpty())
    }

    @Test fun themeRenderersDoNotTouchPlayback() {
        val renderers = listOf(
            File("../android-app/src/main/kotlin/com/fidelis/player/ui/theme"),
            File("../desktop-app/src/main/kotlin/com/fidelis/desktop/ui/theme"),
        ).flatMap { d -> d.walk().filter { it.extension == "kt" }.toList() }
        val banned = listOf("com.fidelis.playback", "com.fidelis.audio", "PlayerService", "PlaybackEngine", "DesktopPlayer")
        val bad = renderers.flatMap { f -> f.readLines().filter { l -> banned.any { l.contains(it) } }.map { "${f.path}: $it" } }
        assertTrue(bad.joinToString("\n"), bad.isEmpty())
    }
}
