package com.losslesshub.diag.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class MixerSelectorTest {
    private fun bp(rate: Int, enc: PcmEncoding, ch: Int = 2, bitPerfect: Boolean = true) =
        MixerCandidate(rate, enc, enc.androidConstant, if (ch == 2) CHANNEL_OUT_STEREO else CHANNEL_OUT_MONO, ch, bitPerfect)

    private val src2496 = FormatSpec(96000, PcmEncoding.PCM_24_PACKED, 2)

    @Test fun exactMatchPreferred() {
        val sel = MixerSelector.select(src2496, listOf(bp(96000, PcmEncoding.PCM_32), bp(96000, PcmEncoding.PCM_24_PACKED)))
        assertIs<MixerSelection.Exact>(sel)
    }

    @Test fun widensTo32WhenNo24() {
        val sel = MixerSelector.select(src2496, listOf(bp(96000, PcmEncoding.PCM_32), bp(96000, PcmEncoding.PCM_16)))
        val w = assertIs<MixerSelection.LosslessWidening>(sel)
        assertEquals(PcmEncoding.PCM_32, w.candidate.encoding)
    }

    @Test fun neverPicksFloatOrNarrower() {
        val sel = MixerSelector.select(src2496, listOf(bp(96000, PcmEncoding.FLOAT), bp(96000, PcmEncoding.PCM_16)))
        assertIs<MixerSelection.None>(sel)
    }

    @Test fun ignoresNonBitPerfectAndWrongRate() {
        val sel = MixerSelector.select(src2496, listOf(bp(96000, PcmEncoding.PCM_24_PACKED, bitPerfect = false), bp(48000, PcmEncoding.PCM_24_PACKED)))
        val none = assertIs<MixerSelection.None>(sel)
        assertTrue("48000" in none.reason)
    }

    @Test fun noBitPerfectAtAll() {
        val sel = MixerSelector.select(src2496, listOf(bp(96000, PcmEncoding.PCM_24_PACKED, bitPerfect = false)))
        assertIs<MixerSelection.None>(sel)
    }
}

class AudioFlingerParserTest {
    // Representative of Android 14 Threads.cpp dump output (header + indented properties).
    private val sample = """
        Libraries loaded:
        Output thread 0x7b4c0d40, name AudioOut_D, tid 1201, type 0 (MIXER):
          I/O handle: 13
          Standby: yes
          Sample rate: 48000 Hz
          HAL format: 0x1 (AUDIO_FORMAT_PCM_16_BIT)
          Channel count: 2
          Output devices: 0x2 (AUDIO_DEVICE_OUT_SPEAKER)
        Output thread 0x7b4c9e00, name AudioOut_2D, tid 2345, type 8 (BIT_PERFECT):
          I/O handle: 45
          Standby: no
          Sample rate: 96000 Hz
          HAL format: 0x6 (AUDIO_FORMAT_PCM_24_BIT_PACKED)
          Channel count: 2
          Output devices: 0x4000000 (AUDIO_DEVICE_OUT_USB_HEADSET)
          2 Tracks of which 1 are active
            Sample rate: 44100
        Input thread 0x7b4caa00, name AudioIn_1E, tid 3000, type 3 (RECORD):
          Sample rate: 16000 Hz
    """.trimIndent()

    @Test fun parsesThreads() {
        val p = AudioFlingerParser.parse(sample)
        assertEquals(2, p.threads.size)
        val bp = p.threads.single { it.isBitPerfect }
        assertEquals("AudioOut_2D", bp.name)
        assertEquals(96000, bp.sampleRate) // first occurrence, not the nested track's 44100
        assertEquals(24, bp.halBits)
        assertEquals(false, bp.standby)
        assertTrue(bp.isUsb)
        assertEquals(false, p.permissionDenied)
    }

    @Test fun detectsPermissionDenial() {
        val p = AudioFlingerParser.parse("Permission Denial: can't dump AudioFlinger from pid=1, uid=10234")
        assertTrue(p.permissionDenied)
        assertTrue(p.threads.isEmpty())
    }
}

class VerdictsTest {
    private val src = FormatSpec(96000, PcmEncoding.PCM_24_PACKED, 2)
    private val cand = MixerCandidate(96000, PcmEncoding.PCM_24_PACKED, 21, CHANNEL_OUT_STEREO, 2, true)
    private val bpThread = OutputThread("h", "AudioOut_2D", "BIT_PERFECT", 8, 96000,
        "0x6 (AUDIO_FORMAT_PCM_24_BIT_PACKED)", 2, false, "USB_HEADSET")

    private fun obs(
        flinger: FlingerParse? = FlingerParse(listOf(bpThread), false),
        dac: Int? = 96000,
        indicator: IndicatorAnswer = IndicatorAnswer.NOT_ASKED,
        trackEnc: PcmEncoding? = PcmEncoding.PCM_24_PACKED,
        trackRate: Int? = 96000,
        wireBits: Int? = 24,
    ) = PlaybackObservation("t", src, MixerSelection.Exact(cand), true, true, 96000,
        trackEnc, trackEnc?.androidConstant, trackRate, true, flinger, dac, if (dac != null) "test" else null, wireBits, indicator)

    @Test fun passRequiresFrameworkAndDevice() {
        val r = Verdicts.judgePlayback(obs())
        assertEquals(TestStatus.PASS, r.status)
        assertEquals(VerificationLevel.DEVICE_CONFIRMED, r.level)
    }

    @Test fun requestedOnlyIsNotAPass() {
        val r = Verdicts.judgePlayback(obs(flinger = null, dac = null))
        assertEquals(TestStatus.INCONCLUSIVE, r.status)
        assertEquals(VerificationLevel.REQUESTED_ONLY, r.level)
    }

