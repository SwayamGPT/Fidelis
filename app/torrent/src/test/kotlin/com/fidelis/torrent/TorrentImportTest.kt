package com.fidelis.torrent

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.fidelis.acquisition.AcquisitionEngine
import com.fidelis.acquisition.EngineConfig
import com.fidelis.acquisition.Identity
import com.fidelis.acquisition.IdentityResolver
import com.fidelis.acquisition.PeerNetwork
import com.fidelis.acquisition.SearchResponse
import com.fidelis.acquisition.States
import com.fidelis.acquisition.TransferInfo
import com.fidelis.hub.api.DownloadDto
import com.fidelis.library.Library
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.io.path.createTempDirectory
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Step 9: a torrent file goes through the same verify → tag → promote import; the payload is never touched. */
class TorrentImportTest {
    private val base = createTempDirectory("torrent-import").toFile()
    private val music = File(base, "music").apply { mkdirs() }
    private val payload = File(base, "payload").apply { mkdirs() }
    private val lib = Library.open(JdbcSqliteDriver("jdbc:sqlite:${File(base, "lib.db").path}"))

    private object NoNetwork : PeerNetwork {
        override fun status() = "off"
        override fun startSearch(text: String, timeoutMs: Int) = error("no search")
        override fun isSearchComplete(id: String) = true
        override fun searchResponses(id: String) = emptyList<SearchResponse>()
        override fun deleteSearch(id: String) {}
        override fun enqueue(user: String, filename: String, size: Long) = error("no soulseek")
        override fun transfer(user: String, filename: String): TransferInfo? = null
        override fun cancel(user: String, filename: String, remove: Boolean) {}
    }

    private val song = Identity(recordingId = "11111111-2222-3333-4444-555555555555", title = "Song", artist = "Artist",
        lengthMs = 3000, album = "Album", albumArtist = "Artist", trackNumber = 1, date = "2001", confidence = 0.9, source = "musicbrainz")

    private fun wav(seed: Int): ByteArray {
        val s = Random(seed).let { r -> IntArray(44100 * 3 * 2) { r.nextInt(-20000, 20000) } }
        fun le(n: Int) = ByteBuffer.allocate(n).order(ByteOrder.LITTLE_ENDIAN)
        fun chunk(id: String, b: ByteArray) = id.toByteArray() + le(4).putInt(b.size).array() + b
        val data = le(s.size * 2).apply { s.forEach { putShort(it.toShort()) } }.array()
        val fmt = le(16).putShort(1).putShort(2).putInt(44100).putInt(44100 * 4).putShort(4).putShort(16).array()
        val body = "WAVE".toByteArray() + chunk("fmt ", fmt) + chunk("data", data)
        return "RIFF".toByteArray() + le(4).putInt(body.size).array() + body
    }

    @Test
    fun a_torrent_file_is_imported_and_its_payload_stays_unchanged_for_seeding() {
        val fake = FakeTorrentEngine(payload)
        val tp = TorrentProvider(lib.db, fake, payload)
        val engine = AcquisitionEngine(lib, NoNetwork, IdentityResolver { _, _, _, _ -> song },
            EngineConfig(musicDir = music, tickMs = 10, retryDelaysMs = listOf(60_000)), extraProviders = listOf(tp))
        engine.reconcile()
        val gid = tp.addGroup("d4:infod4:name5:Albumee".toByteArray(), null, "Album", seeding = true)
        val bytes = wav(7)
        val d = engine.requestTorrentFiles(listOf(AcquisitionEngine.TorrentPick(gid, 0, "Album/01 Artist - Song.wav", bytes.size.toLong(), null, null, null)), "pc").single()
        engine.tick()
        assertEquals("[0]", tp.group(gid)!!.selection, "the task selected its file")
        fake.complete(gid, 0, bytes)
        val end = System.currentTimeMillis() + 20_000
        var cur: DownloadDto = d
        while (cur.state !in States.TERMINAL && System.currentTimeMillis() < end) { engine.tick(); cur = engine.get(d.id)!!; Thread.sleep(10) }
        assertEquals(States.AVAILABLE, cur.state, cur.error)
        val dest = File(music, "Artist/Album (2001)/01 Song.wav")
        assertTrue(dest.isFile, music.walk().toList().toString())
        assertTrue(!dest.readBytes().contentEquals(bytes), "the library copy was tagged")
        assertContentEquals(bytes, fake.content[gid]!![0], "the seeding payload is never modified")
        assertTrue(fake.entries.values.single().seeding, "seeding stays on")
        assertEquals("ACTIVE", tp.group(gid)!!.state, "the group (and its payload) stays")
    }
}
