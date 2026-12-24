package com.fidelis.analysis

import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.sin

/** Deterministic test signals (synthesised drums, clicks, tones and chords). */
class Synth(val rate: Int = 11025, seconds: Double) {
    val buf = DoubleArray((rate * seconds).toInt())
    private val rnd = java.util.Random(7)

    fun click(t: Double, amp: Double = 0.8) = add(t, 0.01) { i -> amp * sin(2 * PI * 1000 * i / rate) }
    fun kick(t: Double, amp: Double = 0.9) = add(t, 0.25) { i -> val s = i.toDouble() / rate; amp * exp(-s * 18) * sin(2 * PI * (50 + 90 * exp(-s * 30)) * s) }
    fun snare(t: Double, amp: Double = 0.5) = add(t, 0.18) { i -> val s = i.toDouble() / rate; amp * exp(-s * 25) * (rnd.nextGaussian() * 0.6 + 0.4 * sin(2 * PI * 190 * s)) }
    fun hat(t: Double, amp: Double = 0.15) { var prev = 0.0; add(t, 0.05) { i -> val n = rnd.nextGaussian(); val hp = n - prev; prev = n; amp * exp(-i.toDouble() / rate * 90) * hp } }
    fun tone(t: Double, dur: Double, hz: Double, amp: Double) = add(t, dur) { i -> val s = i.toDouble() / rate; val env = minOf(1.0, s / 0.02, (dur - s) / 0.05).coerceAtLeast(0.0); amp * env * (sin(2 * PI * hz * s) + 0.3 * sin(4 * PI * hz * s) + 0.15 * sin(6 * PI * hz * s)) }
    fun chord(t: Double, dur: Double, midis: List<Int>, amp: Double = 0.15, cents: Double = 0.0) = midis.forEach { tone(t, dur, hz(it, cents), amp) }
    fun noise(t: Double, dur: Double, amp: Double) = add(t, dur) { amp * rnd.nextGaussian() }

    private fun add(t: Double, dur: Double, f: (Int) -> Double) {
        val s = (t * rate).toInt(); val n = (dur * rate).toInt()
        for (i in 0 until n) { val j = s + i; if (j in buf.indices) buf[j] += f(i) }
    }

    /** As 16-bit mono PCM (clipped at full scale). */
    fun input(bits: Int = 16): ArrayPcmInput {
        val m = (1 shl (bits - 1)) - 1
        return ArrayPcmInput(IntArray(buf.size) { (buf[it] * m).toLong().coerceIn(-m - 1L, m.toLong()).toInt() }, rate, 1, bits)
    }

    companion object {
        fun hz(midi: Int, cents: Double = 0.0) = 440.0 * Math.pow(2.0, (midi - 69 + cents / 100) / 12)

        /** A drum pattern: [beatsPerBar] beats; [kicks], [snares] and [hats] are positions in beats within a bar. */
        fun drums(bpm: Double, seconds: Double, beatsPerBar: Int = 4, kicks: List<Double> = listOf(0.0, 2.0), snares: List<Double> = listOf(1.0, 3.0),
                  hats: List<Double> = (0 until 8).map { it * 0.5 }, start: Double = 0.0, jitter: Double = 0.0, s: Synth = Synth(seconds = seconds)): Synth {
            val beat = 60 / bpm
            val rnd = java.util.Random(3)
            var bar = start
            while (bar < seconds) {
                for (k in kicks) s.kick(bar + k * beat + rnd.nextGaussian() * jitter)
                for (k in snares) s.snare(bar + k * beat + rnd.nextGaussian() * jitter)
                for (k in hats) if (k < beatsPerBar) s.hat(bar + k * beat + rnd.nextGaussian() * jitter, if (k % 1.0 == 0.0) 0.15 else 0.08)
                bar += beatsPerBar * beat
            }
            return s
        }
    }
}
