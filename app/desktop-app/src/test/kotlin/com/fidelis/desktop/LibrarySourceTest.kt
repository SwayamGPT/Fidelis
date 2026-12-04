package com.fidelis.desktop

import com.fidelis.codec.flac.FlacWriter
import com.fidelis.desktop.library.FolderLibrarySource
import com.fidelis.desktop.library.HubLibrarySource
import com.fidelis.hub.api.AlbumDto
import com.fidelis.hub.api.AlbumTrackDto
import com.fidelis.hub.api.AudioFormat
import com.fidelis.hub.api.FileDto
import com.fidelis.hub.api.LibraryDto
import com.fidelis.hub.api.TrackDto
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals

fun sineFlac(f: File, rate: Int, bits: Int, ms: Int, tags: Map<String, String> = emptyMap()) {
    val n = rate * ms / 1000
    val amp = (1 shl (bits - 2)).toDouble()
    val s = IntArray(n * 2) { i -> (amp * kotlin.math.sin(2 * Math.PI * 1000 * (i / 2) / rate)).toInt() }
    f.parentFile.mkdirs()
    FlacWriter.write(f, s, rate, 2, bits, tags.mapValues { listOf(it.value) })
}

class LibrarySourceTest {
    @Test fun folderGroupsByAlbumArtistAndOrdersTracks() {
        val root = Files.createTempDirectory("lib").toFile()
        sineFlac(File(root, "a/2.flac"), 44100, 16, 50, mapOf("TITLE" to "Second", "ARTIST" to "X", "ALBUM" to "One", "TRACKNUMBER" to "2/9", "DATE" to "1999-01-01"))
        sineFlac(File(root, "a/1.flac"), 44100, 16, 50, mapOf("TITLE" to "First", "ARTIST" to "X feat. Y", "ALBUMARTIST" to "X", "ALBUM" to "One", "TRACKNUMBER" to "1"))
        sineFlac(File(root, "b/z.flac"), 96000, 24, 50, mapOf("TITLE" to "Z", "ARTIST" to "W", "ALBUM" to "Two"))
        sineFlac(File(root, ".hidden/h.flac"), 44100, 16, 50)
        File(root, "notes.txt").writeText("not audio")
        val albums = FolderLibrarySource(root).load()
        assertEquals(listOf("W" to "Two", "X" to "One"), albums.map { it.artist to it.title })
        val one = albums[1]
        assertEquals(listOf("First", "Second"), one.tracks.map { it.title })
        assertEquals(1999, one.year)
        assertEquals("24/96", albums[0].tracks.single().format)
        assertEquals("16/44.1", one.tracks[0].format)
    }

    @Test fun hubSourcePicksTheBestVerifiedFile() {
        fun file(id: Long, rate: Int, bits: Int, state: String = "OK") = FileDto(id, AudioFormat(rate, bits, 2), 1, 1000, sourceAuthenticity = "unknown", state = state)
        val t1 = TrackDto(1, "Song", "A", 1, 1000, "STUDIO", files = listOf(file(10, 44100, 16), file(11, 96000, 24), file(12, 192000, 24, "CORRUPT")))
        val t2 = TrackDto(2, "Broken", "A", 1, 1000, "STUDIO", files = listOf(file(13, 44100, 16, "MISSING")))
        val lib = LibraryDto(emptyList(), listOf(AlbumDto(5, "Album", "A", 1, 2001, tracks = listOf(AlbumTrackDto(1, 2, "AUTO", t2), AlbumTrackDto(1, 1, "AUTO", t1)))),
            listOf(TrackDto(3, "Loose", "B", 2, null, "STUDIO", files = listOf(file(14, 48000, 24)))), 7)
        val resolved = mutableListOf<Long>()
        val albums = HubLibrarySource({ resolved += it; "/nonexistent/$it.flac" }, { lib }).load()
        assertEquals(listOf("Album", "Singles"), albums.map { it.title })
        assertEquals(listOf("file:11"), albums[0].tracks.map { it.key }, "unplayable tracks are hidden; best OK file wins")
        assertEquals("24/96", albums[0].tracks[0].format)
        assertEquals(1000, albums[1].tracks[0].durationMs)
        runCatching { albums[0].tracks[0].open() }
        assertEquals(listOf(11L), resolved, "the path is resolved through the hub only when the track is opened")
    }
}
