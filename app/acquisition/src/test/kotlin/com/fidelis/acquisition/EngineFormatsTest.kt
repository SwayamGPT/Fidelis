package com.fidelis.acquisition

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.fidelis.codec.flac.ChannelSource
import com.fidelis.codec.flac.Decoders
import com.fidelis.codec.pcm.PcmVerify
import com.fidelis.hub.api.DownloadDto
import com.fidelis.hub.api.DownloadRequest
import com.fidelis.library.Library
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.io.path.createTempDirectory
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Step 6: format-aware acquisition and the import journal, end to end through the fake slskd. */
class EngineFormatsTest {
    private val base = createTempDirectory("fidelis-fmt").toFile()
    private val music = File(base, "music").apply { mkdirs() }
    private val slskdDl = File(base, "slskd-downloads").apply { mkdirs() }
    private val sources = File(base, "sources").apply { mkdirs() }
    private val dbFile = File(base, "lib.db")
    private fun openLib() = Library.open(JdbcSqliteDriver("jdbc:sqlite:${dbFile.path}"))
    private val lib = openLib()
    private var fake: FakeSlskd? = null
    @AfterTest fun cleanup() { fake?.close(); base.deleteRecursively() }

    private val songId = Identity(recordingId = "11111111-2222-3333-4444-555555555555", title = "Song", artist = "Artist",
        lengthMs = 3000, album = "Album", albumArtist = "Artist", trackNumber = 1, date = "2001", confidence = 0.9, source = "musicbrainz")

    private fun le(n: Int) = ByteBuffer.allocate(n).order(ByteOrder.LITTLE_ENDIAN)
    private fun be(n: Int) = ByteBuffer.allocate(n).order(ByteOrder.BIG_ENDIAN)
    private fun chunk(id: String, b: ByteArray, big: Boolean) = id.toByteArray() + (if (big) be(4) else le(4)).putInt(b.size).array() + b + (if (b.size % 2 == 1) byteArrayOf(0) else byteArrayOf())
    private fun pcm(seed: Int, seconds: Int = 3) = Random(seed).let { r -> IntArray(44100 * seconds * 2) { r.nextInt(-20000, 20000) } }

    private fun wav(name: String, s: IntArray): File {
        val data = le(s.size * 2).apply { s.forEach { putShort(it.toShort()) } }.array()
        val fmt = le(16).putShort(1).putShort(2).putInt(44100).putInt(44100 * 4).putShort(4).putShort(16).array()
        val body = "WAVE".toByteArray() + chunk("fmt ", fmt, false) + chunk("data", data, false)
        return File(sources, name).apply { writeBytes("RIFF".toByteArray() + le(4).putInt(body.size).array() + body) }
    }

    private fun aiff(name: String, s: IntArray): File {
        val data = be(s.size * 2).apply { s.forEach { putShort(it.toShort()) } }.array()
        val comm = be(18).putShort(2).putInt(s.size / 2).putShort(16).putShort((16383 + 15).toShort()).putLong(44100L shl (63 - 15)).array()
        val body = "AIFF".toByteArray() + chunk("COMM", comm, true) + chunk("SSND", be(8).array() + data, true)
        return File(sources, name).apply { writeBytes("FORM".toByteArray() + be(4).putInt(body.size).array() + body) }
    }

    private fun response(user: String, remote: String, file: File, ext: String) =
        SearchResponse(user, listOf(SearchFile(remote, file.length(), ext, 16, 44100, null, 3)), true, 0, 5_000_000)

    private fun engine(responses: List<SearchResponse>, content: Map<String, File>, policy: FormatPreferencePolicy = FormatPreferencePolicy.DEFAULT, l: Library = lib, ident: Identity = songId): AcquisitionEngine {
        fake?.close()
        fake = FakeSlskd(slskdDl, responses, content, bytesPerSecond = 50_000_000)
        return AcquisitionEngine(l, SlskdClient(fake!!.url, "test-key"), IdentityResolver { _, _, _, _ -> ident },
            EngineConfig(slskdDownloads = slskdDl, musicDir = music, tickMs = 10, retryDelaysMs = listOf(60_000), formatPolicy = policy)).also { it.reconcile() }
    }

    private fun AcquisitionEngine.runUntil(id: String, done: (DownloadDto) -> Boolean): DownloadDto {
        val end = System.currentTimeMillis() + 20_000
        while (System.currentTimeMillis() < end) { tick(); val d = get(id)!!; if (done(d)) return d; Thread.sleep(20) }
        error("timed out; state=${get(id)}")
    }
    private fun AcquisitionEngine.finish(id: String) = runUntil(id) { it.state in States.TERMINAL || it.state == States.AWAITING_SELECTION }
    private fun identity(f: File) = ChannelSource.open(f).use { s -> Decoders.open(s).use { PcmVerify.verify(it).pcmIdentity!!.sha256Hex } }

