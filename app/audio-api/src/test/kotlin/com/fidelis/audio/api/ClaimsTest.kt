package com.fidelis.audio.api

import com.fidelis.audio.api.pipeline.Check
import com.fidelis.audio.api.pipeline.EvidenceState
import com.fidelis.audio.api.pipeline.OutputBackend
import com.fidelis.audio.api.pipeline.OutputGrant
import com.fidelis.audio.api.pipeline.PcmLayout
import com.fidelis.audio.api.pipeline.PlaybackReport
import com.fidelis.audio.api.pipeline.SourceReport
import com.fidelis.audio.api.pipeline.Transformation
import com.fidelis.audio.api.pipeline.VerificationScope
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Release gate "claims match evidence": every combination of backend, check states and
 * processing is assessed, and the badge and summary may only say what the evidence supports.
 */
class ClaimsTest {
    private val scopes = listOf(VerificationScope.BACKEND_INPUT, VerificationScope.HOST_SUBMISSION, VerificationScope.TRANSFER_COMPLETION)
    private val states = listOf(null, EvidenceState.VERIFIED, EvidenceState.UNKNOWN, EvidenceState.FAILED)
    private val processings = listOf(emptyList(), listOf(Transformation.Resample(88200, 44100, "High")), listOf(Transformation.DopEncapsulation("DoP")))

    private fun all(): Sequence<PlaybackReport> = sequence {
        for (backend in OutputBackend.entries) for (p in processings) for (a in states) for (b in states) for (c in states) {
            val checks = listOfNotNull(a?.let { Check(scopes[0], it, "x") }, b?.let { Check(scopes[1], it, "x") }, c?.let { Check(scopes[2], it, "x") })
            val assessment = PlaybackReport.assess(p, checks, backend)
            yield(PlaybackReport("t", SourceReport("FLAC", 44100, 24, 2, "d", true, false, "md5", "sample-exact", "FLAC"), p, "plan",
                OutputGrant(backend, "dev", sampleRate = 44100, layout = null), PcmLayout.of(FormatSpec(44100, PcmEncoding.PCM_24_PACKED, 2, 24)), emptyMap(), checks, assessment))
        }
    }

    @Test fun badgesAndSummariesNeverClaimMoreThanTheEvidence() {
        var n = 0
        for (r in all()) {
            n++
            val b = r.badge; val s = r.assessment.summary; val st = r.assessment.bitPerfect
            val ctx = "${r.grant?.backend} ${r.checks.map { it.scope.name + ":" + it.state }} ${r.processing.map { it.description }} → $b / $s"
            if (r.checks.any { it.state == EvidenceState.FAILED }) assertEquals("Check failed", b, ctx)
            if (r.processing.any { !it.lossless } && r.checks.none { it.state == EvidenceState.FAILED }) {
                assertTrue(b.startsWith("Processed"), ctx); assertFalse("BIT-PERFECT" in b || "EXCLUSIVE" in b || "delivered" in b, ctx)
            }
            // A bit-perfect claim always names how far it was verified; never universal.
            if ("BIT-PERFECT" in b) { assertEquals(EvidenceState.VERIFIED, st, ctx); assertTrue("verified to" in b, ctx) }
            if ("USB transfer" in b) { assertEquals(OutputBackend.DIRECT_USB, r.grant?.backend, ctx); assertEquals(VerificationScope.TRANSFER_COMPLETION, r.assessment.scopeReached, ctx) }
            if (r.grant?.backend == OutputBackend.ANDROID_MIXER || r.grant?.backend == OutputBackend.WASAPI_SHARED) {
                assertFalse(st == EvidenceState.VERIFIED, ctx); assertFalse("BIT-PERFECT" in b || "EXCLUSIVE" in b, ctx)
            }
            if (st == EvidenceState.VERIFIED && (r.grant?.backend == OutputBackend.AAUDIO_EXCLUSIVE || r.grant?.backend == OutputBackend.WASAPI_EXCLUSIVE))
                assertTrue("unverified beyond" in s, ctx)
            if (st == EvidenceState.VERIFIED && r.grant?.backend == OutputBackend.CAST) assertTrue("delivered" in s && "renderer" in r.assessment.notProven.joinToString(), ctx)
            if (st == EvidenceState.VERIFIED && r.grant?.backend == OutputBackend.DIRECT_USB) assertTrue(r.assessment.notProven.any { "DAC reception" in it }, ctx)
            // What the DAC does is never claimed.
            assertTrue(r.assessment.notProven.any { "DAC does internally" in it }, ctx)
            assertFalse(Regex("(?i)bit-perfect(?! (to|into|pcm path verified|·))").containsMatchIn(s.replace("Bit-perfect PCM path verified", "bit-perfect pcm path verified")), "unscoped bit-perfect claim: $ctx")
            assertFalse(Regex("(?i)guaranteed|always bit-perfect|universal").containsMatchIn(b + " " + s), ctx)
        }
        assertEquals(OutputBackend.entries.size * processings.size * 64, n)
    }
}

