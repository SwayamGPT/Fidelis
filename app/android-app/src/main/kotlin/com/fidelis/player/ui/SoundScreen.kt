@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package com.fidelis.player.ui

import androidx.compose.foundation.layout.height

import androidx.compose.foundation.layout.Spacer

import com.fidelis.player.ui.theme.fxCard

import com.fidelis.player.ui.theme.Fx

import android.content.ClipData
import android.content.ClipboardManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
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
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.fidelis.dsp.EqPreset
import com.fidelis.playback.SignalStage
import com.fidelis.player.audio.usb.DirectUsbPrefs
import com.fidelis.player.audio.usb.UsbDirect
import com.fidelis.player.service.PlayerService
import com.fidelis.player.service.PlayerUiState
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private val RATES = listOf<Int?>(null, 44_100, 48_000, 88_200, 96_000, 176_400, 192_000)
private fun rateLabel(r: Int?) = r?.let { if (it % 1000 == 0) "${it / 1000} kHz" else "%.1f kHz".format(Locale.ROOT, it / 1000.0) } ?: "Source rate"

/** EQ / resampler for the current output (per USB DAC). Off = the bit-perfect path. */
@Composable
fun SoundScreen(svc: PlayerService, ui: PlayerUiState, onBack: () -> Unit) {
    val ctx = LocalContext.current
    var presets by remember { mutableStateOf(svc.dspStore.profiles().presets) }
    var note by remember { mutableStateOf<String?>(null) }
    val s = ui.dsp
    val import = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        val text = runCatching { ctx.contentResolver.openInputStream(uri)!!.use { it.readBytes().toString(Charsets.UTF_8) } }.getOrElse { note = "Could not read the file: ${it.message}"; return@rememberLauncherForActivityResult }
        val name = (uri.lastPathSegment?.substringAfterLast('/')?.substringBeforeLast('.') ?: "Imported").removeSuffix(" ParametricEQ")
        val (p, problems) = EqPreset.parseAutoEq(name, text)
        if (p.filters.isEmpty()) { note = "No filters found" + problems.joinToString("; ", ": "); return@rememberLauncherForActivityResult }
        svc.dspStore.savePreset(p); presets = svc.dspStore.profiles().presets
        svc.setDsp(s.copy(enabled = true, preset = p))
        note = "Imported ${p.filters.size} filters" + if (problems.isNotEmpty()) " (${problems.size} line(s) not understood)" else ""
    }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = Fx.t.spacing.page.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        PageHeader("Sound", onBack, subtitle = ui.dspDevice)
        SoundCard {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Switch(s.enabled, { svc.setDsp(s.copy(enabled = it)) })
            Text(if (s.active) "DSP on: processed audio, not bit-perfect" else "DSP off: bit-perfect path",
                color = if (s.active) Fx.c.warning else Fx.c.success)
        }
        Text("Kept per output. 64-bit float processing; output is float32 through Android's mixer, which is why DSP turns bit-perfect mode off.",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        androidx.compose.foundation.layout.FlowRow(verticalArrangement = Arrangement.spacedBy(4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            var menu by remember { mutableStateOf(false) }
            Box {
                OutlinedButton(onClick = { menu = true }) { Text(s.preset?.name ?: "No EQ preset") }
                DropdownMenu(menu, { menu = false }) {
                    DropdownMenuItem(text = { Text("No EQ") }, onClick = { menu = false; svc.setDsp(s.copy(preset = null)) })
                    presets.forEach { p -> DropdownMenuItem(text = { Text(p.name) }, onClick = { menu = false; svc.setDsp(s.copy(preset = p)) }) }
                }
            }
            TextButton(onClick = { import.launch(arrayOf("text/plain", "*/*")) }) { Text("Import AutoEQ") }
        }
        note?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
        s.preset?.let { p ->
            val boost = p.maxBoostDb()
            Text("Preamp %+.1f dB".format(Locale.ROOT, p.preampDb))
            Slider(p.preampDb.toFloat(), { v -> svc.setDsp(s.copy(preset = p.copy(preampDb = Math.round(v * 2) / 2.0))) }, valueRange = -24f..0f)
            if (boost > 0 && p.preampDb > -boost) Text("Filters boost up to %.1f dB: use %.1f dB or lower to avoid clipping.".format(Locale.ROOT, boost, -boost),
                color = Fx.c.warning, style = MaterialTheme.typography.bodySmall)
            Column(Modifier.fillMaxWidth()) {
                p.filters.forEachIndexed { i, f ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(f.enabled, { on -> svc.setDsp(s.copy(preset = p.copy(filters = p.filters.mapIndexed { j, g -> if (j == i) g.copy(enabled = on) else g }))) })
                        Text("${f.type.name.lowercase().replace('_', ' ')} %.0f Hz %+.1f dB Q %.2f".format(Locale.ROOT, f.frequency, f.gainDb, f.q),
                            style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            var menu by remember { mutableStateOf(false) }
            Text("Output rate")
            Box {
                OutlinedButton(onClick = { menu = true }) { Text(rateLabel(s.outputRate)) }
                DropdownMenu(menu, { menu = false }) {
                    RATES.forEach { r -> DropdownMenuItem(text = { Text(rateLabel(r)) }, onClick = { menu = false; svc.setDsp(s.copy(outputRate = r)) }) }
                }
            }
        }
        }
        SoundCard { DspStagesSection(svc, s) }
        SoundCard { ExclusiveSection(svc) }
        SoundCard { DirectUsbSection(svc, ui) }
        Spacer(Modifier.height(16.dp))
    }
}

/** A themed card grouping one section of the Sound page. */
@Composable
private fun SoundCard(content: @Composable androidx.compose.foundation.layout.ColumnScope.() -> Unit) {
    Column(Modifier.fillMaxWidth().fxCard(Fx.shape(18)).padding(Fx.t.spacing.card.dp), verticalArrangement = Arrangement.spacedBy(10.dp), content = content)
}

/** The playback report: every transformation and check of what is playing, with its scope. */
@Composable
fun PlaybackReportSection(svc: PlayerService) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var note by remember { mutableStateOf<String?>(null) }
    fun copy(json: Boolean) = scope.launch {
        val r = withContext(Dispatchers.IO) { svc.playbackReport(json) }
        if (r == null) { note = "Nothing is playing."; return@launch }
        ctx.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("Fidelis playback report", r))
        note = (r.lineSequence().firstOrNull { it.startsWith("Assessment:") } ?: "Playback report") + " · copied"
    }
    Text("Playback report", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
    Text("What happens to the audio now playing, from the file to the output, and what each check proves.",
        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    androidx.compose.foundation.layout.FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        OutlinedButton(onClick = { copy(false) }) { Text("Copy playback report") }
        TextButton(onClick = { copy(true) }) { Text("as JSON") }
    }
    note?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
}

/**
 * Direct USB (experimental, P0–P2): the USB DAC report and the usbfs probe. Nothing here streams
 * music yet; the probe plays about 16 ms of silence and hands the DAC back to Android.
 */
@Composable
private fun DirectUsbSection(svc: PlayerService, ui: PlayerUiState) {
    val advanced by svc.advanced.collectAsState()
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val usb = remember { UsbDirect(ctx.applicationContext) }
    val d = ui.direct
    var busy by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf<String?>(null) }
    var redact by remember { mutableStateOf(true) }
    fun copy(text: String) {
        ctx.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("Fidelis USB DAC report", text))
    }
    fun run(probe: Boolean, block: suspend () -> String) {
        if (busy) return
        if (svc.directHolding) {
            // The report can be built from the live session; the probe would take the DAC away from playback.
            if (!probe) { svc.directReport(redact)?.let { result = it; copy(it) }; return }
            result = "The probe needs the DAC to itself: pause and wait 15 s (Fidelis hands it back), or turn Direct USB off, first."; return
        }
        busy = true
        scope.launch {
            val text = runCatching { withContext(Dispatchers.IO) { block() } }.getOrElse { "Failed: ${it.javaClass.simpleName}: ${it.message}" }
            result = text; copy(text); busy = false
        }
    }
    Text("Direct USB (experimental)", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
    Text("Fidelis drives the DAC itself, bypassing Android's mixer, so the DAC gets the file's exact rate and samples. " +
        "While it does, Android's volume does not apply: the volume keys move the DAC's own volume, which starts low. " +
        "Other apps' sound goes to the phone speaker until Fidelis hands the DAC back (15 s after pausing).",
        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Switch(d.enabled, { on ->
            if (!on) { svc.setDirectEnabled(false); return@Switch }
            if (busy) return@Switch
            busy = true
            scope.launch {
                val why = withContext(Dispatchers.IO) { runCatching { usb.prepare() }.getOrElse { it.message } }
                busy = false
                if (why == null) { svc.setDirectEnabled(true); result = null } else result = why
            }
        }, enabled = !busy)
        Text(when {
            !d.enabled -> "Off: Android's audio path"
            d.held -> "On: Fidelis is driving ${d.device ?: "the DAC"}"
            else -> "On: used when a track starts"
        }, color = if (d.enabled) Fx.c.success else MaterialTheme.colorScheme.onSurface)
    }
    if (d.enabled) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            var menu by remember { mutableStateOf(false) }
            Text("Buffer")
            Box {
                OutlinedButton(onClick = { menu = true }) { Text("${d.bufferMs} ms") }
                DropdownMenu(menu, { menu = false }) {
                    DirectUsbPrefs.BUFFERS.forEach { ms -> DropdownMenuItem(text = { Text("$ms ms" + if (ms == 200) " (default)" else "") }, onClick = { menu = false; svc.setDirectBuffer(ms) }) }
                }
            }
        }
        if (d.held && d.volumeDb != null) {
            Text((if (d.softwareVolume) "Software volume (DSP active): %.0f dB" else "DAC hardware volume: %.0f dB").format(Locale.ROOT, d.volumeDb),
                style = MaterialTheme.typography.bodyMedium, color = if (d.softwareVolume) Fx.c.warning else MaterialTheme.colorScheme.onSurface)
            var v by remember(d.volumeDb) { mutableStateOf(d.volumeDb.toFloat()) }
            Slider(v, { v = it }, valueRange = d.floorDb.toFloat()..d.ceilingDb.toFloat(), onValueChangeFinished = { svc.setDirectVolume(v.toDouble()) })
            Text(if (d.softwareVolume) "This DAC has no volume Fidelis can control, so Fidelis scales the samples (with dither). Below 0 dB this is not bit-perfect."
                else "The DAC's own attenuation (read back from the DAC). Samples are not touched.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        } else {
            Text("Starting DAC volume (first use): %.0f dB".format(Locale.ROOT, d.initialDb), style = MaterialTheme.typography.bodyMedium)
            var v by remember(d.initialDb) { mutableStateOf(d.initialDb) }
            Slider(v, { v = it }, valueRange = -60f..0f, onValueChangeFinished = { svc.setDirectInitialDb(Math.round(v).toFloat()) })
        }
        // DoP: descriptors never say whether a DAC decodes it; sending it to one that does not is loud noise.
        var dop by remember(d.device) { mutableStateOf(svc.directDopEnabled()) }
        dop?.let { on ->
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Switch(on, { svc.setDirectDop(it); dop = it })
                Column {
                    Text("This DAC decodes DoP", style = MaterialTheme.typography.bodyMedium)
                    Text("Only if its manual says so. Otherwise DSD is converted to PCM (shown as processed).",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
        if (advanced) d.stats?.let { st ->
            Text("Stream: ${st.stateName} · ${st.urbsCompleted} URBs · ${st.underruns} underruns · ${st.urbErrors + st.packetErrors} errors · " +
                "${st.recoveries} recoveries · buffer ${st.ringFrames * 1000 / maxOf(1, ui.plan?.trackFormat?.sampleRate ?: 1)} ms · ${st.priorityName} · ${st.feedbackName}" +
                (if (st.feedbackLost) " · FEEDBACK LOST" else ""),
                style = MaterialTheme.typography.bodySmall)
        }
        d.note?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
        d.lastFailure?.let { Text("Last direct USB failure: $it (played through the mixer instead)", style = MaterialTheme.typography.bodySmall, color = Fx.c.warning) }
    }
    if (advanced) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Checkbox(redact, { redact = it })
            Text("Hide serial number and USB path", style = MaterialTheme.typography.bodySmall)
        }
        androidx.compose.foundation.layout.FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            OutlinedButton(onClick = { run(false) { usb.report(redact) } }, enabled = !busy) { Text("Copy USB DAC report") }
            OutlinedButton(onClick = { run(true) { usb.probe(redact) } }, enabled = !busy) { Text("Test direct USB") }
        }
    }
    if (busy) Text("Working… (Android may ask for USB permission)", style = MaterialTheme.typography.bodySmall)
    result?.let {
        val head = it.lineSequence().firstOrNull { l -> l.startsWith("Direct USB probe:") } ?: it.lineSequence().first()
        Text(if (it.startsWith("Fidelis USB DAC report")) "$head · copied to the clipboard" else head, style = MaterialTheme.typography.bodySmall,
            color = if ("FAILED" in head) Fx.c.warning else if ("PASSED" in head) Fx.c.success else MaterialTheme.colorScheme.onSurface)
    }
}

