package com.fidelis.desktop.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.fidelis.design.AccentMode
import com.fidelis.design.Colour
import com.fidelis.design.DesignTokens
import com.fidelis.design.Platform
import com.fidelis.design.PreviewSample
import com.fidelis.design.ThemeMode
import com.fidelis.design.ThemePrefs
import com.fidelis.design.ThemeStyle
import com.fidelis.desktop.DesktopApp

/** Settings: appearance, playback and output, updates, and the technical tools (Advanced). */
@Composable
fun SettingsPage(app: DesktopApp) {
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
        PageTitle("Settings", "Appearance, playback, updates")
        Column(Modifier.widthIn(max = 1100.dp).padding(horizontal = Fx.t.spacing.page.dp).padding(bottom = 32.dp), verticalArrangement = Arrangement.spacedBy(20.dp)) {
            Group("Appearance") { AppearanceSettings() }
            Group("Playback and output") { PlaybackSettings(app) }
            Group("Updates") { UpdateSettings(app) }
            Group("Advanced") { AdvancedSettings(app) }
        }
    }
}

@Composable
private fun Group(title: String, content: @Composable ColumnScope.() -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(title.uppercase(), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary, modifier = Modifier.padding(start = 4.dp))
        Column(Modifier.fillMaxWidth().fxCard(Fx.shape(14)).padding(Fx.t.spacing.card.dp), verticalArrangement = Arrangement.spacedBy(12.dp), content = content)
    }
}

@Composable
private fun SettingRow(title: String, detail: String? = null, control: @Composable () -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = Fx.t.spacing.row.dp - 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f).padding(end = 16.dp)) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            detail?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = Fx.c.textSecondary) }
        }
        control()
    }
}

@Composable
private fun <T> Choice(current: T, options: List<T>, name: (T) -> String, set: (T) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        OutlinedButton(onClick = { open = true }, shape = Fx.shape(8)) { Text(name(current), maxLines = 1) }
        DropdownMenu(open, { open = false }) { options.forEach { o -> DropdownMenuItem(text = { Text(name(o)) }, onClick = { open = false; set(o) }) } }
    }
}

// ---- Appearance ----------------------------------------------------------------------------------

@Composable
fun AppearanceSettings() {
    val p = ThemeState.prefs
    val dark = ThemeState.dark
    fun set(f: (ThemePrefs) -> ThemePrefs) = ThemeState.save(f(ThemeState.prefs))
    Row(horizontalArrangement = Arrangement.spacedBy(20.dp)) {
        Column(Modifier.weight(1.6f), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                ThemeMode.entries.forEachIndexed { i, m ->
                    SegmentedButton(p.mode == m, { set { it.copy(mode = m) } }, SegmentedButtonDefaults.itemShape(i, ThemeMode.entries.size)) { Text(m.label, maxLines = 1) }
                }
            }
            ThemeStyle.forPlatform(Platform.WINDOWS).chunked(4).forEach { row ->
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    row.forEach { s -> PreviewTile(ThemeState.preview(s, dark), s.label, p.style == s, Modifier.weight(1f)) { set { it.copy(style = s) } } }
                }
            }
        }
        // The selected style, larger, with its description.
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            PreviewTile(ThemeState.preview(p.style, dark), p.style.label, true, Modifier.fillMaxWidth(), large = true) {}
            Text(p.style.blurb, style = MaterialTheme.typography.bodySmall, color = Fx.c.textSecondary)
        }
    }
    SettingRow("Accent colour", if (ThemeState.tokens.accentAdjusted && p.accentMode != AccentMode.AUTOMATIC) "Adjusted slightly so text and controls stay readable in this theme." else null) {
        SingleChoiceSegmentedButtonRow {
            AccentMode.entries.forEachIndexed { i, m ->
                SegmentedButton(p.accentMode == m, { set { it.copy(accentMode = m) } }, SegmentedButtonDefaults.itemShape(i, AccentMode.entries.size)) {
                    Text(when (m) { AccentMode.AUTOMATIC -> "Album art"; AccentMode.THEME -> if (p.style == ThemeStyle.FLUENT) "Windows" else "Theme"; AccentMode.CUSTOM -> "Custom" }, maxLines = 1)
                }
            }
        }
    }
    if (p.accentMode == AccentMode.CUSTOM) AccentPicker(p.customAccent) { c -> set { it.copy(customAccent = c) } }
    SettingRow("Reduce motion", "Theme and colour changes apply instantly.") { Switch(p.reduceMotion, { v -> set { it.copy(reduceMotion = v) } }) }
    SettingRow("Reduce transparency", "Solid panels instead of frosted glass; no blurred cover. Lighter on older graphics cards.") {
        Switch(p.reduceTransparency, { v -> set { it.copy(reduceTransparency = v) } })
    }
}

