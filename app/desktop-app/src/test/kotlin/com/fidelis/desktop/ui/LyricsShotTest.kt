package com.fidelis.desktop.ui

import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.unit.Density
import com.fidelis.design.Platform
import com.fidelis.design.ThemeInputs
import com.fidelis.design.ThemeStyle
import com.fidelis.design.Tokens
import com.fidelis.library.lyrics.Lrc
import org.jetbrains.skia.EncodedImageFormat
import org.junit.Test
import java.io.File

class LyricsShotTest {
    @Test fun syncedLyricsRender() {
        val lrc = Lrc.parse((0 until 24).joinToString("\n") { i -> "[00:%02d.00]".format(i * 4) + if (i == 6) "" else if (i == 5) "Word <00:20.00>by <00:21.00>word <00:22.00>highlight" else "Line number ${i + 1} of the sample song" })
        for (dark in listOf(true, false)) {
            val t = Tokens.of(ThemeStyle.FIDELIS, Platform.WINDOWS, dark, ThemeInputs(albumAccent = 0xFFD6409F.toInt()))
            val pos = mutableLongStateOf(21_500)
            val scene = ImageComposeScene(1100, 800, Density(1f)) { FidelisTheme(t) { LyricsFullView(lrc, pos, "Midnight Signal", "The Quiet Hours", {}, {}, 34f) } }
            scene.render(0); scene.render(2_000_000_000L)
            File("build/theme-shots").mkdirs()
            File("build/theme-shots/lyrics-${if (dark) "dark" else "light"}.png").writeBytes(scene.render(4_000_000_000L).encodeToData(EncodedImageFormat.PNG)!!.bytes)
            scene.close()
        }
    }
}
