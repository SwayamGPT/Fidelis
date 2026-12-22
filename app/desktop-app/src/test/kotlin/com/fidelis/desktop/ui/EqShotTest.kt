package com.fidelis.desktop.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.fidelis.design.Platform
import com.fidelis.design.ThemeStyle
import com.fidelis.design.Tokens
import com.fidelis.dsp.DspSettings
import com.fidelis.dsp.GraphicEq
import org.jetbrains.skia.EncodedImageFormat
import org.junit.Test
import java.io.File

class EqShotTest {
    @Test fun equaliserAndQueueRender() {
        for ((style, dark) in listOf(ThemeStyle.GLASS to true, ThemeStyle.FIDELIS to false)) {
            val t = Tokens.of(style, Platform.WINDOWS, dark)
            val scene = ImageComposeScene(900, 1100, Density(1f)) {
                FidelisTheme(t) {
                    Box(Modifier.fillMaxSize().fxBackground().padding(24.dp)) {
                        Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
                            Column(Modifier.fxCard(Fx.shape(14)).padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                var s by remember { mutableStateOf(GraphicEq.apply(DspSettings(), GraphicEq.PRESETS[7].second, true)) }
                                EqualizerSettings(s) { s = it }
                            }
                            Column(Modifier.fxCard(Fx.shape(12)).padding(vertical = 8.dp)) {
                                QueueList(List(5) { QueueRow("k$it", "Track ${it + 1}", "Artist") }, 1, {}, { _, _ -> }, {}, rowPadding = 12.dp)
                            }
                        }
                    }
                }
            }
            scene.render(0); scene.render(1_000_000_000)
            File("build/theme-shots").mkdirs()
            File("build/theme-shots/eq-${style.name.lowercase()}.png").writeBytes(scene.render(2_000_000_000).encodeToData(EncodedImageFormat.PNG)!!.bytes)
            scene.close()
        }
    }
}