private val SWATCHES = listOf(0xFFE0A050, 0xFFE5484D, 0xFFF76B15, 0xFFFFC53D, 0xFF46A758, 0xFF12A594, 0xFF00A2C7, 0xFF3E63DD, 0xFF8E4EC6, 0xFFD6409F).map { it.toInt() }

@Composable
private fun AccentPicker(current: Int, onPick: (Int) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        SWATCHES.forEach { c ->
            val sel = (c and 0xFFFFFF) == (current and 0xFFFFFF)
            Box(Modifier.size(26.dp).clip(CircleShape).background(Color(c)).then(if (sel) Modifier.border(3.dp, Fx.c.onSurface, CircleShape) else Modifier)
                .clickable(role = Role.RadioButton) { onPick(c) }.semantics { selected = sel; contentDescription = Colour.hex(c) })
        }
        Spacer(Modifier.width(12.dp))
        Box(Modifier.size(26.dp).clip(CircleShape).background(Color(current)))
        Slider(hueOf(current), { onPick(com.fidelis.playback.ArtPalette.fromHsl(it.toDouble(), 0.7, 0.55)) }, Modifier.width(220.dp))
    }
}

private fun hueOf(c: Int): Float {
    val r = Colour.red(c) / 255f; val g = Colour.green(c) / 255f; val b = Colour.blue(c) / 255f
    val max = maxOf(r, g, b); val min = minOf(r, g, b); val d = max - min
    if (d == 0f) return 0f
    val h = when (max) { r -> ((g - b) / d).mod(6f); g -> (b - r) / d + 2f; else -> (r - g) / d + 4f }
    return (h / 6f).coerceIn(0f, 1f)
}

