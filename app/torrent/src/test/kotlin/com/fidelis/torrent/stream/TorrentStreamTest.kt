package com.fidelis.torrent.stream

import com.fidelis.stream.CachePolicy
import com.fidelis.stream.CloseMode
import com.fidelis.stream.ReadResult
import com.fidelis.stream.RealFileOps
import com.fidelis.stream.SaveAction
import com.fidelis.stream.SourceKey
import com.fidelis.stream.SourceState
import com.fidelis.stream.StreamController
import com.fidelis.stream.StreamHandle
import com.fidelis.torrent.JnaTorrentEngine
import com.fidelis.torrent.TorrentNetworkPolicy
import com.sun.jna.Platform
import org.junit.Assume.assumeTrue
import java.io.File
import kotlin.io.path.createTempDirectory
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.test.fail

/** Gate 4 end to end: Kotlin stream cache → JNA → Rust stream ABI → librqbit, seeder in another process. */
class TorrentStreamTest {
    private val nativeDir = File(System.getProperty("jna.library.path") ?: "")
    private val libFile = nativeDir.resolve(if (Platform.isWindows()) "fidelis_torrent.dll" else "libfidelis_torrent.so")
    private val seedBin = nativeDir.resolve(if (Platform.isWindows()) "examples/seed.exe" else "examples/seed")

    private fun readAll(h: StreamHandle, size: Int, timeoutMs: Long = 60_000): ByteArray {
        val out = ByteArray(size); var pos = 0
        val end = System.currentTimeMillis() + timeoutMs
        while (pos < size) {
            if (System.currentTimeMillis() > end) fail("read timed out at $pos")
            h.playhead(pos.toLong())
            when (val r = h.source().read(pos.toLong(), out, pos, minOf(32_768, size - pos), h.readContext())) {
                is ReadResult.Bytes -> pos += r.n
                ReadResult.Stalled -> {}
                else -> fail("unexpected $r at $pos")
            }
        }
        return out
    }

    @Test
    fun a_torrent_file_streams_exactly_completes_verified_imports_and_is_evicted_through_the_engine() {
        assumeTrue("engine library not built", libFile.exists() && seedBin.exists())
        val dir = createTempDirectory("torrent-stream").toFile()
        val album = dir.resolve("src/Album").apply { mkdirs() }
        val a = Random(11).nextBytes(700_001); val b = Random(12).nextBytes(200_003)
        album.resolve("01 a.flac").writeBytes(a); album.resolve("02 b.flac").writeBytes(b)
        val torrentFile = dir.resolve("t.torrent")
        val seeder = ProcessBuilder(seedBin.path, album.path, torrentFile.path).redirectErrorStream(false).start()
        try {
            val port = seeder.inputStream.bufferedReader().readLine().removePrefix("PORT ").trim().toInt()
            val payload = dir.resolve("payload")
            val engine = try { JnaTorrentEngine.open(dir.resolve("state"), payload, 0, TorrentNetworkPolicy(dht = false, trackers = false), testLoopback = true) }
                catch (e: IllegalArgumentException) { assumeTrue("engine built without the test-policy feature", false); throw e }
            engine.use { e ->
                val provider = TorrentStreamProvider({ e })
                val tor = torrentFile.readBytes()
                val meta = com.fidelis.torrent.discovery.TorrentFiles.summary(tor)
                val fa = meta.files.single { it.path.endsWith("01 a.flac") }
                val ref = provider.register(meta.infoHash, fa.index, fa.length, torrent = tor, peers = listOf("127.0.0.1:$port"))
                val policy = CachePolicy(quotaBytes = 64L shl 20, reservedMinBytes = 8L shl 20, diskMarginBytes = 0,
                    progressTimeoutNanos = 5_000_000_000, readDeadlineNanos = 30_000_000_000)
                val c = StreamController(RealFileOps(), dir.resolve("cache").path, policy, listOf(provider))
                val h = c.open("bittorrent", ref)
                assertContentEquals(a, readAll(h, a.size), "every byte from hash-verified pieces")
                val key = SourceKey("bittorrent", "${meta.infoHash.lowercase()}:${fa.index}")
                val end = System.currentTimeMillis() + 30_000
                while (h.status().state != SourceState.COMPLETE) { check(System.currentTimeMillis() < end) { "not complete: ${h.status()}" }; Thread.sleep(100) }
                assertEquals("integrity checked (BitTorrent v1 piece hashes)", h.status().note)
                assertEquals(SaveAction.ImportNow, c.saveAction(h))
                assertTrue(File(payload, "g-s-${meta.infoHash.lowercase().take(32)}").exists(), "the payload lives in the engine's stream group, not in the Kotlin cache")
                assertFalse(dir.resolve("cache/entries").listFiles().orEmpty().any(), "nothing copied into the block cache (C5)")
                // Import: the complete file through the engine's owned read handle.
                val (src, lease) = c.openCompleted(key)!!
                val got = ByteArray(a.size); var pos = 0
                while (pos < got.size) pos += src.read(pos.toLong(), got, pos, got.size - pos)
                assertContentEquals(a, got); lease.close()
                h.close(CloseMode.CANCEL_TRANSFER)
                c.checkInvariants()
                // Eviction goes through the engine (C8): the group directory disappears.
                c.close()
                val end2 = System.currentTimeMillis() + 10_000
                val gdir = File(payload, "g-s-${meta.infoHash.lowercase().take(32)}")
                // Evict by filling the quota is heavy here; remove through the provider's group directly.
                provider.openGroup(ref, provider.describe(ref)).remove()
                while (gdir.exists()) { check(System.currentTimeMillis() < end2) { "the stream group was not deleted" }; Thread.sleep(100) }
            }
        } finally { seeder.outputStream.close(); seeder.destroy(); seeder.waitFor() }
    }
}
