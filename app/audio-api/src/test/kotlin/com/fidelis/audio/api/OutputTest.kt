package com.fidelis.audio.api

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class OutputTest {
    private val src = FormatSpec(96_000, PcmEncoding.PCM_24_PACKED, 2, 24)
    private fun cand(rate: Int, enc: PcmEncoding, bp: Boolean = true) =
        MixerCandidate(rate, enc, enc.androidConstant, CHANNEL_OUT_STEREO, 2, bp)

    private val bpThread = OutputThread("h", "AudioOut_2D", "BIT_PERFECT", 8, 96_000, "AUDIO_FORMAT_PCM_24_BIT_PACKED", 2, false, "AUDIO_DEVICE_OUT_USB_HEADSET")

    private fun obs(plan: OutputPlan, flinger: FlingerParse? = FlingerParse(listOf(bpThread), false), dac: Int? = null, routed: Boolean? = true) =
        OutputObservation(plan, "DDHiFi", true, true, 96_000, plan.trackFormat.encoding, 96_000, routed, flinger, dac, if (dac != null) "UAC2 clock" else null)

    @Test fun mixerModeSaysWhatTheDacIsSent() {
        // A phone without a bit-perfect mixer (as on the user's OnePlus): only the plain mixer.
        val plan = OutputPlanner.plan(src, emptyList(), usbDacPresent = true)
        assertEquals(OutputMode.SHARED, plan.mode)
        fun mixer(rate: Int, fmt: String) = OutputThread("h", "AudioOut_D", "MIXER", 0, rate, fmt, 2, false, "AUDIO_DEVICE_OUT_USB_HEADSET")
        val same = OutputAssessor.assess(obs(plan, FlingerParse(listOf(mixer(96_000, "AUDIO_FORMAT_PCM_24_BIT_PACKED")), false)))
        assertEquals("Android mixer · 24/96 · not resampled", same.badge)
        assertFalse(same.showBitPerfectBadge)
        val resampled = OutputAssessor.assess(obs(plan, FlingerParse(listOf(mixer(48_000, "AUDIO_FORMAT_PCM_16_BIT")), false)))
        assertEquals("Android mixer · resampled to 48 kHz", resampled.badge)
        assertTrue(resampled.reasons.any { "48000 Hz" in it })
        val reduced = OutputAssessor.assess(obs(plan, FlingerParse(listOf(mixer(96_000, "AUDIO_FORMAT_PCM_16_BIT")), false)))
        assertEquals("Android mixer · reduced to 16-bit · not resampled", reduced.badge)
        // No DUMP permission: no claim either way.
        assertEquals("Android mixer", OutputAssessor.assess(obs(plan, null)).badge)
    }

    @Test fun exactPlanFrameworkConfirmed() {
        val plan = OutputPlanner.plan(src, listOf(cand(96_000, PcmEncoding.PCM_24_PACKED)), true)
        assertEquals(OutputMode.BIT_PERFECT, plan.mode)
        val s = OutputAssessor.assess(obs(plan))
        assertEquals(VerificationLevel.FRAMEWORK_CONFIRMED, s.level)
        assertTrue(s.showBitPerfectBadge)
        assertEquals("BIT-PERFECT · Android confirmed", s.badge)
    }

    @Test fun dacRateUpgradesToDeviceConfirmed() {
        val plan = OutputPlanner.plan(src, listOf(cand(96_000, PcmEncoding.PCM_24_PACKED)), true)
        assertEquals(VerificationLevel.DEVICE_CONFIRMED, OutputAssessor.assess(obs(plan, dac = 96_000)).level)
        val wrong = OutputAssessor.assess(obs(plan, dac = 48_000))
        assertFalse(wrong.showBitPerfectBadge); assertEquals("NOT bit-perfect", wrong.badge)
    }

    @Test fun requestAloneIsNeverABadge() {
        val plan = OutputPlanner.plan(src, listOf(cand(96_000, PcmEncoding.PCM_24_PACKED)), true)
        val s = OutputAssessor.assess(obs(plan, flinger = null))
        assertEquals(VerificationLevel.REQUESTED_ONLY, s.level)
        assertFalse(s.showBitPerfectBadge)
        assertEquals("Bit-perfect requested · unconfirmed", s.badge)
    }

    @Test fun widenedContainerIsPadded() {
        val plan = OutputPlanner.plan(src, listOf(cand(96_000, PcmEncoding.PCM_32)), true)
        assertEquals(OutputMode.BIT_PERFECT_PADDED, plan.mode)
        assertEquals(PcmEncoding.PCM_32, plan.trackFormat.encoding)
    }

    @Test fun noOfferMeansSharedWithReason() {
        val plan = OutputPlanner.plan(src, listOf(cand(48_000, PcmEncoding.PCM_24_PACKED)), true)
        assertEquals(OutputMode.SHARED, plan.mode)
        assertTrue(plan.reason.contains("96000"))
        assertEquals(OutputMode.SHARED, OutputPlanner.plan(src, emptyList(), usbDacPresent = false).mode)
        assertEquals(OutputMode.DSP, OutputPlanner.plan(src, emptyList(), true, dspActive = true).mode)
    }

    @Test fun routingAwayWithdrawsClaim() {
        val plan = OutputPlanner.plan(src, listOf(cand(96_000, PcmEncoding.PCM_24_PACKED)), true)
        val s = OutputAssessor.assess(obs(plan, routed = false))
        assertEquals(VerificationLevel.NONE, s.level)
        assertTrue(s.problems.any { it.contains("routed") })
    }

    @Test fun standbyOrWrongRateThreadIsNotConfirmation() {
        val plan = OutputPlanner.plan(src, listOf(cand(96_000, PcmEncoding.PCM_24_PACKED)), true)
        val s = OutputAssessor.assess(obs(plan, flinger = FlingerParse(listOf(bpThread.copy(sampleRate = 48_000)), false)))
        assertFalse(s.showBitPerfectBadge)
    }
}
