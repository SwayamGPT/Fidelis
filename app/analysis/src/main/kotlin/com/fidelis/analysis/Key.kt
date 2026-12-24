package com.fidelis.analysis

/**
 * Key (spec §11, C10): tuning is estimated first (±50 cents) and the chroma bins shifted by it; window
 * chroma is matched against the Krumhansl–Kessler profiles. Below the decision threshold the key is unknown,
 * never a forced Camelot code.
 */
object Key {
    const val N = 4096
    const val HOP = 2048
    const val RATE = 11025
    const val LOW_HZ = 55.0
    const val HIGH_HZ = 2000.0
    /** The key is known when its correlation is at least this… */
    const val MIN_CORRELATION = 0.5
    /** …and it leads the runner-up by at least this. */
    const val MIN_MARGIN = 0.02

    private val MAJOR = doubleArrayOf(6.35, 2.23, 3.48, 2.33, 4.38, 4.09, 2.52, 5.19, 2.39, 3.66, 2.29, 2.88)
    private val MINOR = doubleArrayOf(6.33, 2.68, 3.52, 5.38, 2.60, 3.53, 2.54, 4.75, 3.98, 2.69, 3.34, 3.17)
    val NAMES = arrayOf("C", "C#", "D", "D#", "E", "F", "F#", "G", "G#", "A", "A#", "B")

    class Result(val key: Int?, val minor: Boolean?, val confidence: Double, val correlation: Double, val margin: Double)

    /** Tuning offset in cents (−50..50) from the magnitude-weighted circular mean of spectral peak deviations. */
    fun tuning(mags: Array<DoubleArray>): Double {
        var c = 0.0; var s = 0.0
        for (m in mags) for (k in 2 until m.size - 1) {
            val f = k.toDouble() * RATE / N
            if (f < LOW_HZ || f > HIGH_HZ || m[k] <= m[k - 1] || m[k] < m[k + 1]) continue
            // Parabolic peak position for a finer frequency.
            val d = m[k - 1] - 2 * m[k] + m[k + 1]
            val kk = k + if (d < 0) 0.5 * (m[k - 1] - m[k + 1]) / d else 0.0
            val p = 12 * log2(kk * RATE / N / 440.0)
            val ang = 2 * Math.PI * (p - Math.floor(p))
            c += m[k] * StrictMath.cos(ang); s += m[k] * StrictMath.sin(ang)
        }
        if (c == 0.0 && s == 0.0) return 0.0
        var dev = StrictMath.atan2(s, c) / (2 * Math.PI) // −0.5..0.5 semitones
        if (dev >= 0.5) dev -= 1.0
        return 100 * dev
    }

    private fun log2(x: Double) = StrictMath.log(x) / StrictMath.log(2.0)

    /**
     * The sustained (harmonic) part of the spectra: each bin's median over 5 frames (≈ 0.9 s). Drum hits and
     * other short sounds drop out; held notes and chords remain. A key is read only from this.
     */
    fun harmonic(mags: Array<DoubleArray>): Array<DoubleArray> {
        if (mags.size < 5) return mags
        val w = DoubleArray(5)
        return Array(mags.size) { t ->
            DoubleArray(mags[t].size) { k ->
                for (j in 0 until 5) w[j] = mags[(t - 2 + j).coerceIn(0, mags.size - 1)][k]
                w.sort(); w[2]
            }
        }
    }

    /** Share of the key band's energy that is sustained: below [MIN_HARMONIC] there is no key to read. */
    fun harmonicShare(all: Array<DoubleArray>, harm: Array<DoubleArray>): Double {
        var a = 0.0; var h = 0.0
        for (t in all.indices) for (k in all[t].indices) {
            val f = k.toDouble() * RATE / N
            if (f < LOW_HZ || f > HIGH_HZ) continue
            a += all[t][k] * all[t][k]; h += harm[t][k] * harm[t][k]
        }
        return if (a > 1e-12) h / a else 0.0
    }

    const val MIN_HARMONIC = 0.25

    /** Average chroma (12 values summing to 1, C first) with the tuning applied; null when there is no pitch. */
    fun chroma(mags: Array<DoubleArray>, tuningCents: Double): DoubleArray? {
        val total = DoubleArray(12)
        for (m in mags) {
            val c = DoubleArray(12)
            for (k in 1 until m.size) {
                val f = k.toDouble() * RATE / N
                if (f < LOW_HZ || f > HIGH_HZ) continue
                val p = 12 * log2(f / 440.0) + 69 - tuningCents / 100.0
                val pc = Math.floorMod(Math.round(p).toInt(), 12)
                c[pc] += m[k] * m[k]
            }
            val sum = c.sum()
            if (sum > 1e-12) for (i in 0 until 12) total[i] += c[i] / sum
        }
        val t = total.sum()
        return if (t > 0) DoubleArray(12) { total[it] / t } else null
    }

    fun detect(chroma: DoubleArray?): Result {
        if (chroma == null) return Result(null, null, 0.0, 0.0, 0.0)
        val scores = ArrayList<Triple<Int, Boolean, Double>>()
        for (k in 0 until 12) for (minor in listOf(false, true)) {
            val prof = if (minor) MINOR else MAJOR
            scores += Triple(k, minor, corr(chroma, DoubleArray(12) { prof[Math.floorMod(it - k, 12)] }))
        }
        if (scores.any { it.third.isNaN() }) return Result(null, null, 0.0, 0.0, 0.0)
        scores.sortWith(compareByDescending<Triple<Int, Boolean, Double>> { it.third }.thenBy { it.first }.thenBy { it.second })
        val best = scores[0]; val margin = best.third - scores[1].third
        val conf = (best.third.coerceIn(0.0, 1.0) * (margin / 0.1).coerceIn(0.0, 1.0))
        val known = best.third >= MIN_CORRELATION && margin >= MIN_MARGIN
        return if (known) Result(best.first, best.second, conf, best.third, margin) else Result(null, null, conf, best.third, margin)
    }

    private fun corr(a: DoubleArray, b: DoubleArray): Double = AnalysisPcm.correlation(a, b)

    /** Camelot code ("8B" = C major, "5A" = C minor), only for a known key. */
    fun camelot(key: Int, minor: Boolean): String {
        // Major: C = 8B, then +7 semitones = +1 step. Minor: A = 8A.
        val steps = if (minor) Math.floorMod((key - 9) * 7, 12) else Math.floorMod(key * 7, 12)
        return "${(steps + 7) % 12 + 1}${if (minor) "A" else "B"}"
    }
}
