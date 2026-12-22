package com.fidelis.library.inspect

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/**
 * Transform-codec signature. A file decoded from a lapped-transform (MDCT) codec, analysed again
 * with the same transform at the codec's block alignment, gives back the codec's quantised
 * coefficients: whole bands the encoder dropped come back as (near) exact zeros. At any other
 * alignment, and for audio that never went through such a codec, no alignment stands out.
 *
 * The score is the fraction of empty bands at the best alignment divided by the fraction at
 * other alignments. Sine-window MDCT with 576- and 1024-sample hops (MP3-like long blocks, AAC);
 * other filterbanks may not show it, so absence proves nothing.
 */
internal object MdctSignature {
    data class Result(val ratio: Double, val emptyFraction: Double, val hop: Int, val offset: Int)

    fun analyse(x: DoubleArray, rate: Int, upToHz: Double): Result {
        var best = Result(0.0, 0.0, 0, 0)
        for (hop in intArrayOf(576, 1024)) {
            val r = analyse(x, rate, upToHz, hop) ?: continue
            if (r.ratio > best.ratio) best = r
        }
        return best
    }

    private fun analyse(x: DoubleArray, rate: Int, upToHz: Double, hop: Int): Result? {
        val len = 2 * hop
        val binHz = rate / 2.0 / hop
        val bandW = 16
        val kLo = (5000 / binHz).toInt() / bandW * bandW
        val kHi = minOf((upToHz * 0.95 / binHz).toInt(), hop) / bandW * bandW
        if (kHi - kLo < 4 * bandW) return null
        val w = DoubleArray(len) { sin(PI * (it + 0.5) / len) }
        val allBands = (kLo until kHi step bandW).toList()
        val table = HashMap<Int, DoubleArray>()
        fun row(k: Int) = table.getOrPut(k) { DoubleArray(len) { n -> w[n] * cos(PI / hop * (n + 0.5 + hop / 2.0) * (k + 0.5)) } }
        fun emptyFraction(offset: Int, blocks: Int, bands: List<Int>): Double {
            var empty = 0; var total = 0
            for (b in 0 until blocks) {
                val start = offset + b * hop
                if (start + len > x.size) break
                val e = DoubleArray(bands.size)
                for ((bi, k0) in bands.withIndex()) {
                    var s = 0.0
                    for (k in k0 until k0 + bandW) { val r = row(k); var c = 0.0; for (n in 0 until len) c += r[n] * x[start + n]; s += c * c }
                    e[bi] = s
                }
                val med = e.sorted()[e.size / 2]
                if (med <= 1e-18) continue
                for (v in e) { total++; if (v < med * 1e-3) empty++ }
            }
            return if (total == 0) 0.0 else empty.toDouble() / total
        }
        // Continuous alignment statistic: the deepest band dip per block (log10 of energy / median),
        // averaged. At the codec's alignment, dropped bands come back as exact zeros.
        fun dip(offset: Int, blocks: Int, bands: List<Int>): Double {
            var sum = 0.0; var n = 0
            for (b in 0 until blocks) {
                val start = offset + b * hop * 3
                if (start + len > x.size) break
                val e = DoubleArray(bands.size)
                for ((bi, k0) in bands.withIndex()) {
                    var s2 = 0.0
                    for (k in k0 until k0 + bandW) { val r = row(k); var c = 0.0; for (q in 0 until len) c += r[q] * x[start + q]; s2 += c * c }
                    e[bi] = s2
                }
                val med = e.sorted()[e.size / 2]
                if (med <= 1e-18) continue
                sum += kotlin.math.log10(e.min() / med + 1e-12); n++
            }
            return if (n == 0) 0.0 else sum / n
        }
        // 1. Coarse search (every 4 samples), then refine around the best.
        val bands8 = allBands.filterIndexed { i, _ -> i % maxOf(1, allBands.size / 8) == 0 }.take(8)
        var bestOff = 0; var bestD = Double.MAX_VALUE
        for (o in 0 until hop step 4) { val d = dip(o, 6, bands8); if (d < bestD) { bestD = d; bestOff = o } }
        for (o in bestOff - 3..bestOff + 3) { val oo = (o + hop) % hop; val d = dip(oo, 6, bands8); if (d < bestD) { bestD = d; bestOff = oo } }
        // 2. Evaluate the best alignment and a baseline of other alignments on more blocks.
        val blocks = minOf(40, (x.size - len) / hop - 1)
        if (blocks < 8) return null
        val atBest = emptyFraction(bestOff, blocks, allBands)
        val others = (1..8).map { emptyFraction((bestOff + it * hop / 9 + 7) % hop, blocks, allBands) }
        val base = maxOf(others.average(), 1.0 / (blocks * allBands.size))
        return Result(atBest / base, atBest, hop, bestOff)
    }
}
