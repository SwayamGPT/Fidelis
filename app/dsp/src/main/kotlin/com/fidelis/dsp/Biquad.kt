package com.fidelis.dsp

import kotlinx.serialization.Serializable
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

@Serializable
enum class FilterType { PEAKING, LOW_SHELF, HIGH_SHELF, LOW_PASS, HIGH_PASS }

@Serializable
data class EqFilter(val type: FilterType, val frequency: Double, val gainDb: Double = 0.0, val q: Double = 0.707, val enabled: Boolean = true)

/** Normalised biquad coefficients (a0 = 1), RBJ Audio EQ Cookbook, in double precision. */
data class Coefficients(val b0: Double, val b1: Double, val b2: Double, val a1: Double, val a2: Double) {
    /** |H(e^jw)| in dB at [freq] for [sampleRate]. */
    fun magnitudeDb(freq: Double, sampleRate: Double): Double {
        val w = 2 * PI * freq / sampleRate
        val c1 = cos(w); val s1 = sin(w); val c2 = cos(2 * w); val s2 = sin(2 * w)
        val nr = b0 + b1 * c1 + b2 * c2; val ni = -(b1 * s1 + b2 * s2)
        val dr = 1 + a1 * c1 + a2 * c2; val di = -(a1 * s1 + a2 * s2)
        return 20 * log10(hypot(nr, ni) / hypot(dr, di))
    }

    companion object {
        val IDENTITY = Coefficients(1.0, 0.0, 0.0, 0.0, 0.0)

        fun of(f: EqFilter, sampleRate: Double): Coefficients {
            if (!f.enabled) return IDENTITY
            require(f.frequency > 0 && f.frequency < sampleRate / 2) { "filter at ${f.frequency} Hz is outside 0..${sampleRate / 2} Hz" }
            require(f.q > 0) { "Q must be positive" }
            val a = 10.0.pow(f.gainDb / 40)
            val w0 = 2 * PI * f.frequency / sampleRate
            val cw = cos(w0); val alpha = sin(w0) / (2 * f.q)
            val sa = 2 * sqrt(a) * alpha
            val (b0, b1, b2, a0, a1, a2) = when (f.type) {
                FilterType.PEAKING -> Six(1 + alpha * a, -2 * cw, 1 - alpha * a, 1 + alpha / a, -2 * cw, 1 - alpha / a)
                FilterType.LOW_SHELF -> Six(a * ((a + 1) - (a - 1) * cw + sa), 2 * a * ((a - 1) - (a + 1) * cw), a * ((a + 1) - (a - 1) * cw - sa),
                    (a + 1) + (a - 1) * cw + sa, -2 * ((a - 1) + (a + 1) * cw), (a + 1) + (a - 1) * cw - sa)
                FilterType.HIGH_SHELF -> Six(a * ((a + 1) + (a - 1) * cw + sa), -2 * a * ((a - 1) + (a + 1) * cw), a * ((a + 1) + (a - 1) * cw - sa),
                    (a + 1) - (a - 1) * cw + sa, 2 * ((a - 1) - (a + 1) * cw), (a + 1) - (a - 1) * cw - sa)
                FilterType.LOW_PASS -> Six((1 - cw) / 2, 1 - cw, (1 - cw) / 2, 1 + alpha, -2 * cw, 1 - alpha)
                FilterType.HIGH_PASS -> Six((1 + cw) / 2, -(1 + cw), (1 + cw) / 2, 1 + alpha, -2 * cw, 1 - alpha)
            }
            return Coefficients(b0 / a0, b1 / a0, b2 / a0, a1 / a0, a2 / a0)
        }
    }
}

private data class Six(val a: Double, val b: Double, val c: Double, val d: Double, val e: Double, val f: Double)

/** One biquad per channel, transposed direct form II (good numerical behaviour in double). */
class Biquad(private val c: Coefficients, channels: Int) {
    private val z1 = DoubleArray(channels)
    private val z2 = DoubleArray(channels)

    fun process(ch: Int, x: Double): Double {
        val y = c.b0 * x + z1[ch]
        z1[ch] = c.b1 * x - c.a1 * y + z2[ch]
        z2[ch] = c.b2 * x - c.a2 * y
        return y
    }

    fun reset() { z1.fill(0.0); z2.fill(0.0) }
}
