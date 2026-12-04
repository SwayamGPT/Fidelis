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
}