/** Source → decoder → DSP/packing → output → evidence, colored by what was actually checked. */
@Composable
fun SignalPathView(stages: List<SignalStage>) {
    Column(Modifier.padding(top = 6.dp)) {
        stages.forEach { st ->
            Row {
                Text(st.name, Modifier.width(96.dp), fontWeight = FontWeight.SemiBold, style = MaterialTheme.typography.bodySmall,
                    color = when (st.ok) { true -> Fx.c.success; false -> MaterialTheme.colorScheme.error; null -> MaterialTheme.colorScheme.onSurfaceVariant })
                Text(st.detail, style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}

/** AAudio exclusive: Android's mixer is bypassed on any route that grants it (phones and DAPs). */
@Composable
private fun ExclusiveSection(svc: PlayerService) {
    var on by remember { mutableStateOf(svc.exclusiveEnabled) }
    Text("Exclusive output (AAudio)", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
    Text("Asks Android for an exclusive stream at each track's own rate and format, on the phone's or player's own output. " +
        "Fidelis checks what Android actually granted and falls back to the normal mixer otherwise. Exclusive access does not prove " +
        "the device's own processing is off, so this is never called bit-perfect beyond the stream.",
        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Switch(on, { svc.exclusiveEnabled = it; on = it })
        Text(if (on) "On" else "Off")
    }
    svc.exclusiveNote?.let { Text("Last result: $it", style = MaterialTheme.typography.bodySmall, color = Fx.c.warning) }
}

/** Resampling quality and the optional processing stages (each marks the output as processed). */
@Composable
private fun DspStagesSection(svc: PlayerService, s: com.fidelis.dsp.DspSettings) {
    Text("Processing stages", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
    Text("Used only when switched on (or when an output cannot take a file's rate). Each one is listed in the playback report.",
        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    @Composable fun <T> choice(label: String, current: T, options: List<T>, name: (T) -> String, set: (T) -> Unit) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            var menu by remember { mutableStateOf(false) }
            Text(label)
            Box {
                OutlinedButton(onClick = { menu = true }) { Text(name(current)) }
                DropdownMenu(menu, { menu = false }) { options.forEach { o -> DropdownMenuItem(text = { Text(name(o)) }, onClick = { menu = false; set(o) }) } }
            }
        }
    }
    choice("Resampling quality", s.quality, com.fidelis.dsp.ResampleQuality.entries.toList(), { "${it.label} (${it.stopbandDb.toInt()} dB)" }) { svc.setDsp(s.copy(quality = it)) }
    choice("Channels", s.channelMap, com.fidelis.dsp.ChannelMap.entries.toList(), { it.label }) { svc.setDsp(s.copy(channelMap = it, enabled = s.enabled || it != com.fidelis.dsp.ChannelMap.NONE)) }
    choice("Bass mono below", s.bassMonoHz, listOf(null, 80.0, 120.0, 200.0), { it?.let { hz -> "${hz.toInt()} Hz" } ?: "off" }) { svc.setDsp(s.copy(bassMonoHz = it, enabled = s.enabled || it != null)) }
    choice("Dither", s.ditherKind, com.fidelis.dsp.DitherKind.entries.toList(), { it.label }) { svc.setDsp(s.copy(ditherKind = it)) }
    choice("True-peak limiter (-1 dBTP)", s.limiter, listOf(false, true), { if (it) "on" else "off" }) { svc.setDsp(s.copy(limiter = it)) }
    val ui by svc.ui.collectAsState()
    choice("Loudness normalisation", s.normalize, com.fidelis.dsp.NormalizeMode.entries.toList(), { it.label }) { svc.setDsp(s.copy(normalize = it)) }
    if (s.normalize != com.fidelis.dsp.NormalizeMode.OFF && !s.active)
        Text("Normalisation applies only while processing is on; bit-perfect playback is never changed.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    choice("Speed (tempo and pitch)", s.speed, listOf(0.9, 0.95, 1.0, 1.05, 1.1), { if (it == 1.0) "normal" else "×$it" }) { svc.setDsp(s.copy(speed = it, enabled = s.enabled || it != 1.0)) }
}

/** "Certify this device": the guided run's progress and the profile draft to send. */
@Composable
fun CertifySection(svc: PlayerService) {
    var open by remember { mutableStateOf(false) }
    var yaml by remember { mutableStateOf<String?>(null) }
    val clipboard = androidx.compose.ui.platform.LocalClipboardManager.current
    TextButton(onClick = { open = !open; yaml = svc.certificationYaml() }) { Text(if (open) "Hide certification" else "Certify this device") }
    if (!open) return
    val done = svc.certification.entries().associateBy { it.capability }
    Text("Play through Direct USB to gather evidence. Descriptors only make a capability \"supported\"; playing it makes it \"verified\".",
        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    for ((cap, step) in com.fidelis.audio.api.pipeline.HardwareProfile.GUIDE) {
        val e = done[cap]
        val mark = when (e?.state) { com.fidelis.audio.api.pipeline.EvidenceState.VERIFIED -> "✓"; com.fidelis.audio.api.pipeline.EvidenceState.FAILED -> "✗"; else -> "○" }
        Text("$mark $step", style = MaterialTheme.typography.bodySmall)
    }
    Text("Verified playing time: ${svc.certification.verifiedMinutes} min", style = MaterialTheme.typography.labelSmall)
    val y = yaml
    if (y == null) Text("Attach the DAC (and turn Direct USB on) to make a profile.", style = MaterialTheme.typography.bodySmall)
    else Row {
        TextButton(onClick = { yaml = svc.certificationYaml(); clipboard.setText(androidx.compose.ui.text.AnnotatedString(yaml ?: y)) }) { Text("Copy profile (YAML)") }
    }
}