class CertificationTest {
    @Test fun onlyObservedResultsBecomeVerifiedAndFailuresStick() {
        var now = 0L
        val log = com.fidelis.audio.api.pipeline.CertificationLog { now }
        fun report(state: EvidenceState, scope: VerificationScope?) = PlaybackReport("t", SourceReport("FLAC", 96000, 24, 2, "d", true, false, "md5", "s", "x"),
            emptyList(), "p", OutputGrant(OutputBackend.DIRECT_USB, "DAC", sampleRate = 96000, layout = null),
            PcmLayout.of(FormatSpec(96000, PcmEncoding.PCM_24_PACKED, 2, 24)), emptyMap(), emptyList(),
            PlaybackReport.Assessment(state, scope, "s", emptyList()))
        log.observe(report(EvidenceState.VERIFIED, VerificationScope.HOST_SUBMISSION))
        assertTrue(log.entries().isEmpty(), "short of transfer completion: not verified")
        repeat(400) { now += 5000; log.observe(report(EvidenceState.VERIFIED, VerificationScope.TRANSFER_COMPLETION)) }
        assertEquals(EvidenceState.VERIFIED, log.entries().first { it.capability == "pcm 24-bit/96000 Hz 2ch" }.state)
        assertTrue(log.entries().any { it.capability == "long duration (30 min)" })
        log.record("hot unplug", EvidenceState.FAILED, "sound came from the speaker")
        log.record("hot unplug", EvidenceState.VERIFIED, "paused")
        assertEquals(EvidenceState.FAILED, log.entries().first { it.capability == "hot unplug" }.state)
        val yaml = com.fidelis.audio.api.pipeline.HardwareProfile.draft(0x06cb, 0x1595, 0x0100, "DAC", null, "ab", emptyList(), log.entries(), "Android 16", "Fidelis", "2026-12-22")
        assertTrue("vid_pid: \"06cb:1595\"" in yaml && "state: verified" in yaml && "state: failed" in yaml && "capability: \"hardware volume\"\n    state: unknown" in yaml, yaml)
    }
}

class PowerTest {
    @Test fun wakeLockOnlyWhileFidelisFeedsTheOutput() {
        var acquires = 0; var releases = 0
        val lock = object : com.fidelis.audio.api.pipeline.WakePolicy.Lock {
            override var held = false
            override fun acquire() { held = true; acquires++ }
            override fun release() { held = false; releases++ }
        }
        val p = com.fidelis.audio.api.pipeline.WakePolicy(lock)
        p.update(true, OutputMode.SHARED); assertFalse(p.held, "the mixer keeps itself awake")
        p.update(true, OutputMode.DIRECT_USB); assertTrue(p.held)
        p.update(true, OutputMode.DIRECT_USB); assertEquals(1, acquires, "not acquired twice")
        p.update(false, OutputMode.DIRECT_USB); assertFalse(p.held)
        p.update(true, OutputMode.EXCLUSIVE); assertTrue(p.held)
        p.releaseNow(); assertFalse(p.held); assertEquals(acquires, releases)
        assertEquals(200, com.fidelis.audio.api.pipeline.BufferProfile.BALANCED.directUsbMs)
    }

    @Test fun aRouteChangeWhilePlayingPauses() {
        // Policy: a change of output while playing never reroutes; it pauses.
        assertEquals(com.fidelis.audio.api.pipeline.PlaybackPolicy.Action.PAUSE_NEVER_REROUTE,
            com.fidelis.audio.api.pipeline.PlaybackPolicy.decide(com.fidelis.audio.api.pipeline.PlaybackPolicy.Event.ROUTE_CHANGED))
    }
}

class HardwareProfilesTest {
    private fun hardwareDir(): java.io.File? = generateSequence(java.io.File("").absoluteFile) { it.parentFile }
        .map { java.io.File(it, "docs/hardware") }.firstOrNull { it.isDirectory }

    /** Known-DAC profiles are generated from certified results, never guessed. */
    @Test fun confirmedBuiltInProfilesHaveVerifiedHardwareFiles() {
        val dir = hardwareDir() ?: error("docs/hardware not found")
        val yamls = dir.listFiles { f -> f.extension == "yaml" }!!.map { it.readText() }
        assertTrue(yamls.isNotEmpty())
        for (p in DacProfile.BUILT_IN) {
            val doc = yamls.firstOrNull { p.fingerprint in it }
            if (!p.confirmed && !p.dop) continue
            assertTrue(doc != null, "${p.name}: no docs/hardware profile with descriptor ${p.fingerprint}")
            if (p.confirmed) assertTrue(Regex("capability: \"pcm playback via direct usb[^\"]*\"\\s+state: verified").containsMatchIn(doc!!), "${p.name} is confirmed but its profile has no verified Direct USB playback")
            if (p.dop) assertTrue(Regex("capability: \"dop\"\\s+state: verified").containsMatchIn(doc!!), "${p.name} claims DoP but its profile does not verify it")
        }
        // Every profile names its identity.
        for (y in yamls) assertTrue("identity:" in y && "capabilities:" in y)
    }

    @Test fun windowsDraftListsProbesAndPlayedFormats() {
        val log = com.fidelis.audio.api.pipeline.CertificationLog { 0 }
        log.record("wasapi exclusive 24-in-32/96000 Hz", com.fidelis.audio.api.pipeline.EvidenceState.VERIFIED, "played")
        val y = com.fidelis.audio.api.pipeline.HardwareProfile.draftWasapi("{0.0.0.00000000}.{x}", "Speakers (DAC)",
            listOf(com.fidelis.audio.api.pipeline.HardwareProfile.Probe(96000, 32, 24, true), com.fidelis.audio.api.pipeline.HardwareProfile.Probe(44100, 16, 16, false)),
            log.entries(), "Windows 11", "Fidelis", "2026-12-22")
        assertTrue("state: verified" in y && "state: unsupported" in y && y.split("24-in-32/96000").size == 2, y)
    }
}