/** A miniature Fidelis window in a style, from its tokens and fixed sample content. */
@Composable
fun PreviewTile(t: DesignTokens, label: String, selected: Boolean, modifier: Modifier, large: Boolean = false, onClick: () -> Unit) {
    val c = t.colors
    val shape = Fx.shapeFor(t, 12); val small = Fx.shapeFor(t, 5)
    val bg = t.effects.gradient?.let { g -> Modifier.background(Color(c.background)).background(Brush.linearGradient(g.map { Color(it) })) } ?: Modifier.background(Color(c.background))
    val ring = if (selected && !large) Modifier.border(3.dp, MaterialTheme.colorScheme.primary, shape) else Modifier.border(1.dp, Fx.c.divider, shape)
    val k = if (large) 1.5f else 1f
    Column(modifier.semantics { this.selected = selected; contentDescription = "$label theme" }.clip(shape).then(ring).clickable(role = Role.RadioButton, onClick = onClick)) {
        Row(Modifier.fillMaxWidth().aspectRatio(if (large) 1.9f else 1.45f).then(bg)) {
            // Rail
            Column(Modifier.width((14 * k).dp).fillMaxSize().background(Color(Colour.over(c.surface, c.background)).copy(alpha = if (t.effects.translucent) 0.6f else 1f)).padding(top = (8 * k).dp),
                horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy((5 * k).dp)) {
                repeat(4) { i -> Box(Modifier.size((6 * k).dp).clip(CircleShape).background(if (i == 0) Color(c.primary) else Color(c.textSecondary).copy(alpha = 0.6f))) }
            }
            Column(Modifier.weight(1f).padding((7 * k).dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.size((if (t.effects.largeArtwork) 38 else 30).times(k).dp).clip(small).background(Brush.linearGradient(PreviewSample.COVER.map { Color(it) })))
                    Spacer(Modifier.width((6 * k).dp))
                    Column {
                        Text(PreviewSample.TITLE, color = Color(c.onSurface), fontSize = (9 * k).sp, fontWeight = FontWeight(t.type.headingWeight), maxLines = 1, fontFamily = Fonts.family(t.type.headingFont))
                        Text(PreviewSample.ARTIST, color = Color(c.primary), fontSize = (7.5f * k).sp, maxLines = 1, fontFamily = Fonts.family(t.type.font))
                    }
                }
                Spacer(Modifier.weight(1f))
                Row(Modifier.fillMaxWidth().clip(small).background(Color(Colour.over(c.surfaceRaised, c.background)).copy(alpha = Colour.alpha(c.surfaceRaised) / 255f))
                    .then(if (t.border.width > 0f) Modifier.border(1.dp, Color(t.border.color), small) else Modifier).padding((4 * k).dp), verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.size((12 * k).dp).clip(if (t.shapes.pill) CircleShape else small).background(Color(c.primary)))
                    Spacer(Modifier.width((5 * k).dp))
                    Box(Modifier.weight(1f).height((3 * k).dp).background(Color(c.divider))) { Box(Modifier.fillMaxWidth(PreviewSample.PROGRESS).height((3 * k).dp).background(Color(c.primary))) }
                }
            }
        }
        Row(Modifier.fillMaxWidth().background(Fx.c.surfaceRaised).padding(horizontal = 10.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(label, style = MaterialTheme.typography.labelLarge, color = if (selected) MaterialTheme.colorScheme.primary else Fx.c.onSurface, maxLines = 1, modifier = Modifier.weight(1f))
            if (selected && !large) Text("✓", color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.Bold)
        }
    }
}

// ---- Playback and output ------------------------------------------------------------------------

@Composable
private fun PlaybackSettings(app: DesktopApp) {
    val p = app.player
    if (p == null) { Text("No audio engine on this computer.", color = Fx.c.textSecondary); return }
    var crossfade by remember { mutableStateOf(p.crossfadeMs) }
    SettingRow("Crossfade", "Off keeps albums gapless.") {
        Choice(crossfade, listOf(0, 2000, 4000, 6000, 10000), { if (it == 0) "Off (gapless)" else "${it / 1000} s" }) {
            crossfade = it; p.crossfadeMs = it; java.util.prefs.Preferences.userRoot().node("fidelis/playback").putInt("crossfade_ms", it)
        }
    }
    var buffer by remember { mutableStateOf(p.bufferMs) }
    var prof by remember { mutableStateOf(p.bufferProfile) }
    SettingRow("Buffer", "Larger buffers survive heavy load; smaller ones react faster.") {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Choice(prof, com.fidelis.audio.api.pipeline.BufferProfile.entries.toList(), { it.label }) { prof = it; p.bufferProfile = it; buffer = p.bufferMs }
            Choice(buffer, listOf(0, 3, 5, 10, 20, 50), { if (it == 0) "Driver default" else "$it ms" }) { buffer = it; p.bufferMs = it }
        }
    }
    var adaptive by remember { mutableStateOf(p.adaptiveQuality) }
    SettingRow("Lower processing quality if the computer can't keep up", "Only when EQ or resampling is on; always shown in the playback report.") {
        Switch(adaptive, { adaptive = it; p.adaptiveQuality = it })
    }
    var shared by remember { mutableStateOf(p.sharedFallback) }
    SettingRow("Use shared mode when the device refuses exclusive mode", "Windows then mixes and converts the audio; it is reported as processed.") {
        Switch(shared, { shared = it; p.sharedFallback = it })
    }
}

