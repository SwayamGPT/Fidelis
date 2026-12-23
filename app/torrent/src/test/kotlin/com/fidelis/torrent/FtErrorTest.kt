package com.fidelis.torrent

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals

class FtErrorTest {
    /** The Kotlin codes equal the C header's, name by name (the header is the contract). */
    @Test
    fun codes_match_the_c_header() {
        val header = File(System.getProperty("fidelis.torrent.header")).readText()
        val defs = Regex("""#define FT_E_(\w+)\s+(-?\d+)""").findAll(header).associate { it.groupValues[1] to it.groupValues[2].toInt() }
        assertEquals(defs.keys, FtError.entries.map { it.name }.toSet())
        for (e in FtError.entries) assertEquals(defs[e.name], e.code, e.name)
    }

    @Test
    fun status_json_parses() {
        val s = JnaTorrentEngine.parseStatus("""{"state":"live","paused":false,"finished":false,"error":null,"progress_bytes":5,"uploaded_bytes":0,"total_bytes":10,"file_progress":[5,0],"file_lengths":[5,5],"down_bps":100,"up_bps":null,"peers":2}""")
        assertEquals(true, s.fileComplete(0)); assertEquals(false, s.fileComplete(1)); assertEquals(2, s.peers)
    }
}
