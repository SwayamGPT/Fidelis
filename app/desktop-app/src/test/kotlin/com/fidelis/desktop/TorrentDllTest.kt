package com.fidelis.desktop

import com.fidelis.torrent.FtError
import com.fidelis.torrent.JnaTorrentEngine
import com.fidelis.torrent.TorrentException
import com.fidelis.torrent.TorrentNetworkPolicy
import org.junit.Assume.assumeTrue
import java.io.File
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** The release fidelis_torrent.dll the MSI bundles loads through JNA, starts a production session and refuses the test-only field. */
class TorrentDllTest {
    @Test fun theBundledEngineLoadsAndRefusesTheTestPolicy() {
        val dir = File(System.getProperty("jna.library.path") ?: "")
        assumeTrue("engine not built", dir.resolve("fidelis_torrent.dll").exists() || dir.resolve("libfidelis_torrent.so").exists())
        val tmp = createTempDirectory("dll").toFile()
        JnaTorrentEngine.open(tmp.resolve("s"), tmp.resolve("p"), 0, TorrentNetworkPolicy(dht = false, trackers = false)).use { e ->
            assertEquals(emptyList(), e.groups())
            val dup = assertFailsWith<TorrentException> { JnaTorrentEngine.open(tmp.resolve("s"), tmp.resolve("p"), 0, TorrentNetworkPolicy()) }
            assertEquals(FtError.DUPLICATE, dup.error)
        }
        assertFailsWith<IllegalArgumentException>("release builds refuse allow_loopback") {
            JnaTorrentEngine.open(tmp.resolve("s"), tmp.resolve("p"), 0, TorrentNetworkPolicy(), testLoopback = true).close()
        }
    }
}
