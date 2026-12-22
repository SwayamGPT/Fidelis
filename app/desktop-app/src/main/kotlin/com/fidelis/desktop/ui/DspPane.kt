package com.fidelis.desktop.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.fidelis.desktop.DesktopApp
import com.fidelis.desktop.player.PlayerUi
import com.fidelis.dsp.DspSettings
import com.fidelis.dsp.EqPreset
import com.fidelis.playback.SignalStage
import java.util.Locale
import javax.swing.JFileChooser
import javax.swing.filechooser.FileNameExtensionFilter

val OUTPUT_RATES = listOf<Int?>(null, 44_100, 48_000, 88_200, 96_000, 176_400, 192_000)
fun rateLabel(r: Int?) = r?.let { "%s kHz".format(Locale.ROOT, if (it % 1000 == 0) "${it / 1000}" else "%.1f".format(Locale.ROOT, it / 1000.0)) } ?: "Source rate (no resampling)"

/** EQ / resampler for the current output device. Off is the bit-perfect path; on is labelled DSP everywhere. */
@Composable
fun DspPane(app: DesktopApp, ui: PlayerUi, modifier: Modifier) {
    // Settings → Advanced on Windows lives here.
    var inspectText by remember { mutableStateOf<String?>(null) }
    val player = app.player
    var presets by remember { mutableStateOf(app.dspStore.profiles().presets) }
    var note by remember { mutableStateOf<String?>(null) }
    val s = ui.dsp
    fun set(n: DspSettings) { player?.setDsp(n) }
    Column(modifier.verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text("Sound · ${ui.deviceName ?: "no device"}", style = MaterialTheme.typography.titleMedium)
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Switch(checked = s.enabled, onCheckedChange = { set(s.copy(enabled = it)) }, enabled = player != null && ui.deviceId != null)
            Text(if (s.active) "DSP on: output is processed (EQ/resampling) and is not bit-perfect"
                else "DSP off: bit-perfect path", color = if (s.active) Color(0xFFFFB300) else Color(0xFF4CAF50))
        }
        Text("Settings are kept per output device. Processing is 64-bit float; integer output gets TPDF dither.",
            style = MaterialTheme.typography.bodySmall, color = Color.Gray)
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            var menu by remember { mutableStateOf(false) }
            Box {
                OutlinedButton(onClick = { menu = true }) { Text(s.preset?.name ?: "No EQ preset") }
                DropdownMenu(menu, { menu = false }) {
                    DropdownMenuItem(text = { Text("No EQ") }, onClick = { menu = false; set(s.copy(preset = null)) })
                    presets.forEach { p -> DropdownMenuItem(text = { Text(p.name) }, onClick = { menu = false; set(s.copy(preset = p)) }) }
                }
            }
            TextButton(onClick = {
                val fc = JFileChooser().apply { dialogTitle = "AutoEQ ParametricEQ.txt"; fileFilter = FileNameExtensionFilter("AutoEQ / Equalizer APO (*.txt)", "txt") }
                if (fc.showOpenDialog(null) == JFileChooser.APPROVE_OPTION) {
                    val f = fc.selectedFile
                    val name = f.nameWithoutExtension.removeSuffix(" ParametricEQ").ifBlank { "Imported" }
                    val (p, problems) = runCatching { EqPreset.parseAutoEq(name, f.readText()) }.getOrElse { note = "Could not read ${f.name}: ${it.message}"; return@TextButton }
                    if (p.filters.isEmpty()) { note = "No filters found in ${f.name}" + problems.joinToString("; ", ": "); return@TextButton }
                    app.dspStore.savePreset(p); presets = app.dspStore.profiles().presets
                    set(s.copy(enabled = true, preset = p))
                    note = "Imported ${p.filters.size} filters from ${f.name}" + if (problems.isNotEmpty()) " (${problems.size} line(s) not understood: ${problems.first()})" else ""
                }
            }) { Text("Import AutoEQ…") }
            s.preset?.let { p ->
                TextButton(onClick = { app.dspStore.deletePreset(p.name); presets = app.dspStore.profiles().presets; set(s.copy(preset = null)) }) { Text("Delete preset") }
            }
        }
        note?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
        s.preset?.let { p ->
            val boost = p.maxBoostDb()
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Preamp %+.1f dB".format(Locale.ROOT, p.preampDb), Modifier.width(140.dp))
                Slider(p.preampDb.toFloat(), { v -> set(s.copy(preset = p.copy(preampDb = Math.round(v * 2) / 2.0))) }, valueRange = -24f..0f, modifier = Modifier.weight(1f))
            }
            if (boost > 0 && p.preampDb > -boost) Text("Filters boost up to %.1f dB: a preamp of %.1f dB or lower avoids clipping.".format(Locale.ROOT, boost, -boost),
                color = Color(0xFFFFB300), style = MaterialTheme.typography.bodySmall)
            Column(Modifier.fillMaxWidth()) {
                p.filters.forEachIndexed { i, f ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(f.enabled, { on -> set(s.copy(preset = p.copy(filters = p.filters.mapIndexed { j, g -> if (j == i) g.copy(enabled = on) else g }))) })
                        Text("${i + 1}. ${f.type.name.lowercase().replace('_', ' ')}  %.0f Hz  %+.1f dB  Q %.2f".format(Locale.ROOT, f.frequency, f.gainDb, f.q),
                            style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            var menu by remember { mutableStateOf(false) }
            Text("Output rate")
            Box {
                OutlinedButton(onClick = { menu = true }) { Text(rateLabel(s.outputRate)) }
                DropdownMenu(menu, { menu = false }) {
                    OUTPUT_RATES.forEach { r -> DropdownMenuItem(text = { Text(rateLabel(r)) }, onClick = { menu = false; set(s.copy(outputRate = r)) }) }
                }
            }
            Checkbox(s.dither, { set(s.copy(dither = it)) }); Text("Dither")
            Checkbox(s.ditherKind == com.fidelis.dsp.DitherKind.SHAPED, { set(s.copy(ditherKind = if (it) com.fidelis.dsp.DitherKind.SHAPED else com.fidelis.dsp.DitherKind.TPDF)) }); Text("noise-shaped")
            Checkbox(s.limiter, { set(s.copy(limiter = it)) }); Text("True-peak limiter (-1 dBTP)")
        }
        player?.let { p ->
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                var bm by remember { mutableStateOf(false) }
                var buffer by remember { mutableStateOf(p.bufferMs) }
                Text("Device buffer")
                Box {
                    OutlinedButton(onClick = { bm = true }) { Text(if (buffer == 0) "driver default" else "$buffer ms") }
                    DropdownMenu(bm, { bm = false }) { listOf(0, 3, 5, 10, 20, 50).forEach { ms -> DropdownMenuItem(text = { Text(if (ms == 0) "driver default" else "$ms ms") }, onClick = { bm = false; buffer = ms; p.bufferMs = ms }) } }
                }
                var prof by remember { mutableStateOf(p.bufferProfile) }
                var pm by remember { mutableStateOf(false) }
                Box {
                    OutlinedButton(onClick = { pm = true }) { Text(prof.label) }
                    DropdownMenu(pm, { pm = false }) { com.fidelis.audio.api.pipeline.BufferProfile.entries.forEach { b -> DropdownMenuItem(text = { Text(b.label) }, onClick = { pm = false; prof = b; p.bufferProfile = b; buffer = p.bufferMs }) } }
                }
                var adaptive by remember { mutableStateOf(p.adaptiveQuality) }
                Checkbox(adaptive, { adaptive = it; p.adaptiveQuality = it }); Text("Lower DSP quality if needed (disclosed)")
                var shared by remember { mutableStateOf(p.sharedFallback) }
                Checkbox(shared, { shared = it; p.sharedFallback = it })
                Text("Use WASAPI shared mode when the device refuses exclusive mode (Windows mixes and converts: reported as processed)")
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            var qm by remember { mutableStateOf(false) }
            Text("Resampling quality")
            Box {
                OutlinedButton(onClick = { qm = true }) { Text("${s.quality.label} (${s.quality.stopbandDb.toInt()} dB)") }
                DropdownMenu(qm, { qm = false }) { com.fidelis.dsp.ResampleQuality.entries.forEach { q -> DropdownMenuItem(text = { Text(q.label) }, onClick = { qm = false; set(s.copy(quality = q)) }) } }
            }
            var nm by remember { mutableStateOf(false) }
            Text("Normalise")
            Box {
                OutlinedButton(onClick = { nm = true }) { Text(s.normalize.label) }
                DropdownMenu(nm, { nm = false }) { com.fidelis.dsp.NormalizeMode.entries.forEach { m -> DropdownMenuItem(text = { Text(m.label) }, onClick = { nm = false; set(s.copy(normalize = m)) }) } }
            }
            var cm by remember { mutableStateOf(false) }
            Text("Channels")
            Box {
                OutlinedButton(onClick = { cm = true }) { Text(s.channelMap.label) }
                DropdownMenu(cm, { cm = false }) { com.fidelis.dsp.ChannelMap.entries.forEach { c -> DropdownMenuItem(text = { Text(c.label) }, onClick = { cm = false; set(s.copy(channelMap = c, enabled = s.enabled || c != com.fidelis.dsp.ChannelMap.NONE)) }) } }
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            androidx.compose.material3.Switch(UiSettings.advanced, { UiSettings.showAdvanced(it) })
            Text("Show technical details (signal path, checks, reports)")
            androidx.compose.foundation.layout.Spacer(Modifier.width(16.dp))
            androidx.compose.material3.Switch(Fx.black, { UiSettings.useBlack(it) })
            Text("Pure black (AMOLED)")
        }
        // Updates
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            val u = app.updates
            val us by u.state.collectAsState()
            var auto by remember { mutableStateOf(u.autoCheck) }
            Checkbox(auto, { auto = it; u.autoCheck = it }); Text("Check for updates daily")
            var pre by remember { mutableStateOf(u.testBuilds) }
            Checkbox(pre, { pre = it; u.testBuilds = it }); Text("Include test versions")
            OutlinedButton(onClick = { u.check() }) { Text("Check now") }
            Text(when (val s = us) {
                is com.fidelis.desktop.DesktopUpdate.Checking -> "Checking…"
                is com.fidelis.desktop.DesktopUpdate.UpToDate -> "Up to date (${s.version})"
                is com.fidelis.desktop.DesktopUpdate.Available -> "${s.release.version} available"
                is com.fidelis.desktop.DesktopUpdate.Downloading -> "Downloading ${s.percent}%"
                is com.fidelis.desktop.DesktopUpdate.Failed -> s.message
                else -> "Version ${u.currentVersion}"
            }, color = Fx.TextDim, style = MaterialTheme.typography.bodySmall)
        }
        // The playback report: every transformation and check, with what each proves.
        var reportNote by remember { mutableStateOf<String?>(null) }
        if (UiSettings.advanced) Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            fun copy(json: Boolean) {
                val r = app.player?.playbackReport(json)
                if (r == null) { reportNote = "Nothing is playing."; return }
                java.awt.Toolkit.getDefaultToolkit().systemClipboard.setContents(java.awt.datatransfer.StringSelection(r), null)
                reportNote = (r.lineSequence().firstOrNull { it.startsWith("Assessment:") } ?: "Report") + " · copied"
            }
            OutlinedButton(onClick = { copy(false) }) { Text("Copy playback report") }
            TextButton(onClick = { copy(true) }) { Text("as JSON") }
            OutlinedButton(onClick = {
                inspectText = "Decoding the whole file and measuring…"
                Thread {
                    inspectText = runCatching { app.player?.inspectCurrent()?.toText() ?: "Inspection covers FLAC files; nothing FLAC is playing." }
                        .getOrElse { "Inspection failed: ${it.message}" }
                }.apply { isDaemon = true }.start()
            }) { Text("Inspect this file") }
            OutlinedButton(onClick = {
                reportNote = "Probing the device's formats…"
                Thread {
                    reportNote = runCatching {
                        val y = app.player?.certificationYaml() ?: return@runCatching "No output device."
                        java.awt.Toolkit.getDefaultToolkit().systemClipboard.setContents(java.awt.datatransfer.StringSelection(y), null)
                        "Device profile copied (formats probed; those you played are marked verified)."
                    }.getOrElse { "Could not probe: ${it.message}" }
                }.apply { isDaemon = true }.start()
            }) { Text("Certify this output device") }
        }
        reportNote?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
        inspectText?.let { SelectionContainer { Text(it, style = MaterialTheme.typography.bodySmall) } }
    }
}

/** The audiophile signal path: one line per stage, colored by what was checked. */
@Composable
fun SignalPathView(stages: List<SignalStage>) {
    if (stages.isEmpty()) return
    Column(Modifier.fillMaxWidth().padding(top = 6.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        stages.forEach { st ->
            Row {
                Text(st.name, Modifier.width(110.dp), fontWeight = FontWeight.SemiBold, style = MaterialTheme.typography.bodySmall,
                    color = when (st.ok) { true -> Color(0xFF4CAF50); false -> MaterialTheme.colorScheme.error; null -> Color.Gray })
                Text(st.detail, style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}