    @Test fun wavIsImportedIntactWithItsOwnContainerAndTags() {
        val src = wav("a.wav", pcm(1))
        val remote = "alice\\Artist\\Album\\01 Artist - Song.wav"
        val e = engine(listOf(response("alice", remote, src, "wav")), mapOf(remote to src))
        val d = e.finish(e.request(DownloadRequest("Artist", "Song"), "phone").id)
        assertEquals(States.AVAILABLE, d.state, d.error)
        val dest = File(music, "Artist/Album (2001)/01 Song.wav")
        assertTrue(dest.isFile, music.walk().toList().toString())
        assertEquals(identity(src), identity(dest), "the audio is exactly the source's")
        val tags = ChannelSource.open(dest).use { s -> Decoders.open(s).use { it.comments!!.tags } }
        assertEquals("Song", tags["TITLE"]!!.first())
        assertEquals(songId.recordingId, tags["MUSICBRAINZ_TRACKID"]!!.first())
        val st = lib.db.acquisitionQueries.importStep(d.id).executeAsOne()
        assertEquals("DB_COMMITTED", st.state)
        val row = lib.db.filesQueries.fileByPath(dest.toPath().toRealPath().toString()).executeAsOne()
        assertEquals("WAV", row.codec)
        assertEquals(st.file_sha256, row.content_sha256, "file_sha256 describes the final, tagged file")
        assertTrue(st.transfer_sha256 != st.file_sha256, "the transfer hash and the final hash are different facts")
    }

    @Test fun aiffIsImportedIntact() {
        val src = aiff("a.aiff", pcm(2))
        val remote = "bob\\Artist\\Album\\01 Artist - Song.aiff"
        val e = engine(listOf(response("bob", remote, src, "aiff")), mapOf(remote to src))
        val d = e.finish(e.request(DownloadRequest("Artist", "Song"), "phone").id)
        assertEquals(States.AVAILABLE, d.state, d.error)
        val dest = File(music, "Artist/Album (2001)/01 Song.aiff")
        assertEquals(identity(src), identity(dest))
    }

    @Test fun theActualFileIsCheckedNotTheClaim() {
        // Claims FLAC, is a WAV: with a FLAC-only policy the actual file is refused after download.
        val src = wav("x.wav", pcm(3))
        val remote = "carol\\Artist\\Album\\01 Artist - Song.flac"
        val e = engine(listOf(response("carol", remote, src, "flac")), mapOf(remote to src), FormatPreferencePolicy(order = listOf("FLAC")))
        val d = e.runUntil(e.request(DownloadRequest("Artist", "Song"), "phone").id) { it.error?.contains("actual file") == true }
        assertTrue(d.error!!.contains("WAV is not in your format order"), d.error)
        assertTrue(music.walkTopDown().none { it.isFile && it.parentFile.name != ".fidelis-staging" })
        assertTrue(lib.db.acquisitionQueries.journalOf(d.id).executeAsList().none { it.step == "committed" })
    }

    @Test fun theSameAudioUnderANewImportKeepsOneFile() {
        val src = wav("a.wav", pcm(4))
        val remote = "dave\\Artist\\Album\\01 Artist - Song.wav"
        val e = engine(listOf(response("dave", remote, src, "wav")), mapOf(remote to src))
        val a = e.finish(e.request(DownloadRequest("Artist", "Song"), "phone").id)
        val b = e.finish(e.request(DownloadRequest("Artist", "Song"), "phone").id)
        assertEquals(States.AVAILABLE, a.state); assertEquals(States.AVAILABLE, b.state)
        assertEquals(1, music.walkTopDown().count { it.isFile && it.extension == "wav" })
        assertEquals(1L, lib.db.filesQueries.stats().executeAsOne().files)
    }

