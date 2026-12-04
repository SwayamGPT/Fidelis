package com.fidelis.audio.api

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
