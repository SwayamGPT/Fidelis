package com.fidelis.torrent.discovery

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class ArchiveFilesTest {
    @Test fun only_original_lossless_files_with_md5_and_length_in_track_order() {
        val body = """{"files":[
          {"name":"02 Two.flac","source":"original","size":"2000","md5":"0123456789ABCDEF0123456789abcdef","length":"3:05","track":"2/9","title":"Two"},
          {"name":"01 One.flac","source":"original","size":"1000","md5":"bad","length":"61.5","track":"1"},
          {"name":"01 One.mp3","source":"derivative","size":"300"},
          {"name":"cover.jpg","source":"original","size":"50"},
          {"name":"../escape.flac","source":"original","size":"10"},
          {"name":"zero.wav","source":"original","size":"0"},
          {"name":"live.aiff","source":"original","size":"5000"}
        ]}"""
        val f = ArchiveSource.parseFiles(body)
        assertEquals(listOf("01 One.flac", "02 Two.flac", "live.aiff"), f.map { it.name })
        assertNull(f[0].md5, "a malformed MD5 counts as none")
        assertEquals("0123456789abcdef0123456789abcdef", f[1].md5)
        assertEquals(61.5, f[0].lengthSec); assertEquals(185.0, f[1].lengthSec)
        assertEquals(2, f[1].track)
    }

    @Test fun no_files_array_gives_nothing() { assertEquals(emptyList(), ArchiveSource.parseFiles("{}")) }
}
