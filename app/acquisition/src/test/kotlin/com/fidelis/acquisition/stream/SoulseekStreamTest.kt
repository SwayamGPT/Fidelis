package com.fidelis.acquisition.stream

import com.fidelis.soulseek.Attr
import com.fidelis.soulseek.FakeServer
import com.fidelis.soulseek.FileInfo
import com.fidelis.soulseek.ShareIndex
import com.fidelis.soulseek.SharedEntry
import com.fidelis.soulseek.SoulseekClient
import com.fidelis.soulseek.SoulseekConfig
import com.fidelis.stream.CachePolicy
import com.fidelis.stream.CloseMode
import com.fidelis.stream.ProgressiveByteSource
import com.fidelis.stream.ReadResult
import com.fidelis.stream.RealFileOps
import com.fidelis.stream.SourceKey
import com.fidelis.stream.SourceState
import com.fidelis.stream.StreamController
import com.fidelis.stream.StreamHandle
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.io.path.createTempDirectory
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/** Gate 3: Soulseek streaming against real clients on the fake network (spec §6, C3). */
class SoulseekStreamTest {
    private val dir = createTempDirectory("slsk-stream").toFile()
    private val closers = mutableListOf<AutoCloseable>()
    @AfterTest fun cleanup() { closers.reversed().forEach { runCatching { it.close() } }; dir.deleteRecursively() }

    private val remote = "@@music\\Artist\\Album\\01 Song.wav"

    /** A real WAV (so the completion decode check can pass), ~3 MB. */
    private val wav: ByteArray = run {
        val frames = 44100 * 17
        val pcm = ByteBuffer.allocate(frames * 4).order(ByteOrder.LITTLE_ENDIAN)
        val rnd = java.util.Random(5)
        repeat(frames) { pcm.putShort(rnd.nextInt().toShort()); pcm.putShort(rnd.nextInt().toShort()) }
        val data = pcm.array()
        val h = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        h.put("RIFF".toByteArray()).putInt(36 + data.size).put("WAVE".toByteArray())
        h.put("fmt ".toByteArray()).putInt(16).putShort(1).putShort(2).putInt(44100).putInt(176400).putShort(4).putShort(16)
        h.put("data".toByteArray()).putInt(data.size)
        h.array() + data
    }

    private fun server() = FakeServer().also { closers += it }
    private fun client(srv: FakeServer, name: String) =
        SoulseekClient(SoulseekConfig(name, "pw", host = "127.0.0.1", port = srv.port, listenPort = 0, indirectTimeoutMs = 4_000, minSearchIntervalMs = 0))
            .also { closers += it; it.start() }

    private fun sharer(srv: FakeServer, limitBps: Long, slots: Int = 2, content: ByteArray = wav): SoulseekClient {
        val f = File(dir, "src-${System.nanoTime()}.wav").apply { writeBytes(content) }
        return client(srv, "sharer").apply {
            setShares(ShareIndex(listOf(SharedEntry(FileInfo(remote, f.length(), mapOf(Attr.DURATION to 17))) { f.inputStream() })))
            setSharing(true)
            setUploadLimits(slots, limitBps)
        }
    }

    private fun until(timeoutMs: Long = 20_000, what: String, cond: () -> Boolean) {
        val end = System.currentTimeMillis() + timeoutMs
        while (!cond()) { if (System.currentTimeMillis() > end) fail("timed out waiting for $what"); Thread.sleep(20) }
    }

    private val policy = CachePolicy(blockSize = 64 * 1024, quotaBytes = 64L shl 20, reservedMinBytes = 8L shl 20, diskMarginBytes = 0,
        progressTimeoutNanos = 2_000_000_000, readDeadlineNanos = 30_000_000_000)

    private class Rig(val provider: SoulseekStreamProvider, val controller: StreamController, val me: SoulseekClient)

    private fun rig(srv: FakeServer): Rig {
        val me = client(srv, "me")
        until(what = "login") { me.isLoggedIn }
        val p = SoulseekStreamProvider({ me }, retryAnswerMs = 8_000)
        val c = StreamController(RealFileOps(), createTempDirectory("cache").toString(), policy, listOf(p)).also { closers += it }
        return Rig(p, c, me)
    }

    private val ref get() = SoulseekStreamProvider.Ref("sharer", remote, wav.size.toLong(), 1411, 17).encode()

    private fun readAt(h: StreamHandle, offset: Long, len: Int, timeoutMs: Long = 30_000): ByteArray {
        val b = ByteArray(len); var got = 0
        val end = System.currentTimeMillis() + timeoutMs
        while (got < len) {
            if (System.currentTimeMillis() > end) fail("read at $offset timed out")
            when (val r = h.source().read(offset + got, b, got, len - got, h.readContext())) {
                is ReadResult.Bytes -> got += r.n
                ReadResult.Stalled -> {}
                else -> fail("read at $offset: $r")
            }
        }
        return b
    }

