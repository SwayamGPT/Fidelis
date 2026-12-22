package com.fidelis.dsp

import kotlin.math.ceil

/**
 * A 10-band graphic equaliser built on the parametric EQ: one peaking filter per octave band
 * (31 Hz … 16 kHz, Q 1.41), and a preamp that always cuts enough to prevent clipping.
 * Like every EQ, it processes the audio: the output is no longer bit-perfect (and says so).
 */
object GraphicEq {
    const val NAME = "Graphic EQ"
    val BANDS = listOf(31.0, 62.0, 125.0, 250.0, 500.0, 1000.0, 2000.0, 4000.0, 8000.0, 16000.0)
    const val Q = 1.41
    const val MAX_DB = 12.0

    /** Built-in curves (dB per band). */
    val PRESETS: List<Pair<String, List<Double>>> = listOf(
        "Flat" to List(10) { 0.0 },
        "Bass boost" to listOf(6.0, 5.0, 4.0, 2.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0),
        "Bass cut" to listOf(-6.0, -4.0, -2.0, -1.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0),
        "Treble boost" to listOf(0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 1.0, 3.0, 4.5, 5.0),
        "Vocal" to listOf(-2.0, -2.0, -1.0, 1.0, 3.0, 3.5, 3.0, 1.5, 0.0, -1.0),
        "Warm" to listOf(3.0, 2.5, 2.0, 1.0, 0.0, -0.5, -1.0, -1.5, -2.0, -2.5),
        "Bright" to listOf(-1.0, -1.0, 0.0, 0.0, 0.0, 1.0, 2.0, 3.0, 3.5, 4.0),
        "V-shape" to listOf(5.0, 4.0, 2.0, 0.0, -2.0, -2.0, 0.0, 2.0, 4.0, 5.0),
        "Loudness (low volume)" to listOf(5.0, 4.0, 2.0, 0.0, 0.0, 0.0, 0.0, 1.0, 3.0, 4.0),
    )

    /** The preset for [gains] (dB per band, clamped to ±12 dB), preamp set so nothing clips. */
    fun preset(gains: List<Double>): EqPreset {
        require(gains.size == BANDS.size) { "need ${BANDS.size} band gains" }
        val g = gains.map { it.coerceIn(-MAX_DB, MAX_DB) }
        val filters = BANDS.mapIndexed { i, f -> EqFilter(FilterType.PEAKING, f, g[i], Q, enabled = g[i] != 0.0) }
        val draft = EqPreset(NAME, 0.0, filters)
        val boost = draft.maxBoostDb()
        // Round the cut up to the next 0.5 dB so the peak stays at or below 0 dBFS.
        return draft.copy(preampDb = if (boost <= 0.0) 0.0 else -ceil(boost * 2) / 2)
    }

    /** The band gains if [p] is a graphic EQ preset, else null (an imported AutoEQ preset, for example). */
    fun gainsOf(p: EqPreset?): List<Double>? {
        if (p == null || p.name != NAME || p.filters.size != BANDS.size) return null
        if (p.filters.map { it.frequency } != BANDS) return null
        return p.filters.map { it.gainDb }
    }

    /** Settings with the graphic EQ on ([on]) or off; off removes only this EQ, other processing stays. */
    fun apply(s: DspSettings, gains: List<Double>, on: Boolean): DspSettings =
        if (on) s.copy(enabled = true, preset = preset(gains))
        else if (gainsOf(s.preset) != null) s.copy(preset = null, enabled = s.copy(preset = null).active) else s
}
