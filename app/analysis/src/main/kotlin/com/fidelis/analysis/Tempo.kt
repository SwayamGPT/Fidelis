package com.fidelis.analysis

/**
 * BPM from the onset envelope (spec §11): autocorrelation, then candidates with confidences. Half or double
 * tempo is settled by rhythmic evidence, not a fixed prior:
 * - the beat period is the shortest strong periodicity (within 80 % of the strongest, ≤ 210 BPM);
 * - if alternate beats of that grid are clearly weaker than the others (an accent pattern, e.g. off-beat
 *   hi-hats between kicks and snares), the beat is twice as long.
 * The period is refined from its multiples (sub-frame precision). The confidence is a score, not a probability.
 */
object Tempo {
    const val MIN_BPM = 40.0
    const val MAX_BPM = 240.0
    const val MAX_PICK_BPM = 210.0
    const val UNKNOWN_BELOW = 0.2
    /** Alternate beats weaker than this share of the others mean an accent pattern: the beat is twice as long. */
    const val ALTERNATION = 0.75

    class Result(val bpm: Double?, val confidence: Double, val alt: Double?, val periodFrames: Double, val phaseFrames: Double, val beatStrength: Double)

    fun estimate(env: DoubleArray, fps: Double = Onsets.FPS): Result {
        val maxLag = minOf(env.size - 1, (4.5 * fps).toInt())
        val minLag = (60 * fps / MAX_BPM).toInt() - 1
        val hiLag = (60 * fps / MIN_BPM).toInt() + 1
        if (env.size < 4 * hiLag || maxLag <= hiLag) return Result(null, 0.0, null, 0.0, 0.0, 0.0)
        val acf = DoubleArray(maxLag + 1)
        for (l in 0..maxLag) { var s = 0.0; for (t in 0 until env.size - l) s += env[t] * env[t + l]; acf[l] = s }
        if (acf[0] <= 1e-12) return Result(null, 0.0, null, 0.0, 0.0, 0.0)
        for (l in maxLag downTo 0) acf[l] /= acf[0]
        val peaks = (maxOf(2, minLag)..minOf(hiLag, maxLag - 1)).filter { acf[it] > acf[it - 1] && acf[it] >= acf[it + 1] && acf[it] > 0 }
        if (peaks.isEmpty()) return Result(null, 0.0, null, 0.0, 0.0, 0.0)
        val h = peaks.maxOf { acf[it] }
        var lag = (peaks.firstOrNull { acf[it] >= 0.8 * h && 60 * fps / it <= MAX_PICK_BPM }
            ?: peaks.filter { 60 * fps / it <= MAX_PICK_BPM }.maxByOrNull { acf[it] } ?: peaks.maxBy { acf[it] }).toDouble()
        lag = refine(acf, lag, maxLag)

        // Accent pattern: alternate beats clearly weaker → the beat is twice as long.
        var (phase, strength) = grid(env, lag)
        val (even, odd) = alternation(env, lag, phase)
        if (minOf(even, odd) < ALTERNATION * maxOf(even, odd) && 60 * fps / (2 * lag) >= MIN_BPM) {
            if (odd > even) phase += lag
            lag = refine(acf, 2 * lag, maxLag)
            strength = grid(env, lag).second
        }
        val bpm = 60 * fps / lag
        // Confidence: how far the chosen period's correlation stands above the average in the tempo range.
        val range = (maxOf(2, minLag)..minOf(hiLag, maxLag))
        val mean = range.sumOf { acf[it] } / range.count()
        val at = interp(acf, lag)
        val conf = ((at - mean) / (1 - mean)).coerceIn(0.0, 1.0)
        val alt = listOf(bpm * 2, bpm / 2).filter { it in MIN_BPM..MAX_BPM }.maxByOrNull { interp(acf, 60 * fps / it) }
        return if (conf < UNKNOWN_BELOW) Result(null, conf, null, lag, phase, strength)
        else Result(bpm, conf, alt, lag, phase, strength)
    }

    private fun interp(a: DoubleArray, x: Double): Double {
        if (x < 0 || x > a.size - 1) return 0.0
        val i = x.toInt(); val f = x - i
        return if (i + 1 < a.size) a[i] * (1 - f) + a[i + 1] * f else a[i]
    }

    /** Sub-frame period from the peaks near its multiples (later multiples weigh more). */
    private fun refine(acf: DoubleArray, lag: Double, maxLag: Int): Double {
        var num = 0.0; var den = 0.0
        val top = acf[lag.toInt().coerceIn(1, maxLag)]
        var k = 1
        while (k * lag + 2 <= maxLag) {
            val c = (k * lag).toInt()
            val r = maxOf(2, k)
            var best = -1; var bv = Double.NEGATIVE_INFINITY
            for (i in maxOf(1, c - r)..minOf(maxLag - 1, c + r)) if (acf[i] > bv) { bv = acf[i]; best = i }
            if (best > 0 && bv >= 0.5 * top && acf[best] >= acf[best - 1] && acf[best] >= acf[best + 1]) {
                val y0 = acf[best - 1]; val y1 = acf[best]; val y2 = acf[best + 1]
                val d = y0 - 2 * y1 + y2
                val pos = best + if (d < 0) 0.5 * (y0 - y2) / d else 0.0
                num += pos * k; den += k * k.toDouble()
            }
            k++
        }
        return if (den > 0) num / den else lag
    }

    /** The beat phase that collects the most onset energy, and the beat strength (beat vs. average energy, 0–1). */
    fun grid(env: DoubleArray, lag: Double): Pair<Double, Double> {
        var best = 0.0; var bestSum = -1.0
        val steps = lag.toInt().coerceAtLeast(1)
        for (p in 0 until steps) {
            var s = 0.0; var n = 0; var t = p.toDouble()
            while (t < env.size) { s += env[t.toInt()]; n++; t += lag }
            if (n > 0 && s / n > bestSum) { bestSum = s / n; best = p.toDouble() }
        }
        val mean = env.average()
        val ratio = if (mean > 0) bestSum / mean else 0.0
        return best to (if (ratio > 1) (ratio - 1) / ratio else 0.0)
    }

    private fun alternation(env: DoubleArray, lag: Double, phase: Double): Pair<Double, Double> {
        var e = 0.0; var o = 0.0; var ne = 0; var no = 0
        var t = phase; var i = 0
        while (t < env.size) {
            // The strongest value within ±1 frame (beats drift a little in real playing).
            val c = t.toInt()
            val v = (maxOf(0, c - 1)..minOf(env.size - 1, c + 1)).maxOf { env[it] }
            if (i % 2 == 0) { e += v; ne++ } else { o += v; no++ }
            t += lag; i++
        }
        return (if (ne > 0) e / ne else 0.0) to (if (no > 0) o / no else 0.0)
    }
}
