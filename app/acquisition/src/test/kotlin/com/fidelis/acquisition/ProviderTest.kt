package com.fidelis.acquisition

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.fidelis.acquisition.provider.AttemptId
import com.fidelis.acquisition.provider.LookupResult
import com.fidelis.acquisition.provider.PayloadLostException
import com.fidelis.acquisition.provider.ProviderError
import com.fidelis.acquisition.provider.ResolvedCandidate
import com.fidelis.acquisition.provider.SoulseekProvider
import com.fidelis.acquisition.provider.TaskId
import com.fidelis.acquisition.provider.TerminalRecord
import com.fidelis.acquisition.provider.TransferEvent
import com.fidelis.library.Library
import java.io.File
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** The provider contract, on an in-memory network: attempts, lookup, replay, payload loss, handles. */
class ProviderTest {
    private val dir = createTempDirectory("prov").toFile()
    private val db = File(dir, "lib.db")
    private fun lib() = Library.open(JdbcSqliteDriver("jdbc:sqlite:${db.path}"))

    /** A network whose transfers finish when told to. */
    private class FakeNet(val dir: File) : PeerNetwork {
        val enqueued = mutableListOf<String>()
        val done = mutableMapOf<String, File>()
        val failed = mutableSetOf<String>()
        override fun status() = "connected"
        override fun startSearch(text: String, timeoutMs: Int) = "s"
        override fun isSearchComplete(id: String) = true
        override fun searchResponses(id: String) = emptyList<SearchResponse>()
        override fun deleteSearch(id: String) {}
        override fun enqueue(user: String, filename: String, size: Long) { enqueued += "$user|$filename" }
        override fun transfer(user: String, filename: String): TransferInfo? {
            val k = "$user|$filename"
            if (k in failed) return TransferInfo(0, 10, true, false, "Errored", null)
            val f = done[k] ?: return if (k in enqueued) TransferInfo(3, 10, false, false, "InProgress", null) else null
            return TransferInfo(f.length(), f.length(), true, true, "Succeeded", f)
        }
        override fun cancel(user: String, filename: String, remove: Boolean) {}
        fun complete(user: String, filename: String, bytes: ByteArray) { done["$user|$filename"] = File(dir, filename.replace('\\', '_')).apply { writeBytes(bytes) } }
    }

    private val t = TaskId("task-1")
    private val cand = ResolvedCandidate("u", "a\\song.flac", 5, "flac")

    @Test fun downloadIsIdempotentPerAttemptAndLookupFollowsTheLatest() {
        val net = FakeNet(dir); val p = SoulseekProvider(lib().db, net)
        assertEquals(LookupResult.NotFound, p.lookup(t))
        p.download(t, AttemptId(t, 1), cand)
        p.download(t, AttemptId(t, 1), cand)          // a retry of the same call after a crash
        assertEquals(1, net.enqueued.size, "one transfer per attempt")
        assertIs<LookupResult.Running>(p.lookup(t))
        p.download(t, AttemptId(t, 2), cand)
        assertEquals(2, p.lookup(t).attemptNumber)
    }

    @Test fun completionIsJournalledAndReplayedAfterARestart() {
        val net = FakeNet(dir)
        val p1 = SoulseekProvider(lib().db, net)
        val h = p1.download(t, AttemptId(t, 1), cand)
        net.complete("u", "a\\song.flac", byteArrayOf(1, 2, 3, 4, 5))
        val r = p1.lookup(t)
        assertIs<LookupResult.Finished>(r); assertIs<TerminalRecord.Completed>(r.terminal)
        // A collector that attaches after completion still sees it (state-replaying flow).
        assertIs<TransferEvent.Completed>(h.events.value)
        // "Restart": a new provider over the same database replays the terminal outcome.
        val p2 = SoulseekProvider(lib().db, net)
        val h2 = p2.reattach(t, AttemptId(t, 1))!!
        assertIs<TransferEvent.Completed>(h2.events.value)
        // Events carry no handle; the importer opens one and owns it.
        p2.openCompleted(t, AttemptId(t, 1)).use { s -> assertEquals(5, s.size) }
    }

