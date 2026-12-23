package com.fidelis.torrent

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.fidelis.acquisition.provider.AttemptId
import com.fidelis.acquisition.provider.LookupResult
import com.fidelis.acquisition.provider.PayloadLostException
import com.fidelis.acquisition.provider.ProviderError
import com.fidelis.acquisition.provider.ResolvedCandidate
import com.fidelis.acquisition.provider.TaskId
import com.fidelis.acquisition.provider.TerminalRecord
import com.fidelis.acquisition.provider.TransferEvent
import com.fidelis.library.Library
import java.io.File
import java.util.UUID
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class TorrentProviderTest {
    private val dir = createTempDirectory("torrent-provider").toFile()
    private val payload = dir.resolve("payload").apply { mkdirs() }
    private val dbFile = dir.resolve("lib.db")
    private fun lib() = Library.open(JdbcSqliteDriver("jdbc:sqlite:${dbFile.path}"))
    private var now = 1_000L
    private fun provider(engine: TorrentEngine, db: Library = lib()) = TorrentProvider(db.db, engine, payload, clock = { now++ })
    private val torrent = "d4:infod4:name5:Albumee".toByteArray()

    private fun cand(gid: String, index: Int, size: Long) = ResolvedCandidate("torrent", "Album/0$index.flac", size, "flac", gid, index)
    private fun task(n: Int) = TaskId("t$n")

    @Test
    fun five_tracks_one_group_one_task_each_and_selection_follows_the_tasks() {
        val e = FakeTorrentEngine(payload)
        val p = provider(e)
        val gid = p.addGroup(torrent, null, "Album", seeding = false)
        assertEquals("ACTIVE", p.group(gid)!!.state)
        assertEquals("[]", p.group(gid)!!.selection, "nothing selected until a task asks for a file")
        val h0 = p.download(task(0), AttemptId(task(0), 1), cand(gid, 0, 1000))
        p.download(task(1), AttemptId(task(1), 1), cand(gid, 1, 2000))
        assertEquals("[0,1]", p.group(gid)!!.selection)
        assertEquals(1, e.entries.size, "one engine entry for the group")
        e.complete(gid, 0)
        p.poll()
        val c = assertIs<TransferEvent.Completed>(h0.events.value)
        assertEquals(1000, c.transfer.expectedSize)
        assertIs<TransferEvent.Progress>(p.progress(task(1)))
        // The importer gets an owned handle, copies through it, and the payload stays (seeding source).
        p.openCompleted(task(0), AttemptId(task(0), 1)).use { assertEquals(1000, it.size) }
        p.release(task(0))
        assertTrue(payload.resolve("g-$gid").isDirectory)
    }

    @Test
    fun cancelling_one_file_deselects_it_and_deletes_nothing_shared() {
        val e = FakeTorrentEngine(payload)
        val p = provider(e)
        val gid = p.addGroup(torrent, null, null, false)
        p.download(task(0), AttemptId(task(0), 1), cand(gid, 0, 1000))
        p.download(task(1), AttemptId(task(1), 1), cand(gid, 1, 2000))
        p.cancel(task(1))
        assertEquals("[0]", p.group(gid)!!.selection)
        assertIs<LookupResult.Finished>(p.lookup(task(1))).also { assertEquals(TerminalRecord.Cancelled, it.terminal) }
        assertTrue(payload.resolve("g-$gid").isDirectory)
        assertFalse(e.calls.any { it.startsWith("remove") }, "no payload removal on a single-file cancel")
    }

    @Test
    fun a_retry_is_a_new_attempt_on_the_same_file_slot() {
        val e = FakeTorrentEngine(payload)
        val p = provider(e)
        val gid = p.addGroup(torrent, null, null, false)
        val a1 = p.download(task(0), AttemptId(task(0), 1), cand(gid, 0, 1000))
        p.cancel(task(0))
        val a2 = p.download(task(0), AttemptId(task(0), 2), cand(gid, 0, 1000))
        assertEquals(a1.providerTaskId, a2.providerTaskId, "the file slot is stable across attempts")
        assertEquals(2, p.lookup(task(0)).attemptNumber)
        // Idempotent per attempt: the same attempt again returns the existing task.
        p.download(task(0), AttemptId(task(0), 2), cand(gid, 0, 1000))
        assertEquals(2, p.lookup(task(0)).attemptNumber)
    }

    @Test
    fun a_lost_payload_rewrites_the_terminal_record_before_failing() {
        val e = FakeTorrentEngine(payload)
        val p = provider(e)
        val gid = p.addGroup(torrent, null, null, false)
        p.download(task(0), AttemptId(task(0), 1), cand(gid, 0, 1000))
        e.complete(gid, 0)
        p.poll()
        e.content[gid]!!.remove(0)
        assertFailsWith<PayloadLostException> { p.openCompleted(task(0), AttemptId(task(0), 1)) }
        val f = assertIs<LookupResult.Finished>(p.lookup(task(0)))
        val rec = assertIs<TerminalRecord.Failed>(f.terminal)
        assertEquals(ProviderError.PAYLOAD_LOST, rec.error.reason)
        assertTrue(rec.error.retryable)
    }

    @Test
    fun a_group_is_removed_only_when_its_tasks_are_done_and_seeding_stopped() {
        val e = FakeTorrentEngine(payload)
        val p = provider(e)
        val gid = p.addGroup(torrent, null, null, seeding = true)
        p.download(task(0), AttemptId(task(0), 1), cand(gid, 0, 1000))
        assertFailsWith<IllegalStateException> { p.removeGroup(gid, true) }
        p.setSeeding(gid, false)
        assertFailsWith<IllegalStateException> { p.removeGroup(gid, true) }
        e.complete(gid, 0); p.poll()
        p.removeGroup(gid, true)
        assertFalse(payload.resolve("g-$gid").exists())
        assertEquals(null, p.group(gid))
    }

    @Test
    fun the_selection_limit_is_enforced() {
        val e = FakeTorrentEngine(payload)
        val db = lib()
        val p = TorrentProvider(db.db, e, payload, clock = { now++ }, maxSelectedFiles = 1)
        val gid = p.addGroup(torrent, null, null, false)
        p.download(task(0), AttemptId(task(0), 1), cand(gid, 0, 1000))
        assertFailsWith<IllegalArgumentException> { p.download(task(1), AttemptId(task(1), 1), cand(gid, 1, 2000)) }
    }

    // ---- the reconciliation matrix: each row, run twice (idempotent) --------------------------------

    private fun restart(db: Library, f: (TorrentProvider, FakeTorrentEngine) -> Unit) {
        val e2 = FakeTorrentEngine(payload) // a fresh engine: nothing survives a restart inside it
        val p2 = provider(e2, db)
        f(p2, e2)
    }

    @Test
    fun active_group_with_its_directory_is_readded_in_resume_mode() {
        val db = lib()
        val p = provider(FakeTorrentEngine(payload), db)
        val gid = p.addGroup(torrent, null, null, false)
        p.download(task(0), AttemptId(task(0), 1), cand(gid, 0, 1000))
        restart(db) { p2, e2 ->
            val r = p2.reconcile()
            assertEquals(1, r.readded)
            assertTrue(e2.calls.single().startsWith("add $gid resume=true sel=[0]"), e2.calls.toString())
            val again = p2.reconcile()
            assertEquals(1, again.adopted, "second run adopts, changes nothing")
            assertEquals(1, e2.entries.size)
        }
    }

    @Test
    fun preparing_group_with_a_directory_and_no_engine_entry_starts_over() {
        val db = lib()
        db.db.acquisitionQueries.insertGroup("11111111-1111-1111-1111-111111111111", torrent, null, null, "[]", 0, 1, 1)
        val d = payload.resolve("g-11111111-1111-1111-1111-111111111111").apply { mkdirs(); resolve("junk").writeText("x") }
        restart(db) { p2, e2 ->
            val r = p2.reconcile()
            assertEquals(1, r.recreated)
            assertFalse(d.resolve("junk").exists(), "the directory was deleted before creation restarted")
            assertTrue(e2.calls.single().contains("resume=false"))
            assertEquals("ACTIVE", p2.group("11111111-1111-1111-1111-111111111111")!!.state)
            p2.reconcile()
            assertEquals(1, e2.entries.size)
        }
    }

    @Test
    fun a_group_whose_directory_and_engine_entry_are_gone_fails_its_tasks_retryably() {
        val db = lib()
        val p = provider(FakeTorrentEngine(payload), db)
        val gid = p.addGroup(torrent, null, null, false)
        p.download(task(0), AttemptId(task(0), 1), cand(gid, 0, 1000))
        payload.resolve("g-$gid").deleteRecursively()
        restart(db) { p2, _ ->
            val r = p2.reconcile()
            assertEquals(1, r.failedGroups)
            val f = assertIs<TerminalRecord.Failed>(assertIs<LookupResult.Finished>(p2.lookup(task(0))).terminal)
            assertTrue(f.error.retryable)
            assertEquals(null, p2.group(gid))
            assertEquals(0, p2.reconcile().failedGroups)
        }
    }

    @Test
    fun orphan_directories_and_engine_entries_are_removed_but_other_names_are_left_alone() {
        val db = lib()
        val orphan = payload.resolve("g-${UUID.randomUUID()}").apply { mkdirs() }
        val unrelated = payload.resolve("keep-me").apply { mkdirs() }
        restart(db) { p2, e2 ->
            e2.addTorrent("stray", torrent, null, false)
            val r = p2.reconcile()
            assertEquals(1, r.removedDirs)
            assertEquals(1, r.removedEngine)
            assertFalse(orphan.exists())
            assertTrue(unrelated.exists())
        }
    }

    @Test
    fun an_orphan_directory_holding_a_link_never_follows_it() {
        val outside = dir.resolve("outside").apply { mkdirs(); resolve("keep").writeText("keep") }
        val orphan = payload.resolve("g-${UUID.randomUUID()}").apply { mkdirs() }
        java.nio.file.Files.createSymbolicLink(orphan.toPath().resolve("link"), outside.toPath())
        restart(lib()) { p2, _ -> p2.reconcile() }
        assertEquals("keep", outside.resolve("keep").readText())
    }
}
