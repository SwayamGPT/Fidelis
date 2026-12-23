package com.fidelis.desktop.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.fidelis.design.Platform
import com.fidelis.design.ThemeStyle
import com.fidelis.design.Tokens
import com.fidelis.desktop.acquire.TorrentRow
import com.fidelis.torrent.AddSheet
import com.fidelis.torrent.TorrentFile
import org.jetbrains.skia.EncodedImageFormat
import org.junit.Test
import java.io.File

class TorrentShotTest {
    @Test fun addSheetAndTorrentRowsRender() {
        val sheet = AddSheet("g", "Artist – Album (2001) [FLAC 24-96]", listOf(
            TorrentFile(0, "Album/01 Opening.flac", 61_000_000, false), TorrentFile(1, "Album/02 Second.flac", 72_000_000, false),
            TorrentFile(2, "Album/03 Third.wav", 98_000_000, false), TorrentFile(3, "Album/cover.jpg", 400_000, false),
            TorrentFile(4, "Album/extras/making-of.mkv", 700_000_000, false)))
        for ((style, dark) in listOf(ThemeStyle.GLASS to true, ThemeStyle.FIDELIS to false)) {
            val t = Tokens.of(style, Platform.WINDOWS, dark)
            val scene = ImageComposeScene(980, 900, Density(1f)) {
                FidelisTheme(t) {
                    Box(Modifier.fillMaxSize().fxBackground().padding(8.dp)) {
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            AddSheetCard(sheet, true, sheet.preselected(listOf("FLAC", "WAV", "AIFF"), false), { _, _ -> }, {})
                            GroupRow(TorrentRow("a", "Another Album", 0.42f, 1_200_000, 30_000, 7, true, false, false, false, 9), {}, {})
                            GroupRow(TorrentRow("b", "Done Album", 1f, 0, 50_000, 3, true, false, false, true, 12), {}, {})
                        }
                    }
                }
            }
            scene.render(0); scene.render(1_000_000_000)
            File("build/theme-shots").mkdirs()
            File("build/theme-shots/torrent-${style.name.lowercase()}.png").writeBytes(scene.render(2_000_000_000).encodeToData(EncodedImageFormat.PNG)!!.bytes)
            scene.close()
        }
    }
}