    @Test fun aLostPayloadRewritesTheRecordBeforeFailing() {
        val net = FakeNet(dir); val p = SoulseekProvider(lib().db, net)
        p.download(t, AttemptId(t, 1), cand)
        net.complete("u", "a\\song.flac", byteArrayOf(1, 2, 3, 4, 5))
        p.lookup(t)
        File(dir, "a_song.flac").delete()
        assertFailsWith<PayloadLostException> { p.openCompleted(t, AttemptId(t, 1)) }
        repeat(2) {
            // Repeated restarts never replay the old completion.
            val r = SoulseekProvider(lib().db, net).lookup(t)
            assertIs<LookupResult.Finished>(r)
            val f = assertIs<TerminalRecord.Failed>(r.terminal)
            assertEquals(ProviderError.PAYLOAD_LOST, f.error.reason)
        }
    }

    @Test fun aChangedPayloadIsAlsoLost() {
        val net = FakeNet(dir); val p = SoulseekProvider(lib().db, net)
        p.download(t, AttemptId(t, 1), cand)
        net.complete("u", "a\\song.flac", byteArrayOf(1, 2, 3, 4, 5))
        p.lookup(t)
        File(dir, "a_song.flac").writeBytes(byteArrayOf(1, 2))
        assertFailsWith<PayloadLostException> { p.openCompleted(t, AttemptId(t, 1)) }
    }

    @Test fun aRecordedButNeverEnqueuedAttemptIsEnqueuedOnceOnReattach() {
        val net = FakeNet(dir)
        val l = lib()
        // The crash window: the provider persisted the attempt, the process died before enqueueing.
        l.db.acquisitionQueries.insertProviderTask(t.value, 1, "soulseek", "u|a\\song.flac", 5, null, 0)
        val p = SoulseekProvider(l.db, net)
        assertIs<LookupResult.Starting>(p.lookup(t))
        p.reattach(t, AttemptId(t, 1)); p.reattach(t, AttemptId(t, 1))
        assertEquals(1, net.enqueued.size)
    }

    @Test fun failuresAreTerminalRecords() {
        val net = FakeNet(dir); val p = SoulseekProvider(lib().db, net)
        p.download(t, AttemptId(t, 1), cand)
        net.failed += "u|a\\song.flac"
        val r = p.lookup(t)
        assertIs<LookupResult.Finished>(r); assertIs<TerminalRecord.Failed>(r.terminal)
    }

    @Test fun terminalRecordsRoundTrip() {
        for (rec in listOf(TerminalRecord.Completed(com.fidelis.acquisition.provider.ProviderTaskId("x|y"), 3, 9, 7),
            TerminalRecord.Failed(ProviderError(true, "m", ProviderError.PAYLOAD_LOST)), TerminalRecord.Cancelled))
            assertEquals(rec, SoulseekProvider.decode(SoulseekProvider.encode(rec)))
    }

    @Test fun tiersAndPolicy() {
        assertEquals(QualityTier.T1, QualityTier.of(true, 20, 96000))
        assertEquals(QualityTier.T2, QualityTier.of(true, 24, 64000)); assertEquals(QualityTier.T2, QualityTier.of(true, 24, 32000))
        assertEquals(QualityTier.T3, QualityTier.of(true, 16, 192000))
        assertEquals(QualityTier.T3L, QualityTier.of(true, 8, 44100))
        assertEquals(QualityTier.T4, QualityTier.of(true, 16, null)); assertEquals(QualityTier.T4, QualityTier.of(true, null, 44100))
        assertEquals(QualityTier.T5, QualityTier.of(false, 16, 44100)); assertEquals(QualityTier.T6, QualityTier.of(null, 24, 96000))
        // Every (bits × rate) has exactly one tier
        for (b in 1..32) for (r in listOf(8000, 32000, 44100, 48000, 64000, 88200, 96000, 192000)) QualityTier.of(true, b, r)
        assertTrue(QualityTier.entries.sortedBy { it.ordinal } == listOf(QualityTier.T1, QualityTier.T2, QualityTier.T3, QualityTier.T3L, QualityTier.T4, QualityTier.T5, QualityTier.T6))
        val def = FormatPreferencePolicy.DEFAULT
        assertEquals(null, def.refusal(FormatClaim.of("wav", 24, 96000)))
        assertTrue(def.refusal(FormatClaim.of("mp3", null, null))!!.startsWith("lossy"))
        assertTrue(def.refusal(FormatClaim.of("xyz", null, null))!!.startsWith("format unknown"))
        assertEquals(null, def.copy(allowLossy = true).refusal(FormatClaim.of("xyz", null, null)))
        assertTrue(def.copy(order = listOf("FLAC")).refusal(FormatClaim.of("aiff", 16, 44100))!!.contains("not in your format order"))
        assertTrue(def.copy(minBits = 24).refusal(FormatClaim.of("flac", 16, 44100))!!.contains("24"))
        // WAV plausibility is a heuristic: a big cover lowers the rank only slightly; truncation strongly
        val payload = 44100L * 2 * 2 * 100
        assertEquals(1.0, plausibility("WAV", payload + 1000, 100, 16, 44100))
        assertEquals(0.8, plausibility("WAV", payload + (20L shl 20), 100, 16, 44100))
        assertEquals(0.3, plausibility("WAV", payload / 2, 100, 16, 44100))
    }

