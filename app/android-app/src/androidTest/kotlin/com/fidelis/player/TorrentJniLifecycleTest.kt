package com.fidelis.player

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.fidelis.torrent.FtError
import com.fidelis.torrent.JniTorrentEngine
import com.fidelis.torrent.TorrentJni
import com.fidelis.torrent.TorrentNetworkPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicInteger

/**
 * C8 / C15 through JNI on Android: the Rust stream-group lifecycle. A torrent with no peers keeps a read
 * blocked; removing its group ends the read with REMOVED at once, the group is deleted only when its last
 * stream closes, and a stale stream id is refused afterwards.
 */
@RunWith(AndroidJUnit4::class)
class TorrentJniLifecycleTest {
    @Test fun removal_during_a_blocked_read_ends_it_and_deletes_after_the_last_close() {
        assumeTrue("libfidelis_torrent.so is not in this APK's ABI", TorrentJni.load())
        val root = File(InstrumentationRegistry.getInstrumentation().targetContext.filesDir, "torrent-jni-test").apply { deleteRecursively(); mkdirs() }
        val engine = JniTorrentEngine.open(File(root, "state"), File(root, "payload"), 0,
            TorrentNetworkPolicy(allowLan = false, dht = false, trackers = false)) { error("no owned files in this test") }
        try {
            val id = engine.addTorrent("s-lifecycle", torrent("song.flac", ByteArray(300_000) { (it * 7).toByte() }), null, false)
            val a = engine.streamOpen(id, 0)
            val b = engine.streamOpen(id, 0) // a second stream on the same group
            val rc = AtomicInteger(Int.MIN_VALUE)
            val reader = Thread { rc.set(engine.streamRead(a, 1, 0, ByteArray(16_384), 0, 16_384, 60_000)) }.apply { start() }
            Thread.sleep(500)
            assertEquals("the read is still blocked: no peers", Int.MIN_VALUE, rc.get())
            val t0 = System.nanoTime()
            engine.groupRemove(id, true)
            reader.join(5_000)
            val ms = (System.nanoTime() - t0) / 1_000_000
            println("torrent jni test: blocked read ended with ${FtError.of(rc.get())} in $ms ms")
            assertEquals(FtError.REMOVED.code, rc.get())
            assertTrue("the blocked read ended promptly ($ms ms)", ms < 2_000)
            assertEquals("removing while streams are open", 1, engine.groupState(id))
            engine.streamClose(a)
            assertEquals("still removing: one stream is open", 1, engine.groupState(id))
            engine.streamClose(b)
            val end = System.currentTimeMillis() + 10_000
            while (engine.groupState(id) != 2 && System.currentTimeMillis() < end) Thread.sleep(20)
            assertEquals("removed once the last stream closed", 2, engine.groupState(id))
            val left = File(root, "payload").listFiles().orEmpty().filter { it.name.contains("lifecycle") }
            assertTrue("the group's files are deleted: $left", left.isEmpty())
            val stale = runCatching { engine.streamRead(a, 2, 0, ByteArray(16), 0, 16, 1_000) }
            assertTrue("a stale stream id is refused (${stale.getOrNull() ?: stale.exceptionOrNull()})",
                stale.isFailure || stale.getOrNull()!! < 0)
            println("torrent jni test: removed and deleted after the last close; stale id refused")
        } finally { engine.close(); root.deleteRecursively() }
    }

    /** A single-file v1 torrent (16 KiB pieces), bencoded. */
    private fun torrent(name: String, data: ByteArray): ByteArray {
        val pieceLen = 16_384
        val pieces = ByteArrayOutputStream()
        var o = 0
        while (o < data.size) { val n = minOf(pieceLen, data.size - o); pieces.write(MessageDigest.getInstance("SHA-1").apply { update(data, o, n) }.digest()); o += n }
        val out = ByteArrayOutputStream()
        fun s(x: String) { val b = x.toByteArray(); out.write("${b.size}:".toByteArray()); out.write(b) }
        fun bytes(b: ByteArray) { out.write("${b.size}:".toByteArray()); out.write(b) }
        fun i(x: Long) { out.write("i${x}e".toByteArray()) }
        out.write('d'.code); s("info"); out.write('d'.code)
        s("length"); i(data.size.toLong()); s("name"); s(name); s("piece length"); i(pieceLen.toLong()); s("pieces"); bytes(pieces.toByteArray())
        out.write('e'.code); out.write('e'.code)
        return out.toByteArray()
    }
}
