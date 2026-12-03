package com.fidelis.acq

import org.junit.Assume.assumeTrue
import java.io.File
import kotlin.io.path.createTempDirectory
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AcquisitionTest {
    private val tmp = createTempDirectory("fidelis-acq").toFile()
    @AfterTest fun cleanup() { tmp.deleteRecursively() }

    private fun hasFlac() = runCatching { ProcessBuilder("flac", "--version").start().waitFor() == 0 }.getOrDefault(false)

    /** A real FLAC file (noise, so it does not compress away): [seconds] at 24/96 stereo. */
    private fun makeFlac(name: String, seconds: Double = 2.0, rate: Int = 96_000, bits: Int = 24): File {
        val frames = (rate * seconds).toInt()
        val raw = ByteArray(frames * 2 * bits / 8)
        var x = 88172645463325252L
        for (i in raw.indices) { x = x xor (x shl 13); x = x xor (x ushr 7); x = x xor (x shl 17); raw[i] = x.toByte() }
        val rawF = File(tmp, "$name.raw").apply { writeBytes(raw) }
        val out = File(tmp, "$name.flac")
        val p = ProcessBuilder("flac", "-s", "-f", "--force-raw-format", "--endian=little", "--sign=signed", "--channels=2",
            "--bps=$bits", "--sample-rate=$rate", "-o", out.path, rawF.path).redirectErrorStream(true).start()
        check(p.waitFor() == 0) { p.inputStream.readBytes().decodeToString() }
        rawF.delete()
        return out
    }

    private val q = TrackQuery("Daft Punk", "Get Lucky", durationSec = 369)

    private fun file(name: String, size: Long = 60_000_000, bits: Int? = 24, rate: Int? = 96000, length: Int? = 369, locked: Boolean = false) =
        SearchFile(name, size, name.substringAfterLast('.'), bits, rate, null, length, locked)

    // ---------------- ranking ----------------

    @Test fun hardChecksRejectWrongCandidates() {
        val r = Ranking.rank(listOf(SearchResponse("u1", listOf(
            file("Music\\Daft Punk\\RAM\\08 Get Lucky.mp3", 9_000_000, null, null),
            file("Music\\Daft Punk\\RAM\\08 Get Lucky.flac", locked = true),
            file("Music\\Other Artist\\08 Get Lucky.flac"),
            file("Music\\Daft Punk\\RAM\\07 Lose Yourself to Dance.flac"),
            file("Music\\Daft Punk\\RAM\\08 Get Lucky.flac", length = 250),
            file("Music\\Daft Punk\\RAM\\08 Get Lucky.flac"),
        ), hasFreeUploadSlot = true)), q)
        assertEquals(1, r.candidates.size, r.rejected.toString())
        val reasons = r.rejected.map { it.reason }
        assertTrue(reasons.any { it.startsWith("not FLAC") })
        assertTrue("locked" in reasons)
        assertTrue("artist not in path" in reasons)
        assertTrue("title not in file name" in reasons)
        assertTrue(reasons.any { it.startsWith("duration off") })
    }

    @Test fun rankingPrefersIdentityThenAvailability() {
        val good = SearchResponse("fast", listOf(file("share\\Daft Punk - Random Access Memories (2013)\\08 Get Lucky.flac")), true, 0, 5_000_000)
        val slow = SearchResponse("slow", listOf(file("share\\Daft Punk - Random Access Memories (2013)\\08 Get Lucky.flac")), false, 40, 50_000)
        val remix = SearchResponse("remix", listOf(file("share\\Daft Punk\\Get Lucky (Daft Punk Remix) Live.flac", length = 371)), true, 0, 5_000_000)
        val r = Ranking.rank(listOf(slow, remix, good), q)
        assertEquals(listOf("fast", "slow", "remix"), r.candidates.map { it.username })
        assertTrue(r.candidates.last().manualReview.isNotEmpty(), "live/remix flagged for manual review")
        assertTrue(r.candidates.all { it.score <= 100.0 })
    }

    @Test fun durationNearMissGoesToReview() {
        val r = Ranking.rank(listOf(SearchResponse("u", listOf(file("Daft Punk\\08 Get Lucky.flac", length = 375)), true)), q)
        assertEquals(1, r.candidates.size)
        assertTrue(r.candidates[0].manualReview.any { it.startsWith("duration differs") })
    }

    @Test fun implausiblySmallFlacScoresLowOnIntegrity() {
        assertEquals(0.0, Ranking.plausibleSize(file("x.flac", size = 5_000_000, length = 369)))   // ~108 kbps
        assertEquals(1.0, Ranking.plausibleSize(file("x.flac", size = 45_000_000, length = 369)))  // ~975 kbps
    }

    @Test fun normalizationHandlesAccentsAndPunctuation() {
        assertEquals("beyonce and jay z", Ranking.normalize("Beyoncé & JAY-Z"))
    }

    // ---------------- files, journal, import ----------------

    @Test fun localPathMirrorsSlskdLayout() {
        assertEquals(File(File(tmp, "RAM"), "08 x.flac"), localPathFor(tmp, "@@abc\\Music\\RAM\\08 x.flac"))
        assertEquals(File(tmp, "x.flac"), localPathFor(tmp, "x.flac"))
    }

    @Test fun destinationIsDeterministicAndWindowsSafe() {
        val d = destinationFor(tmp, TrackQuery("AC/DC", "What? Me: Worry.", null))
        assertEquals("AC_DC - What_ Me_ Worry.flac", d.name)
        assertEquals("AC_DC", d.parentFile.name)
        assertEquals(importIdFor(q, "u", "f"), importIdFor(q.copy(artist = "DAFT PUNK"), "u", "f"))
    }

    @Test fun streamInfoMatchesEncoderParameters() {
        assumeTrue(hasFlac())
        val f = makeFlac("si", seconds = 0.5, rate = 44_100, bits = 16)
        val i = assertNotNull(FlacTools.streamInfo(f))
        assertEquals(44_100, i.sampleRate); assertEquals(16, i.bitsPerSample); assertEquals(2, i.channels)
        assertEquals(22_050L, i.totalSamples)
        assertNull(FlacTools.streamInfo(File(tmp, "not.flac").apply { writeText("ID3 nope") }))
    }

    @Test fun journalAndReconcile() {
        val j = ImportJournal(File(tmp, "j/journal.jsonl"))
        j.record("a", JournalStep.Downloaded); j.record("a", JournalStep.Verified); j.record("b", JournalStep.Downloaded)
        j.record("b", JournalStep.Verified); j.record("b", JournalStep.Promoted); j.record("b", JournalStep.Complete)
        assertEquals(mapOf("a" to JournalStep.Verified, "b" to JournalStep.Complete), j.lastSteps())
        val lib = File(tmp, "lib/Artist").apply { mkdirs() }
        File(lib, ".x.flac.fidelis-tmp").writeText("partial")
        val notes = reconcile(File(tmp, "lib"), j)
        assertTrue(notes.any { it.contains("orphan") })
        assertTrue(notes.any { it.contains("import a stopped after Verified") })
        assertFalse(File(lib, ".x.flac.fidelis-tmp").exists())
    }

    // ---------------- C1 end-to-end against a fake slskd ----------------

    private fun c1(fake: FakeSlskd, downloads: File, library: File?, key: String = "test-key") = C1Test(
        SlskdClient(fake.url, key),
        C1Config(q, downloads, library, File(tmp, "journal.jsonl"), cancelAt = 0.2, pollMs = 50, queueWaitMs = 20_000, downloadWaitMs = 20_000),
        log = {},
    )

    @Test fun c1FullFlowPasses() {
        assumeTrue(hasFlac())
        val flac = makeFlac("song", seconds = 3.0)
        val remote = "@@share\\Music\\Daft Punk - RAM\\08 Get Lucky.flac"
        val downloads = File(tmp, "downloads"); val library = File(tmp, "library")
        FakeSlskd(downloads, listOf(
            SearchResponse("peer", listOf(SearchFile(remote, flac.length(), "flac", 24, 96000, null, null)), true, 0, 1_000_000),
            SearchResponse("mp3guy", listOf(SearchFile("x\\Daft Punk\\Get Lucky.mp3", 9_000_000, "mp3")), true),
        ), mapOf(remote to flac), bytesPerSecond = flac.length() / 2).use { fake ->
            val t = c1(fake, downloads, library)
            val v = t.run()
            assertEquals(Verdict.PASS, v, t.checks.joinToString("\n"))
            assertEquals(AcqState.Available, t.state)
            val names = t.checks.map { it.name }
            assertTrue(listOf("search", "download started", "cancel", "resume", "flac -t", "import").all { it in names }, names.toString())
            assertTrue(t.checks.first { it.name == "resume" }.evidence.startsWith("resumed from offset"))
            val dest = destinationFor(library, q)
            assertTrue(dest.isFile)
            assertEquals(FlacTools.sha256(flac), FlacTools.sha256(dest))
            assertEquals(JournalStep.Complete, ImportJournal(File(tmp, "journal.jsonl")).lastSteps().values.single())
        }
    }

    @Test fun c1CorruptFileIsRejectedAndNeverImported() {
        assumeTrue(hasFlac())
        val flac = makeFlac("bad", seconds = 2.0)
        val corrupt = File(tmp, "corrupt.flac").apply {
            val b = flac.readBytes(); for (i in b.size / 2 until b.size / 2 + 64) b[i] = (b[i].toInt() xor 0x5A).toByte(); writeBytes(b)
        }
        val remote = "share\\Daft Punk\\08 Get Lucky.flac"
        val downloads = File(tmp, "downloads"); val library = File(tmp, "library")
        FakeSlskd(downloads, listOf(SearchResponse("peer", listOf(SearchFile(remote, corrupt.length(), "flac")), true)),
            mapOf(remote to corrupt), bytesPerSecond = corrupt.length() / 2).use { fake ->
            val t = c1(fake, downloads, library)
            assertEquals(Verdict.FAIL, t.run())
            assertEquals(AcqState.Rejected, t.state)
            assertEquals(Verdict.FAIL, t.checks.first { it.name == "flac -t" }.verdict)
            assertFalse(destinationFor(library, q).exists(), "a corrupt file must never reach the library")
        }
    }

    @Test fun c1WrongApiKeyFails() {
        FakeSlskd(File(tmp, "d"), emptyList(), emptyMap()).use { fake ->
            val t = c1(fake, File(tmp, "d"), null, key = "wrong")
            assertEquals(Verdict.FAIL, t.run())
            assertTrue(t.checks.single().evidence.contains("401"))
        }
    }

    @Test fun c1NotLoggedInIsInconclusive() {
        FakeSlskd(File(tmp, "d"), emptyList(), emptyMap(), loggedIn = false).use { fake ->
            assertEquals(Verdict.INCONCLUSIVE, c1(fake, File(tmp, "d"), null).run())
        }
    }

    @Test fun c1NothingFoundIsInconclusive() {
        FakeSlskd(File(tmp, "d"), listOf(SearchResponse("p", listOf(SearchFile("a\\b.mp3", 1000, "mp3")))), emptyMap()).use { fake ->
            val t = c1(fake, File(tmp, "d"), null)
            assertEquals(Verdict.INCONCLUSIVE, t.run())
            assertEquals(AcqState.NotFound, t.state)
        }
    }
}
