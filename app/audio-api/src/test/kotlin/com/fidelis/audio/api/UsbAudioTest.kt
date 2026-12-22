package com.fidelis.audio.api

import java.io.ByteArrayOutputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Builds USB Audio descriptor sets byte by byte, the way a DAC's firmware lays them out. */
private class Desc {
    private val out = ByteArrayOutputStream()
    fun d(type: Int, vararg body: Int) = apply { out.write(body.size + 2); out.write(type); body.forEach { out.write(it and 0xFF) } }
    fun iface(num: Int, alt: Int, eps: Int, sub: Int, proto: Int) = d(0x04, num, alt, eps, 0x01, sub, proto, 0)
    fun cs(vararg body: Int) = d(0x24, *body)
    fun ep(addr: Int, attr: Int, maxPacket: Int, interval: Int, synch: Int? = null) =
        if (synch == null) d(0x05, addr, attr, maxPacket and 0xFF, maxPacket shr 8, interval)
        else d(0x05, addr, attr, maxPacket and 0xFF, maxPacket shr 8, interval, 0, synch)
    fun csEp(vararg body: Int) = d(0x25, *body)
    fun bytes(): ByteArray = out.toByteArray()
}

private fun w(v: Int) = intArrayOf(v and 0xFF, v shr 8)
private fun t3(v: Int) = intArrayOf(v and 0xFF, (v shr 8) and 0xFF, v shr 16)
private fun dw(v: Int) = intArrayOf(v and 0xFF, (v shr 8) and 0xFF, (v shr 16) and 0xFF, (v ushr 24) and 0xFF)

/** A typical UAC2 dongle: clock 0x29 (or a selector), USB streaming terminal 2 → FU 0x0A → output 3; 16 and 24-bit alts, async with feedback. */
private fun uac2(selector: Boolean = false, feedback: Boolean = true, featureUnit: Boolean = true, highBandwidth: Boolean = false): ByteArray = Desc().apply {
    iface(0, 0, 0, 1, 0x20)
    cs(0x01, *w(0x0200), 0x08, *w(0), 0)                                   // AC header (abbreviated)
    cs(0x0A, 0x29, 0x03, 0x07, 0, 0)                                        // clock source 0x29: internal programmable, freq r/w, validity read
    if (selector) cs(0x0B, 0x28, 2, 0x29, 0x2A, 0x03, 0)                    // selector 0x28: inputs 0x29, 0x2A
    if (selector) cs(0x0A, 0x2A, 0x03, 0x07, 0, 0)
    val clockForTerminal = if (selector) 0x28 else 0x29
    cs(0x02, 0x02, *w(0x0101), 0, clockForTerminal, 2, *dw(0x3), 0, *w(0), 0)     // input terminal 2: USB streaming
    if (featureUnit) cs(0x06, 0x0A, 0x02, *dw(0x0F), *dw(0), *dw(0), 0)    // FU 0x0A: master mute+volume r/w
    cs(0x03, 0x03, *w(0x0302), 0, if (featureUnit) 0x0A else 0x02, clockForTerminal, *w(0), 0) // output terminal 3: headphones
    iface(1, 0, 0, 2, 0x20)                                                 // zero-bandwidth alt 0
    for ((alt, bits) in listOf(1 to 16, 2 to 24)) {
        val slot = if (bits == 16) 2 else 4
        iface(1, alt, if (feedback) 2 else 1, 2, 0x20)
        cs(0x01, 0x02, 0, 0x01, *dw(0x1), 2, *dw(0x3), 0)                  // AS_GENERAL: terminal 2, Type I, PCM, 2 ch
        cs(0x02, 0x01, slot, bits)                                          // FORMAT_TYPE I
        val mp = if (highBandwidth) (1 shl 11) or 0x200 else 0x188
        ep(0x01, 0x05, mp, 1)                                               // ISO OUT, async
        csEp(0x01, 0, 0, 0, 0, 0)
        if (feedback) ep(0x81, 0x11, 4, 4)                                  // ISO IN, feedback usage
    }
}.bytes()

