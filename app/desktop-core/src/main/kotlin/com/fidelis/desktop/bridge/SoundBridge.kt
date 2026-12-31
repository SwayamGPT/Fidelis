package com.fidelis.desktop.bridge

import com.fidelis.dsp.ChannelMap
import com.fidelis.dsp.DitherKind
import com.fidelis.dsp.DspSettings
import com.fidelis.dsp.DspStore
import com.fidelis.dsp.EqPreset
import com.fidelis.dsp.GraphicEq
import com.fidelis.dsp.NormalizeMode
import com.fidelis.dsp.ResampleQuality
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File

/** Sound (processing) for the output device in use, with what the old page computed from the settings. */
data class SoundView(
    val device: String?,
    /** False without an output device (settings are kept per device). */
    val canChange: Boolean,
    val settings: DspSettings,
    /** Processing is on: the output is not bit-perfect. */
    val active: Boolean,
    /** The 10 band gains when the graphic EQ is the preset, else null. */
    val graphicGains: List<Double>?,
    /** An imported (AutoEQ) preset is in use. */
    val imported: Boolean,
    /** The largest boost of the preset's filters (dB): the preamp should cut at least this much. */
    val maxBoostDb: Double,
    /** Saved presets (imported AutoEQ files), by name. */
    val presets: List<String>,
)

data class Choice(val name: String, val label: String)
data class GraphicPreset(val name: String, val gains: List<Double>)

/** The fixed choices of the Sound page (from the Kotlin enums and tables, never copied into the front end). */
data class SoundOptions(
    val outputRates: List<Int?>,
    val qualities: List<Choice>,
    val normalize: List<Choice>,
    val channelMaps: List<Choice>,
    val ditherKinds: List<Choice>,
    val bands: List<Double>,
    val maxBandDb: Double,
    val graphicPresets: List<GraphicPreset>,
)

class SoundBridge(private val store: DspStore, private val current: () -> DspSettings, private val apply: (DspSettings) -> Unit) {
    companion object {
        val OUTPUT_RATES = listOf<Int?>(null, 44_100, 48_000, 88_200, 96_000, 176_400, 192_000)
        val options = SoundOptions(
            OUTPUT_RATES,
            ResampleQuality.entries.map { Choice(it.name, "${it.label} (${it.stopbandDb.toInt()} dB)") },
            NormalizeMode.entries.map { Choice(it.name, it.label) },
            ChannelMap.entries.map { Choice(it.name, it.label) },
            DitherKind.entries.map { Choice(it.name, it.label) },
            GraphicEq.BANDS, GraphicEq.MAX_DB,
            GraphicEq.PRESETS.map { (n, g) -> GraphicPreset(n, g) },
        )

        fun view(s: DspSettings, device: String?, canChange: Boolean, presets: List<EqPreset>): SoundView {
            val g = GraphicEq.gainsOf(s.preset)
            return SoundView(device, canChange, s, s.active, g, s.preset != null && g == null, s.preset?.maxBoostDb() ?: 0.0, presets.map { it.name })
        }
    }

    /**
     * Changes what [p] names; the rest stays. A key with JSON null clears it (outputRate, preset).
     * preset: a saved preset's name; filter: {index, on}; preampDb: −24…0 in 0.5 dB steps.
     */
    fun set(p: JsonObject) {
        var s = current()
        fun bool(k: String) = p[k]?.jsonPrimitive?.booleanOrNull
        bool("enabled")?.let { s = s.copy(enabled = it) }
        bool("dither")?.let { s = s.copy(dither = it) }
        bool("limiter")?.let { s = s.copy(limiter = it) }
        if ("outputRate" in p) s = s.copy(outputRate = (p["outputRate"] as? JsonNull)?.let { null } ?: p["outputRate"]!!.jsonPrimitive.intOrNull
            ?.also { require(it in OUTPUT_RATES) { "not an output rate: $it" } })
        p["quality"]?.jsonPrimitive?.content?.let { s = s.copy(quality = ResampleQuality.valueOf(it)) }
        p["normalize"]?.jsonPrimitive?.content?.let { s = s.copy(normalize = NormalizeMode.valueOf(it)) }
        p["ditherKind"]?.jsonPrimitive?.content?.let { s = s.copy(ditherKind = DitherKind.valueOf(it)) }
        p["channelMap"]?.jsonPrimitive?.content?.let { c -> ChannelMap.valueOf(c).let { m -> s = s.copy(channelMap = m, enabled = s.enabled || m != ChannelMap.NONE) } }
        if ("preset" in p) s = s.copy(preset = if (p["preset"] is JsonNull) null
            else p["preset"]!!.jsonPrimitive.content.let { n -> store.profiles().presets.firstOrNull { it.name == n } ?: error("no preset $n") })
        p["preampDb"]?.jsonPrimitive?.doubleOrNull?.let { v -> s.preset?.let { pr -> s = s.copy(preset = pr.copy(preampDb = (Math.round(v.coerceIn(-24.0, 0.0) * 2) / 2.0))) } }
        p["filter"]?.jsonObject?.let { f ->
            val i = f["index"]!!.jsonPrimitive.intOrNull ?: error("missing \"index\"")
            val on = f["on"]!!.jsonPrimitive.booleanOrNull ?: error("missing \"on\"")
            val pr = s.preset ?: error("no preset")
            s = s.copy(preset = pr.copy(filters = pr.filters.mapIndexed { j, g -> if (j == i) g.copy(enabled = on) else g }))
        }
        apply(s)
    }

    /** The graphic EQ: [gains] per band, switched [on] or off (off removes only the graphic EQ). */
    fun graphic(gains: List<Double>, on: Boolean) = apply(GraphicEq.apply(current(), gains, on))

    /** Imports an AutoEQ / Equalizer APO ParametricEQ.txt, saves it and turns it on; returns what happened. */
    fun importAutoEq(path: String): String {
        val f = File(path)
        val name = f.nameWithoutExtension.removeSuffix(" ParametricEQ").ifBlank { "Imported" }
        val (p, problems) = runCatching { EqPreset.parseAutoEq(name, f.readText()) }.getOrElse { return "Could not read ${f.name}: ${it.message}" }
        if (p.filters.isEmpty()) return "No filters found in ${f.name}" + problems.joinToString("; ", ": ")
        store.savePreset(p)
        apply(current().copy(enabled = true, preset = p))
        return "Imported ${p.filters.size} filters from ${f.name}" + if (problems.isNotEmpty()) " (${problems.size} line(s) not understood: ${problems.first()})" else ""
    }

    fun deletePreset(name: String) {
        store.deletePreset(name)
        if (current().preset?.name == name) apply(current().copy(preset = null))
    }

    /** Gains from a JSON array. */
    fun gains(p: JsonObject) = p["gains"]?.jsonArray?.map { it.jsonPrimitive.doubleOrNull ?: error("a gain is not a number") } ?: error("missing \"gains\"")
}
