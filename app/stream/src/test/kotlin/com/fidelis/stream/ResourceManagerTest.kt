package com.fidelis.stream

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** C6 §4 and C7: stream weights, fairness, background limits, optional work. */
class ResourceManagerTest {
    private class Clock { var t = 0L; fun advance(s: Long) { t += s * 1_000_000_000 } }

    @Test fun the_stream_with_least_headroom_gets_weight_three_and_nobody_starves() {
        var a = 0.4; var b = 2.0
        val m = ResourceManager()
        m.register("a") { a }; m.register("b") { b }
        assertEquals(mapOf("a" to 3, "b" to 1), m.weights())
        val turns = (0 until 400).map { m.nextTurn() }
        assertEquals(300, turns.count { it == "a" })
        assertEquals(100, turns.count { it == "b" }, "the other stream keeps a quarter of the turns")
        a = 3.0; b = 0.1
        assertEquals(mapOf("a" to 1, "b" to 3), m.weights(), "priority follows the lowest headroom")
        m.unregister("b")
        assertEquals(mapOf("a" to 1), m.weights(), "a single stream: no boost needed")
        m.unregister("a"); assertNull(m.nextTurn())
    }

    @Test fun background_drops_to_the_degraded_limit_and_recovers_after_ten_healthy_seconds() {
        val c = Clock(); var h = 2.0
        val m = ResourceManager(c::t)
        m.register("s") { h }
        assertFalse(m.backgroundLimit().degraded)
        h = 0.5
        val l = m.backgroundLimit()
        assertTrue(l.degraded); assertEquals(64L * 1024, l.downBytesPerSecond); assertEquals(32L * 1024, l.upBytesPerSecond)
        h = 1.5
        c.advance(5); assertTrue(m.backgroundLimit().degraded, "not before 10 s healthy")
        c.advance(6); assertTrue(m.backgroundLimit().degraded, "the 10 s count starts at the first healthy check")
        c.advance(10); assertFalse(m.backgroundLimit().degraded)
        h = 0.9; m.backgroundLimit(); h = 1.2; c.advance(9)
        assertTrue(m.backgroundLimit().degraded, "a dip restarts the count")
    }

    @Test fun analysis_and_model_work_wait_while_playback_or_a_stream_struggles() {
        var h = 2.0
        val m = ResourceManager()
        m.register("s") { h }
        assertTrue(m.allow(ResourceManager.Work.ANALYSIS) && m.allow(ResourceManager.Work.MODEL))
        m.setPlaybackUnstable(true)
        assertFalse(m.allow(ResourceManager.Work.ANALYSIS)); assertFalse(m.allow(ResourceManager.Work.MODEL))
        m.setPlaybackUnstable(false); h = 0.2
        assertFalse(m.allow(ResourceManager.Work.ANALYSIS), "a stream under target: optional work waits")
    }
}
