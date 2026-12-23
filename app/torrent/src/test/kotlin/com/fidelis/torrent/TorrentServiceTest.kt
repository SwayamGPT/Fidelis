package com.fidelis.torrent

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.fidelis.acquisition.DownloadSettings
import com.fidelis.library.Library
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class TorrentServiceTest {
    private val dir = createTempDirectory("torrent-service").toFile()
    private val payload = dir.resolve("payload").apply { mkdirs() }
    private val lib = Library.open(JdbcSqliteDriver("jdbc:sqlite:${dir.resolve("lib.db").path}"))

    private fun torrent(vararg files: String): ByteArray {
        val list = files.joinToString("") { f -> val p = f.split('/'); "d6:lengthi1e4:pathl" + p.joinToString("") { "${it.toByteArray().size}:$it" } + "ee" }
        return "d4:infod5:filesl${list}e4:name5:Album12:piece lengthi16384e6:pieces0:ee".toByteArray()
    }

    @Test
    fun the_add_sheet_offers_only_audio_and_artwork_and_settings_round_trip() {
        val fake = FakeTorrentEngine(payload)
        val svc = TorrentService(lib.db, dir.resolve("state"), payload, TorrentSettings(enabled = true, seedByDefault = false), openEngine = { fake })
        val sheet = svc.addTorrentFile(torrent("Album/01.flac", "Album/02.flac", "Album/cover.jpg"), "Album")
        assertEquals(3, sheet.selectable.size)
        assertEquals(0L, svc.provider.group(sheet.groupId)!!.seeding, "the seeding default comes from settings")
        assertFailsWith<IllegalArgumentException> { svc.addTorrentFile(torrent("Film/movie.mkv")) }
        svc.provider.removeGroupNow(sheet.groupId)
        assertEquals(null, svc.provider.group(sheet.groupId))
        svc.close()
        val s = TorrentSettings(enabled = true, indexers = listOf(TorrentSettings.Indexer("Local", "http://127.0.0.1:9117/api", "key1")), port = 51413)
        assertEquals(s, TorrentSettings.decode(s.encode()))
        assertEquals(TorrentSettings(), TorrentSettings.decode("not json"))
        val d = DownloadSettings(formatOrder = listOf("WAV", "FLAC", "MP3"), allowLossy = true, sharing = true)
        assertEquals(d, DownloadSettings.decode(d.encode()))
        assertEquals(listOf("WAV", "FLAC"), d.formatPolicy.order, "unknown codecs are dropped from the order")
        assertTrue(d.shareSettings.onlyVerified)
    }

    @Test
    fun the_albums_artwork_is_fetched_through_an_owned_handle() {
        val fake = FakeTorrentEngine(payload)
        val svc = TorrentService(lib.db, dir.resolve("state"), payload, TorrentSettings(enabled = true), openEngine = { fake })
        val sheet = svc.addTorrentFile(torrent("Album/01.flac", "Album/02.flac", "Album/cover.jpg"))
        val art = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 1, 2, 3)
        val got = java.util.concurrent.LinkedBlockingQueue<Any>()
        svc.fetchCover(sheet.groupId, 2, dir.resolve("cover.img")) { got.put(it ?: "none") }
        assertEquals("[2]", svc.provider.group(sheet.groupId)!!.selection, "the artwork is selected")
        fake.complete(sheet.groupId, 2, art)
        val f = got.poll(10, java.util.concurrent.TimeUnit.SECONDS)
        assertTrue(f is java.io.File && f.readBytes().contentEquals(art), "$f")
        svc.close()
    }
}
