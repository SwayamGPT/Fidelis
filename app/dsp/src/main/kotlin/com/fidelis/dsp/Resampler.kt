package com.fidelis.dsp

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Polyphase windowed-sinc sample-rate converter for any rational ratio (44.1k↔48k families and
 * integer ratios), in double precision. Kaiser window (β 9.0, ~90 dB stopband), cutoff just below
 * the lower Nyquist frequency.
 */
class Resampler(val inRate: Int, val outRate: Int, private val channels: Int, tapsPerPhase: Int = 64) {
    private val l: Int
    private val m: Int
    private val taps = tapsPerPhase
    private val phases: Array<DoubleArray>
    private val hist = Array(channels) { DoubleArray(taps) }
    private var pos = 0 // ring write index
    private var acc = 0 // output phase accumulator in 1/L input-sample units

    init {
        val g = gcd(inRate, outRate)
        l = outRate / g; m = inRate / g
        val n = taps * l
        val cutoff = 0.5 / maxOf(l, m) * 0.96 // normalised to the L-times upsampled rate
        val beta = 9.0
        val proto = DoubleArray(n) { i ->
            val t = i - (n - 1) / 2.0
            val sinc = if (abs(t) < 1e-12) 2 * cutoff else sin(2 * PI * cutoff * t) / (PI * t)
            val r = 2.0 * i / (n - 1) - 1
            sinc * bessel0(beta * sqrt(maxOf(0.0, 1 - r * r))) / bessel0(beta)
        }
        phases = Array(l) { p -> DoubleArray(taps) { k -> proto.getOrElse(p + k * l) { 0.0 } * l } }
    }

    /** Output frames produced for [inFrames] input frames, at most. */
    fun maxOutput(inFrames: Int): Int = ((inFrames.toLong() * l) / m + 2).toInt()

    /** Consumes [n] frames of [input] ([channel][frame]); writes into [out]; returns frames written. */
    fun process(input: Array<DoubleArray>, n: Int, out: Array<DoubleArray>): Int {
        var o = 0
        for (i in 0 until n) {
            for (c in 0 until channels) hist[c][pos] = input[c][i]
            while (acc < l) {
                val h = phases[acc]
                for (c in 0 until channels) {
                    val hc = hist[c]
                    var s = 0.0
                    var idx = pos
                    for (k in 0 until taps) { s += h[k] * hc[idx]; idx = if (idx == 0) taps - 1 else idx - 1 }
                    out[c][o] = s
                }
                o++
                acc += m
            }
            acc -= l
            pos = (pos + 1) % taps
        }
        return o
    }

    fun reset() { hist.forEach { it.fill(0.0) }; pos = 0; acc = 0 }

    companion object {
        private tailrec fun gcd(a: Int, b: Int): Int = if (b == 0) a else gcd(b, a % b)
        private fun bessel0(x: Double): Double {
            var sum = 1.0; var term = 1.0; var k = 1
            while (term > 1e-12 * sum) { term *= (x / (2 * k)) * (x / (2 * k)); sum += term; k++ }
            return sum
        }
    }
}
