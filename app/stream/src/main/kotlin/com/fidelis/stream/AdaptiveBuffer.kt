package com.fidelis.stream

/**
 * The buffer target in seconds of audio (spec C6). Fed with the bytes committed so far; the target
 * rises at once with instability and falls by at most 1 s per 10 s of healthy playback.
 *
 * Measures over the last 30 s in 1 s bins: `cv` (coefficient of variation of the arrival rate),
 * `stalls` (in the last 2 minutes) and `margin` (arrival rate ÷ audio byte rate).
 * `target = clamp(5 + 20·min(1, cv) + 5·stalls + (margin < 1.5 ? 5 : 0), 5, 30)`.
 *
 * Changed with trace evidence (see the gate-2 report). Downloading continues while a song plays, so on
 * any link averaging over 1× the buffer keeps growing, and the target only matters when playback has to
 * wait: at a start, after a seek, after a rebuffer. On every trace, the instability terms (cv, margin)
 * only lengthened those waits (after seeks 13.6 s against 4.3 s; after rebuffers 15.3 % of the time
 * rebuffering against 4.3 %) and never prevented a rebuffer. So the target is **5 s plus 5 s per stall
 * or rebuffer in the last 2 minutes** (capped at 30 s). The full formula ([computed]) is kept for
 * diagnostics and the trace comparison. No NaN is ever computed (zero rate: cv = 1, margin = 0).
 */
class AdaptiveBuffer(
    private val bitrateBps: Long?,
    private val clock: () -> Long = System::nanoTime,
    /** Resume after a rebuffer with the full C6 formula (kept for the trace comparison; see the report). */
    private val fullFormulaOnResume: Boolean = false,
) {
    private val done = ArrayDeque<Long>() // completed 1 s bins, newest last, at most 30
    private var current = 0L
    private var binStart = -1L
    private var lastTotal = 0L
    private val stallTimes = ArrayDeque<Long>()
    private var target = MIN
    private var lastLower = 0L
    @Volatile var hasStarted = false; private set
    /** True after a rebuffer, until playback resumes: the full formula applies. */
    @Volatile var resuming = false; private set

    /** Playback started (or resumed). */
    @Synchronized fun started() { hasStarted = true; resuming = false; update(clock()) }

    /** Playback ran dry (a rebuffer): it counts like a stall, and resuming waits for the resume target. */
    @Synchronized fun rebuffered() { resuming = true; val now = clock(); stallTimes.addLast(now); update(now) }

    /** A seek: the new position starts with the minimum, like a start. */
    @Synchronized fun seeked() { resuming = false }

    /** Records the total committed bytes now. Call often (each status poll). */
    @Synchronized fun sample(totalBytes: Long) {
        val now = clock()
        if (binStart < 0) { binStart = now; lastTotal = totalBytes; lastLower = now; return }
        current += (totalBytes - lastTotal).coerceAtLeast(0)
        lastTotal = totalBytes
        while (now - binStart >= SEC) {
            done.addLast(current); current = 0
            if (done.size > 30) done.removeFirst()
            binStart += SEC
        }
        update(now)
    }

    @Synchronized fun stalled() { val now = clock(); stallTimes.addLast(now); update(now) }

    /** The current target, in seconds of audio. */
    @Synchronized fun targetSeconds(): Double =
        if (resuming && fullFormulaOnResume) target else (MIN + 5.0 * stallTimes.size).coerceAtMost(MAX)

    /** Target in bytes: seconds × bits per second ÷ 8, bounded to 256 KB–64 MB (C6). */
    @Synchronized fun targetBytes(): Long {
        val br = bitrateBps ?: return MAX_BYTES
        return (targetSeconds() * br / 8).toLong().coerceIn(MIN_BYTES, MAX_BYTES)
    }

    private fun update(now: Long) {
        while (stallTimes.isNotEmpty() && now - stallTimes.first() > 120 * SEC) stallTimes.removeFirst()
        val wanted = computed()
        if (wanted >= target) { target = wanted; lastLower = now }
        else if (now - lastLower >= 10 * SEC) { target = maxOf(wanted, target - 1.0); lastLower = now }
    }

    /** The formula with its guards (C6). */
    @Synchronized fun computed(): Double {
        if (done.size < WARMUP_BINS) return (MIN + 5.0 * stallTimes.size).coerceAtMost(MAX)
        val n = done.size
        val mean = done.sum().toDouble() / n
        var cv = 1.0
        var margin = 0.0
        if (mean > 0) {
            val v = done.sumOf { (it - mean) * (it - mean) } / n
            cv = kotlin.math.sqrt(v) / mean
            margin = bitrateBps?.let { mean * 8 / it } ?: 2.0
        }
        val t = 5 + 20 * minOf(1.0, cv) + 5 * stallTimes.size + (if (margin < 1.5) 5 else 0)
        return t.coerceIn(MIN, MAX)
    }

    companion object {
        const val SEC = 1_000_000_000L
        const val MIN = 5.0
        const val MAX = 30.0
        const val WARMUP_BINS = 3
        const val MIN_BYTES = 256L * 1024
        const val MAX_BYTES = 64L shl 20
    }
}
