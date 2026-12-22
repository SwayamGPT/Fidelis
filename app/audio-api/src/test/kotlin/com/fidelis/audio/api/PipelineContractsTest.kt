package com.fidelis.audio.api

import com.fidelis.audio.api.pipeline.Check
import com.fidelis.audio.api.pipeline.DeviceIdentity
import com.fidelis.audio.api.pipeline.DeviceLifecycle
import com.fidelis.audio.api.pipeline.Endian
import com.fidelis.audio.api.pipeline.EvidenceState
import com.fidelis.audio.api.pipeline.FormatNegotiator
import com.fidelis.audio.api.pipeline.Json
import com.fidelis.audio.api.pipeline.OutputBackend
import com.fidelis.audio.api.pipeline.PcmLayout
import com.fidelis.audio.api.pipeline.PlaybackPolicy
import com.fidelis.audio.api.pipeline.PlaybackReport
import com.fidelis.audio.api.pipeline.SampleType
import com.fidelis.audio.api.pipeline.Transformation
import com.fidelis.audio.api.pipeline.VerificationScope
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class PipelineContractsTest {
    private fun le(v: Long, n: Int) = ByteArray(n) { (v shr (8 * it)).toByte() }
    private fun be(v: Long, n: Int) = ByteArray(n) { (v shr (8 * (n - 1 - it))).toByte() }
    private val samples = intArrayOf(0, 1, -1, 8_388_607, -8_388_608, 12345, -54321, 4_000_000)

    @Test fun layoutsUnpackToTheSameSamples() {
        val cases = listOf(
            PcmLayout(SampleType.INT, 24, 24, 2) to { v: Int -> le(v.toLong(), 3) },
            PcmLayout(SampleType.INT, 32, 24, 2) to { v: Int -> le(v.toLong() shl 8, 4) },                       // WASAPI-style 24-in-32
            PcmLayout(SampleType.INT, 32, 24, 2, msbAligned = false) to { v: Int -> le(v.toLong(), 4) },
            PcmLayout(SampleType.INT, 24, 24, 2, endian = Endian.BE) to { v: Int -> be(v.toLong(), 3) },
            PcmLayout(SampleType.FLOAT, 32, 24, 2) to { v: Int -> le(java.lang.Float.floatToRawIntBits(v / 8388608f).toLong(), 4) },
        )
        for ((layout, pack) in cases) {
            val bytes = samples.flatMap { pack(it).toList() }.toByteArray()
            val out = IntArray(samples.size)
            layout.unpack(bytes, 0, samples.size / 2, out)
            assertContentEquals(samples, out, layout.label)
        }
        // Same bit depth, different layouts: different formats.
        assertNotEquals(PcmLayout(SampleType.INT, 24, 24, 2), PcmLayout(SampleType.INT, 32, 24, 2))
        assertEquals("s24 in 32 (MSB) LE · 2ch", PcmLayout.of(FormatSpec(96000, PcmEncoding.PCM_32, 2, 24)).label)
        assertEquals("s16 LE · 2ch", PcmLayout.of(FormatSpec(44100, PcmEncoding.PCM_16, 2, 16)).label)
    }

    @Test fun repackingIsLosslessOnlyWhenEveryBitFits() {
        val s24 = PcmLayout.source(24, 2)
        assertTrue(Transformation.Repack(s24, PcmLayout(SampleType.INT, 32, 24, 2)).lossless)
        assertFalse(Transformation.Repack(s24, PcmLayout(SampleType.INT, 16, 16, 2)).lossless)
        assertTrue(Transformation.Repack(s24, PcmLayout(SampleType.FLOAT, 32, 24, 2)).lossless)
        assertFalse(Transformation.Repack(PcmLayout.source(32, 2), PcmLayout(SampleType.FLOAT, 32, 24, 2)).lossless)
    }

    private fun plan(mode: OutputMode, track: FormatSpec, src: FormatSpec = track) = OutputPlan(mode, src, track, MixerSelection.None("t"), "t")

    @Test fun negotiatorNamesEveryChange() {
        val src = FormatSpec(44100, PcmEncoding.PCM_24_PACKED, 2, 24)
        val exact = FormatNegotiator.negotiate(24, 2, 44100, plan(OutputMode.DIRECT_USB, src))
        assertTrue(exact.formatterOnly); assertTrue(exact.transformations.isEmpty())
        val padded = FormatNegotiator.negotiate(24, 2, 44100, plan(OutputMode.BIT_PERFECT_PADDED, FormatSpec(44100, PcmEncoding.PCM_32, 2, 24)))
        assertTrue(padded.formatterOnly); assertTrue(padded.transformations.single() is Transformation.Repack)
        val resampled = FormatNegotiator.negotiate(24, 2, 88200, plan(OutputMode.DSP, FormatSpec(44100, PcmEncoding.PCM_24_PACKED, 2, 24)))
        assertFalse(resampled.formatterOnly); assertTrue(resampled.transformations.any { it is Transformation.Resample })
    }

    private fun ok(vararg s: VerificationScope) = s.map { Check(it, EvidenceState.VERIFIED, "ok") }

    @Test fun oneRuleForEveryClaim() {
        val all = ok(VerificationScope.BACKEND_INPUT, VerificationScope.HOST_SUBMISSION, VerificationScope.TRANSFER_COMPLETION)
        val usb = PlaybackReport.assess(emptyList(), all, OutputBackend.DIRECT_USB)
        assertEquals(EvidenceState.VERIFIED, usb.bitPerfect)
        assertEquals("Bit-perfect PCM path verified to USB transfer completion", usb.summary)
        assertTrue(usb.notProven.any { "4c" in it })
        assertEquals("Exclusive · bit-perfect to the output backend; unverified beyond it",
            PlaybackReport.assess(emptyList(), ok(VerificationScope.BACKEND_INPUT, VerificationScope.HOST_SUBMISSION), OutputBackend.WASAPI_EXCLUSIVE).summary)
        val mixer = PlaybackReport.assess(listOf(Transformation.SystemMixer("Android")), ok(VerificationScope.BACKEND_INPUT), OutputBackend.ANDROID_MIXER)
        assertEquals(EvidenceState.UNSUPPORTED, mixer.bitPerfect); assertTrue(mixer.summary.startsWith("Processed"))
        val failed = PlaybackReport.assess(emptyList(), listOf(Check(VerificationScope.BACKEND_INPUT, EvidenceState.FAILED, "differ")), OutputBackend.DIRECT_USB)
        assertEquals(EvidenceState.FAILED, failed.bitPerfect)
        // Without the sample equivalence, nothing is claimed.
        assertEquals(EvidenceState.UNKNOWN, PlaybackReport.assess(emptyList(), ok(VerificationScope.FILE_INTEGRITY), OutputBackend.DIRECT_USB).bitPerfect)
        // A gap stops the scope: 4b without 4a does not count.
        assertEquals(VerificationScope.BACKEND_INPUT, PlaybackReport.assess(emptyList(), ok(VerificationScope.BACKEND_INPUT, VerificationScope.TRANSFER_COMPLETION), OutputBackend.DIRECT_USB).scopeReached)
    }

    @Test fun badgesComeFromTheAssessment() {
        fun report(backend: OutputBackend, processing: List<Transformation>, checks: List<Check>) = PlaybackReport(
            "t", com.fidelis.audio.api.pipeline.SourceReport("FLAC", 44100, 24, 2, "d 1", true, false, "md5", "sample-exact", "FLAC 24/44.1"),
            processing, "Direct USB", com.fidelis.audio.api.pipeline.OutputGrant(backend, "DAC", sampleRate = 44100, layout = null),
            PcmLayout.source(24, 2), emptyMap(), checks, PlaybackReport.assess(processing, checks, backend))
        val all = ok(VerificationScope.BACKEND_INPUT, VerificationScope.HOST_SUBMISSION, VerificationScope.TRANSFER_COMPLETION)
        assertEquals("BIT-PERFECT · verified to USB transfer", report(OutputBackend.DIRECT_USB, emptyList(), all).badge)
        assertEquals("EXCLUSIVE · bit-perfect to the backend", report(OutputBackend.WASAPI_EXCLUSIVE, emptyList(), all).badge)
        assertEquals("Processed · system mixer", report(OutputBackend.ANDROID_MIXER, listOf(Transformation.SystemMixer("Android")), all).badge)
        assertEquals("Check failed", report(OutputBackend.DIRECT_USB, emptyList(), all + Check(VerificationScope.HOST_SUBMISSION, EvidenceState.FAILED, "x")).badge)
        // An UNKNOWN twin does not cancel a verified check at the same scope; a FAILED one does.
        val twin = all + Check(VerificationScope.HOST_SUBMISSION, EvidenceState.UNKNOWN, "no checkpoint yet")
        assertEquals(VerificationScope.TRANSFER_COMPLETION, PlaybackReport.assess(emptyList(), twin, OutputBackend.DIRECT_USB).scopeReached)
    }

    @Test fun jsonQuotesEveryString() {
        assertEquals("""{"t":"{Intro}","n":[1,null,"a\"b\\c\n"],"m":{"k":true}}""", Json.obj("t" to "{Intro}", "n" to listOf(1, null, "a\"b\\c\n"), "m" to mapOf("k" to true)).text)
    }

    @Test fun deviceIdentityIsMoreThanVidPid() {
        val raw = byteArrayOf(9, 4, 1, 1, 1, 1, 2, 0x20, 0)
        val a = DeviceIdentity.usb(0x06cb, 0x1595, 1, raw)
        val b = DeviceIdentity.usb(0x06cb, 0x1595, 1, raw + byteArrayOf(0))
        assertEquals(a.key, DeviceIdentity.usb(0x06cb, 0x1595, 1, raw).key)
        assertNotEquals(a.key, b.key)                      // other firmware/descriptors: other identity
    }

    @Test fun lifecycleTransitionsAreShared() {
        val l = DeviceLifecycle()
        for (e in listOf(DeviceLifecycle.Event.ATTACHED, DeviceLifecycle.Event.PROBE_STARTED, DeviceLifecycle.Event.PROBED, DeviceLifecycle.Event.OPEN_REQUESTED, DeviceLifecycle.Event.OPENED))
            assertTrue(l.on(e), "$e from ${l.state}")
        assertEquals(DeviceLifecycle.State.ACTIVE, l.state)
        assertFalse(l.on(DeviceLifecycle.Event.OPENED))                       // not allowed: unchanged
        assertTrue(l.on(DeviceLifecycle.Event.FAULT)); assertEquals(DeviceLifecycle.State.RECOVERING, l.state)
        assertTrue(l.on(DeviceLifecycle.Event.RECOVERY_FAILED)); assertEquals(DeviceLifecycle.State.PAUSED, l.state)   // never reroutes
        assertTrue(l.on(DeviceLifecycle.Event.DETACHED)); assertEquals(DeviceLifecycle.State.DISCONNECTED, l.state)
        assertEquals(8, l.history.size)
    }

    @Test fun policyNeverDucksOrReroutes() {
        assertEquals(PlaybackPolicy.Action.PAUSE_TRANSIENT, PlaybackPolicy.decide(PlaybackPolicy.Event.NAVIGATION_PROMPT))
        assertEquals(PlaybackPolicy.Action.PAUSE_TRANSIENT, PlaybackPolicy.decide(PlaybackPolicy.Event.CALL_STARTED))
        assertEquals(PlaybackPolicy.Action.RESUME_IF_PAUSED_BY_POLICY, PlaybackPolicy.decide(PlaybackPolicy.Event.CALL_ENDED))
        assertEquals(PlaybackPolicy.Action.PAUSE_NEVER_REROUTE, PlaybackPolicy.decide(PlaybackPolicy.Event.OUTPUT_REMOVED))
        assertTrue(PlaybackPolicy.Action.entries.none { "DUCK" in it.name })
    }
}
