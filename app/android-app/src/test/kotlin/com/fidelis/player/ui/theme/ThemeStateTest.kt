package com.fidelis.player.ui.theme

import com.fidelis.design.Platform
import com.fidelis.design.ThemeMode
import com.fidelis.design.ThemePrefs
import com.fidelis.design.ThemeStyle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class ThemeStateTest {
    @Test fun nightModeFollowsTheConfiguration() {
        assertTrue(ThemeSettings.isNight(0x20 or 0x01)); assertFalse(ThemeSettings.isNight(0x10 or 0x01)); assertFalse(ThemeSettings.isNight(0))
    }

    @Test fun themeChangesOnlyChangeThemeState() {
        // Switching every style and mode recomputes tokens; nothing else is involved.
        for (s in ThemeStyle.forPlatform(Platform.ANDROID)) for (m in ThemeMode.entries) {
            ThemeState.prefs = ThemePrefs(style = s, mode = m); ThemeState.systemDark = m != ThemeMode.LIGHT
            assertEquals(s, ThemeState.tokens.style)
        }
        ThemeState.prefs = ThemePrefs()
    }

    @Test fun lightDarkSwitchesDoNotRecreateTheActivity() {
        val manifest = File("src/main/AndroidManifest.xml").readText()
        val main = manifest.substringAfter("android:name=\".MainActivity\"").substringBefore(">")
        assertTrue("MainActivity handles uiMode itself", main.contains("android:configChanges=\"uiMode\""))
    }
}
