package com.fidelis.stream

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** C6: the buffer target, and its validation against bursty network traces. */
class AdaptiveBufferTest {
    private val br = 1_411_200L // CD-quality PCM, bits per second
    private val bytesPerSec = br / 8

    private class Clock { var t = 0L; fun advance(ms: Long) { t += ms * 1_000_000 } }

    /** Feeds [rate] (bytes/s) for [seconds] in 100 ms steps. */
    private fun feed(a: AdaptiveBuffer, c: Clock, total: LongArray, rate: Double, seconds: Int) {
        repeat(seconds * 10) { c.advance(100); total[0] += (rate / 10).toLong(); a.sample(total[0]) }
    }

    @Test fun formula_values_units_and_guards() {
        run { // warm-up: the 5 s minimum
            val c = Clock(); val a = AdaptiveBuffer(br, c::t); val t = longArrayOf(0)
            a.sample(0); feed(a, c, t, 3.0 * bytesPerSec, 2)
            assertEquals(5.0, a.targetSeconds())
        }
        run { // to start: the 5 s minimum, whatever the link does
            val c = Clock(); val a = AdaptiveBuffer(br, c::t); val t = longArrayOf(0)
            a.sample(0); feed(a, c, t, 0.0, 10)
            assertEquals(5.0, a.targetSeconds(), "a start is never held to 30 s")
            a.rebuffered(); assertEquals(10.0, a.targetSeconds(), "a rebuffer adds 5 s")
            a.seeked(); assertEquals(10.0, a.targetSeconds(), "the rebuffer still counts after a seek (2 minutes)")
            val full = AdaptiveBuffer(br, c::t, fullFormulaOnResume = true)
            full.sample(t[0]); feed(full, c, t, 0.0, 10); full.rebuffered()
            assertEquals(30.0, full.targetSeconds(), "the full formula on a zero-rate link: 30 s, no NaN")
        }
        run { // steady and fast: 5 s
            val c = Clock(); val a = AdaptiveBuffer(br, c::t); val t = longArrayOf(0)
            a.started(); a.sample(0); feed(a, c, t, 3.0 * bytesPerSec, 40)
            assertEquals(5.0, a.computed(), 0.5)
        }
        run { // steady at 1.1×: low margin adds 5 s
            val c = Clock(); val a = AdaptiveBuffer(br, c::t); val t = longArrayOf(0)
            a.started(); a.sample(0); feed(a, c, t, 1.1 * bytesPerSec, 40)
            assertEquals(10.0, a.computed(), 0.5)
            assertEquals((a.targetSeconds() * br / 8).toLong(), a.targetBytes(), "bytes = seconds × bits/s ÷ 8")
        }
        run { // zero rate after warm-up: maximum instability, no NaN
            val c = Clock(); val a = AdaptiveBuffer(br, c::t); val t = longArrayOf(0)
            a.started(); a.sample(0); feed(a, c, t, 0.0, 10)
            assertEquals(30.0, a.computed()); assertFalse(a.targetSeconds().isNaN())
        }
        run { // no bitrate known: bytes fall back to the maximum
            val a = AdaptiveBuffer(null); assertEquals(AdaptiveBuffer.MAX_BYTES, a.targetBytes())
        }
    }

    @Test fun rises_at_once_falls_slowly_and_stalls_expire() {
        val c = Clock(); val a = AdaptiveBuffer(br, c::t); val t = longArrayOf(0)
        a.started(); a.sample(0); feed(a, c, t, 3.0 * bytesPerSec, 10)
        val base = a.targetSeconds()
        a.stalled()
        assertEquals(base + 5, a.targetSeconds(), 0.01, "a stall raises the target at once")
        feed(a, c, t, 3.0 * bytesPerSec, 100)
        assertEquals(base + 5, a.targetSeconds(), 0.01, "still counted within 2 minutes")
        feed(a, c, t, 3.0 * bytesPerSec, 30)
        assertEquals(5.0, a.targetSeconds(), 0.01, "back to the minimum once the stall is older than 2 minutes")
    }

    // ---- trace validation (C6 "validation against bursty networks") --------------------------------

    data class Result(val startup: Double, val rebufferRatio: Double, val rebuffers: Int, val avgMultiple: Double, val seekWait: Double = 0.0)

    /**
     * Plays a 10-minute stream over [trace] (bytes/s per 100 ms step) and measures the outcome. Every
     * [seekEverySteps] the listener seeks to a part not buffered yet: the buffer at the new position
     * starts empty (that wait is a start-up after a seek, not a rebuffer). [fixedTarget] replaces the
     * adaptive target (the comparison baseline).
     */
    private fun simulate(trace: (step: Int) -> Double, seekEverySteps: Int = 0, fixedTarget: Double? = null, full: Boolean = false): Result {
        val c = Clock(); val a = AdaptiveBuffer(br, c::t, fullFormulaOnResume = full)
        fun target() = fixedTarget ?: a.targetSeconds()
        var afterSeek = false
        var seekWaitTotal = 0.0; var seeks = 0
        var arrived = 0L; var played = 0.0
        var playing = false; var started = -1.0
        var rebufferTime = 0.0; var playTime = 0.0; var rebuffers = 0
        a.sample(0)
        val steps = 10 * 60 * 10
        var sum = 0.0
        for (s in 0 until steps) {
            c.advance(100)
            val r = trace(s); sum += r
            arrived += (r / 10).toLong()
            a.sample(arrived)
            if (seekEverySteps > 0 && s > 0 && s % seekEverySteps == 0 && started >= 0) {
                played = arrived.toDouble(); playing = false; afterSeek = true; seeks++; a.seeked() // the new position: nothing buffered
            }
            val bufferedSec = (arrived - played) / bytesPerSec
            if (!playing) {
                if (started >= 0 && !afterSeek) rebufferTime += 0.1
                if (afterSeek) seekWaitTotal += 0.1
                if (bufferedSec >= target()) { playing = true; afterSeek = false; a.started(); if (started < 0) started = s / 10.0 }
            } else {
                val need = bytesPerSec * 0.1
                if (arrived - played >= need) { played += need; playTime += 0.1 }
                else { playing = false; rebuffers++; a.rebuffered() }
            }
        }
        return Result(started, rebufferTime / maxOf(playTime, 1.0), rebuffers, sum / steps / bytesPerSec, if (seeks == 0) 0.0 else seekWaitTotal / seeks)
    }