    @Test fun deviceWithoutFrameworkIsInconclusive() {
        val r = Verdicts.judgePlayback(obs(flinger = null, dac = 96000))
        assertEquals(TestStatus.INCONCLUSIVE, r.status)
    }

    @Test fun frameworkOnlyIsInconclusive() {
        val r = Verdicts.judgePlayback(obs(dac = null, indicator = IndicatorAnswer.NO_INDICATOR))
        assertEquals(TestStatus.INCONCLUSIVE, r.status)
        assertEquals(VerificationLevel.FRAMEWORK_CONFIRMED, r.level)
    }

    @Test fun media3DowngradeTo16BitFails() {
        val r = Verdicts.judgePlayback(obs(trackEnc = PcmEncoding.PCM_16))
        assertEquals(TestStatus.FAIL, r.status)
    }

    @Test fun floatTrackFails() {
        assertEquals(TestStatus.FAIL, Verdicts.judgePlayback(obs(trackEnc = PcmEncoding.FLOAT)).status)
    }

    @Test fun resampledTrackFails() {
        assertEquals(TestStatus.FAIL, Verdicts.judgePlayback(obs(trackRate = 48000)).status)
    }

    @Test fun mixerThreadInsteadOfBitPerfectFails() {
        val mixer = bpThread.copy(typeName = "MIXER", typeId = 0)
        val r = Verdicts.judgePlayback(obs(flinger = FlingerParse(listOf(mixer), false)))
        assertEquals(TestStatus.FAIL, r.status)
    }

    @Test fun dacRateMismatchFails() {
        assertEquals(TestStatus.FAIL, Verdicts.judgePlayback(obs(dac = 48000)).status)
    }

    @Test fun momentaryFreqJitterAccepted() {
        assertEquals(TestStatus.PASS, Verdicts.judgePlayback(obs(dac = 95999)).status)
    }

    @Test fun narrowWireFails() {
        assertEquals(TestStatus.FAIL, Verdicts.judgePlayback(obs(wireBits = 16)).status)
    }

    @Test fun notOfferedIsNotSupported() {
        val o = obs().copy(selection = MixerSelection.None("no 192k"))
        assertEquals(TestStatus.NOT_SUPPORTED, Verdicts.judgePlayback(o).status)
    }
}

class UsbAudioDescriptorsTest {
    private fun b(vararg v: Int) = v.map { it.toByte() }

    @Test fun parsesUac2ClockAndFormat() {
        val raw = (
            b(9, 2, 0, 0, 2, 1, 0, 0x80, 50) +                 // config
            b(9, 4, 0, 0, 0, 1, 1, 0x20, 0) +                  // AC interface 0, UAC2
            b(8, 0x24, 0x0A, 0x29, 3, 7, 0, 0) +               // clock source id 0x29
            b(9, 4, 1, 1, 1, 1, 2, 0x20, 0) +                  // AS interface 1 alt 1
            b(6, 0x24, 0x02, 1, 4, 24)                         // format type I: 4-byte subslot, 24-bit
        ).toByteArray()
        val info = UsbAudioDescriptors.parse(raw)
        assertEquals(2, info.uacVersion)
        assertEquals(0, info.audioControlInterface)
        assertEquals(listOf(0x29), info.clockSourceIds)
        assertEquals(24, info.streamingFormats.single().bitResolution)
        assertEquals(4, info.streamingFormats.single().subslotBytes)
    }

    @Test fun parsesFrequencyRanges() {
        fun le(v: Int) = listOf(v, v shr 8, v shr 16, v shr 24).map { it.toByte() }
        val buf = (b(2, 0) + le(44100) + le(44100) + le(0) + le(96000) + le(96000) + le(0)).toByteArray()
        val r = UsbAudioDescriptors.parseFrequencyRanges(buf, buf.size)
        assertEquals(listOf(44100..44100, 96000..96000), r)
    }
}

class SourceParsersTest {
    @Test fun parsesFlacStreamInfo() {
        // STREAMINFO for 96000 Hz, 2 ch, 24 bit, 1_000_000 samples.
        val packed = (96000L shl 44) or (1L shl 41) or (23L shl 36) or 1_000_000L
        val si = ByteArray(34)
        for (i in 0 until 8) si[10 + i] = (packed ushr (56 - 8 * i)).toByte()
        val head = "fLaC".toByteArray() + byteArrayOf(0x80.toByte(), 0, 0, 34) + si
        val info = FlacHeader.parse(head)!!
        assertEquals(FlacStreamInfo(96000, 2, 24, 1_000_000L), info)
        assertEquals(PcmEncoding.PCM_24_PACKED, info.toFormatSpec().encoding)
    }

    @Test fun rejectsNonFlac() {
        assertEquals(null, FlacHeader.parse(ByteArray(64)))
    }

    private val stream = """
        DDHiFi TC44C at usb-xhci-hcd.1.auto-1, high speed : USB Audio

        Playback:
          Status: Running
            Interface = 1
            Altset = 2
            Packet Size = 582
            Momentary freq = 96000 Hz (0xc.0000)
            Feedback Format = 16.16
          Interface 1
            Altset 1
            Format: S16_LE
            Channels: 2
            Rates: 44100, 48000
          Interface 1
            Altset 2
            Format: S24_3LE
            Channels: 2
            Rates: 44100, 48000, 96000, 192000

        Capture:
          Status: Stop
    """.trimIndent()

    @Test fun parsesAsoundRunningStream() {
        val s = AsoundParser.parsePlayback(stream)!!
        assertTrue(s.running)
        assertEquals(96000, s.momentaryFreqHz)
        assertEquals("S24_3LE", s.wireFormat)
        assertEquals(24, s.wireBits)
        assertEquals(2, s.wireChannels)
    }
}
