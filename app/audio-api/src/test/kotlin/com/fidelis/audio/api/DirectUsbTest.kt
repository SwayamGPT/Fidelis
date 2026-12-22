package com.fidelis.audio.api

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Raw descriptors of the Headphone Zone x ddHiFi DAC, from the user's USB DAC report (OnePlus, Android 16). */
private val DDHIFI = """
12 01 01 02 ef 02 01 40 cb 06 95 15 01 00 01 02 00 01 09 02 0e 01 03 01 04 a0 32 08 0b 00 02 01
00 20 00 09 04 00 00 00 01 01 20 00 09 24 01 00 02 04 40 00 00 08 24 0a 09 03 07 00 00 11 24 02
01 01 01 00 09 02 03 00 00 00 00 00 00 00 12 24 06 02 01 03 00 00 00 0c 00 00 00 0c 00 00 00 00
0c 24 03 03 02 03 00 02 09 00 00 00 09 04 01 00 00 01 02 20 00 09 04 01 01 01 01 02 20 00 10 24
01 01 00 01 01 00 00 00 02 03 00 00 00 00 06 24 02 01 02 10 07 05 01 0d c0 00 01 08 25 01 00 00
02 02 00 09 04 01 02 01 01 02 20 00 10 24 01 01 00 01 01 00 00 00 02 03 00 00 00 00 06 24 02 01
03 18 07 05 01 0d 20 01 01 08 25 01 00 00 02 02 00 09 04 01 03 01 01 02 20 00 10 24 01 01 00 01
01 00 00 00 02 03 00 00 00 00 06 24 02 01 04 20 07 05 01 0d 80 01 01 08 25 01 00 00 02 02 00 08
0b 02 01 03 00 00 00 09 04 02 00 01 03 00 00 00 09 21 11 01 00 01 22 3f 00 07 05 83 03 40 00 07
""".trim().split(Regex("\\s+")).map { it.toInt(16).toByte() }.toByteArray()

/** The rates the DAC's clock 9 answered GET RANGE with. */
private object DdhifiClock : UsbClockQuery {
    override fun ranges(clockId: Int) = if (clockId == 9) listOf(8000, 16000, 32000, 44100, 48000, 96000, 192000, 384000).map { it..it } else null
    override fun valid(clockId: Int) = true
}

/** A fake feature unit: per-channel volume in 1/256 dB, range -127..0 dB in 1 dB steps, plus mute. */
private class FakeFeatureUnit(val ignoreSets: Boolean = false) : UsbControl {
    val volume = mutableMapOf(1 to 0, 2 to 0)
    var mute = 1
    override fun transfer(requestType: Int, request: Int, value: Int, index: Int, buf: ByteArray, len: Int): Int {
        val sel = value shr 8; val ch = value and 0xFF
        if (index != (2 shl 8)) return -1
        fun put16(o: Int, v: Int) { buf[o] = v.toByte(); buf[o + 1] = (v shr 8).toByte() }
        return when {
            requestType == 0xA1 && request == 0x02 && sel == 2 -> { put16(0, 1); put16(2, -127 * 256); put16(4, 0); put16(6, 256); 8 }
            requestType == 0xA1 && request == 0x01 && sel == 2 -> { put16(0, volume[ch] ?: return -1); 2 }
            requestType == 0x21 && request == 0x01 && sel == 2 -> { if (!ignoreSets) volume[ch] = ((buf[0].toInt() and 0xFF) or (buf[1].toInt() shl 8)); 2 }
            requestType == 0xA1 && request == 0x01 && sel == 1 && ch == 0 -> { buf[0] = mute.toByte(); 1 }
            requestType == 0x21 && request == 0x01 && sel == 1 && ch == 0 -> { if (!ignoreSets) mute = buf[0].toInt(); 1 }
            else -> -1
        }
    }
}

