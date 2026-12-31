package com.fidelis.library

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.fidelis.codec.flac.ChannelSource
import com.fidelis.codec.flac.FlacWriter
import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files
import kotlin.io.path.createTempDirectory
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LibraryTest {
    private val root = createTempDirectory("fidelis-lib").toFile()
    private var now = 1_000L
    private val lib = Library.open(JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)) { now }

    private fun flac(rel: String, seconds: Double = 1.0, bits: Int = 16, rate: Int = 8000, seed: Int = rel.hashCode(), padded: Boolean = false, vararg tags: Pair<String, String>): File {
        val f = File(root, rel).apply { parentFile.mkdirs() }
        val r = Random(seed)
        val frames = (seconds * rate).toInt()
        val lim = 1 shl (bits - 1)
        val s = IntArray(frames * 2) { if (padded) (r.nextInt(-32768, 32768) shl (bits - 16)) else r.nextInt(-lim, lim) }
        FlacWriter.write(f, s, rate, 2, bits, tags.groupBy({ it.first }, { it.second }))
        return f
    }

    private fun scan() = lib.scan(FileEntries.walk(root))
    private val q get() = lib.db

    /** A small DSF (DSD64 stereo) with an ID3 tag, as SACD rips ship. */
    private fun dsf(rel: String, title: String, artist: String, album: String, seconds: Double = 0.1): File {
        val f = File(root, rel).apply { parentFile.mkdirs() }
        val rate = 2822400; val bytes = (rate * seconds).toInt() / 8; val bs = 4096; val ch = 2
        val blocks = (bytes + bs - 1) / bs; val dataLen = blocks.toLong() * bs * ch
        val id3body = java.io.ByteArrayOutputStream()
        for ((id, text) in listOf("TIT2" to title, "TPE1" to artist, "TALB" to album, "TRCK" to "1")) {
            val t = byteArrayOf(3) + text.toByteArray(); id3body.write(id.toByteArray())
            id3body.write(byteArrayOf(0, 0, 0, t.size.toByte(), 0, 0)); id3body.write(t)
        }
        val b = id3body.toByteArray()
        val tag = byteArrayOf('I'.code.toByte(), 'D'.code.toByte(), '3'.code.toByte(), 3, 0, 0, 0, 0, ((b.size shr 7) and 0x7F).toByte(), (b.size and 0x7F).toByte()) + b
        val o = java.io.ByteArrayOutputStream()
        fun le(v: Long, k: Int) { for (i in 0 until k) o.write(((v shr (8 * i)) and 0xFF).toInt()) }
        o.write("DSD ".toByteArray()); le(28, 8); le(92 + dataLen + tag.size, 8); le(92 + dataLen, 8)
        o.write("fmt ".toByteArray()); le(52, 8); le(1, 4); le(0, 4); le(2, 4); le(ch.toLong(), 4); le(rate.toLong(), 4); le(1, 4); le(bytes * 8L, 8); le(bs.toLong(), 4); le(0, 4)
        o.write("data".toByteArray()); le(12 + dataLen, 8)
        repeat((dataLen).toInt()) { o.write(0x96) }
        o.write(tag)
        f.writeBytes(o.toByteArray())
        return f
    }

    @Test fun dsdFilesAreCataloguedAtTheirOwnRate() {
        dsf("SACD/01.dsf", "Track One", "Pianist", "Sonatas")
        flac("SACD/readme-not-audio.flac", tags = arrayOf("TITLE" to "x"))
        val r = scan()
        assertEquals(2, r.added); assertEquals(0, r.unreadable)
        val rel = q.catalogQueries.allReleases().executeAsList().single { it.title == "Sonatas" }
        val t = q.catalogQueries.tracksOfRelease(rel.id).executeAsList().single()
        assertEquals("Track One", t.title)
        assertEquals(2822400L, t.sample_rate); assertEquals(1L, t.bits_per_sample)
        assertEquals("DSD64", FormatLabel.short(t.sample_rate!!.toInt(), t.bits_per_sample!!.toInt()))
        assertEquals("FLAC 24/96", FormatLabel.long(96000, 24))
        val open = { f: com.fidelis.library.db.Audio_files -> ChannelSource.open(File(f.path)) }
        val file = q.filesQueries.fileByPath(File(root, "SACD/01.dsf").toPath().toRealPath().toString()).executeAsOne()
        val v = lib.verify(file.id, open)
        assertTrue(v.containerValid, v.error)
    }

    @Test fun indexesAlbumsArtistsAndTracks() {
        flac("A/Album/01.flac", 3.0, tags = arrayOf("ARTIST" to "The Band", "ALBUM" to "First", "TITLE" to "Song One", "TRACKNUMBER" to "1/2", "DATE" to "1999-05-01"))
        flac("A/Album/02.flac", 4.0, tags = arrayOf("ARTIST" to "The Band", "ALBUM" to "First", "TITLE" to "Song Two", "TRACKNUMBER" to "2"))
        flac("loose.flac", tags = arrayOf())
        val r = scan()
        assertEquals(3, r.added); assertEquals(0, r.unreadable)
        val stats = q.filesQueries.stats().executeAsOne()
        assertEquals(3, stats.files); assertEquals(3, stats.recordings); assertEquals(1, stats.releases)
        val artists = q.catalogQueries.allArtists().executeAsList()
        assertEquals(listOf("The Band", "Unknown artist"), artists.map { it.name }) // sorted as "Band, The"
        assertEquals("Band, The", artists.first { it.name == "The Band" }.sort_name)
        val rel = q.catalogQueries.allReleases().executeAsList().single()
        assertEquals(1999L, rel.year)
        val tracks = q.catalogQueries.tracksOfRelease(rel.id).executeAsList()
        assertEquals(listOf("Song One", "Song Two"), tracks.map { it.title })
        assertTrue(tracks.all { it.resolution == "UNRESOLVED" && it.sample_rate == 8000L })
        // Untagged file: title from the file name, no release.
        assertTrue(q.catalogQueries.allArtists().executeAsList().any { it.name == "Unknown artist" })
    }

    @Test fun releaseYearDoesNotDependOnScanOrder() {
        // Only the second track carries the date, and it is scanned last.
        flac("Alb/02.flac", tags = arrayOf("ARTIST" to "Band", "ALBUM" to "Record", "TITLE" to "Two", "TRACKNUMBER" to "2"))
        scan()
        assertEquals(null, q.catalogQueries.allReleases().executeAsList().single().year)
        flac("Alb/01.flac", tags = arrayOf("ARTIST" to "Band", "ALBUM" to "Record", "TITLE" to "One", "TRACKNUMBER" to "1", "DATE" to "2004"))
        scan()
        assertEquals(2004L, q.catalogQueries.allReleases().executeAsList().single().year)
    }

    @Test fun walkOrderIsDeterministic() {
        listOf("b/2.flac", "a/9.flac", "a/1.flac", "c.flac").forEach { flac(it) }
        val paths = FileEntries.walk(root).map { it.path }.toList()
        assertEquals(paths.sorted(), paths)
    }

    @Test fun albumsWithoutSongsAreNotListed() {
        val gone = listOf("1" to "One", "2" to "Two").map { (n, t) -> flac("g$n.flac", tags = arrayOf("ARTIST" to "X", "ALBUM" to "Gone", "TITLE" to t, "TRACKNUMBER" to n)) }
        flac("k.flac", tags = arrayOf("ARTIST" to "X", "ALBUM" to "Kept", "TITLE" to "Three", "TRACKNUMBER" to "1"))
        fun albums() = q.catalogQueries.releasesWithFiles().executeAsList().map { it.title }
        fun rescan() = lib.scan(FileEntries.walk(root), removeMissing = true)
        rescan(); assertEquals(listOf("Gone", "Kept"), albums())
        val bytes = gone[0].readBytes()
        gone[0].delete(); rescan(); assertEquals(listOf("Gone", "Kept"), albums())
        gone[1].delete(); rescan(); assertEquals(listOf("Kept"), albums())
        // Downloaded again: the album is back.
        gone[0].writeBytes(bytes); rescan(); assertEquals(listOf("Gone", "Kept"), albums())
    }

    @Test fun filesImportedDuringAScanAreKept() {
        val a = flac("a.flac", tags = arrayOf("ARTIST" to "X", "TITLE" to "One"))
        val b = flac("b.flac", tags = arrayOf("ARTIST" to "X", "TITLE" to "Two"))
        scan()
        a.delete(); b.delete()
        // The storage was listed (empty); then a new song and a deleted one downloaded again are imported.
        lib.scan(sequence {
            val c = flac("c.flac", tags = arrayOf("ARTIST" to "X", "TITLE" to "Three"))
            flac("b.flac", tags = arrayOf("ARTIST" to "X", "TITLE" to "Two")); b.setLastModified(b.lastModified() + 5000)
            lib.scan(sequenceOf(b, c).map { FileEntry(it, it.toPath().toRealPath().toString()) }, markMissing = false)
        }, removeMissing = true)
        assertEquals(listOf("Three", "Two"), q.catalogQueries.allTracks().executeAsList().map { it.title }.sorted())
    }

    @Test fun scanningOneFolderLeavesOtherFoldersAlone() {
        flac("one/a.flac", tags = arrayOf("ARTIST" to "X", "TITLE" to "One"))
        flac("two/b.flac", tags = arrayOf("ARTIST" to "X", "TITLE" to "Two"))
        fun scanOf(dir: String) = File(root, dir).let { d -> lib.scan(FileEntries.walk(d), missingUnder = d.toPath().toRealPath().toString() + File.separator) }
        scanOf("one"); scanOf("two")
        assertEquals(listOf("One", "Two"), q.catalogQueries.allTracks().executeAsList().map { it.title }.sorted())
        // A file deleted from the folder scanned still goes missing.
        File(root, "two/b.flac").delete()
        assertEquals(1, scanOf("two").missing)
        assertEquals(listOf("One"), q.catalogQueries.allTracks().executeAsList().map { it.title })
    }

    @Test fun rescanIsIncrementalAndTracksMissingFiles() {
        val a = flac("a.flac", tags = arrayOf("ARTIST" to "X", "TITLE" to "One"))
        flac("b.flac", tags = arrayOf("ARTIST" to "X", "TITLE" to "Two"))
        assertEquals(2, scan().added)
        val again = scan()
        assertEquals(2, again.unchanged); assertEquals(0, again.added + again.updated)
        // Retag one file → updated; delete the other → MISSING (kept), then restored.
        flac("a.flac", tags = arrayOf("ARTIST" to "X", "TITLE" to "One (Live)")); a.setLastModified(a.lastModified() + 5000)
        val b = File(root, "b.flac"); val bBytes = b.readBytes(); b.delete()
        val r = scan()
        assertEquals(1, r.updated); assertEquals(1, r.missing)
        val missing = q.filesQueries.allFilePaths().executeAsList().single { it.path.endsWith("b.flac") }
        assertEquals("MISSING", missing.scan_state)
        b.writeBytes(bBytes)
        assertEquals(1, scan().updated)
        assertEquals("OK", q.filesQueries.fileById(missing.id).executeAsOne().scan_state)
        // The live retag became its own recording (live never merges into studio).
        val recs = q.catalogQueries.recordingsByArtistTitle(q.catalogQueries.artistByKey("x").executeAsOne().id, "one live").executeAsList()
        assertEquals("LIVE", recs.single().kind)
    }

    @Test fun identityMatchingMergesCopiesAndKeepsVersionsApart() {
        // Same song, two encodings (16/44.1 and 24/96) with a ±1 s difference → one recording, two files.
        flac("cd/song.flac", 10.0, tags = arrayOf("ARTIST" to "Ana", "TITLE" to "Río", "ALBUM" to "CD"))
        flac("hires/song.flac", 11.0, bits = 24, rate = 9600, tags = arrayOf("ARTIST" to "ana", "TITLE" to "Rio - 2015 Remaster", "ALBUM" to "Hi-Res"))
        // Same name but 30 s longer: a different recording (e.g. extended version).
        flac("ext/song.flac", 40.0, tags = arrayOf("ARTIST" to "Ana", "TITLE" to "Río"))
        scan()
        val ana = q.catalogQueries.artistByKey("ana").executeAsOne()
        val recs = q.catalogQueries.recordingsByArtistTitle(ana.id, "rio").executeAsList()
        assertEquals(2, recs.size)
        val merged = recs.single { q.filesQueries.filesOfRecording(it.id).executeAsList().size == 2 }
        val files = q.filesQueries.filesOfRecording(merged.id).executeAsList()
        assertEquals(24L, files.first().bits_per_sample) // best copy first
        val variants = q.catalogQueries.variantsOf(merged.id).executeAsList().map { it.label }.toSet()
        assertEquals(setOf("unknown", "remaster 2015"), variants)
        assertTrue(q.catalogQueries.identifiersOf(merged.id).executeAsList().all { it.type == "TAG_MATCH" })
    }

    @Test fun musicBrainzIdsResolveStrongly() {
        val mbid = "0f2a1b3c-1111-2222-3333-444455556666"
        val rel = "aaaaaaaa-1111-2222-3333-444455556666"
        flac("1.flac", 5.0, tags = arrayOf("ARTIST" to "Band", "TITLE" to "Name A", "ALBUM" to "LP", "TRACKNUMBER" to "1",
            "MUSICBRAINZ_TRACKID" to mbid, "MUSICBRAINZ_ALBUMID" to rel, "ISRC" to "us-abc-12-34567"))
        // Different title spelling, far-off duration, but the same MBID: same recording.
        flac("2.flac", 60.0, tags = arrayOf("ARTIST" to "Band", "TITLE" to "Name-A (Mono)", "MUSICBRAINZ_TRACKID" to mbid))
        scan()
        val rec = q.catalogQueries.recordingByMbid(mbid).executeAsOne()
        assertEquals("USABC1234567", rec.isrc)
        assertEquals(2, q.filesQueries.filesOfRecording(rec.id).executeAsList().size)
        val ids = q.catalogQueries.identifiersOf(rec.id).executeAsList()
        assertEquals(1.0, ids.first().confidence)
        val track = q.catalogQueries.tracksOfRelease(q.catalogQueries.releaseByMbid(rel).executeAsOne().id).executeAsOne()
        assertEquals("RESOLVED", track.resolution)
    }

    @Test fun verificationSeparatesFacts() {
        val good = flac("good.flac", tags = arrayOf("TITLE" to "g"))
        val padded = flac("padded.flac", bits = 24, padded = true, tags = arrayOf("TITLE" to "p"))
        val bad = flac("bad.flac", 2.0, tags = arrayOf("TITLE" to "b"))
        scan()
        // Flip one audio byte deep in the file: frame CRC-16 fails.
        RandomAccessFile(bad, "rw").use { it.seek(it.length() - 2000); val b = it.read(); it.seek(it.length() - 2000); it.write(b xor 0x55) }
        val open = { f: com.fidelis.library.db.Audio_files -> ChannelSource.open(File(f.path)) }
        fun id(f: File) = q.filesQueries.fileByPath(f.toPath().toRealPath().toString()).executeAsOne().id
        val g = lib.verify(id(good), open)
        assertTrue(g.containerValid); assertTrue(g.suspiciousTranscode!!.startsWith("INSPECT1;int=OK:CONFIRMED;bits=OK"), g.suspiciousTranscode); assertEquals(64, g.sha256!!.length)
        val p = lib.verify(id(padded), open)
        assertTrue(p.containerValid); assertTrue("bits=PROBLEM:CONFIRMED" in p.suspiciousTranscode!!, p.suspiciousTranscode)
        val b = lib.verify(id(bad), open)
        assertFalse(b.containerValid)
        val row = q.filesQueries.fileById(id(bad)).executeAsOne()
        assertEquals("CORRUPT", row.scan_state); assertEquals(0L, row.container_valid)
        // Authenticity is never upgraded by verification: still UNKNOWN.
        assertEquals("UNKNOWN", q.filesQueries.fileById(id(good)).executeAsOne().source_authenticity)
        // Nothing left to verify except the corrupt one (no longer OK).
        assertTrue(lib.verifyPending(olderThan = now, limit = 10, open = open).isEmpty())
        assertEquals(2, lib.verifyPending(olderThan = now + 1, limit = 10, open = open).size) // re-check when due
    }

    @Test fun duplicatesAreDetectedByAudioContent() {
        val a = flac("x/a.flac", seed = 42, tags = arrayOf("TITLE" to "Same"))
        Files.copy(a.toPath(), File(root, "y/a-copy.flac").apply { parentFile.mkdirs() }.toPath())
        flac("z/other.flac", seed = 43, tags = arrayOf("TITLE" to "Same"))
        scan()
        val groups = q.filesQueries.duplicateGroups().executeAsList()
        assertEquals(1, groups.size); assertEquals(2L, groups.single().copies)
    }

    @Test fun unreadableFilesAreRecordedNotFatal() {
        File(root, "junk.flac").writeText("not audio")
        flac("ok.flac", tags = arrayOf("TITLE" to "ok"))
        val r = scan()
        assertEquals(1, r.added); assertEquals(1, r.unreadable)
        assertEquals(1L, q.filesQueries.stats().executeAsOne().problem_files)
    }

    @Test fun symlinksEscapingTheRootAreIgnored() {
        val outside = createTempDirectory("fidelis-outside").toFile()
        FlacWriter.write(File(outside, "secret.flac"), IntArray(200), 8000, 2, 16)
        Files.createSymbolicLink(File(root, "link.flac").toPath(), File(outside, "secret.flac").toPath())
        flac("in.flac", tags = arrayOf("TITLE" to "in"))
        assertEquals(1, scan().added)
        assertNull(FileEntries.resolveInside(root, File(outside, "secret.flac").path))
    }

    @Test fun changeFeedPagesAndExpires() {
        flac("1.flac", tags = arrayOf("ARTIST" to "A", "TITLE" to "1", "ALBUM" to "R"))
        scan()
        val first = lib.changesSince(0, limit = 3)
        assertIs<Library.Changes.Page>(first); assertEquals(3, first.changes.size); assertTrue(first.more)
        var cursor = first.nextCursor
        while (true) { val p = lib.changesSince(cursor) as Library.Changes.Page; cursor = p.nextCursor; if (!p.more) break }
        assertEquals(q.syncQueries.latestSeq().executeAsOne(), cursor)
        assertTrue((lib.changesSince(cursor) as Library.Changes.Page).changes.isEmpty())
        flac("2.flac", tags = arrayOf("ARTIST" to "A", "TITLE" to "2"))
        scan()
        val entities = (lib.changesSince(cursor) as Library.Changes.Page).changes.map { it.entity }.toSet()
        assertTrue("file" in entities && "recording" in entities)
        lib.pruneChanges(keepLast = 2)
        assertIs<Library.Changes.Expired>(lib.changesSince(0))
        assertIs<Library.Changes.Expired>(lib.changesSince(999_999))
        assertNotEquals(0L, q.syncQueries.latestSeq().executeAsOne())
    }

    @Test fun keysNormalize() {
        assertEquals(Keys.title("Song (2011 Remaster)"), Keys.title("Song - Remastered 2011"))
        assertEquals(Keys.title("Song"), Keys.title("Song (feat. Someone)"))
        assertNotEquals(Keys.title("Song"), Keys.title("Song (Live)"))
        assertEquals(Keys.artist("The Beatles"), Keys.artist("Beatles"))
        assertEquals(Keys.artist("Simon & Garfunkel"), Keys.artist("Simon and Garfunkel"))
        assertEquals(Keys.artist("Beyoncé"), Keys.artist("Beyonce"))
    }

    @Test fun upgradesVersion1Databases() {
        val f = File(root, "v1.db")
        File("src/main/sqldelight/databases/1.db").copyTo(f)
        JdbcSqliteDriver("jdbc:sqlite:${f.path}").use { it.execute(null, "PRAGMA user_version = 1", 0) }
        val lib = Library.open(JdbcSqliteDriver("jdbc:sqlite:${f.path}"))
        lib.db.acquisitionQueries.insertDownload("d1", "Searching", "A", "T", null, null, null, "dev", 1, 1)
        lib.db.acquisitionQueries.setWork("{}", 2, "d1")
        assertEquals("{}", lib.db.acquisitionQueries.downloadById("d1").executeAsOne().work)
        val v = lib.driver.executeQuery(null, "PRAGMA user_version", { c -> app.cash.sqldelight.db.QueryResult.Value(c.next().value.let { c.getLong(0) }) }, 0).value
        assertEquals(com.fidelis.library.db.LibraryDatabase.Schema.version, v)
    }
}