    @Test fun rankingOrdersByIdentityThenTierThenFormatPreference() {
        fun f(name: String, ext: String, bits: Int, rate: Int, size: Long = 30_000_000) = SearchFile("Artist\\Album\\01 Artist - Song.$ext".replace("Song", name), size, ext, bits, rate, null, 180)
        val resp = listOf(SearchResponse("u", listOf(f("Song", "wav", 16, 44100, 31_752_100), f("Song", "flac", 16, 44100), f("Song", "aiff", 24, 96000, 103_680_100), f("Song", "mp3", 16, 44100)), true, 0, 1_000_000))
        val r = Ranking.rank(resp, TrackQuery("Artist", "Song", 180))
        assertEquals(listOf("aiff", "flac", "wav"), r.candidates.map { it.file.extension })   // T1 AIFF first; FLAC before WAV within T3
        assertTrue(r.rejected.any { it.reason.startsWith("lossy") })
        val wavFirst = Ranking.rank(resp, TrackQuery("Artist", "Song", 180), FormatPreferencePolicy(order = listOf("WAV", "FLAC", "AIFF")))
        assertEquals(listOf("aiff", "wav", "flac"), wavFirst.candidates.map { it.file.extension })
    }

    private fun engineOver(l: Library, net: PeerNetwork) = AcquisitionEngine(l, net, null, EngineConfig(musicDir = File(dir, "music").apply { mkdirs() }, tickMs = 10))

    /** p < c: the coordinator journalled attempt 2, the provider only knows attempt 1 → attempt 2 is started once. */
    @Test fun coordinatorAheadStartsItsAttemptOnce() {
        val net = FakeNet(dir); val l = lib(); val e = engineOver(l, net)
        val d = e.requestFile(FilePick("u", "a\\song.flac", 5), "phone")
        e.tick()
        assertEquals(1, net.enqueued.size)
        // Simulate: the coordinator moved to attempt 2 (journalled) and died before calling the provider.
        val w = l.db.acquisitionQueries.downloadById(d.id).executeAsOne().work!!.replace("\"attemptNo\":1", "\"attemptNo\":2")
        l.db.acquisitionQueries.setWork(w, 1, d.id)
        val e2 = engineOver(lib(), net)
        e2.tick(); e2.tick()
        assertEquals(2, net.enqueued.size, "attempt 2 started exactly once")
        assertEquals(2, SoulseekProvider(lib().db, net).lookup(TaskId(d.id)).attemptNumber)
    }

    /** p > c: the provider is ahead of the coordinator → the task waits for reconciliation; nothing is started. */
    @Test fun providerAheadPausesForReconciliation() {
        val net = FakeNet(dir); val l = lib(); val e = engineOver(l, net)
        val d = e.requestFile(FilePick("u", "a\\song.flac", 5), "phone")
        e.tick()
        l.db.acquisitionQueries.insertProviderTask(d.id, 5, "soulseek", "u|a\\song.flac", 5, null, 0)
        val before = net.enqueued.size
        e.tick(); e.tick()
        assertEquals(before, net.enqueued.size)
        assertEquals("needs reconciliation", e.get(d.id)!!.error)
    }
}
