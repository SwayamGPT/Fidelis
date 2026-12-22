package com.fidelis.player.ui.theme

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import app.cash.paparazzi.DeviceConfig
import app.cash.paparazzi.Paparazzi
import com.fidelis.design.Platform
import com.fidelis.design.ThemeMode
import com.fidelis.design.ThemePrefs
import com.fidelis.design.ThemeStyle
import com.fidelis.player.ui.Pill
import com.fidelis.player.ui.PreviewTile
import com.fidelis.player.ui.ScreenTitle
import org.junit.Rule
import org.junit.Test

/** The Android theme matrix (8 styles x light/dark) rendered on the JVM; images in build/reports/paparazzi. */
class ThemeShotsTest {
    // Paparazzi 1.3 renders with layoutlib for API 34; the app compiles against 36, so render with the android-34 platform.
    @get:Rule val paparazzi = Paparazzi(
        environment = app.cash.paparazzi.detectEnvironment().run { copy(compileSdkVersion = 34, platformDir = platformDir.replace(Regex("android-\\d+"), "android-34")) },
        deviceConfig = DeviceConfig.PIXEL_6, maxPercentDifference = 0.1)

    @Test fun everyStyleInLightAndDark() {
        for (style in ThemeStyle.forPlatform(Platform.ANDROID)) for (dark in listOf(true, false)) {
            ThemeState.prefs = ThemePrefs(style = style, mode = if (dark) ThemeMode.DARK else ThemeMode.LIGHT)
            paparazzi.snapshot("${style.name.lowercase()}-${if (dark) "dark" else "light"}") {
                FidelisTheme {
                    Box(Modifier.fillMaxSize().fxBackground()) {
                        Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            ScreenTitle("Library", "48 albums · 612 tracks")
                            Column(Modifier.padding(horizontal = Fx.t.spacing.page.dp).fillMaxWidth().fxCard(Fx.shape(18)).padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text("Midnight Signal", style = MaterialTheme.typography.titleLarge)
                                Text("The Quiet Hours", style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.primary)
                                Text("Long Exposure · FLAC 24-bit / 96 kHz", style = MaterialTheme.typography.bodyMedium, color = Fx.c.textSecondary)
                                Text("Pauses at the end of this track", style = MaterialTheme.typography.bodySmall, color = Fx.c.textTertiary)
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) { Pill("Bit-perfect", Fx.c.success); Pill("DoP", Fx.c.warning); Pill("Resampled", Fx.c.error) }
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) { Button({}) { Text("Play") }; OutlinedButton({}) { Text("Queue") }; Switch(true, {}) }
                            }
                            Row(Modifier.padding(horizontal = Fx.t.spacing.page.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                ThemeStyle.forPlatform(Platform.ANDROID).take(3).forEach { s -> PreviewTile(ThemeState.preview(s, dark), s.label, s == style, Modifier.weight(1f)) {} }
                            }
                            Box(Modifier.padding(horizontal = 24.dp).size(76.dp).fxGlow().fxCard(Fx.pill))
                            Box(Modifier.height(1.dp))
                        }
                    }
                }
            }
        }
    }
}
