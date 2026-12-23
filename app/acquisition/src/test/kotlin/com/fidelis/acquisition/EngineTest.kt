package com.fidelis.acquisition

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.fidelis.codec.flac.ChannelSource
import com.fidelis.codec.flac.FlacDecoder
import com.fidelis.codec.flac.FlacWriter
import com.fidelis.hub.api.DownloadDto
import com.fidelis.hub.api.DownloadRequest
import com.fidelis.library.Library
import java.io.File
import java.io.RandomAccessFile
import kotlin.io.path.createTempDirectory
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class EngineTest {
    private val base = createTempDirectory("fidelis-acq").toFile()
    private val music = File(base, "music").apply { mkdirs() }
    private val slskdDl = File(base, "slskd-downloads").apply { mkdirs() }
    private val sources = File(base, "sources").apply { mkdirs() }
    private val lib = Library.open(JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY))
    private var fake: FakeSlskd? = null
    private val events = mutableListOf<DownloadDto>()

    @AfterTest fun cleanup() { fake?.close(); base.deleteRecursively() }

    private val songId = Identity(
        recordingId = "11111111-2222-3333-4444-555555555555", title = "Song", artist = "Artist", artistId = "aaaaaaaa-2222-3333-4444-555555555555",
        lengthMs = 3000, album = "Album", albumArtist = "Artist", releaseId = "bbbbbbbb-2222-3333-4444-555555555555",
        trackNumber = 1, trackCount = 10, disc = 1, date = "2001-05-01", isrc = "USABC0100001", confidence = 0.9, source = "musicbrainz",
    )

    private fun source(name: String, seed: Int, seconds: Int = 3, corrupt: Boolean = false): File {
        val f = File(sources, name)
        val r = Random(seed)
        FlacWriter.write(f, IntArray(44100 * seconds * 2) { r.nextInt(-20000, 20000) }, 44100, 2, 16, mapOf("TITLE" to listOf("junk tag")))
        if (corrupt) RandomAccessFile(f, "rw").use { it.seek(it.length() / 2); val b = it.read(); it.seek(it.length() / 2); it.write(b xor 0x40) }
        return f
    }

    private fun response(user: String, remote: String, file: File, seconds: Int = 3, free: Boolean = true) =
        SearchResponse(user, listOf(SearchFile(remote, file.length(), "flac", 16, 44100, null, seconds)), free, 0, 5_000_000)

    private fun engine(responses: List<SearchResponse>, content: Map<String, File>, resolver: IdentityResolver? = IdentityResolver { _, _, _, _ -> songId },
                       retry: List<Long> = listOf(60_000)): AcquisitionEngine {
        fake?.close()
        fake = FakeSlskd(slskdDl, responses, content, bytesPerSecond = 50_000_000)
        return AcquisitionEngine(lib, SlskdClient(fake!!.url, "test-key"), resolver,
            EngineConfig(slskdDownloads = slskdDl, musicDir = music, tickMs = 10, retryDelaysMs = retry)).also { it.startForTest() }
    }

    private fun AcquisitionEngine.startForTest() { reconcile(); setPublisher { events += it } }

    private fun AcquisitionEngine.runUntil(id: String, timeoutMs: Long = 20_000, done: (DownloadDto) -> Boolean): DownloadDto {
        val end = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < end) {
            tick()
            val d = get(id)!!
            if (done(d)) return d
            Thread.sleep(30)
        }
        error("timed out; state=${get(id)}")
    }

    private fun AcquisitionEngine.finish(id: String) = runUntil(id) { it.state in States.TERMINAL || it.state == States.AWAITING_SELECTION }

    @Test fun happyPathImportsVerifiedTaggedFile() {
        val src = source("a.flac", 1)
        val remote = "@@music\\Artist\\Album\\01 Artist - Song.flac"
        val e = engine(listOf(response("alice", remote, src)), mapOf(remote to src))
        val d = e.request(DownloadRequest("Artist", "Song"), "phone")
        val done = e.finish(d.id)
        assertEquals(States.AVAILABLE, done.state, done.error)
        val dest = File(music, "Artist/Album (2001)/01 Song.flac")
        assertTrue(dest.isFile)
        FlacDecoder(ChannelSource.open(dest)).use { dec ->
            assertEquals(songId.recordingId, dec.comments!!.first("MUSICBRAINZ_TRACKID"))
            assertEquals("Song", dec.comments!!.first("TITLE"))
            assertEquals(d.id, dec.comments!!.first("FIDELIS_IMPORT_ID"))
        }
        val row = lib.db.filesQueries.fileByPath(dest.toPath().toRealPath().toString()).executeAsOne()
        assertEquals("CLAIMED_LOSSLESS", row.source_authenticity)
        assertEquals(songId.recordingId, lib.db.catalogQueries.recordingByMbid(songId.recordingId!!).executeAsOne().mbid)
        assertEquals(listOf("downloaded", "inspected", "verified", "metadata", "promoted", "committed", "complete"),
            lib.db.acquisitionQueries.journalOf(d.id).executeAsList().map { it.step })
        assertTrue(e.list().single { it.id == d.id }.quality != null, "the inspection's label is shown with the download")
        assertFalse(localPathFor(slskdDl, remote).exists(), "slskd copy cleaned up")
        assertTrue(File(music, ".fidelis-staging").list().isNullOrEmpty())
        assertTrue(events.map { it.state }.containsAll(listOf(States.CANDIDATES_FOUND, States.DOWNLOADING, States.VERIFYING, States.IMPORTING, States.AVAILABLE)))
    }

    @Test fun corruptSourceFallsThroughToNextCandidate() {
        val bad = source("bad.flac", 2, corrupt = true)
        val good = source("good.flac", 3)
        val r1 = "bob\\Artist - Album\\01 Artist - Song.flac"
        val r2 = "carol\\Album\\01 - Artist - Song.flac"
        // bob ranks first (free slot, faster); his file is corrupt.
        val e = engine(listOf(response("bob", r1, bad), response("carol", r2, good, free = false)), mapOf(r1 to bad, r2 to good))
        val d = e.request(DownloadRequest("Artist", "Song"), "phone")
        val first = e.runUntil(d.id) { it.state == States.DOWNLOADING }
        assertEquals("bob", first.candidates.first().user)
        assertEquals(States.AVAILABLE, e.finish(d.id).state)
        val dest = File(music, "Artist/Album (2001)/01 Song.flac")
        FlacDecoder(ChannelSource.open(dest)).use { dec -> while (dec.decodeFrame() != null) {}; assertEquals(com.fidelis.codec.flac.Md5Status.VERIFIED, dec.md5Status) }
        val errs = events.mapNotNull { it.error }.distinct()
        assertTrue(errs.any { it.startsWith("previous source failed:") }, errs.toString())
    }

    @Test fun uncertainCandidatesWaitForTheUser() {
        val live = source("live.flac", 4)
        val remote = "dave\\Artist\\Live 1999\\01 Artist - Song (Live).flac"
        val e = engine(listOf(response("dave", remote, live)), mapOf(remote to live))
        val d = e.request(DownloadRequest("Artist", "Song"), "phone")
        val waiting = e.finish(d.id)
        assertEquals(States.AWAITING_SELECTION, waiting.state)
        assertTrue(waiting.candidates.single().reasons.any { "different recording" in it })
        assertEquals(null, e.select(d.id, "nope"))
        assertNotNull(e.select(d.id, waiting.candidates.single().id))
        assertEquals(States.AVAILABLE, e.runUntil(d.id) { it.state in States.TERMINAL }.state)
    }

    @Test fun nothingFoundRetriesThenGivesUp() {
        val e = engine(emptyList(), emptyMap(), retry = listOf(60_000))
        val d = e.request(DownloadRequest("Nobody", "Nothing"), "phone")
        val retried = e.runUntil(d.id) { it.attempts == 1 }
        assertEquals(States.SEARCHING, retried.state); assertEquals("no acceptable lossless file found", retried.error)
        assertTrue(lib.db.acquisitionQueries.downloadById(d.id).executeAsOne().next_attempt_at!! > System.currentTimeMillis())
        // Retry is due now: the second miss is final.
        lib.driver.execute(null, "UPDATE downloads SET next_attempt_at = 0 WHERE id = '${d.id}'", 0)
        assertEquals(States.NOT_FOUND, e.finish(d.id).state)
    }

    @Test fun restartAfterPromoteCommitsWithoutDuplicating() {
        val src = source("a.flac", 5)
        val remote = "erin\\Artist\\Album\\01 Artist - Song.flac"
        val e1 = engine(listOf(response("erin", remote, src)), mapOf(remote to src))
        val d = e1.request(DownloadRequest("Artist", "Song"), "phone")
        e1.runUntil(d.id) { it.state == States.IMPORTING }
        // Simulate a crash right after the atomic rename: file promoted + journaled, DB not committed.
        val staged = File(music, ".fidelis-staging/${d.id}.flac")
        val dest = FileImportSink(music).target(e1.placement(lib.db.acquisitionQueries.downloadById(d.id).executeAsOne(), songId))
        dest.parentFile.mkdirs(); staged.renameTo(dest)
        lib.db.acquisitionQueries.journal(d.id, "promoted", 1, dest.path)
        File(music, ".fidelis-staging/orphan-123.part").writeText("leftover")
        // "Restart": a new engine over the same DB.
        val e2 = engine(listOf(response("erin", remote, src)), mapOf(remote to src))
        assertFalse(File(music, ".fidelis-staging/orphan-123.part").exists(), "orphans removed at startup")
        assertEquals(States.AVAILABLE, e2.finish(d.id).state)
        assertEquals(1L, lib.db.filesQueries.stats().executeAsOne().files)
        assertEquals(1, music.walkTopDown().count { it.isFile && it.extension == "flac" })
    }

    @Test fun sameAudioTwiceIsImportedOnce() {
        val src = source("a.flac", 6)
        val remote = "fred\\Artist\\Album\\01 Artist - Song.flac"
        val e = engine(listOf(response("fred", remote, src)), mapOf(remote to src))
        val a = e.request(DownloadRequest("Artist", "Song"), "phone")
        assertEquals(States.AVAILABLE, e.finish(a.id).state)
        val b = e.request(DownloadRequest("Artist", "Song"), "phone")
        assertEquals(States.AVAILABLE, e.finish(b.id).state)
        assertEquals(1, music.walkTopDown().count { it.isFile && it.extension == "flac" })
    }

    @Test fun cancelStopsAndCleansUp() {
        val src = source("a.flac", 7)
        val remote = "gina\\Artist\\Album\\01 Artist - Song.flac"
        val e = engine(listOf(response("gina", remote, src)), mapOf(remote to src))
        val d = e.request(DownloadRequest("Artist", "Song"), "phone")
        e.runUntil(d.id) { it.state == States.DOWNLOADING }
        assertTrue(e.cancel(d.id))
        assertEquals(States.REJECTED, e.get(d.id)!!.state)
        repeat(5) { e.tick() }
        assertEquals(States.REJECTED, e.get(d.id)!!.state)
        assertEquals(0, music.walkTopDown().count { it.isFile && it.extension == "flac" })
    }

    @Test fun withoutMusicBrainzTheRequestIsUsed() {
        val src = source("a.flac", 8)
        val remote = "hank\\Some Artist\\Some Album\\03 Some Artist - Other Song.flac"
        val e = engine(listOf(response("hank", remote, src)), mapOf(remote to src), resolver = null)
        val d = e.request(DownloadRequest("Some Artist", "Other Song", album = "Some Album", durationMs = 3000), "phone")
        assertEquals(States.AVAILABLE, e.finish(d.id).state)
        assertTrue(File(music, "Some Artist/Some Album/Other Song.flac").isFile)
    }

    @Test fun musicBrainzPicksOnlyConfidentStudioMatches() {
        val mb = MusicBrainzClient(base = "http://unused")
        fun rec(id: String, title: String, len: Long?, score: Int, dis: String? = null) = MusicBrainzClient.Recording(id, title, len, score, dis,
            listOf(MusicBrainzClient.ArtistCredit("Artist", "", MusicBrainzClient.Artist("a1", "Artist"))),
            listOf(MusicBrainzClient.Release("r1", "Album", "Official", "2001", media = listOf(MusicBrainzClient.Media(1, 10, listOf(MusicBrainzClient.Track("t1", "4", 4)))))))
        val picked = mb.pick(listOf(rec("live", "Song", 200_000, 100, "live, 1999"), rec("studio", "Song", 181_000, 95), rec("other", "Song", 400_000, 99)), "Artist", "Song", 180_000)
        assertEquals("studio", picked?.recordingId); assertEquals(4, picked?.trackNumber); assertEquals("Album", picked?.album)
        assertEquals(null, mb.pick(listOf(rec("x", "Different", 180_000, 100)), "Artist", "Song", 180_000))
    }
}
