package com.fidelis.library

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.fidelis.codec.flac.ByteSource
import com.fidelis.codec.flac.ChannelSource
import com.fidelis.codec.flac.FlacWriter
import com.fidelis.library.db.Audio_files
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.io.path.createTempDirectory
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Step 4: identity, verification states, deduplication and the v3 → v4 migration. */
class LibraryIdentityTest {
    private val root = createTempDirectory("ident").toFile()
    private val lib = Library.open(JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY))
    private val open = { f: Audio_files -> ChannelSource.open(File(f.path)) as ByteSource }
    private val q get() = lib.db.filesQueries

    private fun samples(seed: Int, frames: Int = 4000) = Random(seed).let { r -> IntArray(frames * 2) { r.nextInt(-32768, 32768) } }

    private fun flac(name: String, s: IntArray, title: String, rate: Int = 44100) =
        File(root, name).also { FlacWriter.write(it, s, rate, 2, 16, mapOf("TITLE" to listOf(title), "ARTIST" to listOf("Band"))) }

    private fun wav(name: String, s: IntArray, title: String, rate: Int = 44100, cutBytes: Int = 0): File {
        val data = ByteBuffer.allocate(s.size * 2).order(ByteOrder.LITTLE_ENDIAN).apply { s.forEach { putShort(it.toShort()) } }.array()
        val fmt = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN).putShort(1).putShort(2).putInt(rate).putInt(rate * 4).putShort(4).putShort(16).array()
        fun chunk(id: String, b: ByteArray) = id.toByteArray() + ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(b.size).array() + b + (if (b.size % 2 == 1) byteArrayOf(0) else byteArrayOf())
        val info = "INFO".toByteArray() + chunk("INAM", (title + "\u0000").toByteArray()) + chunk("IART", "Band\u0000".toByteArray())
        val body = "WAVE".toByteArray() + chunk("fmt ", fmt) + chunk("LIST", info) + chunk("data", data)
        val all = "RIFF".toByteArray() + ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(body.size).array() + body
        return File(root, name).apply { writeBytes(all.copyOf(all.size - cutBytes)) }
    }

    private fun row(f: File) = q.fileByPath(f.toPath().toRealPath().toString()).executeAsOne()
    private fun verify(f: File) = lib.verify(row(f).id, open)
    private fun scan() = lib.scan(FileEntries.walk(root))

    @Test fun sameAudioInFlacAndWavJoinsOneVariant() {
        val s = samples(1)
        val a = flac("a.flac", s, "Song"); val b = wav("b.wav", s, "Song (2011 Remaster)")
        scan()
        assertEquals("WAV", row(b).codec); assertEquals("PENDING", row(b).verification_state)
        assertNotEquals(row(a).variant_id, row(b).variant_id, "different labels start in different variants")
        verify(a); verify(b)
        val ra = row(a); val rb = row(b)
        assertEquals("VERIFIED", ra.verification_state); assertEquals("VERIFIED", rb.verification_state)
        assertEquals(ra.pcm_sha256, rb.pcm_sha256); assertEquals(ra.pcm_format, rb.pcm_format)
        assertEquals(ra.variant_id, rb.variant_id, "identical audio is one mastering")
        assertEquals(1, lib.sameAudioGroups().size)
        assertEquals("v1;rate=44100;ch=2;bits=16;layout=1:00000003", rb.pcm_format)
    }

    @Test fun differentRateNeverMerges() {
        val s = samples(2)
        val a = flac("a.flac", s, "Song"); val b = wav("b.wav", s, "Song (2011 Remaster)", rate = 48000)
        scan(); verify(a); verify(b)
        assertNotEquals(row(a).pcm_sha256, row(b).pcm_sha256)
        assertNotEquals(row(a).variant_id, row(b).variant_id)
    }

    @Test fun damagedFilesHaveNoIdentityAndNeverMerge() {
        val s = samples(3)
        flac("a.flac", s, "Song"); val b = wav("b.wav", s, "Song (2011 Remaster)", cutBytes = 10)
        scan(); verify(b)
        val rb = row(b)
        assertEquals("DAMAGED", rb.verification_state); assertNull(rb.pcm_sha256)
        assertEquals("CORRUPT", rb.scan_state)
    }

    @Test fun transientReadErrorsStayPending() {
        val b = wav("b.wav", samples(4), "Song")
        scan()
        val failing = { f: Audio_files ->
            val real = ChannelSource.open(File(f.path))
            object : ByteSource by real {
                override fun read(position: Long, dst: ByteArray, off: Int, len: Int): Int = if (position > 2000) throw IOException("disk went away") else real.read(position, dst, off, len)
            } as ByteSource
        }
        lib.verify(row(b).id, failing)
        val r = row(b)
        assertEquals("PENDING", r.verification_state); assertEquals("disk went away", r.last_verify_error)
        assertEquals("OK", r.scan_state, "a transient error never marks a file damaged")
        verify(b)
        assertEquals("VERIFIED", row(b).verification_state)
    }

    @Test fun theSameFileTwiceIsADuplicateNotASecondIdentity() {
        val a = wav("a.wav", samples(5), "Song")
        a.copyTo(File(root, "copy.wav"))
        scan(); verify(a); verify(File(root, "copy.wav"))
        val copy = row(File(root, "copy.wav"))
        assertEquals(row(a).id, copy.duplicate_of); assertNull(copy.content_sha256)
    }

    @Test fun headerLengthIsEnforcedByTheDatabase() {
        val a = wav("a.wav", samples(6), "Song"); scan()
        val id = row(a).id
        val e = assertFailsWith<Exception> { q.setIdentity("VERIFIED", "x", null, "f", "00".repeat(14) + "03" + "00".repeat(17), null, null, id) }
        assertTrue(e.message!!.contains("layout kind"), e.message)
        q.setIdentity("VERIFIED", "x", null, "f", "4650434d01000200" + "0".repeat(48), null, null, id)
    }

    @Test fun dsdIsNotApplicable() {
        // the existing DSD test covers scanning; here the state alone
        val r = Library.open(JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY))
        r.db.filesQueries.insertFile("/x.dsf", null, null, 1, 1, 2822400, 1, 2, 1, null, "OK", "TAGS", 0.0, "UNKNOWN", 1, "DSD", "NOT_APPLICABLE")
        assertEquals("NOT_APPLICABLE", r.db.filesQueries.fileByPath("/x.dsf").executeAsOne().verification_state)
    }

    /**
     * The migrated released v3 schema equals a freshly created v4 schema: every table's columns,
     * every index and trigger. (A fast stand-in for SQLDelight's verifyMigrations, which CI does not run.)
     */
    @Test fun migratedSchemaEqualsFreshSchema() {
        fun describe(d: JdbcSqliteDriver): Map<String, String> {
            val out = sortedMapOf<String, String>()
            d.executeQuery(null, "SELECT type, name, sql FROM sqlite_master WHERE name NOT LIKE 'sqlite_%' ORDER BY name", { c ->
                val rows = mutableListOf<Triple<String, String, String?>>()
                while (c.next().value) rows += Triple(c.getString(0)!!, c.getString(1)!!, c.getString(2))
                app.cash.sqldelight.db.QueryResult.Value(rows)
            }, 0).value.forEach { (type, name, sql) ->
                out["$type:$name"] = if (type == "table") d.executeQuery(null, "PRAGMA table_info('$name')", { c ->
                    val cols = mutableListOf<String>()
                    while (c.next().value) cols += listOf(c.getString(1), c.getString(2)?.uppercase(), c.getLong(3), c.getString(4), c.getLong(5)).joinToString("|")
                    app.cash.sqldelight.db.QueryResult.Value(cols.joinToString(";"))
                }, 0).value else (sql ?: "").replace(Regex("\\s+"), " ").trim()
            }
            return out
        }
        val f = File(root, "m3.db")
        File("src/main/sqldelight/databases/3.db").copyTo(f)
        JdbcSqliteDriver("jdbc:sqlite:${f.path}").use { it.execute(null, "PRAGMA user_version = 3", 0) }
        val migrated = Library.open(JdbcSqliteDriver("jdbc:sqlite:${f.path}")).driver as JdbcSqliteDriver
        val fresh = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).also { com.fidelis.library.db.LibraryDatabase.Schema.create(it) }
        assertEquals(describe(fresh), describe(migrated))
    }

    /** A v3 database (the released schema) with duplicate hashes migrates without losing anything. */
    @Test fun v3WithDuplicateHashesMigrates() {
        val f = File(root, "v3.db")
        File("src/main/sqldelight/databases/3.db").copyTo(f)
        JdbcSqliteDriver("jdbc:sqlite:${f.path}").use { d ->
            d.execute(null, "PRAGMA user_version = 3", 0)
            d.execute(null, "INSERT INTO audio_files(id, path, file_size, modified_at, sample_rate, bits_per_sample, channels, total_samples, content_sha256, scan_state, metadata_source, added_at) VALUES (1, '/a.flac', 1, 1, 44100, 16, 2, 1, 'aaa', 'OK', 'TAGS', 1)", 0)
            d.execute(null, "INSERT INTO audio_files(id, path, file_size, modified_at, sample_rate, bits_per_sample, channels, total_samples, content_sha256, scan_state, metadata_source, added_at) VALUES (2, '/copy.flac', 1, 1, 44100, 16, 2, 1, 'aaa', 'OK', 'TAGS', 1)", 0)
            d.execute(null, "INSERT INTO audio_files(id, path, file_size, modified_at, sample_rate, bits_per_sample, channels, total_samples, content_sha256, scan_state, metadata_source, added_at) VALUES (3, '/x.dsf', 1, 1, 2822400, 1, 2, 1, 'bbb', 'OK', 'TAGS', 1)", 0)
            d.execute(null, "INSERT INTO artists(id, name, sort_name, name_key) VALUES (1, 'a', 'a', 'a')", 0)
            d.execute(null, "INSERT INTO recordings(id, artist_id, title, title_key, kind) VALUES (1, 1, 't', 't', 'STUDIO')", 0)
            d.execute(null, "INSERT INTO playback_history(recording_id, file_id, device, played_at, ms_played, output_mode) VALUES (1, 2, 'd', 1, 1, 'x')", 0)
            d.execute(null, "INSERT INTO playback_history(recording_id, file_id, device, played_at, ms_played, output_mode) VALUES (1, 2, 'd', 2, 1, 'x')", 0)
        }
        val lib = Library.open(JdbcSqliteDriver("jdbc:sqlite:${f.path}"))
        val fq = lib.db.filesQueries
        val one = fq.fileById(1).executeAsOne(); val two = fq.fileById(2).executeAsOne(); val dsd = fq.fileById(3).executeAsOne()
        // the row with play history is canonical; nothing is deleted
        assertEquals("aaa", two.content_sha256); assertNull(two.duplicate_of)
        assertEquals(2L, one.duplicate_of); assertNull(one.content_sha256)
        assertEquals("NOT_APPLICABLE", dsd.verification_state); assertEquals("DSD", dsd.codec)
        assertEquals("PENDING", one.verification_state); assertNull(one.pcm_sha256)
        assertNotNull(fq.fileById(1).executeAsOneOrNull())
    }

    /** The database written by the released v3 app (testdata/db/README.md) migrates to v4 with nothing lost. */
    @Test fun theReleasedV3DatabaseMigrates() {
        val f = File(root, "v3-release.db")
        File("testdata/db/v3-release.db").copyTo(f)
        fun count(sql: String) = JdbcSqliteDriver("jdbc:sqlite:${f.path}").use { d -> d.executeQuery(null, sql, { c -> c.next(); app.cash.sqldelight.db.QueryResult.Value(c.getLong(0)!!) }, 0).value }
        val playlists = count("SELECT count(*) FROM playlist_entries"); val plays = count("SELECT count(*) FROM playback_history")
        val files = count("SELECT count(*) FROM audio_files"); val recordings = count("SELECT count(*) FROM recordings")
        assertTrue(playlists > 0 && plays > 0 && files == 5L)
        val lib = Library.open(JdbcSqliteDriver("jdbc:sqlite:${f.path}"))
        assertEquals(5L, count("PRAGMA user_version"))
        assertEquals(files, count("SELECT count(*) FROM audio_files"), "no file row is deleted")
        assertEquals(recordings, count("SELECT count(*) FROM recordings"))
        assertEquals(playlists, count("SELECT count(*) FROM playlist_entries"), "playlists survive")
        assertEquals(plays, count("SELECT count(*) FROM playback_history"), "play history survives")
        assertEquals(1L, count("SELECT count(*) FROM audio_files WHERE duplicate_of IS NOT NULL"), "the copy is marked, not deleted")
        assertEquals(0L, count("SELECT count(*) FROM (SELECT content_sha256 FROM audio_files WHERE content_sha256 IS NOT NULL GROUP BY 1 HAVING count(*) > 1)"))
        assertEquals(1L, count("SELECT count(*) FROM audio_files WHERE codec = 'DSD' AND verification_state = 'NOT_APPLICABLE'"))
        assertEquals(4L, count("SELECT count(*) FROM audio_files WHERE codec = 'FLAC' AND verification_state = 'PENDING' AND pcm_sha256 IS NULL"))
        assertEquals(0L, count("SELECT count(*) FROM playback_history WHERE file_id IN (SELECT id FROM audio_files WHERE duplicate_of IS NOT NULL)"), "history is re-pointed to the canonical row")
        assertTrue(lib.db.catalogQueries.allTracks().executeAsList().isNotEmpty())
    }

    /** v4 → v5 (R2): history keeps every row and gains the listening-signal columns; the DJ tables exist. */
    @Test fun v4MigratesToV5KeepingHistory() {
        val f = File(root, "v4.db")
        File("src/main/sqldelight/databases/4.db").copyTo(f)
        JdbcSqliteDriver("jdbc:sqlite:${f.path}").use { d ->
            d.execute(null, "PRAGMA user_version = 4", 0)
            d.execute(null, "INSERT INTO artists(id, name, sort_name, name_key) VALUES (1, 'a', 'a', 'a')", 0)
            d.execute(null, "INSERT INTO recordings(id, artist_id, title, title_key, kind) VALUES (1, 1, 't', 't', 'STUDIO')", 0)
            d.execute(null, "INSERT INTO playback_history(recording_id, file_id, device, played_at, ms_played, output_mode) VALUES (1, NULL, 'd', 5, 1000, 'x')", 0)
        }
        val lib = Library.open(JdbcSqliteDriver("jdbc:sqlite:${f.path}"))
        fun count(sql: String) = lib.driver.executeQuery(null, sql, { c -> c.next(); app.cash.sqldelight.db.QueryResult.Value(c.getLong(0)!!) }, 0).value
        assertEquals(5L, count("PRAGMA user_version"))
        assertEquals(1L, count("SELECT count(*) FROM playback_history WHERE ended IS NULL AND seeks = 0 AND replay = 0"), "old rows kept, new signals unknown")
        for (t in listOf("audio_features", "audio_feature_windows", "track_analysis", "taste_profile", "dj_sessions", "dj_session_tracks", "history_rollup_tracks", "history_rollup_artists"))
            assertEquals(0L, count("SELECT count(*) FROM $t"), t)
    }

    /** An interrupted v4 → v5 migration rolls back: the database is still a readable v4 with nothing lost. */
    @Test fun anInterruptedMigrationLeavesAReadableV4() {
        val f = File(root, "v4-broken.db")
        File("src/main/sqldelight/databases/4.db").copyTo(f)
        JdbcSqliteDriver("jdbc:sqlite:${f.path}").use { d ->
            d.execute(null, "PRAGMA user_version = 4", 0)
            d.execute(null, "INSERT INTO artists(id, name, sort_name, name_key) VALUES (1, 'a', 'a', 'a')", 0)
            d.execute(null, "INSERT INTO recordings(id, artist_id, title, title_key, kind) VALUES (1, 1, 't', 't', 'STUDIO')", 0)
            d.execute(null, "INSERT INTO playback_history(recording_id, file_id, device, played_at, ms_played, output_mode) VALUES (1, NULL, 'd', 5, 1000, 'x')", 0)
            // A table in the way makes the migration fail after its first statements (the ALTERs).
            d.execute(null, "CREATE TABLE taste_profile (x INTEGER)", 0)
        }
        assertFailsWith<Exception> { Library.open(JdbcSqliteDriver("jdbc:sqlite:${f.path}")) }
        JdbcSqliteDriver("jdbc:sqlite:${f.path}").use { d ->
            fun count(sql: String) = d.executeQuery(null, sql, { c -> c.next(); app.cash.sqldelight.db.QueryResult.Value(c.getLong(0)!!) }, 0).value
            assertEquals(4L, count("PRAGMA user_version"))
            assertEquals(1L, count("SELECT count(*) FROM playback_history"))
            assertEquals(0L, count("SELECT count(*) FROM pragma_table_info('playback_history') WHERE name = 'ended'"), "the ALTERs were rolled back")
            assertEquals(0L, count("SELECT count(*) FROM sqlite_master WHERE name = 'audio_features'"))
        }
    }
}