/** A UAC1 dongle: discrete 44.1/48 kHz, 16-bit, adaptive. */
private fun uac1(continuous: Boolean = false): ByteArray = Desc().apply {
    iface(0, 0, 0, 1, 0x00)
    cs(0x01, *w(0x0100), *w(0), 1, 1)
    cs(0x02, 0x01, *w(0x0101), 0, 2, *w(3), 0, 0)
    cs(0x06, 0x02, 0x01, 1, 0x03, 0x00, 0x00, 0)                            // FU 2: control size 1, master mute+volume
    cs(0x03, 0x03, *w(0x0302), 0, 0x02, 0)
    iface(1, 0, 0, 2, 0x00)
    iface(1, 1, 1, 2, 0x00)
    cs(0x01, 0x01, 1, *w(0x0001))                                           // AS_GENERAL: terminal 1, PCM
    if (continuous) cs(0x02, 0x01, 2, 2, 16, 0, *t3(8000), *t3(96000))
    else cs(0x02, 0x01, 2, 2, 16, 2, *t3(44100), *t3(48000))
    ep(0x01, 0x09, 0xC8, 1, synch = 0)                                      // ISO OUT adaptive
    csEp(0x01, 0x01, 0, 0, 0)
}.bytes()


/** A UAC2 DAC with an asynchronous OUT endpoint and no feedback endpoint, plus a capture
 *  interface whose IN data endpoint is marked "implicit feedback data". */
private fun uac2Implicit(): ByteArray = Desc().apply {
    iface(0, 0, 0, 1, 0x20)
    cs(0x01, *w(0x0200), 0x08, *w(0), 0)
    cs(0x0A, 0x29, 0x03, 0x07, 0, 0)
    cs(0x02, 0x02, *w(0x0101), 0, 0x29, 2, *dw(0x3), 0, *w(0), 0)
    cs(0x03, 0x03, *w(0x0302), 0, 0x02, 0x29, *w(0), 0)
    iface(1, 0, 0, 2, 0x20)
    iface(1, 1, 1, 2, 0x20)
    cs(0x01, 0x02, 0, 0x01, *dw(0x1), 2, *dw(0x3), 0)
    cs(0x02, 0x01, 4, 24)
    ep(0x01, 0x05, 0x188, 1)                                                // ISO OUT async, no feedback
    iface(2, 0, 0, 2, 0x20)
    iface(2, 1, 1, 2, 0x20)
    cs(0x01, 0x05, 0, 0x01, *dw(0x1), 2, *dw(0x3), 0)
    cs(0x02, 0x01, 4, 24)
    ep(0x82, 0x25, 0x188, 1)                                                // ISO IN async, implicit feedback data
}.bytes()

private class FakeClock(val ranges: Map<Int, List<IntRange>> = mapOf(0x29 to listOf(44100..44100, 48000..48000, 96000..96000, 192000..192000)),
                        val selected: Int = 1, val validity: Boolean? = true) : UsbClockQuery {
    override fun selectorInput(selectorId: Int) = selected
    override fun ranges(clockId: Int) = ranges[clockId]
    override fun valid(clockId: Int) = validity
}

class UsbAudioTest {
    @Test fun uac2DongleIsDescribed() {
        val d = UsbAudioDescriptors.parse(uac2())
        assertEquals(2, d.uacVersion); assertTrue(d.errors.isEmpty(), d.errors.toString())
        assertEquals(listOf(0x29), d.clockSources.map { it.id })
        assertEquals(2, d.altSettings.size)
        val a = d.altSettings.first { it.alternate == 2 }
        assertEquals(4, a.subslotBytes); assertEquals(24, a.bitResolution); assertEquals(2, a.channels)
        assertEquals(SyncType.ASYNC, a.dataEndpoint!!.syncType)
        assertEquals(0x81, a.feedbackEndpoint!!.address)
        assertTrue(d.featureUnitFor(2)!!.masterVolumeWritable)
    }