class DirectUsbTest {
    @Test fun ddhifiDescriptorsMatchItsReport() {
        assertEquals(288, DDHIFI.size)
        val d = UsbAudioDescriptors.parse(DDHIFI)
        assertTrue(d.errors.isEmpty(), d.errors.toString())
        assertEquals(2, d.uacVersion)
        assertEquals(listOf(9), d.clockSources.map { it.id })
        val caps = UsbCapabilities.discover(d, DdhifiClock)
        assertEquals(listOf(1, 2, 3), caps.map { it.alternate })
        assertTrue(caps.all { it.syncType == SyncType.SYNC && it.feedbackEndpoint == null && it.unsupported == null })
        assertEquals(listOf(192, 288, 384), caps.map { it.endpointMaxBytes })
        assertEquals(listOf(16, 24, 32), caps.map { it.bitResolution })
        // 48 frames per 125 µs microframe: room for 384 kHz in every alt.
        assertTrue(caps.all { it.endpointMaxBytes / it.frameBytes * 8000 >= 384000 })
        val fu = d.featureUnitFor(1)!!
        assertTrue(fu.channelVolumeWritable && !fu.masterVolumeWritable && fu.masterMuteWritable)
    }

    @Test fun ddhifiChooserNeverResamples() {
        val caps = UsbCapabilities.discover(UsbAudioDescriptors.parse(DDHIFI), DdhifiClock)
        val c = UsbFormatChooser.choose(caps, 44100, 24, 2)
        assertEquals(2, c.capability!!.alternate); assertFalse(c.zeroPadded)
        assertEquals(PcmEncoding.PCM_24_PACKED, c.capability!!.encoding)
        assertEquals(1, UsbFormatChooser.choose(caps, 44100, 16, 2).capability!!.alternate)
        // 88.2 and 176.4 kHz are not offered by this DAC: refused, so the mixer is used instead.
        assertNull(UsbFormatChooser.choose(caps, 88200, 24, 2).capability)
        assertNull(UsbFormatChooser.choose(caps, 176400, 24, 2).capability)
        assertEquals(3, UsbFormatChooser.choose(caps, 384000, 32, 2).capability!!.alternate)
    }

    @Test fun ddhifiProfileMatchesItsFingerprintButIsNotConfirmed() {
        val p = DacProfile.match(DacProfile.BUILT_IN, 0x06cb, 0x1595, DDHIFI)
        assertNotNull(p); assertFalse(p.confirmed)
    }

    @Test fun volumeIsSetVerifiedAndRestored() {
        val ctl = FakeFeatureUnit()
        val v = UsbVolume.discover(ctl, UsbAudioDescriptors.parse(DDHIFI), 1)!!
        assertEquals(listOf(1, 2), v.channels)
        assertEquals(-80.0, v.floorDb); assertEquals(0.0, v.ceilingDb)
        v.saveOriginal()
        assertEquals(-30.0, v.set(-30.0)!!, 0.01)
        assertEquals(-30 * 256, ctl.volume[1]); assertEquals(-30 * 256, ctl.volume[2])
        assertEquals(0, ctl.mute)                       // unmuted
        assertEquals(0.0, v.set(+6.0)!!, 0.01)          // never above 0 dB
        assertEquals(-80.0, v.set(-200.0)!!, 0.01)
        v.restore()
        assertEquals(0, ctl.volume[1]); assertEquals(1, ctl.mute)
    }

    @Test fun nativeDsdNeedsAnExactIdentity() {
        val table = listOf(NativeDsdIdentity(0x16d0, 0x071a, 2, 0x0199, NativeDsdEncoding.U32_LE))
        assertNotNull(NativeDsdIdentity.match(table, 0x16d0, 0x071a, 2, 0x0199))
        assertNull(NativeDsdIdentity.match(table, 0x16d0, 0x071a, 2, 0x0203))          // other firmware
        assertNull(NativeDsdIdentity.match(table, 0x16d0, 0x071a, 1, 0x0199))          // other alt setting
        assertNull(NativeDsdIdentity.match(NativeDsdIdentity.KNOWN, 0x06cb, 0x1595, 2, 1))   // the ddHiFi: no
    }

    @Test fun volumeIsOnlyEverLowered() {
        val ctl = FakeFeatureUnit()
        ctl.volume[1] = -50 * 256; ctl.volume[2] = -10 * 256          // left already quieter than the start level
        val v = UsbVolume.discover(ctl, UsbAudioDescriptors.parse(DDHIFI), 1)!!
        assertEquals(-40.0, v.lowerTo(-40.0)!!, 0.01)
        assertEquals(-50 * 256, ctl.volume[1])                         // kept, never raised
        assertEquals(-40 * 256, ctl.volume[2])                         // lowered
        assertEquals(0, ctl.mute)                                       // unmuted and verified
        ctl.volume[1] = -60 * 256; ctl.volume[2] = -60 * 256           // knob turned down between songs
        assertEquals(-60.0, v.lowerTo(-30.0)!!, 0.01)                   // the lower level wins
    }

