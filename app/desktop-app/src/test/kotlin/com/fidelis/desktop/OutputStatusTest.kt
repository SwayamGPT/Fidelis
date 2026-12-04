package com.fidelis.desktop

import com.fidelis.audio.api.FormatSpec
import com.fidelis.audio.api.PcmEncoding
import com.fidelis.audio.api.VerificationLevel
import com.fidelis.desktop.audio.DesktopOutputAssessor
import com.fidelis.desktop.audio.EngineState
import com.fidelis.desktop.audio.EngineStatus
import com.fidelis.desktop.audio.WasapiNegotiator
import com.fidelis.desktop.audio.WindowsProcessing
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class OutputStatusTest {
    private val src = FormatSpec(96000, PcmEncoding.PCM_24_PACKED, 2, 24)
    private val plan = WasapiNegotiator.planFor(src, src)
    private fun st(state: EngineState = EngineState.RUNNING, exclusive: Boolean = true, rate: Int = 96000, container: Int = 24, valid: Int = 24,
                   processing: WindowsProcessing = WindowsProcessing()) =
        EngineStatus(state, exclusive, rate, container, valid, 2, 960, 0, 0, false, 0, 0, 0, 0, processing)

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

    @Test fun rawGrantedWithNoEffectsKeepsTheClaimAndSaysSo() {
        val s = DesktopOutputAssessor.assess(plan, st(processing = WindowsProcessing(true, true, false, 0)), "{dac}", "USB DAC")
        assertTrue(s.showBitPerfectBadge)
        assertTrue(s.reasons.any { "APOs) bypassed" in it }, s.reasons.toString())
        assertTrue(s.reasons.any { it.startsWith("Raw mode granted") }, s.reasons.toString())
        assertTrue(s.reasons.any { "no audio effects active" in it }, s.reasons.toString())
        assertEquals("Audio engine + APOs bypassed (exclusive) · raw mode granted · 0 active effects",
            DesktopOutputAssessor.processingSummary(WindowsProcessing(true, true, false, 0), true))
    }

    @Test fun rawRefusedIsACaveatNotAFailure() {
        val s = DesktopOutputAssessor.assess(plan, st(processing = WindowsProcessing(false, false, null, null)), "{dac}", "USB DAC")
        assertTrue(s.showBitPerfectBadge, "exclusive already bypasses the APOs")
        assertTrue(s.reasons.any { it == "The endpoint refused raw mode (it does not advertise it): processing inside the driver cannot be ruled out" }, s.reasons.toString())
    }

    @Test fun activeEffectsWithdrawTheClaim() {
        val s = DesktopOutputAssessor.assess(plan, st(processing = WindowsProcessing(true, true, null, 2)), "{dac}", "USB DAC")
        assertFalse(s.showBitPerfectBadge)
        assertEquals("NOT bit-perfect", DesktopOutputAssessor.badge(s))
        assertTrue(s.problems.any { "2 audio effect(s)" in it })
    }

    @Test fun unknownProcessingClaimsNothing() {
        assertEquals(null, DesktopOutputAssessor.processingSummary(WindowsProcessing(), true))
        val s = DesktopOutputAssessor.assess(plan, st(), "{dac}", "USB DAC")
        assertFalse(s.reasons.any { "Raw mode" in it || "refused raw" in it || "effects active" in it }, s.reasons.toString())
    }
}
