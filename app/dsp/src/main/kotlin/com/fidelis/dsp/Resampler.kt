package com.fidelis.dsp

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Resampling quality. Each level is a design target for the Kaiser prototype, measured in CI:
 * passband to 0.4535·fs_low (20 kHz at 44.1 kHz) with at most [rippleDb] ripple, stopband from
 * fs_low/2 with at least [stopbandDb] attenuation; linear phase (symmetric impulse response).
 * Upsampling never adds resolution; it only changes the sample rate.
 */
enum class ResampleQuality(val label: String, val stopbandDb: Double, val rippleDb: Double) {
    STANDARD("Standard", 100.0, 0.005),
    HIGH("High", 120.0, 0.001),
    MAXIMUM("Maximum", 140.0, 0.0002);

    /** Kaiser β for the stopband target (Kaiser's formula for A > 50 dB). */
    val beta get() = 0.1102 * (stopbandDb - 8.7)
}

/**
 * Polyphase windowed-sinc sample-rate converter for any rational ratio, in double precision.
 * The prototype's length follows from the quality's stopband and the transition band
 * (0.4535 → 0.5 of the lower rate), so every ratio meets the same targets.
 */
class Resampler(val inRate: Int, val outRate: Int, private val channels: Int, val quality: ResampleQuality = ResampleQuality.HIGH) {
    val l: Int
    val m: Int
    val tapsPerPhase: Int
    private val phases: Array<DoubleArray>
    private val hist: Array<DoubleArray>
    private var pos = 0 // ring write index
    private var acc = 0 // output phase accumulator in 1/L input-sample units
    /** The prototype (at L × the input rate), for measurement. */
    val prototype: DoubleArray

    init {
        val g = gcd(inRate, outRate)
        l = outRate / g; m = inRate / g
        val maxLm = maxOf(l, m).toDouble()
        // Normalised to the upsampled rate: the lower Nyquist is 0.5 / max(L, M).
        val pass = PASS / maxLm
        val stop = 0.5 / maxLm
        val cutoff = (pass + stop) / 2
        val dw = 2 * PI * (stop - pass)
        // Designed with a 3 dB margin over the target (Kaiser's length and β formulas are estimates).
        val design = quality.stopbandDb + 3
        val n = ceil((design - 8.0) / (2.285 * dw)).toInt().let { ceil(it.toDouble() / l).toInt() * l + 1 }
        tapsPerPhase = (n + l - 1) / l
        val beta = 0.1102 * (design - 8.7)
        prototype = DoubleArray(n) { i ->
            val t = i - (n - 1) / 2.0
            val sinc = if (abs(t) < 1e-12) 2 * cutoff else sin(2 * PI * cutoff * t) / (PI * t)
            val r = 2.0 * i / (n - 1) - 1
            sinc * bessel0(beta * sqrt(maxOf(0.0, 1 - r * r))) / bessel0(beta)
        }
        // Unity DC gain per phase (sum of the prototype = L).
        val sum = prototype.sum()
        for (i in prototype.indices) prototype[i] *= l / sum
        phases = Array(l) { p -> DoubleArray(tapsPerPhase) { k -> prototype.getOrElse(p + k * l) { 0.0 } } }
        hist = Array(channels) { DoubleArray(tapsPerPhase) }
    }

    /** Output frames produced for [inFrames] input frames, at most. */
    fun maxOutput(inFrames: Int): Int = ((inFrames.toLong() * l) / m + 2).toInt()

    /** Consumes [n] frames of [input] ([channel][frame]); writes into [out]; returns frames written. */
    fun process(input: Array<DoubleArray>, n: Int, out: Array<DoubleArray>): Int {
        var o = 0
        val taps = tapsPerPhase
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

    /** The frame-count arithmetic alone (no filtering): output frames for [inFrames], for long-run checks. */
    fun countOutput(inFrames: Long): Long {
        var a = acc.toLong(); var o = 0L
        // Each input frame yields outputs while a < L, then a -= L; closed form per input frame.
        for (i in 0 until inFrames) { while (a < l) { o++; a += m }; a -= l }
        return o
    }

    /** Magnitude (dB, relative to DC) of the prototype at [f] Hz of the *output* signal band. */
    fun responseDb(f: Double): Double {
        val fs = inRate.toDouble() * l
        var re = 0.0; var im = 0.0
        for (i in prototype.indices) { re += prototype[i] * cos(2 * PI * f / fs * i); im -= prototype[i] * sin(2 * PI * f / fs * i) }
        return 20 * log10(sqrt(re * re + im * im) / l)
    }

    /** The lower Nyquist frequency and passband edge (Hz). */
    val lowerRate get() = minOf(inRate, outRate)
    val passbandEdgeHz get() = PASS * lowerRate

    companion object {
        const val PASS = 0.4535
        private tailrec fun gcd(a: Int, b: Int): Int = if (b == 0) a else gcd(b, a % b)
        private fun bessel0(x: Double): Double {
            var sum = 1.0; var term = 1.0; var k = 1
            while (term > 1e-15 * sum) { term *= (x / (2 * k)) * (x / (2 * k)); sum += term; k++ }
            return sum
        }
    }
}

/**
 * Which rate to send when the output refuses the source's: one policy for direct USB, AAudio
 * and WASAPI. In order: the exact rate; the closest supported rate in the same family
 * (44.1 kHz or 48 kHz multiples), preferring one at or above the source when two are equally
 * close (nothing above the source band is discarded); then the supported rate needing the least
 * conversion (simplest ratio); then the other family. Never higher just because it is higher.
 */
object RatePolicy {
    fun family(rate: Int) = if (rate % 11025 == 0) 44100 else if (rate % 8000 == 0) 48000 else 0

    private fun ratioCost(a: Int, b: Int): Int { val g = gcd(a, b); return a / g + b / g }
    private tailrec fun gcd(a: Int, b: Int): Int = if (b == 0) a else gcd(b, a % b)

    fun choose(source: Int, candidates: List<Int> = STANDARD_RATES, supported: (Int) -> Boolean): Int? {
        if (supported(source)) return source
        val ok = candidates.filter(supported)
        if (ok.isEmpty()) return null
        val same = ok.filter { family(it) == family(source) && family(source) != 0 }
        val dist = { r: Int -> abs(log10(r.toDouble() / source)) }
        if (same.isNotEmpty()) return same.minWith(compareBy<Int> { dist(it) }.thenBy { if (it >= source) 0 else 1 })
        return ok.minWith(compareBy<Int> { ratioCost(it, source) }.thenBy { dist(it) }.thenBy { if (it >= source) 0 else 1 })
    }

    val STANDARD_RATES = listOf(44100, 48000, 88200, 96000, 176400, 192000, 352800, 384000, 705600, 768000)
}
