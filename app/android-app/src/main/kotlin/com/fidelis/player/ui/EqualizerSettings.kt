package com.fidelis.player.ui

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.fidelis.dsp.DspSettings
import com.fidelis.dsp.GraphicEq
import java.util.Locale
import com.fidelis.player.ui.theme.Fx

/**
 * Settings → Equaliser: a 10-band graphic EQ with presets. Changes apply when a slider is let go
 * (not on every pixel of a drag). An EQ processes the audio, so the output is not bit-perfect while
 * it is on; the switch says so and the playback report lists it.
 */
@Composable
fun EqualizerSettings(settings: DspSettings, apply: (DspSettings) -> Unit) {
    val saved = GraphicEq.gainsOf(settings.preset)
    val imported = settings.preset != null && saved == null
    val on = settings.enabled && saved != null
    var gains by remember(saved) { mutableStateOf(saved ?: List(GraphicEq.BANDS.size) { 0.0 }) }
    fun commit(g: List<Double>, enable: Boolean = true) { gains = g; apply(GraphicEq.apply(settings, g, enable)) }

    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f).padding(end = 12.dp)) {
            Text("Equaliser", style = MaterialTheme.typography.bodyLarge)
            Text(if (on) "On: the audio is processed, so it is not bit-perfect." else "Off: bit-perfect playback.",
                style = MaterialTheme.typography.bodySmall, color = if (on) Fx.c.warning else Fx.c.textSecondary)
        }
        Switch(on, { commit(gains, it) })
    }
    if (imported) Text("An imported preset (${settings.preset?.name}) is active; switching the equaliser on replaces it. Imported presets stay under Sound.",
        style = MaterialTheme.typography.bodySmall, color = Fx.c.textSecondary)

    // Presets
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        GraphicEq.PRESETS.forEach { (name, g) ->
            val chosen = on && gains == g
            PillTabs(listOf(name), if (chosen) name else "", { it }, fill = false) { commit(g) }
        }
    }
    // Bands
    GraphicEq.BANDS.forEachIndexed { i, f ->
        var v by remember(gains) { mutableStateOf(gains[i].toFloat()) }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(if (f >= 1000) "${(f / 1000).toInt()} kHz" else "${f.toInt()} Hz", style = MaterialTheme.typography.labelMedium,
                color = Fx.c.textSecondary, modifier = Modifier.width(56.dp))
            Slider(v, { v = (Math.round(it * 2) / 2f) }, Modifier.weight(1f), valueRange = -12f..12f,
                onValueChangeFinished = { commit(gains.toMutableList().also { it[i] = v.toDouble() }) },
                colors = SliderDefaults.colors(activeTrackColor = MaterialTheme.colorScheme.primary, inactiveTrackColor = Fx.c.divider))
            Text("%+.1f".format(Locale.ROOT, v), style = MaterialTheme.typography.labelMedium, textAlign = TextAlign.End, modifier = Modifier.width(48.dp))
        }
    }
    Row(verticalAlignment = Alignment.CenterVertically) {
        val pre = GraphicEq.preset(gains).preampDb
        Text(if (pre < 0) "Preamp %.1f dB (automatic, prevents clipping)".format(Locale.ROOT, pre) else "Preamp 0 dB",
            style = MaterialTheme.typography.bodySmall, color = Fx.c.textSecondary, modifier = Modifier.weight(1f))
        TextButton(onClick = { commit(List(GraphicEq.BANDS.size) { 0.0 }, on) }) { Text("Reset") }
    }
}
