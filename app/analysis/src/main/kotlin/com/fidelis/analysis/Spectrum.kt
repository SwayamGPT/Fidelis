package com.fidelis.analysis

/** A deterministic radix-2 FFT and short-time spectra (twiddles from StrictMath; fixed summation order). */
class Fft(val n: Int) {
    init { require(n >= 2 && n and (n - 1) == 0) { "power of two" } }
    private val cos = DoubleArray(n / 2) { StrictMath.cos(2 * Math.PI * it / n) }
    private val sin = DoubleArray(n / 2) { -StrictMath.sin(2 * Math.PI * it / n) }
    private val rev = IntArray(n).also { r -> val bits = Integer.numberOfTrailingZeros(n); for (i in 0 until n) r[i] = Integer.reverse(i) ushr (32 - bits) }
    val hann = DoubleArray(n) { 0.5 - 0.5 * StrictMath.cos(2 * Math.PI * it / n) }

    /** In-place transform of (re, im). */
    fun transform(re: DoubleArray, im: DoubleArray) {
        for (i in 0 until n) { val j = rev[i]; if (j > i) { var t = re[i]; re[i] = re[j]; re[j] = t; t = im[i]; im[i] = im[j]; im[j] = t } }
        var size = 2
        while (size <= n) {
            val half = size / 2; val step = n / size
            var start = 0
            while (start < n) {
                var k = 0
                for (j in start until start + half) {
                    val wr = cos[k]; val wi = sin[k]
                    val xr = re[j + half] * wr - im[j + half] * wi
                    val xi = re[j + half] * wi + im[j + half] * wr
                    re[j + half] = re[j] - xr; im[j + half] = im[j] - xi
                    re[j] += xr; im[j] += xi
                    k += step
                }
                start += size
            }
            size *= 2
        }
    }

    /** Magnitude spectra (bins 0..n/2) of Hann-windowed frames of [x], hop [hop]. */
    fun magnitudes(x: FloatArray, hop: Int): Array<DoubleArray> {
        if (x.size < n) return emptyArray()
        val frames = (x.size - n) / hop + 1
        val re = DoubleArray(n); val im = DoubleArray(n)
        return Array(frames) { f ->
            val o = f * hop
            for (i in 0 until n) { re[i] = x[o + i] * hann[i]; im[i] = 0.0 }
            transform(re, im)
            DoubleArray(n / 2 + 1) { k -> StrictMath.sqrt(re[k] * re[k] + im[k] * im[k]) }
        }
    }

    companion object {
        private val cache = java.util.concurrent.ConcurrentHashMap<Int, Fft>()
        fun of(n: Int): Fft = cache.getOrPut(n) { Fft(n) }
    }
}

/** The onset envelope at 11 025 Hz (spectral flux of log magnitudes), shared by BPM, onsets and edges. */
object Onsets {
    const val RATE = 11025
    const val N = 1024
    const val HOP = 128
    const val FPS = RATE.toDouble() / HOP

    /** Rectified flux with its local mean removed (one value per hop). */
    fun envelope(x: FloatArray): DoubleArray {
        val mags = Fft.of(N).magnitudes(x, HOP)
        if (mags.size < 2) return DoubleArray(0)
        val raw = DoubleArray(mags.size)
        var prev = DoubleArray(N / 2 + 1) { StrictMath.log1p(100.0 * mags[0][it]) }
        for (t in 1 until mags.size) {
            var s = 0.0
            val cur = DoubleArray(N / 2 + 1) { StrictMath.log1p(100.0 * mags[t][it]) }
            for (k in cur.indices) { val d = cur[k] - prev[k]; if (d > 0) s += d }
            raw[t] = s; prev = cur
        }
        // Remove a moving average (≈ 0.4 s) and keep what rises above it.
        val w = 17
        val out = DoubleArray(raw.size)
        var acc = 0.0
        for (i in raw.indices) {
            acc += raw[i]; if (i - 2 * w - 1 >= 0) acc -= raw[i - 2 * w - 1]
        }
        for (i in raw.indices) {
            var s = 0.0; var c = 0
            for (j in maxOf(0, i - w)..minOf(raw.size - 1, i + w)) { s += raw[j]; c++ }
            out[i] = maxOf(0.0, raw[i] - s / c)
        }
        return out
    }

    /** Onsets per second: local maxima over ±3 frames that rise above the mean by half a standard deviation. */
    fun density(env: DoubleArray): Double {
        if (env.size < 8) return 0.0
        val mean = env.average(); val sd = StrictMath.sqrt(env.sumOf { (it - mean) * (it - mean) } / env.size)
        var n = 0
        for (i in env.indices) {
            if (env[i] <= mean + 0.5 * sd) continue
            var peak = true
            for (j in maxOf(0, i - 3)..minOf(env.size - 1, i + 3)) if (env[j] > env[i] || (env[j] == env[i] && j < i)) { peak = false; break }
            if (peak) n++
        }
        return n / (env.size / FPS)
    }
}