    @Test fun capabilitiesAndChooser() {
        val caps = UsbCapabilities.discover(UsbAudioDescriptors.parse(uac2()), FakeClock())
        assertTrue(caps.all { it.unsupported == null }, caps.map { it.unsupported }.toString())
        val exact = UsbFormatChooser.choose(caps, 96000, 24, 2)
        assertEquals(2, exact.capability!!.alternate); assertEquals(PcmEncoding.PCM_32, exact.capability!!.encoding)
        val sixteen = UsbFormatChooser.choose(caps, 44100, 16, 2)
        assertEquals(1, sixteen.capability!!.alternate); assertFalse(sixteen.zeroPadded)
        // 20-bit source: carried zero-padded in the 24-bit alt.
        assertTrue(UsbFormatChooser.choose(caps, 48000, 20, 2).zeroPadded)
        // Unsupported rate: refused, never resampled.
        val none = UsbFormatChooser.choose(caps, 88200, 24, 2)
        assertNull(none.capability); assertTrue(none.explanation.last().contains("never resamples"))
        // 32-bit source: no truncation.
        assertNull(UsbFormatChooser.choose(caps, 96000, 32, 2).capability)
    }

    @Test fun clockSelectorIsFollowedAndValidityChecked() {
        val d = UsbAudioDescriptors.parse(uac2(selector = true))
        val two = FakeClock(ranges = mapOf(0x2A to listOf(48000..48000)), selected = 2)
        val caps = UsbCapabilities.discover(d, two)
        assertEquals(listOf(0x28, 0x2A), caps.first().clockPath)
        assertTrue(caps.first().supports(48000)); assertFalse(caps.first().supports(44100))
        val invalid = UsbCapabilities.discover(d, FakeClock(validity = false))
        assertTrue(invalid.all { it.unsupported?.contains("not valid") == true })
    }

    @Test fun asyncWithoutFeedbackIsRejected() {
        val caps = UsbCapabilities.discover(UsbAudioDescriptors.parse(uac2(feedback = false)), FakeClock())
        assertTrue(caps.all { it.unsupported == "asynchronous endpoint without a feedback endpoint" })
        assertNull(UsbFormatChooser.choose(caps, 48000, 24, 2).capability)
    }

    @Test fun noFeatureUnitMeansNoHardwareVolume() {
        val d = UsbAudioDescriptors.parse(uac2(featureUnit = false))
        assertNull(d.featureUnitFor(2))
    }

    @Test fun highBandwidthPacketSize() {
        val ep = UsbAudioDescriptors.parse(uac2(highBandwidth = true)).altSettings.first().dataEndpoint!!
        assertEquals(0x200 * 2, ep.maxBytes)
        assertEquals(125, ep.serviceIntervalUs(highSpeed = true))
        assertEquals(1000, ep.serviceIntervalUs(highSpeed = false))
    }

    @Test fun uac1DiscreteAndContinuousRates() {
        val d = UsbAudioDescriptors.parse(uac1())
        assertEquals(1, d.uacVersion)
        val caps = UsbCapabilities.discover(d)
        assertEquals(listOf(44100..44100, 48000..48000), caps.single().rates)
        assertEquals(SyncType.ADAPTIVE, caps.single().syncType)
        assertTrue(d.featureUnits.single().masterVolumeWritable)
        val cont = UsbCapabilities.discover(UsbAudioDescriptors.parse(uac1(continuous = true))).single()
        assertTrue(cont.supports(88200)); assertFalse(cont.supports(176400))
    }

    @Test fun malformedDescriptorsAreRejectedSafely() {
        val good = uac2()
        // Truncated mid-descriptor, a zero length, and a length running past the end.
        for (bad in listOf(good.copyOf(good.size - 3), good.copyOf(40).also { it[9] = 0 }, byteArrayOf(9, 4, 0, 0))) {
            val d = UsbAudioDescriptors.parse(bad)
            assertTrue(d.errors.isNotEmpty())
        }
        assertTrue(UsbAudioDescriptors.parse(ByteArray(0)).altSettings.isEmpty())
    }