    /** A staged file byte-identical to one already in the library is linked to it, not imported again. */
    @Test fun aByteIdenticalFileIsLinked() {
        val src = wav("a.wav", pcm(5))
        val remote = "gus\\Artist\\Album\\01 Artist - Song.wav"
        val e = engine(listOf(response("gus", remote, src, "wav")), mapOf(remote to src))
        val a = e.finish(e.request(DownloadRequest("Artist", "Song"), "phone").id)
        val dest = File(music, "Artist/Album (2001)/01 Song.wav")
        val row = lib.db.filesQueries.fileByPath(dest.toPath().toRealPath().toString()).executeAsOne()
        // A second import reaches TAGGED with exactly those bytes in staging.
        val q = lib.db.acquisitionQueries
        q.insertDownload("dup", States.IMPORTING, "Artist", "Song", null, null, null, "phone", 1, 1)
        val staged = File(music, ".fidelis-staging/dup.wav").apply { parentFile.mkdirs(); writeBytes(dest.readBytes()) }
        q.startImport("dup", 1, 1)
        q.setImportStep("TAGGED", staged.path, null, "x", "y", "z", row.content_sha256, 0, 1, "dup")
        assertEquals(States.AVAILABLE, e.finish("dup").state)
        assertEquals(1L, q.importStep("dup").executeAsOne().linked)
        assertTrue(!staged.exists()); assertEquals(1, music.walkTopDown().count { it.isFile && it.extension == "wav" })
        assertEquals(States.AVAILABLE, a.state)
    }

    /** A crash at each import state (simulated by rewinding the journal): a new engine finishes exactly once. */
    @Test fun importRecoversFromEveryState() {
        val q = lib.db.acquisitionQueries
        for ((i, crash) in listOf("COPIED", "VERIFIED", "TAGGED", "MOVED_NOT_RECORDED", "PROMOTED").withIndex()) {
            val src = wav("r$i.wav", pcm(10 + i))
            val remote = "erin$i\\Artist\\Album$i\\01 Artist - Song.wav"
            val ident = songId.copy(album = "Album $i")
            val e1 = engine(listOf(response("erin$i", remote, src, "wav")), mapOf(remote to src), ident = ident)
            val id = e1.request(DownloadRequest("Artist", "Song $i"), "phone").id
            when (crash) {
                "COPIED" -> { e1.runUntil(id) { it.state == States.METADATA_MATCHING }; q.setImportStep("COPIED", null, null, null, null, null, null, 0, 2, id) }
                "VERIFIED" -> e1.runUntil(id) { it.state == States.METADATA_MATCHING }
                "TAGGED" -> e1.runUntil(id) { it.state == States.IMPORTING }
                else -> {
                    e1.runUntil(id) { it.state == States.IMPORTING }
                    // The atomic move happened; the process died before (or after) recording it.
                    val st = q.importStep(id).executeAsOne()
                    val target = FileImportSink(music).target(e1.placement(q.downloadById(id).executeAsOne(), ident, "wav"))
                    target.parentFile.mkdirs(); File(st.staging_path!!).renameTo(target)
                    if (crash == "PROMOTED") q.setImportStep("PROMOTED", null, target.toPath().toRealPath().toString(), null, null, null, null, 0, 2, id)
                }
            }
            val l2 = openLib()
            val e2 = engine(listOf(response("erin$i", remote, src, "wav")), mapOf(remote to src), l = l2, ident = ident)
            val d = e2.finish(id)
            assertEquals(States.AVAILABLE, d.state, "$crash: ${d.error}")
            assertEquals("DB_COMMITTED", l2.db.acquisitionQueries.importStep(id).executeAsOne().state, crash)
        }
        assertEquals(5, music.walkTopDown().count { it.isFile && it.extension == "wav" }, "each imported once")
        assertEquals(5L, lib.db.filesQueries.stats().executeAsOne().files)
    }

    @Test fun mixedFormatAlbumTracksEachKeepTheirContainer() {
        val a = wav("t1.wav", pcm(20)); val b = aiff("t2.aiff", pcm(21))
        val r1 = "fay\\Artist\\Album\\01 Artist - One.wav"; val r2 = "fay\\Artist\\Album\\02 Artist - Two.aiff"
        val e = engine(emptyList(), mapOf(r1 to a, r2 to b))
        val d1 = e.requestFile(FilePick("fay", r1, a.length(), 16, 44100, 3, artist = "Artist", album = "Album", title = "One", trackNumber = 1), "phone")
        val d2 = e.requestFile(FilePick("fay", r2, b.length(), 16, 44100, 3, artist = "Artist", album = "Album", title = "Two", trackNumber = 2), "phone")
        assertEquals(States.AVAILABLE, e.finish(d1.id).state); assertEquals(States.AVAILABLE, e.finish(d2.id).state)
        val exts = music.walkTopDown().filter { it.isFile && it.parentFile.name != ".fidelis-staging" }.map { it.extension }.toSet()
        assertEquals(setOf("wav", "aiff"), exts)
    }
}