    @Test fun save_to_library_after_a_partial_stream_resumes_after_the_cached_bytes_and_fetches_nothing_twice() {
        val srv = server(); val s = sharer(srv, limitBps = 1_000_000); until(what = "sharer") { s.isLoggedIn }
        val r = rig(srv)
        val h = r.controller.open("soulseek", ref)
        readAt(h, 0, 1_200_000)
        val st = h.status()
        val prefix = st.bufferedRanges.first().let { assertEquals(0L, it.first); it.last + 1 }
        assertTrue(prefix in 1_200_000 until wav.size.toLong(), "a partial stream: $prefix")
        val e = r.controller.entry(st.key)!!
        // Save to library (spec §3): the cached bytes become the download's .part; the download resumes after them.
        val net = com.fidelis.acquisition.NativeNetwork(r.me, File(dir, "downloads").apply { mkdirs() })
        net.preseed("sharer", remote, com.fidelis.stream.EntrySource(e), prefix)
        h.close(CloseMode.CANCEL_TRANSFER)
        val dest = net.localFile("sharer", remote)
        assertEquals(prefix, File(dest.path + ".part").length())
        // The resume offset: the download's byte count when its transfer starts (C3: nothing fetched twice).
        val resumedAt = java.util.concurrent.atomic.AtomicLong(-1)
        val poll = Thread {
            while (!Thread.currentThread().isInterrupted) {
                r.me.lastDownload("sharer", remote)?.takeIf { !it.streaming && it.state == com.fidelis.soulseek.TransferState.TRANSFERRING }?.let { resumedAt.compareAndSet(-1, it.bytes) }
                try { Thread.sleep(1) } catch (_: InterruptedException) { return@Thread }
            }
        }.apply { start() }
        net.enqueue("sharer", remote, wav.size.toLong())
        until(60_000, "the download: ${r.me.lastDownload("sharer", remote)}") { dest.isFile }
        poll.interrupt(); poll.join()
        assertContentEquals(wav, dest.readBytes())
        assertTrue(resumedAt.get() >= prefix, "the download resumed at ${resumedAt.get()}, after the $prefix cached bytes")
    }

    @Test fun streams_every_byte_from_a_throttled_peer_and_completes_decode_checked() {
        val srv = server(); val s = sharer(srv, limitBps = 1_500_000); until(what = "sharer") { s.isLoggedIn }
        val r = rig(srv)
        val h = r.controller.open("soulseek", ref)
        assertContentEquals(wav, readAt(h, 0, wav.size))
        val e = r.controller.entry(SourceKey("soulseek", "sharer\u0000$remote"))!!
        until(what = "complete") { e.complete }
        assertEquals("decode checked · source not verified", r.provider.completionLabel())
        h.close(CloseMode.CANCEL_TRANSFER)
    }

    @Test fun a_seek_ahead_restarts_at_the_offset_and_the_gap_is_fetched_afterwards() {
        val srv = server(); val s = sharer(srv, limitBps = 200_000); until(what = "sharer") { s.isLoggedIn }
        val r = rig(srv)
        val h = r.controller.open("soulseek", ref)
        until(what = "transfer") { (r.controller.entry(SourceKey("soulseek", "sharer\u0000$remote"))?.bitmap()?.cardinality() ?: 0) > 1 }
        val far = 2_500_000L
        val t0 = System.currentTimeMillis()
        h.aim(far, 1)
        val bytes = readAt(h, far, 10_000)
        val waited = System.currentTimeMillis() - t0
        assertContentEquals(wav.copyOfRange(far.toInt(), far.toInt() + 10_000), bytes)
        assertTrue(waited < 8_000, "the seek restarted at the offset: $waited ms (in order it would take ~12 s)")
        assertEquals(2, r.provider.transfersStarted.get(), "one restart; ${r.provider.startLog}")
        assertTrue(h.status().note?.contains("queue") == true, "the restart warned about the queue: ${h.status().note}")
        // The rest of the file, including the prefix before the seek (Save to library needs it).
        r.controller.entry(SourceKey("soulseek", "sharer\u0000$remote"))!!.let { e -> until(60_000, "the gap") { e.complete } }
        assertContentEquals(wav, readAt(h, 0, wav.size))
        h.close(CloseMode.CANCEL_TRANSFER)
    }

    @Test fun a_seek_into_data_arriving_soon_waits_instead_of_restarting() {
        val srv = server(); val s = sharer(srv, limitBps = 1_000_000); until(what = "sharer") { s.isLoggedIn }
        val r = rig(srv)
        val h = r.controller.open("soulseek", ref)
        val e = r.controller.entry(SourceKey("soulseek", "sharer\u0000$remote"))!!
        until(what = "transfer running for over a second") { e.bitmap().cardinality() > 20 }
        val pos = e.bitmap().nextClearBit(0).toLong() * policy.blockSize
        h.aim(pos + 1_000_000, 1) // ~1 s away at the current rate
        Thread.sleep(500)
        assertEquals(1, r.provider.transfersStarted.get(), "no restart: the data arrives soon in order; ${r.provider.startLog}")
        h.close(CloseMode.CANCEL_TRANSFER)
    }

