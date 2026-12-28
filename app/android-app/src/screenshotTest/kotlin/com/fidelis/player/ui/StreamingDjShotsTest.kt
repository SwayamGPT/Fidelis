package com.fidelis.player.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import app.cash.paparazzi.DeviceConfig
import app.cash.paparazzi.Paparazzi
import com.fidelis.design.ThemeMode
import com.fidelis.design.ThemePrefs
import com.fidelis.djmodel.IdeaStage
import com.fidelis.playback.PlayState
import com.fidelis.player.ui.theme.FidelisTheme
import com.fidelis.player.ui.theme.ThemeState
import com.fidelis.player.ui.theme.fxBackground
import com.fidelis.torrent.stream.StreamingHub.StreamInfo
import org.junit.Rule
import org.junit.Test

/**
 * Gate 6 and gate 8 screenshots (spec §8, §13): the Now Playing stream strip in its states and the DJ's
 * segment and idea views, with the app's own label and reason texts. Images in build/reports/paparazzi.
 */
class StreamingDjShotsTest {
    @get:Rule val paparazzi = Paparazzi(
        deviceConfig = DeviceConfig.PIXEL_6, maxPercentDifference = 0.1)

    private fun shot(name: String, dark: Boolean = true, body: @androidx.compose.runtime.Composable () -> Unit) {
        ThemeState.prefs = ThemePrefs(mode = if (dark) ThemeMode.DARK else ThemeMode.LIGHT)
        paparazzi.snapshot(name) {
            FidelisTheme { Box(Modifier.fillMaxSize().fxBackground()) { Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) { body() } } }
        }
    }

    @Test fun streamStates() = shot("stream-states") {
        val partial = StreamInfo(520_000, 42.0, "38 % in the stream cache", null, null)
        StreamStripView("Streaming · Soulseek · source not verified", PlayState.PLAYING, 42.0, null, partial, canSave = true, onRetry = {}, onSave = {})
        StreamStripView("Buffering · BitTorrent", PlayState.BUFFERING, 3.0, "Pieces verified so far", partial, canSave = false, onRetry = {}, onSave = {})
        StreamStripView("Soulseek is very slow or not responding", PlayState.RETRY_REQUIRED, null, null, partial, canSave = true, onRetry = {}, onSave = {})
        StreamStripView("Complete · integrity checked (matches the Archive's listed MD5)", PlayState.PLAYING, 180.0, null,
            StreamInfo(1_850_000, 180.0, "Kept in the stream cache", "integrity checked (matches the Archive's listed MD5)", null),
            canSave = false, onRetry = {}, onSave = {}, infoOpen = true)
    }

    @Test fun streamSequentialLight() = shot("stream-sequential-light", dark = false) {
        StreamStripView("Streaming · Internet Archive", PlayState.PLAYING, 12.0, "This server doesn't allow seeking ahead",
            StreamInfo(410_000, 12.0, "Cache full: this song won't be kept (≈ 34 s ahead · 17 s back)", null, "This server doesn't allow seeking ahead"),
            canSave = false, onRetry = {}, onSave = {}, infoOpen = true)
    }

    @Test fun djSegmentAndIdeas() = shot("dj-segment-ideas") {
        SegmentCard(0, listOf(
            "Long Exposure · Midnight Signal" to listOf("You often play this", "Smooth tempo (96 → 98 BPM)", "Fits the key (8A → 9A)"),
            "Paper Lanterns · Harbour Lights" to listOf("Not played for 3 months", "Energy rises", "Fits your evenings"),
            "The Quiet Hours · Slow Tide" to listOf("New to you", "A change of style")))
        IdeaRow("Northern Static · Glass Avenue", ideaStage(IdeaStage.SUGGESTED_NOT_CHECKED, null), "Similar mood to your evening picks")
        IdeaRow("Lowland Choir · Field Notes", ideaStage(IdeaStage.FOUND_IN_SEARCH, "Soulseek"), null)
        IdeaRow("Arc Weather · Small Hours", ideaStage(IdeaStage.SOURCE_AVAILABLE, "Internet Archive"), null)
        IdeaRow("Paper Lanterns · Undertow", ideaStage(IdeaStage.SEARCHED_NOT_FOUND, null), null)
    }

    @Test fun settingsSections() = shot("settings-sections") {
        SettingsIndex(linkedMapOf(
            "Appearance" to "Theme and colours", "Equaliser" to "Off", "Playback" to "Crossfade, notifications, lyrics, buffer",
            "Downloads" to "Mobile data, quality checks, stream cache, Soulseek", "BitTorrent (experimental)" to "Search sources, seeding, storage",
            "DJ" to "Sessions from your library, analysis", "DJ model (optional)" to "Downloading 42 %", "Privacy" to "Listening history",
            "Updates" to "Installed: 0.0.13", "Advanced" to "Technical details, reports, diagnostics")) {}
    }

    @Test fun modelRows() = shot("dj-model-rows") {
        val models = com.fidelis.djmodel.Catalog.load().models
        val small = models.first { it.id == "qwen3-0.6b" }; val medium = models.first { it.id == "qwen3-1.7b" }; val large = models.first { it.id == "qwen3-4b" }
        ModelRow(small, downloading = null, progress = 0f, installed = false, askMobile = true, error = null, onDownload = {}, onCancel = {}, onRemove = {}, onWait = {})
        ModelRow(medium, downloading = medium.id, progress = 0.42f, installed = false, askMobile = false, error = null,
            note = "Connection lost; trying again in 6 s (attempt 2 of 8)", onDownload = {}, onCancel = {}, onRemove = {}, onWait = {})
        ModelRow(large, downloading = medium.id, progress = 0f, installed = false, askMobile = false,
            error = "Download stopped: Software caused connection abort. Download again to continue where it stopped.", onDownload = {}, onCancel = {}, onRemove = {}, onWait = {})
    }
}
