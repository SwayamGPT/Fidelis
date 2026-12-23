package com.fidelis.torrent

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.fidelis.acquisition.provider.AttemptId
import com.fidelis.acquisition.provider.ResolvedCandidate
import com.fidelis.acquisition.provider.TaskId
import com.fidelis.acquisition.provider.TransferEvent
import com.fidelis.library.Library
import com.sun.jna.Platform
import org.junit.Assume.assumeTrue
import java.io.File
import java.nio.ByteBuffer
import kotlin.io.path.createTempDirectory
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs

/**
 * Kotlin → JNA → Rust → librqbit, with a seeder in another process (one session per process).
 * Needs the engine built with the test-policy feature, and the `seed` example; skipped otherwise.
 */
class JnaTorrentEngineTest {
    private val nativeDir = File(System.getProperty("jna.library.path") ?: "")
    private val libFile = nativeDir.resolve(if (Platform.isWindows()) "fidelis_torrent.dll" else "libfidelis_torrent.so")
    private val seedBin = nativeDir.resolve(if (Platform.isWindows()) "examples/seed.exe" else "examples/seed")

    @Test
    fun a_file_downloads_through_the_provider_and_is_read_through_the_owned_handle_only() {
        assumeTrue("engine library not built", libFile.exists() && seedBin.exists())
        val dir = createTempDirectory("jna-torrent").toFile()
        val album = dir.resolve("src/Album").apply { mkdirs() }
        val a = Random(1).nextBytes(300_001); val b = Random(2).nextBytes(500_003)
        album.resolve("01 a.flac").writeBytes(a); album.resolve("02 b.flac").writeBytes(b)
        val torrentFile = dir.resolve("t.torrent")
        val seeder = ProcessBuilder(seedBin.path, album.path, torrentFile.path).redirectErrorStream(false).start()
        try {
            val port = seeder.inputStream.bufferedReader().readLine().removePrefix("PORT ").trim().toInt()
            val payload = dir.resolve("payload")
            val opened = try { JnaTorrentEngine.open(dir.resolve("state"), payload, 0, TorrentNetworkPolicy(dht = false, trackers = false), testLoopback = true) }
                catch (e: IllegalArgumentException) { assumeTrue("engine built without the test-policy feature", false); throw e }
            opened.use { engine ->
                val lib = Library.open(JdbcSqliteDriver("jdbc:sqlite:${dir.resolve("lib.db").path}"))
                val p = TorrentProvider(lib.db, engine, payload)
                val gid = p.addGroup(torrentFile.readBytes(), null, "Album", seeding = false)
                val files = p.files(gid)
                val ia = files.single { it.path.endsWith("01 a.flac") }.index
                val t = TaskId("task-a")
                val h = p.download(t, AttemptId(t, 1), ResolvedCandidate("torrent", files[ia].path, files[ia].length, "flac", gid, ia))
                engine.addPeer(engine.groups().single().engineId, "127.0.0.1:$port")
                val end = System.currentTimeMillis() + 60_000
                while (h.events.value !is TransferEvent.Completed) {
                    check(System.currentTimeMillis() < end) { "timed out: ${h.events.value}" }
                    Thread.sleep(200); p.poll()
                }
                assertEquals(300_001, assertIs<TransferEvent.Completed>(h.events.value).transfer.expectedSize)
                val got = p.openCompleted(t, AttemptId(t, 1)).use { src ->
                    val out = java.io.ByteArrayOutputStream()
                    val buf = ByteBuffer.allocate(64 * 1024)
                    while (src.channel.read(buf.clear()) > 0) out.write(buf.array(), 0, buf.position())
                    out.toByteArray()
                }
                assertContentEquals(a, got)
                // An unselected file is never handed out.
                val ib = files.single { it.path.endsWith("02 b.flac") }.index
                assertFailsWith<TorrentException> { engine.openFile(engine.groups().single().engineId, ib) }
            }
        } finally { seeder.outputStream.close(); seeder.destroy(); seeder.waitFor() }
    }

    @Test
    fun the_engine_refuses_a_second_session_and_reports_its_reason() {
        assumeTrue("engine library not built", libFile.exists())
        val dir = createTempDirectory("jna-torrent2").toFile()
        JnaTorrentEngine.open(dir.resolve("s"), dir.resolve("p"), 0, TorrentNetworkPolicy(dht = false, trackers = false)).use {
            val e = assertFailsWith<TorrentException> { JnaTorrentEngine.open(dir.resolve("s"), dir.resolve("p"), 0, TorrentNetworkPolicy(dht = false)) }
            assertEquals(FtError.DUPLICATE, e.error)
            assertEquals(true, e.message!!.contains("already live"))
        }
    }
}