    @Test fun isoScheduleDeliversExactlyTheRate() {
        for (rate in listOf(44100, 48000, 88200, 96000, 176400, 192000)) for ((hs, iv) in listOf(true to 1, true to 2, true to 4, false to 1)) {
            val us = UsbEndpoint(1, 5, 512, iv).serviceIntervalUs(hs)
            val s = IsoSchedule(rate, us)
            val seconds = 10
            val total = (0 until s.packetsPerSecond * seconds).sumOf { s.nextFrames().toLong() }
            assertEquals(rate.toLong() * seconds, total, "rate $rate hs=$hs interval=$iv")
        }
    }

    @Test fun feedbackDecodingBySpeedWithPlausibilityCheck() {
        // High speed 16.16: 44.1 kHz / 8000 microframes = 5.5125 frames per microframe.
        val hs = dw((5.5125 * 65536).toInt()).map { it.toByte() }.toByteArray()
        assertEquals(5.5125, UsbFeedback.decode(hs, 4, true, 44100, 125)!!, 1e-3)
        assertEquals(5.5125 * 8, UsbFeedback.decode(hs, 4, true, 44100, 1000)!!, 1e-2)
        // Full speed 10.14: 44.1 frames per ms.
        val fs = t3((44.1 * 16384).toInt()).map { it.toByte() }.toByteArray()
        assertEquals(44.1, UsbFeedback.decode(fs, 3, false, 44100, 1000)!!, 1e-2)
        // Implausible (5 % off) or too short: rejected.
        val off = t3((46.3 * 16384).toInt()).map { it.toByte() }.toByteArray()
        assertNull(UsbFeedback.decode(off, 3, false, 44100, 1000))
        assertNull(UsbFeedback.decode(hs, 2, true, 44100, 125))
        // A 16.16 value at full speed is only accepted with the profile quirk.
        val q = dw((44.1 * 65536).toInt()).map { it.toByte() }.toByteArray()
        assertNull(UsbFeedback.decode(q, 4, false, 44100, 1000))
        assertEquals(44.1, UsbFeedback.decode(q, 4, false, 44100, 1000, quirk1616AtFullSpeed = true)!!, 1e-2)
    }

    @Test fun profilesMatchOnlyTheirFingerprint() {
        val raw = uac2()
        val p = DacProfile(DacProfile.SCHEMA, 0x1234, 0x5678, null, DacProfile.fingerprint(raw), "Test DAC")
        assertNotNull(DacProfile.match(listOf(p), 0x1234, 0x5678, raw))
        assertNull(DacProfile.match(listOf(p), 0x1234, 0x5678, uac2(selector = true)))   // other firmware
        assertNull(DacProfile.match(listOf(p.copy(schemaVersion = DacProfile.SCHEMA + 1)), 0x1234, 0x5678, raw))
    }

    @Test fun reportRedactsAndExplains() {
        val raw = uac2()
        val d = UsbAudioDescriptors.parse(raw)
        val id = UsbDacIdentity("Test DAC", "Acme", 0x1234, 0x5678, 0x0100, "SN123", "/dev/bus/usb/001/004")
        val probe = UsbProbeResult(listOf(ProbeStage("open", true, "fd 42"), ProbeStage("submit", false, "SUBMITURB failed", errno = 22)))
        val full = UsbDacReport.build(id, raw, d, UsbCapabilities.discover(d, FakeClock()), "Android 15", probe)
        assertTrue("SN123" in full && "FAILED at submit" in full && "errno 22" in full && "24/96000: alt 2" in full, full)
        val red = UsbDacReport.build(id, raw, d, UsbCapabilities.discover(d, FakeClock()), "Android 15", probe, redact = true)
        assertFalse("SN123" in red || "/dev/bus/usb" in red)
    }

    @Test fun asyncWithExplicitFeedbackIsUsable() {
        val caps = UsbCapabilities.discover(UsbAudioDescriptors.parse(uac2()), FakeClock())
        assertTrue(caps.all { it.feedbackKind == FeedbackKind.EXPLICIT && it.feedbackEndpoint == 0x81 })
        assertNotNull(UsbFormatChooser.choose(caps, 48000, 24, 2).capability)
    }

