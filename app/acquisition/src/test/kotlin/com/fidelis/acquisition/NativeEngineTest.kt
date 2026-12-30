package com.fidelis.acquisition

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.fidelis.codec.flac.ChannelSource
import com.fidelis.codec.flac.FlacDecoder
import com.fidelis.codec.flac.FlacWriter
import com.fidelis.codec.flac.Md5Status
import com.fidelis.hub.api.DownloadDto
import com.fidelis.hub.api.DownloadRequest
import com.fidelis.library.Library
import com.fidelis.soulseek.Attr
import com.fidelis.soulseek.FakeServer
import com.fidelis.soulseek.FileInfo
import com.fidelis.soulseek.ShareIndex
import com.fidelis.soulseek.SharedEntry
import com.fidelis.soulseek.SoulseekClient
import com.fidelis.soulseek.SoulseekConfig
import com.fidelis.soulseek.TransferState
import java.io.File
import java.io.RandomAccessFile
import kotlin.io.path.createTempDirectory
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The acquisition engine on the built-in Soulseek client, against a fake server and a real sharing client. */
class NativeEngineTest {
    private val base = createTempDirectory("fidelis-native").toFile()
    private val music = File(base, "music").apply { mkdirs() }
    private val src = File(base, "src").apply { mkdirs() }
    private val lib = Library.open(JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY))
    private val closers = mutableListOf<AutoCloseable>()
    @AfterTest fun cleanup() { closers.reversed().forEach { runCatching { it.close() } }; base.deleteRecursively() }

    private val srv = FakeServer().also { closers += it }
    private fun client(name: String) = SoulseekClient(SoulseekConfig(name, "pw", host = "127.0.0.1", port = srv.port, listenPort = 0, minSearchIntervalMs = 0))
        .also { closers += it; it.start() }

    private fun flac(name: String, seed: Int, tags: Map<String, List<String>> = emptyMap(), corrupt: Boolean = false): File {
        val f = File(src, name); val r = Random(seed)
        FlacWriter.write(f, IntArray(44100 * 3 * 2) { r.nextInt(-20000, 20000) }, 44100, 2, 16, tags)
        if (corrupt) RandomAccessFile(f, "rw").use { it.seek(it.length() / 2); val b = it.read(); it.seek(it.length() / 2); it.write(b xor 0x40) }
        return f
    }

    private fun sharer(files: Map<String, File>) = client("sharer").apply {
        setShares(ShareIndex(files.map { (p, f) -> SharedEntry(FileInfo(p, f.length(), if (p.endsWith(".flac")) mapOf(Attr.DURATION to 3, Attr.SAMPLE_RATE to 44100, Attr.BIT_DEPTH to 16) else emptyMap())) { f.inputStream() } }))
        setSharing(true)
    }

    private fun waitFor(what: String, cond: () -> Boolean) { val end = System.currentTimeMillis() + 15_000; while (!cond()) { check(System.currentTimeMillis() < end) { "timed out: $what" }; Thread.sleep(20) } }

    private fun engine(me: SoulseekClient, resolver: IdentityResolver?, coverWaitMs: Long = 5 * 60_000, coverArt: CoverArt? = null) =
        AcquisitionEngine(lib, NativeNetwork(me, File(base, "dl")), resolver,
            EngineConfig(musicDir = music, searchTimeoutMs = 1500, tickMs = 10, retryDelaysMs = emptyList(), coverWaitMs = coverWaitMs), coverArt = coverArt)
            .also { it.setPublisher { } ; it.reconcile() }

    private fun picture(f: File) = FlacDecoder(ChannelSource.open(f)).use { it.pictures.singleOrNull()?.data }
    private val jpg = TestImages.jpeg()

    private fun AcquisitionEngine.finish(id: String): DownloadDto {
        val end = System.currentTimeMillis() + 30_000
        while (System.currentTimeMillis() < end) { tick(); val d = get(id)!!; if (d.state in States.TERMINAL || d.state == States.AWAITING_SELECTION) return d; Thread.sleep(30) }
        error("timed out: ${get(id)}")
    }

    private val song = Identity(recordingId = "11111111-2222-3333-4444-555555555555", title = "Song", artist = "Artist", artistId = null,
        lengthMs = 3000, album = "Album", albumArtist = "Artist", releaseId = null, trackNumber = 1, trackCount = 10, disc = 1, date = "2001-05-01",
        isrc = null, confidence = 0.9, source = "musicbrainz")

    @Test fun searchRankDownloadVerifyImport() {
        val good = flac("good.flac", 1)
        val s = sharer(mapOf("@@f\\Artist\\Album\\01 Artist - Song.flac" to good))
        val me = client("me"); waitFor("logins") { s.isLoggedIn && me.isLoggedIn }
        val e = engine(me, resolver = { _, _, _, _ -> song })
        val d = e.finish(e.request(DownloadRequest("Artist", "Song"), "phone").id)
        assertEquals(States.AVAILABLE, d.state, d.error)
        val dest = File(music, "Artist/Album (2001)/01 Song.flac")
        assertTrue(dest.isFile)
        FlacDecoder(ChannelSource.open(dest)).use { dec -> while (dec.decodeFrame() != null) {}; assertEquals(Md5Status.VERIFIED, dec.md5Status); assertEquals(listOf("Song"), dec.comments!!.tags["TITLE"]) }
        assertEquals(1, lib.db.catalogQueries.allTracks().executeAsList().size)
    }

    @Test fun pickedFileKeepsItsTagsAndGetsTheFolderCover() {
        val tagged = flac("t.flac", 2, mapOf("ARTIST" to listOf("Band"), "ALBUM" to listOf("Record"), "TITLE" to listOf("Tune"), "TRACKNUMBER" to listOf("3"), "DATE" to listOf("1999")))
        val cover = File(src, "cover.jpg").apply { writeBytes(TestImages.jpeg(shade = 0x112233)) }
        val folder = "@@f\\Band\\1999 - Record [FLAC]"
        val s = sharer(mapOf("$folder\\03. Tune.flac" to tagged, "$folder\\cover.jpg" to cover))
        val me = client("me"); waitFor("logins") { s.isLoggedIn && me.isLoggedIn }
        val e = engine(me, null)
        // What the app does for an album pick: list the folder, fetch the cover, then request each track.
        val files = me.folderContents("sharer", folder)
        val img = files.single { it.basename == "cover.jpg" }
        val got = File(base, "cover-dl.jpg")
        val cd = me.download("sharer", img.path, img.size, got); waitFor("cover") { cd.state.terminal }
        assertEquals(TransferState.COMPLETED, cd.state)
        val track = files.single { it.extension == "flac" }
        val d = e.finish(e.requestFile(FilePick("sharer", track.path, track.size, 16, 44100, 3, cover = got), "phone").id)
        assertEquals(States.AVAILABLE, d.state, d.error)
        val dest = File(music, "Band/Record (1999)/03 Tune.flac")
        assertTrue(dest.isFile, music.walk().toList().toString())
        FlacDecoder(ChannelSource.open(dest)).use { dec ->
            assertEquals(listOf("Band"), dec.comments!!.tags["ARTIST"])
            assertContentEquals(cover.readBytes(), dec.pictures.single().data)
            assertTrue(dec.pictures.single().isFrontCover)
        }
    }

    @Test fun duplicatesAreNotDownloadedTwice() {
        val tagged = flac("t.flac", 2, mapOf("ARTIST" to listOf("Band"), "ALBUM" to listOf("Record"), "TITLE" to listOf("Tune")))
        val folder = "@@f\\Band\\Record"
        val other = "@@g\\Mirror\\Band - Record"
        val s = sharer(mapOf("$folder\\01. Tune.flac" to tagged, "$other\\01 - Tune.flac" to tagged))
        val me = client("me"); waitFor("logins") { s.isLoggedIn && me.isLoggedIn }
        val e = engine(me, null)
        val pick = FilePick("sharer", "$folder\\01. Tune.flac", tagged.length(), artist = "Band", album = "Record")
        val (first, why0) = e.requestFileIfNew(pick, "phone")
        assertEquals(null, why0)
        // The same file again while it downloads: skipped.
        assertEquals("already downloading", e.requestFileIfNew(pick, "phone").second)
        assertEquals(States.AVAILABLE, e.finish(first!!.id).state)
        // After import: the same file, and the same song from another sharer, are skipped.
        assertEquals("already downloaded", e.requestFileIfNew(pick, "phone").second)
        val mirror = FilePick("sharer", "$other\\01 - Tune.flac", tagged.length(), artist = "Band", album = "Record")
        assertEquals("already in your library", e.requestFileIfNew(mirror, "phone").second)
        // A different song is not a duplicate.
        assertEquals(null, e.duplicateOf(FilePick("sharer", "$folder\\02. Other Song.flac", 1, artist = "Band")))
    }

    /** Japanese titles used to fold to "" (only a-z and 0-9 were kept), so they were never recognised as duplicates. */
    @Test fun japaneseSongsAreRecognisedAsDuplicates() {
        val tagged = flac("j.flac", 2, mapOf("ARTIST" to listOf("米津玄師"), "ALBUM" to listOf("STRAY SHEEP"), "TITLE" to listOf("感電")))
        val folder = "@@f\\米津玄師\\STRAY SHEEP"
        val other = "@@g\\J-Pop\\米津玄師 - STRAY SHEEP"
        val s = sharer(mapOf("$folder\\01. 感電.flac" to tagged, "$other\\01 - 感電.flac" to tagged))
        val me = client("me"); waitFor("logins") { s.isLoggedIn && me.isLoggedIn }
        val e = engine(me, null)
        val pick = FilePick("sharer", "$folder\\01. 感電.flac", tagged.length(), artist = "米津玄師", album = "STRAY SHEEP")
        val done = e.finish(e.requestFileIfNew(pick, "phone").first!!.id)
        assertEquals(States.AVAILABLE, done.state, "the Japanese download imports: $done")
        val mirror = FilePick("sharer", "$other\\01 - 感電.flac", tagged.length(), artist = "米津玄師", album = "STRAY SHEEP")
        assertEquals("already in your library", e.requestFileIfNew(mirror, "phone").second)
        // Another Japanese song by the same artist is not a duplicate.
        assertEquals(null, e.duplicateOf(FilePick("sharer", "$folder\\02. 馬と鹿.flac", 1, artist = "米津玄師")))
    }

    @Test fun deletedSongCanBeDownloadedAgain() {
        val tagged = flac("t.flac", 2, mapOf("ARTIST" to listOf("Band"), "ALBUM" to listOf("Record"), "TITLE" to listOf("Tune")))
        val folder = "@@f\\Band\\Record"
        val s = sharer(mapOf("$folder\\01. Tune.flac" to tagged))
        val me = client("me"); waitFor("logins") { s.isLoggedIn && me.isLoggedIn }
        val e = engine(me, null)
        val pick = FilePick("sharer", "$folder\\01. Tune.flac", tagged.length(), artist = "Band", album = "Record")
        assertEquals(States.AVAILABLE, e.finish(e.requestFileIfNew(pick, "phone").first!!.id).state)
        assertEquals("already downloaded", e.requestFileIfNew(pick, "phone").second)
        val file = File(lib.db.catalogQueries.allTracks().executeAsList().single().path)
        // Deleted, with the library not rescanned yet and then rescanned: either way it is not a duplicate.
        assertTrue(file.delete())
        assertEquals(null, e.duplicateOf(pick))
        lib.scan(emptySequence(), removeMissing = true)
        assertEquals(0, lib.db.catalogQueries.allTracks().executeAsList().size)
        val (again, why) = e.requestFileIfNew(pick, "phone")
        assertEquals(null, why)
        assertEquals(States.AVAILABLE, e.finish(again!!.id).state)
        val track = lib.db.catalogQueries.allTracks().executeAsList().single()
        assertEquals("Tune", track.title); assertEquals("Record", track.album)
        assertTrue(File(track.path).isFile)
        assertEquals("already downloaded", e.requestFileIfNew(pick, "phone").second)
    }

    @Test fun searchResultsAreBestQualityFirst() {
        fun hit(user: String, lossless: Boolean, bits: Int?, rate: Int?, score: Int) = AlbumHit(user, "f", "A", "B", null,
            listOf(FileInfo("f\\1.${if (lossless) "flac" else "mp3"}", 1, buildMap { bits?.let { put(com.fidelis.soulseek.Attr.BIT_DEPTH, it) }; rate?.let { put(com.fidelis.soulseek.Attr.SAMPLE_RATE, it) } })),
            null, true, 0, 0, lossless, score)
        val hits = listOf(hit("mp3fast", false, null, null, 99), hit("cd", true, 16, 44100, 90), hit("hires-slow", true, 24, 96000, 20),
            hit("hires-fast", true, 24, 96000, 80), hit("hires192", true, 24, 192000, 10))
        assertEquals(listOf("hires192", "hires-fast", "hires-slow", "cd", "mp3fast"), hits.sortedWith(QUALITY_ORDER).map { it.user })
    }

    @Test fun coverThatArrivesAfterTheTrackIsStillEmbedded() {
        val path = "@@f\\Band\\Record\\01 Band - Tune.flac"
        val s = sharer(mapOf(path to flac("t.flac", 4)))
        val me = client("me"); waitFor("logins") { s.isLoggedIn && me.isLoggedIn }
        val e = engine(me, null)
        val d = e.requestFile(FilePick("sharer", path, File(src, "t.flac").length(), coverPending = true), "phone")
        // The track downloads and is verified; the metadata step waits for the cover.
        val end = System.currentTimeMillis() + 15_000
        while (e.get(d.id)!!.state != States.METADATA_MATCHING) { check(System.currentTimeMillis() < end) { "stuck in ${e.get(d.id)}" }; e.tick(); Thread.sleep(20) }
        repeat(20) { e.tick(); Thread.sleep(10) }
        assertEquals(States.METADATA_MATCHING, e.get(d.id)!!.state)
        e.setCover(d.id, File(base, "late.jpg").apply { writeBytes(jpg) })
        assertEquals(States.AVAILABLE, e.finish(d.id).state)
        assertContentEquals(jpg, picture(music.walk().first { it.extension == "flac" }))
    }

    @Test fun coverThatNeverComesDoesNotBlockTheImport() {
        val path = "@@f\\Band\\Record\\01 Band - Tune.flac"
        val s = sharer(mapOf(path to flac("t.flac", 5)))
        val me = client("me"); waitFor("logins") { s.isLoggedIn && me.isLoggedIn }
        val e = engine(me, null, coverWaitMs = 300)
        val d = e.finish(e.requestFile(FilePick("sharer", path, File(src, "t.flac").length(), coverPending = true), "phone").id)
        assertEquals(States.AVAILABLE, d.state, d.error)
        assertEquals(null, picture(music.walk().first { it.extension == "flac" }))
    }

    @Test fun coverArtArchiveIsTheFallback() {
        FakeCoverServer(jpg).use { caa ->
            val path = "@@f\\Aurora Lanes\\Night Signal\\01 Aurora Lanes - Static Bloom.flac"
            val s = sharer(mapOf(path to flac("t.flac", 6)))
            val me = client("me"); waitFor("logins") { s.isLoggedIn && me.isLoggedIn }
            val e = engine(me, null, coverArt = caa.coverArt())
            val d = e.finish(e.requestFile(FilePick("sharer", path, File(src, "t.flac").length(), artist = "Aurora Lanes", album = "Night Signal"), "phone").id)
            assertEquals(States.AVAILABLE, d.state, d.error)
            assertContentEquals(jpg, picture(music.walk().first { it.extension == "flac" }))
        }
    }

    @Test fun albumFromABusySharerGetsItsFolderCover() {
        val folder = "@@f\\Band\\Record"
        val cover = File(src, "cover.jpg").apply { writeBytes(jpg) }
        val files = (1..3).associate { i -> "$folder\\0$i - Band - T$i.flac" to flac("t$i.flac", 10 + i) } + ("$folder\\Scans\\cover.jpg" to cover)
        // One upload slot: everything is queued and sent one by one.
        val s = SoulseekClient(SoulseekConfig("sharer", "pw", host = "127.0.0.1", port = srv.port, listenPort = 0, minSearchIntervalMs = 0, uploadSlots = 1)).also { closers += it; it.start() }
        s.setShares(ShareIndex(files.map { (p, f) -> SharedEntry(FileInfo(p, f.length())) { f.inputStream() } })); s.setSharing(true)
        val me = client("me"); waitFor("logins") { s.isLoggedIn && me.isLoggedIn }
        val a = Acquirer(lib, me, File(base, "work"), FileImportSink(music), null, "phone", EngineConfig(musicDir = music, tickMs = 10, retryDelaysMs = emptyList()), coverArt = null)
        val hit = AlbumHit("sharer", folder, "Band", "Record", null, files.keys.filter { it.endsWith(".flac") }.map { FileInfo(it, files.getValue(it).length()) },
            null, true, 0, 1, true, 80)
        a.downloadAlbum(hit)
        val end = System.currentTimeMillis() + 30_000
        while (a.downloads().size < 3 || a.downloads().any { it.state !in States.TERMINAL }) { check(System.currentTimeMillis() < end) { "timed out: ${a.downloads()}" }; a.engine.tick(); Thread.sleep(20) }
        assertEquals(List(3) { States.AVAILABLE }, a.downloads().map { it.state })
        music.walk().filter { it.extension == "flac" }.forEach { assertContentEquals(jpg, picture(it), it.name) }
    }

    @Test fun corruptPickIsRejectedNotImported() {
        val bad = flac("bad.flac", 3, corrupt = true)
        val path = "@@f\\Artist\\Album\\01 Artist - Song.flac"
        val s = sharer(mapOf(path to bad))
        val me = client("me"); waitFor("logins") { s.isLoggedIn && me.isLoggedIn }
        val e = engine(me, null)
        val d = e.finish(e.requestFile(FilePick("sharer", path, bad.length()), "phone").id)
        assertEquals(States.FAILED, d.state)
        assertTrue(d.error!!.contains("MD5") || d.error!!.contains("valid FLAC") || d.error!!.contains("CRC"), d.error)
        assertTrue(music.walk().none { it.isFile && it.extension == "flac" })
    }
}

class PathGuessTest {
    @Test fun commonLayouts() {
        assertEquals(PathGuess("Artist", "Album", "Song", 1, "2001"), PathGuess.parse("@@x\\Music\\Artist\\Album (2001) [FLAC]\\01 - Artist - Song.flac"))
        assertEquals(PathGuess("Band", "Record", "Tune", 3, "1999"), PathGuess.parse("@@x\\Band\\1999 - Record\\03. Tune.flac"))
        assertEquals(PathGuess("Björk", "Homogenic", "Jóga", 2, null), PathGuess.parse("u\\Björk - Homogenic\\02 Jóga.flac"))
        assertEquals("Song", PathGuess.parse("Song.flac").title)
        assertEquals("Night Signal", PathGuess.parse("@@d\\Aurora Lanes\\2024 - Night Signal [24-96 FLAC]\\01 - Aurora Lanes - Static Bloom.flac").album)
        assertEquals("Album", PathGuess.parse("u\\Artist\\Album (2001) [16bit 44.1kHz] (WEB)\\01 Song.flac").album)
        assertEquals("Album (Deluxe Edition)", PathGuess.parse("u\\Artist\\Album (Deluxe Edition)\\01 Song.flac").album)
    }
}
