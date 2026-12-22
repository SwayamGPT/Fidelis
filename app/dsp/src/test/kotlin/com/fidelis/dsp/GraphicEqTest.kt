package com.fidelis.dsp

import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class GraphicEqTest {
    @Test fun presetsRoundTripAndNeverClip() {
        for ((name, gains) in GraphicEq.PRESETS) {
            val p = GraphicEq.preset(gains)
            assertEquals(gains, GraphicEq.gainsOf(p), name)
            assertTrue(p.preampDb <= -p.maxBoostDb() + 1e-9, "$name: preamp ${p.preampDb} must cover boost ${p.maxBoostDb()}")
        }
        assertEquals(0.0, GraphicEq.preset(List(10) { 0.0 }).preampDb)
    }

    @Test fun gainsAreClampedAndOtherPresetsAreNotGraphic() {
        assertEquals(12.0, GraphicEq.gainsOf(GraphicEq.preset(List(10) { 40.0 }))!!.first())
        assertNull(GraphicEq.gainsOf(EqPreset("AutoEQ HD650", -6.0, listOf(EqFilter(FilterType.PEAKING, 100.0, 3.0)))))
    }

    @Test fun turningItOnAndOffOnlyTouchesTheEq() {
        val on = GraphicEq.apply(DspSettings(), GraphicEq.PRESETS[1].second, true)
        assertTrue(on.enabled && on.active)
        val off = GraphicEq.apply(on, GraphicEq.PRESETS[1].second, false)
        assertNull(off.preset)
    }
}