    @Test fun implicitFeedbackIsFoundOnTheCaptureInterface() {
        val d = UsbAudioDescriptors.parse(uac2Implicit())
        assertTrue(d.errors.isEmpty(), d.errors.toString())
        val out = UsbCapabilities.discover(d, FakeClock()).single { it.endpointAddress == 0x01 }
        assertNull(out.unsupported)
        assertEquals(FeedbackKind.IMPLICIT, out.feedbackKind)
        assertEquals(0x82, out.feedbackEndpoint)
        assertEquals(2, out.feedbackInterface); assertEquals(1, out.feedbackAlternate)
        assertEquals(8, out.feedbackFrameBytes)
        assertTrue(UsbDacReport.build(UsbDacIdentity("x", null, 1, 2, null, null, null), uac2Implicit(), d, listOf(out), "A").contains("implicit feedback 0x82 on if 2 alt 1"))
    }

    @Test fun monoIsDuplicatedNeverDownmixed() {
        val caps = UsbCapabilities.discover(UsbAudioDescriptors.parse(uac2()), FakeClock())
        val mono = UsbFormatChooser.choose(caps, 48000, 16, 1)
        assertTrue(mono.duplicateMono); assertEquals(2, mono.capability!!.channels)
        val six = UsbFormatChooser.choose(caps, 48000, 24, 6)
        assertNull(six.capability); assertTrue(six.explanation.last().contains("does not downmix"))
    }

    @Test fun softwareVolumeIsExactAtUnityAndDitheredBelow() {
        val v = SoftwareVolume(24, PcmEncoding.PCM_32)
        val src = ByteArray(8 * 1000)
        for (i in 0 until 2000) { val x = ((i * 7919) % 16_000_000 - 8_000_000) shl 8; for (b in 0 until 4) src[i * 4 + b] = (x shr (8 * b)).toByte() }
        val out = ByteArray(src.size)
        v.process(src, 0, src.size, out)
        assertTrue(src.contentEquals(out))                                  // 0 dB: bit-exact
        v.gainDb = -6.0206                                                   // half
        v.process(src, 0, src.size, out)
        var err = 0.0; var lowBitsZero = true
        for (i in 0 until 2000) {
            fun rd(a: ByteArray) = (0 until 4).fold(0) { acc, b -> acc or ((a[i * 4 + b].toInt() and 0xFF) shl (8 * b)) }
            val x = rd(src) shr 8; val y = rd(out)
            if (y and 0xFF != 0) lowBitsZero = false
            err += (y shr 8) - x / 2.0
        }
        assertTrue(lowBitsZero, "zero padding kept")
        assertTrue(kotlin.math.abs(err / 2000) < 0.1, "dither is unbiased: mean error ${err / 2000}")
        val loud = ByteArray(2); loud[0] = 0xFF.toByte(); loud[1] = 0x7F               // 16-bit full scale
        val v16 = SoftwareVolume(16, PcmEncoding.PCM_16).apply { gainDb = -0.0001 }
        val o16 = ByteArray(2); v16.process(loud, 0, 2, o16)
        assertTrue(((o16[0].toInt() and 0xFF) or (o16[1].toInt() shl 8)) <= 32767)     // clamped, no wrap
    }

    @Test fun dopPackingAndSupport() {
        val l = byteArrayOf(0x12, 0x34, 0x56, 0x78); val r = byteArrayOf(0x9A.toByte(), 0xBC.toByte(), 0xDE.toByte(), 0xF0.toByte())
        val out = ByteArray(2 * 2 * 3)
        DopPacker.pack(arrayOf(l, r), 2, out)
        assertEquals(listOf(0x34, 0x12, 0x05, 0xBC, 0x9A, 0x05, 0x78, 0x56, 0xFA, 0xF0, 0xDE, 0xFA), out.map { it.toInt() and 0xFF })
        assertEquals(176400, DopPacker.pcmRate(2822400))
        val wide = FakeClock(ranges = mapOf(0x29 to listOf(44100..384000)))
        assertTrue(DopPacker.support(UsbCapabilities.discover(UsbAudioDescriptors.parse(uac2()), wide)).contains("DoP possible for DSD64, DSD128"))
        assertTrue(DopPacker.support(UsbCapabilities.discover(UsbAudioDescriptors.parse(uac2()), FakeClock())).contains("DoP not possible"))
    }
}
