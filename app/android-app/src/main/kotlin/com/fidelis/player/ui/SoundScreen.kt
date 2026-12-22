package com.fidelis.player.ui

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
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = onBack) { Text("‹ Back") }
            Text("Sound · ${ui.dspDevice}", style = MaterialTheme.typography.titleMedium)
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Switch(s.enabled, { svc.setDsp(s.copy(enabled = it)) })
            Text(if (s.active) "DSP on: processed audio, not bit-perfect" else "DSP off: bit-perfect path",
                color = if (s.active) Color(0xFFFFB300) else Color(0xFF4CAF50))
        }
        Text("Kept per output. 64-bit float processing; output is float32 through Android's mixer, which is why DSP turns bit-perfect mode off.",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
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
                color = Color(0xFFFFB300), style = MaterialTheme.typography.bodySmall)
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
        DirectUsbSection()
    }
}

/**
 * Direct USB (experimental, P0–P2): the USB DAC report and the usbfs probe. Nothing here streams
 * music yet; the probe plays about 16 ms of silence and hands the DAC back to Android.
 */
@Composable
private fun DirectUsbSection() {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val usb = remember { UsbDirect(ctx.applicationContext) }
    var busy by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf<String?>(null) }
    var redact by remember { mutableStateOf(true) }
    fun copy(text: String) {
        ctx.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("Fidelis USB DAC report", text))
    }
    fun run(block: suspend () -> String) {
        if (busy) return
        busy = true
        scope.launch {
            val text = runCatching { withContext(Dispatchers.IO) { block() } }.getOrElse { "Failed: ${it.javaClass.simpleName}: ${it.message}" }
            result = text; copy(text); busy = false
        }
    }
    Text("Direct USB (experimental)", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
    Text("Checks whether Fidelis can drive your DAC itself, bypassing Android's mixer. The probe briefly takes the DAC from Android, " +
        "sends a few milliseconds of silence and gives it back. It does not play music yet.",
        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    Row(verticalAlignment = Alignment.CenterVertically) {
        Checkbox(redact, { redact = it })
        Text("Hide serial number and USB path", style = MaterialTheme.typography.bodySmall)
    }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedButton(onClick = { run { usb.report(redact) } }, enabled = !busy) { Text("Copy USB DAC report") }
        OutlinedButton(onClick = { run { usb.probe(redact) } }, enabled = !busy) { Text("Test direct USB") }
    }
    if (busy) Text("Working… (Android may ask for USB permission)", style = MaterialTheme.typography.bodySmall)
    result?.let {
        val head = it.lineSequence().firstOrNull { l -> l.startsWith("Direct USB probe:") } ?: it.lineSequence().first()
        Text("$head · copied to the clipboard", style = MaterialTheme.typography.bodySmall,
            color = if ("FAILED" in head) Color(0xFFFFB300) else if ("PASSED" in head) Color(0xFF4CAF50) else MaterialTheme.colorScheme.onSurface)
    }
}

/** Source → decoder → DSP/packing → output → evidence, colored by what was actually checked. */
@Composable
fun SignalPathView(stages: List<SignalStage>) {
    Column(Modifier.padding(top = 6.dp)) {
        stages.forEach { st ->
            Row {
                Text(st.name, Modifier.width(96.dp), fontWeight = FontWeight.SemiBold, style = MaterialTheme.typography.bodySmall,
                    color = when (st.ok) { true -> Color(0xFF4CAF50); false -> MaterialTheme.colorScheme.error; null -> MaterialTheme.colorScheme.onSurfaceVariant })
                Text(st.detail, style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}