    private val traces: Map<String, (Int) -> Double> = run {
        val rnd = Random(11)
        // on/off bursts: 5–20 s at 3×, then 5–20 s at 0
        val bursts = ArrayList<Double>().apply { while (size < 6000) { val on = rnd.nextInt(50, 201); repeat(on) { add(3.0) }; val off = rnd.nextInt(50, 201); repeat(off) { add(0.0) } } }
        // mobile handovers: 4× with 2–8 s at 0 every 30–60 s
        val handover = ArrayList<Double>().apply { while (size < 6000) { repeat(rnd.nextInt(300, 601)) { add(4.0) }; repeat(rnd.nextInt(20, 81)) { add(0.0) } } }
        val jitter = DoubleArray(6000) { rnd.nextDouble(0.0, 4.0) }
        mapOf(
            "on/off bursts (5–20 s)" to { s -> bursts[s] * bytesPerSec },
            "mobile handovers (0 for 2–8 s)" to { s -> handover[s] * bytesPerSec },
            "slow-start ramp (0.2× → 3× over 20 s)" to { s -> (0.2 + 2.8 * minOf(1.0, s / 200.0)) * bytesPerSec },
            "steady 1.1×" to { _ -> 1.1 * bytesPerSec },
            "torrent jitter (0–4× per 100 ms)" to { s -> jitter[s] * bytesPerSec },
        )
    }

    /** Links where the target matters: seeks every 45 s, and 4–8 s outages every 15–30 s. */
    private val seekTraces: Map<String, (Int) -> Double> = run {
        val rnd = Random(23)
        fun outages(rate: Double, on: IntRange, off: IntRange) = ArrayList<Double>().apply { while (size < 6000) { repeat(rnd.nextInt(on.first, on.last + 1)) { add(rate * rnd.nextDouble(0.5, 1.5)) }; repeat(rnd.nextInt(off.first, off.last + 1)) { add(0.0) } } }
        val a = outages(2.0, 150..300, 40..80); val b = outages(3.0, 150..300, 40..80)
        val f1 = outages(2.5, 100..200, 60..100); val f2 = outages(3.5, 100..200, 60..100)
        val prone = outages(1.8, 150..250, 80..150) // avg ≈ 1.2×: outages longer than what a 5 s resume holds
        mapOf(
            "seeks + 4–8 s outages at 2×" to { s -> a[s] * bytesPerSec },
            "seeks + 4–8 s outages at 3×" to { s -> b[s] * bytesPerSec },
            "seeks + 6–10 s outages at 2.5× (flaky)" to { s -> f1[s] * bytesPerSec },
            "seeks + 6–10 s outages at 3.5× (flaky)" to { s -> f2[s] * bytesPerSec },
            "seeks + 8–15 s outages at 1.8× (rebuffer-prone)" to { s -> prone[s] * bytesPerSec },
        )
    }

    @Test fun the_chosen_target_interrupts_least_and_waits_less_than_the_full_formula() {
        val report = StringBuilder()
        var worse = 0
        for ((name, trace) in seekTraces) {
            val ad = simulate(trace, seekEverySteps = 450)
            val fx = simulate(trace, seekEverySteps = 450, fixedTarget = 5.0)
            val fu = simulate(trace, seekEverySteps = 450, full = true)
            // Never more interruptions than a fixed target, never more waiting than the full formula.
            if (ad.rebuffers > fx.rebuffers || ad.rebufferRatio > fu.rebufferRatio + 1e-9) worse++
            report.append("%-48s chosen (5 s + 5 s/stall): %d rebuffers, %.2f %%, seek wait %.1f s · fixed 5 s: %d, %.2f %%, %.1f s · full formula on resume: %d, %.2f %%, %.1f s%n".format(
                name, ad.rebuffers, ad.rebufferRatio * 100, ad.seekWait, fx.rebuffers, fx.rebufferRatio * 100, fx.seekWait, fu.rebuffers, fu.rebufferRatio * 100, fu.seekWait))
        }
        println(report)
        assertEquals(0, worse, report.toString())
    }

    @Test fun bursty_traces_meet_the_c6_thresholds() {
        val report = StringBuilder()
        var failures = 0
        for ((name, trace) in traces) {
            val r = simulate(trace)
            val ok = r.startup in 0.0..10.0 && r.rebufferRatio <= 0.01 && (r.avgMultiple < 1.5 || r.rebuffers <= 1)
            if (!ok) failures++
            report.append("%-40s start-up %5.1f s, rebuffer %5.2f %%, %d rebuffers, avg %.2f× %s%n".format(
                name, r.startup, r.rebufferRatio * 100, r.rebuffers, r.avgMultiple, if (ok) "ok" else "FAIL"))
        }
        println(report)
        assertEquals(0, failures, report.toString())
    }
}
