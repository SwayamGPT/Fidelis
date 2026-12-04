package com.fidelis.desktop

import com.fidelis.audio.api.FormatSpec
import com.fidelis.audio.api.PcmEncoding
import com.fidelis.audio.api.VerificationLevel
import com.fidelis.desktop.audio.DesktopOutputAssessor
import com.fidelis.desktop.audio.EngineState
import com.fidelis.desktop.audio.EngineStatus
import com.fidelis.desktop.audio.WasapiNegotiator
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class OutputStatusTest {
    private val src = FormatSpec(96000, PcmEncoding.PCM_24_PACKED, 2, 24)
    private val plan = WasapiNegotiator.planFor(src, src)
    private fun st(state: EngineState = EngineState.RUNNING, exclusive: Boolean = true, rate: Int = 96000, container: Int = 24, valid: Int = 24) =
        EngineStatus(state, exclusive, rate, container, valid, 2, 960, 0, 0, false, 0, 0, 0, 0)

    @Test fun exclusiveAtTheExactFormatIsConfirmed() {
        val s = DesktopOutputAssessor.assess(plan, st(), "{dac}", "USB DAC")
        assertEquals(VerificationLevel.FRAMEWORK_CONFIRMED, s.level)
        assertTrue(s.showBitPerfectBadge)
        assertEquals("BIT-PERFECT · WASAPI exclusive", DesktopOutputAssessor.badge(s))
    }

    @Test fun anyMismatchWithdrawsTheClaim() {
        for (bad in listOf(st(rate = 48000), st(container = 32), st(exclusive = false), st(state = EngineState.DEVICE_INVALIDATED))) {
            val s = DesktopOutputAssessor.assess(plan, bad, "{dac}", "USB DAC")
            assertFalse(s.showBitPerfectBadge, bad.toString())
            assertEquals(VerificationLevel.NONE, s.level)
            assertEquals("NOT bit-perfect", DesktopOutputAssessor.badge(s))
        }
    }

    @Test fun simulatedDeviceIsNeverBitPerfect() {
        val s = DesktopOutputAssessor.assess(plan, st(), "null", "Null device")
        assertFalse(s.showBitPerfectBadge)
        assertEquals("Simulated output", DesktopOutputAssessor.badge(s))
    }
}