// ---- Updates --------------------------------------------------------------------------------------

@Composable
private fun UpdateSettings(app: DesktopApp) {
    val u = app.updates
    val us by u.state.collectAsState()
    var auto by remember { mutableStateOf(u.autoCheck) }
    SettingRow("Check for updates automatically", "Once a day, from the project's GitHub releases. Nothing installs without you.") { Switch(auto, { auto = it; u.autoCheck = it }) }
    var pre by remember { mutableStateOf(u.testBuilds) }
    SettingRow("Include test versions", "0.x and -suffix versions are marked as pre-releases.") { Switch(pre, { pre = it; u.testBuilds = it }) }
    SettingRow(when (val s = us) {
        is com.fidelis.desktop.DesktopUpdate.Checking -> "Checking…"
        is com.fidelis.desktop.DesktopUpdate.UpToDate -> "Up to date (${s.version})"
        is com.fidelis.desktop.DesktopUpdate.Available -> "${s.release.version} is available"
        is com.fidelis.desktop.DesktopUpdate.Downloading -> "Downloading ${s.percent}%"
        is com.fidelis.desktop.DesktopUpdate.Failed -> s.message
        else -> "Version ${u.currentVersion}"
    }) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (us is com.fidelis.desktop.DesktopUpdate.Available) TextButton(onClick = { u.install() }) { Text("Install and restart") }
            OutlinedButton(onClick = { u.check() }, shape = Fx.shape(8)) { Text("Check now") }
        }
    }
}

// ---- Advanced ------------------------------------------------------------------------------------

@Composable
private fun AdvancedSettings(app: DesktopApp) {
    SettingRow("Show technical details", "Signal path, verification checks and reports on the main pages.") { Switch(UiSettings.advanced, { UiSettings.showAdvanced(it) }) }
    var note by remember { mutableStateOf<String?>(null) }
    var inspectText by remember { mutableStateOf<String?>(null) }
    fun copy(json: Boolean) {
        val r = app.player?.playbackReport(json)
        if (r == null) { note = "Nothing is playing."; return }
        java.awt.Toolkit.getDefaultToolkit().systemClipboard.setContents(java.awt.datatransfer.StringSelection(r), null)
        note = (r.lineSequence().firstOrNull { it.startsWith("Assessment:") } ?: "Report") + " · copied"
    }
    SettingRow("Playback report", "Every transformation and check on the current track, with what each proves.") {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = { copy(false) }, shape = Fx.shape(8)) { Text("Copy") }
            TextButton(onClick = { copy(true) }) { Text("as JSON") }
        }
    }
    SettingRow("Inspect this file", "Decodes the playing FLAC and measures it (upsampling, lossy origin, clipping).") {
        OutlinedButton(onClick = {
            inspectText = "Decoding the whole file and measuring…"
            Thread {
                inspectText = runCatching { app.player?.inspectCurrent()?.toText() ?: "Inspection covers FLAC files; nothing FLAC is playing." }.getOrElse { "Inspection failed: ${it.message}" }
            }.apply { isDaemon = true }.start()
        }, shape = Fx.shape(8)) { Text("Inspect") }
    }
    SettingRow("Certify this output device", "Probes the device's formats and copies a hardware profile.") {
        OutlinedButton(onClick = {
            note = "Probing the device's formats…"
            Thread {
                note = runCatching {
                    val y = app.player?.certificationYaml() ?: return@runCatching "No output device."
                    java.awt.Toolkit.getDefaultToolkit().systemClipboard.setContents(java.awt.datatransfer.StringSelection(y), null)
                    "Device profile copied (formats probed; those you played are marked verified)."
                }.getOrElse { "Could not probe: ${it.message}" }
            }.apply { isDaemon = true }.start()
        }, shape = Fx.shape(8)) { Text("Certify") }
    }
    note?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = Fx.c.textSecondary) }
    inspectText?.let { SelectionContainer { Text(it, style = MaterialTheme.typography.bodySmall) } }
}
