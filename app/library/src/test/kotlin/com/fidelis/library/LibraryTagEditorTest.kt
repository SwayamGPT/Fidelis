package com.fidelis.library

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.fidelis.codec.flac.ChannelSource
import com.fidelis.codec.flac.Decoders
import com.fidelis.codec.tags.ContainerTagWriter
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class LibraryTagEditorTest {
    private val root = createTempDirectory("tagedit").toFile()
    private val db = File(root, "lib.db")
    private fun open() = Library.open(JdbcSqliteDriver("jdbc:sqlite:${db.path}"))
    private val lib = open()

    private fun wav(name: String, frames: Int = 2000): File {
        val data = ByteBuffer.allocate(frames * 4).order(ByteOrder.LITTLE_ENDIAN).apply { repeat(frames) { putShort((it * 7).toShort()); putShort((-it).toShort()) } }.array()
        val fmt = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN).putShort(1).putShort(2).putInt(44100).putInt(44100 * 4).putShort(4).putShort(16).array()
        fun chunk(id: String, b: ByteArray) = id.toByteArray() + ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(b.size).array() + b
        val body = "WAVE".toByteArray() + chunk("fmt ", fmt) + chunk("JUNK", ByteArray(6) { 9 }) + chunk("data", data)
        return File(root, name).apply { writeBytes("RIFF".toByteArray() + ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(body.size).array() + body) }
    }
    private fun idOf(lib: Library, f: File) = lib.db.filesQueries.fileByPath(f.path).executeAsOne().id
    private fun sha(f: File) = MessageDigest.getInstance("SHA-256").digest(f.readBytes()).joinToString("") { "%02x".format(it) }
    private fun title(f: File) = ChannelSource.open(f).use { s -> Decoders.open(s).use { it.comments?.first("TITLE") } }
    private val tags = mapOf("TITLE" to listOf("New Title"), "ARTIST" to listOf("Someone"))

    private fun scanned(name: String): Pair<File, Long> {
        val f = wav(name)
        lib.scan(FileEntries.walk(root))
        return f to idOf(lib, f)
    }

    @Test fun editCommitsTheFinalHash() {
        val (f, id) = scanned("a.wav")
        val r = LibraryTagEditor(lib, OpenFileRegistry()).edit(id, f, tags)
        assertIs<LibraryTagEditor.Outcome.Done>(r)
        assertEquals("New Title", title(f))
        assertEquals(sha(f), lib.db.filesQueries.fileById(id).executeAsOne().content_sha256)
        assertTrue(lib.db.tagRewritesQueries.openRewrites().executeAsList().isEmpty())
    }

    @Test fun openFileDefersThenRetries() {
        val (f, id) = scanned("b.wav")
        val reg = OpenFileRegistry()
        val owner = object : OpenFileRegistry.Owner { override val name = "upload"; override var alive = true }
        val ed = LibraryTagEditor(lib, reg)
        val lease = reg.acquire(f.path, owner)
        val before = sha(f)
        assertIs<LibraryTagEditor.Outcome.Deferred>(ed.edit(id, f, tags))
        assertEquals(before, sha(f))
        lease.close()
        assertEquals(listOf<LibraryTagEditor.Outcome>(LibraryTagEditor.Outcome.Done), ed.retryDeferred())
        assertEquals("New Title", title(f))
    }

    @Test fun leasesNeverExpireButDeadOwnersAreSwept() {
        val reg = OpenFileRegistry()
        val live = object : OpenFileRegistry.Owner { override val name = "slow upload"; override val alive = true }
        val dead = object : OpenFileRegistry.Owner { override val name = "ended"; override var alive = true }
        reg.acquire("/x", live); reg.acquire("/y", dead)
        dead.alive = false
        assertEquals(1, reg.sweep())
        assertTrue(reg.isOpen("/x")); assertFalse(reg.isOpen("/y"))
        reg.releaseAll(live); assertEquals(0, reg.size)
    }

    /** A crash at each journal state, then reconciliation on the next start. */
    @Test fun crashAtEachStateReconciles() {
        for ((i, state) in listOf("PREPARED", "TEMP_VERIFIED", "FILE_REPLACED").withIndex()) {
            val f = wav("c$i.wav", frames = 2000 + i)
            lib.scan(FileEntries.walk(root))
            val id = idOf(lib, f)
            val before = sha(f)
            val ed = LibraryTagEditor(lib, OpenFileRegistry(), crashAfter = { if (it == state) throw LibraryTagEditor.SimulatedCrash() })
            assertFailsWith<LibraryTagEditor.SimulatedCrash> { ed.edit(id, f, tags) }
            // next start: a fresh library on the same database
            val lib2 = open()
            assertEquals(1, LibraryTagEditor(lib2, OpenFileRegistry()).reconcile(), state)
            assertEquals(0, LibraryTagEditor(lib2, OpenFileRegistry()).reconcile(), "reconcile is idempotent")
            assertFalse(ContainerTagWriter.partFile(f).exists(), state)
            val row = lib2.db.filesQueries.fileById(id).executeAsOne()
            when (state) {
                "PREPARED" -> { assertEquals(before, sha(f)); assertEquals(null, title(f)) }
                else -> { assertEquals("New Title", title(f), state); assertEquals(sha(f), row.content_sha256, state) }
            }
        }
    }

    @Test fun tagJsonRoundTrips() {
        val m = mapOf("A" to listOf("x\"y", "\\", "tab\tnew\nline"), "B" to emptyList(), "C" to listOf("ü"))
        assertEquals(m, TagJson.decode(TagJson.encode(m)))
    }

    @Test fun upgradesVersion3Databases() {
        val f = File(root, "v3.db")
        File("src/main/sqldelight/databases/3.db").copyTo(f)
        JdbcSqliteDriver("jdbc:sqlite:${f.path}").use { it.execute(null, "PRAGMA user_version = 3", 0) }
        val lib = Library.open(JdbcSqliteDriver("jdbc:sqlite:${f.path}"))
        assertTrue(lib.db.tagRewritesQueries.openRewrites().executeAsList().isEmpty())
    }
}