    @Test fun volumeThatDoesNotReadBackIsRejected() {
        val v = UsbVolume.discover(FakeFeatureUnit(ignoreSets = true), UsbAudioDescriptors.parse(DDHIFI), 1)!!
        assertNull(v.set(-30.0))
    }

    private fun stats(interrupted: Boolean = false, urbErrors: Long = 0) =
        UsbStreamStats(2, 1000, 1000, 990, 984, 10, 8820, if (interrupted) 1 else 0, urbErrors, 0, 120, 0, 1, interrupted, 125, 64)

    private fun setup(confirmed: Boolean, readback: Int? = 44100): DirectUsbSetup {
        val caps = UsbCapabilities.discover(UsbAudioDescriptors.parse(DDHIFI), DdhifiClock)
        val c = UsbFormatChooser.choose(caps, 44100, 24, 2)
        return DirectUsbSetup("ddHiFi", c.capability!!, c, 44100, readback, -30.0, confirmed)
    }

    private val plan = FormatSpec(44100, PcmEncoding.PCM_24_PACKED, 2, 24).let { OutputPlan(OutputMode.DIRECT_USB, it, it, MixerSelection.None("direct"), "Direct USB") }

    @Test fun badgeNeedsEveryFactAndAConfirmedProfile() {
        val unconfirmed = DirectUsbAssessor.assess(plan, setup(confirmed = false), stats())
        assertFalse(unconfirmed.showBitPerfectBadge)
        assertEquals("Direct USB · experimental · 24/44.1 · not resampled", unconfirmed.badge)
        assertEquals(VerificationLevel.DEVICE_CONFIRMED, unconfirmed.level)

        val ok = DirectUsbAssessor.assess(plan, setup(confirmed = true), stats())
        assertTrue(ok.showBitPerfectBadge); assertEquals("BIT-PERFECT · DIRECT USB VERIFIED", ok.badge)
        assertTrue(ok.reasons.any { it.startsWith("Not proven") })

        val underrun = DirectUsbAssessor.assess(plan, setup(confirmed = true), stats(interrupted = true))
        assertFalse(underrun.showBitPerfectBadge); assertEquals("Direct USB · interrupted", underrun.badge)

        assertFalse(DirectUsbAssessor.assess(plan, setup(confirmed = true), stats(urbErrors = 2)).showBitPerfectBadge)
        assertFalse(DirectUsbAssessor.assess(plan, setup(confirmed = true, readback = 48000), stats()).showBitPerfectBadge)
        assertFalse(DirectUsbAssessor.assess(plan, setup(confirmed = true, readback = null), stats()).showBitPerfectBadge)
    }

    @Test fun ddhifiCannotDoDsd() {
        val caps = UsbCapabilities.discover(UsbAudioDescriptors.parse(DDHIFI), DdhifiClock)
        assertEquals("no native DSD setting; DoP not possible (needs 24-bit at 176.4 or 352.8 kHz)", DopPacker.support(caps))
    }

    @Test fun softwareVolumeAndFeedbackLossWithdrawTheClaim() {
        val sw = DirectUsbAssessor.assess(plan, setup(confirmed = true).copy(volumeDb = null, softwareVolumeDb = -20.0), stats())
        assertFalse(sw.showBitPerfectBadge); assertEquals("Direct USB · software volume", sw.badge)
        val unity = DirectUsbAssessor.assess(plan, setup(confirmed = true).copy(volumeDb = null, softwareVolumeDb = 0.0), stats())
        assertTrue(unity.showBitPerfectBadge)
        val lost = DirectUsbAssessor.assess(plan, setup(confirmed = true), stats().copy(feedbackKind = 1, feedbackLost = true, feedbackRateHz = 44100.0))
        assertFalse(lost.showBitPerfectBadge); assertEquals("Direct USB · feedback lost", lost.badge)
        val rec = DirectUsbAssessor.assess(plan, setup(confirmed = true), stats().copy(state = 8, recoveries = 1))
        assertTrue(rec.reasons.any { "Recovered from 1" in it })
    }
}