    @Test fun scrubbing_makes_one_restart() {
        val srv = server(); val s = sharer(srv, limitBps = 150_000); until(what = "sharer") { s.isLoggedIn }
        val r = rig(srv)
        val h = r.controller.open("soulseek", ref)
        until(what = "transfer") { (r.controller.entry(SourceKey("soulseek", "sharer\u0000$remote"))?.bitmap()?.cardinality() ?: 0) > 0 }
        val src = ProgressiveByteSource(h)
        for (i in 1..10) { src.seekHint(1_000_000L + i * 150_000); Thread.sleep(8) }
        Thread.sleep(600)
        assertEquals(2, r.provider.transfersStarted.get(), "ten positions within 100 ms: one restart")
        h.close(CloseMode.CANCEL_TRANSFER)
    }

    @Test fun a_queued_sender_is_shown_as_waiting() {
        val srv = server(); val s = sharer(srv, limitBps = 0, slots = 0); until(what = "sharer") { s.isLoggedIn }
        val r = rig(srv)
        val h = r.controller.open("soulseek", ref)
        until(what = "queued note") { h.status().note?.startsWith("Waiting for the sender") == true }
        h.close(CloseMode.CANCEL_TRANSFER)
    }

    @Test fun a_peer_that_vanishes_makes_the_source_unavailable() {
        val srv = server(); val s = sharer(srv, limitBps = 100_000); until(what = "sharer") { s.isLoggedIn }
        val r = rig(srv)
        val h = r.controller.open("soulseek", ref)
        val e = r.controller.entry(SourceKey("soulseek", "sharer\u0000$remote"))!!
        until(what = "transfer") { e.bitmap().cardinality() > 0 }
        s.close()
        runCatching { until(60_000, "unavailable") { h.status().state == SourceState.SOURCE_UNAVAILABLE } }
            .onFailure { throw AssertionError("state ${h.status().state}, note ${h.status().note}, starts ${r.provider.startLog}, downloads ${r.me.activeDownloads}", it) }
        h.close(CloseMode.CANCEL_TRANSFER)
    }

    @Test fun a_changed_file_at_the_sender_is_never_mixed() {
        val srv = server(); val s = sharer(srv, limitBps = 0, content = wav.copyOf(wav.size - 4096)); until(what = "sharer") { s.isLoggedIn }
        val r = rig(srv)
        val h = r.controller.open("soulseek", ref) // the search result said wav.size; the sender now has another size
        until(what = "unavailable") { h.status().state == SourceState.SOURCE_UNAVAILABLE }
        assertEquals(0, r.controller.entry(SourceKey("soulseek", "sharer\u0000$remote"))!!.bitmap().cardinality(), "no bytes of the other version")
        h.close(CloseMode.CANCEL_TRANSFER)
    }

    @Test fun save_to_library_after_a_seek_completes_in_the_background_and_resumes_after_a_loss() {
        val srv = server(); var s = sharer(srv, limitBps = 400_000); until(what = "sharer") { s.isLoggedIn }
        val r = rig(srv)
        val key = SourceKey("soulseek", "sharer\u0000$remote")
        val h = r.controller.open("soulseek", ref)
        h.aim(2_000_000, 1)
        readAt(h, 2_000_000, 1000)
        h.close(CloseMode.KEEP_TRANSFER) // Save to library: the transfer goes on without the handle
        val e = r.controller.entry(key)!!
        until(what = "some progress") { e.bitmap().cardinality() > 10 }
        s.close() // the peer is lost mid-save
        runCatching { until(60_000, "the background transfer gives up") { key !in r.controller.backgroundKeys() || e.state() == SourceState.SOURCE_UNAVAILABLE } }
            .onFailure { throw AssertionError("state ${e.state()}, starts ${r.provider.startLog}, downloads ${r.me.activeDownloads}", it) }
        r.controller.cancelBackground(key)
        val have = e.bitmap().cardinality()
        assertTrue(have in 1 until e.blockCount, "partial: $have of ${e.blockCount}")
        // The sender is back: the save resumes from the cached blocks (same source only, C3).
        s = sharer(srv, limitBps = 2_000_000); until(what = "sharer back") { s.isLoggedIn }
        val before = r.provider.bytesReceived.get()
        val h2 = r.controller.open("soulseek", ref)
        until(60_000, "complete") { r.controller.entry(key)?.complete == true }
        val fetched = r.provider.bytesReceived.get() - before
        assertTrue(fetched < wav.size - have.toLong() * policy.blockSize / 2, "resumed: fetched $fetched bytes, not the whole ${wav.size}")
        val (src, lease) = r.controller.openCompleted(key)!!
        val all = ByteArray(wav.size); var pos = 0
        while (pos < all.size) pos += src.read(pos.toLong(), all, pos, all.size - pos)
        lease.close()
        assertContentEquals(wav, all, "the saved file is the original bytes, prefix included")
        h2.close(CloseMode.CANCEL_TRANSFER)
    }
}
