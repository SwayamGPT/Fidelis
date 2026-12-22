package com.fidelis.desktop

import com.fidelis.audio.api.FormatSpec
import com.fidelis.audio.api.OutputMode
import com.fidelis.audio.api.PcmEncoding
import com.fidelis.desktop.audio.FormatProber
import com.fidelis.desktop.audio.FormatRefusedException
import com.fidelis.desktop.audio.WasapiNegotiator
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class NegotiatorTest {
    /** A device that accepts only [accepts] (container, valid) pairs. */
    private class FakeDevice(val accepts: Set<Pair<Int, Int>>) : FormatProber {
        override var deviceId: String? = "dac"
        var open: FormatSpec? = null
        var queued = false
        val tried = mutableListOf<FormatSpec>()
        override fun currentFormat() = open
        override fun busy() = queued
        override fun tryOpen(format: FormatSpec): Boolean {
            tried += format
            return ((format.encoding.containerBits to format.sourceBits) in accepts).also { if (it) open = format }
        }
        override fun lastMessage() = "AUDCLNT_E_UNSUPPORTED_FORMAT"
    }

    private val cd = FormatSpec(44100, PcmEncoding.PCM_16, 2, 16)
    private val hires = FormatSpec(96000, PcmEncoding.PCM_24_PACKED, 2, 24)

    @Test fun exactFormatFirst() {
        val dev = FakeDevice(setOf(16 to 16, 24 to 24, 32 to 32))
        val p = WasapiNegotiator(dev).plan(cd)
        assertEquals(OutputMode.BIT_PERFECT, p.mode)
        assertEquals(cd, p.trackFormat)
        assertEquals(1, dev.tried.size)
    }

    @Test fun paddedWhenTheDacOnlyTakes32Bit() {
        val dev = FakeDevice(setOf(32 to 24))
        val p = WasapiNegotiator(dev).plan(hires)
        assertEquals(OutputMode.BIT_PERFECT_PADDED, p.mode)
        assertEquals(FormatSpec(96000, PcmEncoding.PCM_32, 2, 24), p.trackFormat)
        assertEquals(96000, p.trackFormat.sampleRate, "never resampled")
    }

    @Test fun validBitsEqualContainerFallback() {
        val dev = FakeDevice(setOf(32 to 32))
        val p = WasapiNegotiator(dev).plan(cd)
        assertEquals(FormatSpec(44100, PcmEncoding.PCM_32, 2, 32), p.trackFormat)
        assertEquals(OutputMode.BIT_PERFECT_PADDED, p.mode)
    }

    @Test fun refusalIsExplicit() {
        val dev = FakeDevice(emptySet())
        val e = assertFailsWith<FormatRefusedException> { WasapiNegotiator(dev).plan(cd) }
        assertTrue("does not resample" in e.message!!, e.message)
        assertEquals(WasapiNegotiator.candidates(cd).size, dev.tried.size)
    }

    @Test fun neverProbesWhileAudioIsQueued() {
        val dev = FakeDevice(setOf(16 to 16, 24 to 24))
        val n = WasapiNegotiator(dev)
        n.plan(cd)
        dev.queued = true
        dev.tried.clear()
        // Open format carries the source: reused (gapless). Different rate: a guess, no probe.
        assertEquals(cd, n.plan(cd).trackFormat)
        assertEquals(hires, n.plan(hires).trackFormat)
        assertTrue(dev.tried.isEmpty())
    }

    @Test fun resultsAreCachedPerDevice() {
        val dev = FakeDevice(setOf(32 to 24))
        val n = WasapiNegotiator(dev)
        n.plan(hires); dev.open = null; dev.tried.clear()
        n.plan(hires)
        assertTrue(dev.tried.isEmpty())
        dev.deviceId = "other"
        n.plan(hires)
        assertTrue(dev.tried.isNotEmpty())
    }

    @Test fun candidateLadder() {
        assertEquals(listOf("16/16", "16/24", "24/24", "16/32", "32/32"),
            WasapiNegotiator.candidates(cd).map { "${it.sourceBits}/${it.encoding.containerBits}" })
        assertEquals(listOf("20/24", "24/24", "20/32", "32/32"),
            WasapiNegotiator.candidates(FormatSpec(48000, PcmEncoding.PCM_24_PACKED, 2, 20)).map { "${it.sourceBits}/${it.encoding.containerBits}" })
    }

    @Test fun dspPlansDitheredIntegerAtTheSourceRate() {
        val dev = FakeDevice(setOf(32 to 24, 16 to 16))
        val eq = com.fidelis.dsp.DspSettings(enabled = true, preset = com.fidelis.dsp.EqPreset("x", -3.0))
        val p = WasapiNegotiator(dev) { eq }.plan(cd)
        assertEquals(OutputMode.DSP, p.mode)
        assertEquals(FormatSpec(44100, PcmEncoding.PCM_32, 2, 24), p.trackFormat)
        assertTrue("TPDF dither" in p.reason, p.reason)
    }

    @Test fun dspMayResampleToARateTheDeviceAccepts() {
        val dev = object : FormatProber {
            override var deviceId: String? = "dac"
            val tried = mutableListOf<FormatSpec>()
            override fun currentFormat(): FormatSpec? = null
            override fun busy() = false
            override fun tryOpen(format: FormatSpec) = (format.sampleRate == 48_000 && format.encoding == PcmEncoding.PCM_32).also { tried += format }
            override fun lastMessage() = "refused"
        }
        val eq = com.fidelis.dsp.DspSettings(enabled = true, preset = com.fidelis.dsp.EqPreset("x", -3.0))
        val p = WasapiNegotiator(dev) { eq }.plan(cd)
        assertEquals(48_000, p.trackFormat.sampleRate)
        assertTrue("resampled to 48000 Hz" in p.reason, p.reason)
        // Without DSP the same device is an explicit refusal: the bit-perfect path never resamples.
        assertFailsWith<FormatRefusedException> { WasapiNegotiator(dev).plan(cd) }
    }

    @Test fun probingSkipsRefusedFormatsWithoutOpening() {
        val dev = object : FormatProber {
            override var deviceId: String? = "dac"
            val opened = mutableListOf<FormatSpec>()
            override fun currentFormat(): FormatSpec? = null
            override fun busy() = false
            override fun tryOpen(format: FormatSpec): Boolean { opened += format; return true }
            override fun lastMessage() = ""
            // Only 24-in-32 is accepted (a typical USB driver).
            override fun probe(format: FormatSpec) = format.encoding.containerBits == 32 && format.sourceBits == 24
        }
        val p = WasapiNegotiator(dev).plan(hires)
        assertEquals(PcmEncoding.PCM_32, p.trackFormat.encoding)
        assertEquals(1, dev.opened.size, "only the accepted format is opened")
    }

    @Test fun sharedFallbackOnlyWhenAllowedAndReportedAsMixer() {
        class Dev(override val sharedFallback: Boolean) : FormatProber {
            override var deviceId: String? = "dac"
            var sharedOpened: FormatSpec? = null
            override fun currentFormat(): FormatSpec? = null
            override fun busy() = false
            override fun tryOpen(format: FormatSpec) = false
            override fun lastMessage() = "refused"
            override fun tryOpenShared(format: FormatSpec): Boolean { sharedOpened = format; return true }
        }
        assertFailsWith<com.fidelis.desktop.audio.FormatRefusedException> { WasapiNegotiator(Dev(false)).plan(cd) }
        val d = Dev(true)
        val p = WasapiNegotiator(d).plan(cd)
        assertEquals(OutputMode.SHARED, p.mode)
        assertEquals(cd, d.sharedOpened)
    }
}
