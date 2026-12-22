package com.fidelis.codec.dsd

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * DSD → PCM for one channel, in two linear-phase FIR stages (64-bit float):
 *  1. fs → fs/8: a 96-tap Kaiser lowpass evaluated with byte lookup tables (one output per DSD byte);
 *  2. fs/8 → [outRate]: a polyphase decimating Kaiser lowpass, passband to 0.48 × outRate (at most 30 kHz).
 * Unity DC gain: a full-scale DSD signal maps to full-scale PCM, so SACD 0 dB (50 % modulation)
 * lands at −6 dBFS and its +3 dB peaks do not clip.
 */
class Dsd2Pcm(dsdRate: Int, val outRate: Int) {
    private val fs2 = dsdRate / 8
    val decimation2 = fs2 / outRate
    init { require(fs2 % outRate == 0 && decimation2 >= 1) { "$outRate Hz is not reachable from DSD at $dsdRate Hz" } }

    private val tables: Array<DoubleArray>      // [k][byte] = Σ h1[8k+j] · ±1
    private val hist1: IntArray                 // last 12 bytes (newest at index 0)
    private val h2: DoubleArray
    private val hist2: DoubleArray              // circular stage-2 input history
    private var w2 = 0
    private var phase = 0

    init {
        val h1 = lowpass(96, 0.25 * fs2 / dsdRate, 8.0)
        tables = Array(12) { k -> DoubleArray(256) { b -> (0 until 8).sumOf { j -> h1[8 * k + j] * if ((b shr j) and 1 == 1) 1.0 else -1.0 } } }
        hist1 = IntArray(12) { 0x69 }           // DSD silence pattern
        val dfNorm = 0.08 * outRate / fs2       // transition width / fs2
        var n2 = (72.0 / (2.285 * 2 * PI * dfNorm)).toInt() + 1
        n2 = (n2 + decimation2 - 1) / decimation2 * decimation2
        // Passband to 0.48 × outRate, but never above 30 kHz: DSD's shaped noise rises steeply above that.
        h2 = if (decimation2 == 1) doubleArrayOf(1.0) else lowpass(n2, minOf(0.48 * outRate, 30000.0) / fs2, 7.0)
        hist2 = DoubleArray(h2.size)
    }

    fun reset() { hist1.fill(0x69); hist2.fill(0.0); w2 = 0; phase = 0 }

    /**
     * Feeds [n] DSD bytes (oldest bit in the MSB) and writes the PCM produced into [out] from
     * [outOff], as doubles in −1..1. Returns the number of PCM samples written.
     */
    fun process(dsd: ByteArray, n: Int, out: DoubleArray, outOff: Int): Int {
        var o = outOff
        for (i in 0 until n) {
            // Stage 1: shift in the byte, sum the 12 tables. Inside a byte the LSB is the newest bit.
            System.arraycopy(hist1, 0, hist1, 1, 11)
            hist1[0] = dsd[i].toInt() and 0xFF
            var y = 0.0
            for (k in 0 until 12) y += tables[k][hist1[k]]
            // Stage 2: polyphase decimation.
            hist2[w2] = y
            w2 = if (w2 + 1 == hist2.size) 0 else w2 + 1
            if (++phase == decimation2) {
                phase = 0
                var acc = 0.0
                var r = w2 - 1
                for (m in h2.indices) { if (r < 0) r += hist2.size; acc += h2[m] * hist2[r]; r-- }
                out[o++] = acc
            }
        }
        return o - outOff
    }

    companion object {
        private fun bessel0(x: Double): Double {
            var sum = 1.0; var term = 1.0; var k = 1
            while (term > 1e-12 * sum) { term *= (x / (2 * k)) * (x / (2 * k)); sum += term; k++ }
            return sum
        }

        /** Windowed-sinc lowpass, [cutoff] as a fraction of the sample rate, unity DC gain. */
        fun lowpass(n: Int, cutoff: Double, beta: Double): DoubleArray {
            val mid = (n - 1) / 2.0
            val h = DoubleArray(n) { i ->
                val x = i - mid
                val sinc = if (abs(x) < 1e-9) 2 * cutoff else sin(2 * PI * cutoff * x) / (PI * x)
                val r = 2.0 * i / (n - 1) - 1.0
                sinc * bessel0(beta * sqrt((1 - r * r).coerceAtLeast(0.0))) / bessel0(beta)
            }
            val s = h.sum()
            for (i in h.indices) h[i] /= s
            return h
        }

        /** Response of [h] at [f] (fraction of the sample rate), as linear gain. */
        fun gainAt(h: DoubleArray, f: Double): Double {
            var re = 0.0; var im = 0.0
            for (i in h.indices) { re += h[i] * cos(2 * PI * f * i); im -= h[i] * sin(2 * PI * f * i) }
            return sqrt(re * re + im * im)
        }
    }
}
