package com.fidelis.analysis

/**
 * Short-term loudness (BS.1770 K-weighting, mono) at the analysis rate: the pre-filter (high shelf, +4 dB at
 * 1681.97 Hz, Q 0.7072) and the RLB high-pass (38.13 Hz, Q 0.5003) designed by the bilinear transform for
 * this rate, 3 s blocks every 1 s. Values below −70 LUFS are silence.
 */
object Loudness {
    class Result(val shortTerm: DoubleArray, val mean: Double?, val range: Double?)

    private class Biquad(val b0: Double, val b1: Double, val b2: Double, val a1: Double, val a2: Double) {
        var z1 = 0.0; var z2 = 0.0
        fun run(x: Double): Double { val y = b0 * x + z1; z1 = b1 * x - a1 * y + z2; z2 = b2 * x - a2 * y; return y }
    }

    private fun shelf(rate: Int): Biquad {
        val f0 = 1681.974450955533; val g = 3.999843853973347; val q = 0.7071752369554196
        val k = StrictMath.tan(Math.PI * f0 / rate)
        val vh = StrictMath.pow(10.0, g / 20.0); val vb = StrictMath.pow(vh, 0.4996667741545416)
        val a0 = 1.0 + k / q + k * k
        return Biquad((vh + vb * k / q + k * k) / a0, 2.0 * (k * k - vh) / a0, (vh - vb * k / q + k * k) / a0, 2.0 * (k * k - 1.0) / a0, (1.0 - k / q + k * k) / a0)
    }

    private fun highpass(rate: Int): Biquad {
        val f0 = 38.13547087602444; val q = 0.5003270373238773
        val k = StrictMath.tan(Math.PI * f0 / rate)
        val a0 = 1.0 + k / q + k * k
        return Biquad(1.0, -2.0, 1.0, 2.0 * (k * k - 1.0) / a0, (1.0 - k / q + k * k) / a0)
    }

    fun measure(x: FloatArray, rate: Int): Result {
        val s = shelf(rate); val h = highpass(rate)
        val sq = DoubleArray(x.size) { val y = h.run(s.run(x[it].toDouble())); y * y }
        val block = 3 * rate; val hop = rate
        if (sq.size < block) return Result(DoubleArray(0), null, null)
        val st = DoubleArray((sq.size - block) / hop + 1) { b ->
            var acc = 0.0; for (i in b * hop until b * hop + block) acc += sq[i]
            -0.691 + 10 * StrictMath.log10(maxOf(acc / block, 1e-20))
        }
        val gated = st.filter { it > -70.0 }
        if (gated.isEmpty()) return Result(st, null, null)
        val mean = 10 * StrictMath.log10(gated.sumOf { StrictMath.pow(10.0, it / 10) } / gated.size)
        val rel = gated.filter { it > mean - 20 }.sorted()
        val range = if (rel.size >= 2) rel[((rel.size - 1) * 0.95).toInt()] - rel[((rel.size - 1) * 0.10).toInt()] else 0.0
        return Result(st, mean, range)
    }
}
