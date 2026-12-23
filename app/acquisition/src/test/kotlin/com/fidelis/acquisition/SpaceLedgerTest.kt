package com.fidelis.acquisition

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class SpaceLedgerTest {
    private val lib = File("/vol/library/music"); private val pay = File("/vol/payload/torrents")
    private val GB = 1024L * 1024 * 1024
    private fun ledger(free: Map<String, Long>, sameVolume: Boolean = false) = SpaceLedger(
        freeOf = { f -> free.getValue(if (sameVolume) "one" else f.path.split('/')[2]) },
        volumeOf = { f -> if (sameVolume) "one" else f.path.split('/')[2] },
        reserveOf = { 2 * GB })

    @Test fun aFullLibraryVolumeWithAFreePayloadVolumeRefusesToStart() {
        val l = ledger(mapOf("library" to 2 * GB + 100 * 1024 * 1024, "payload" to 500 * GB))
        val e = assertFailsWith<SpaceLedger.InsufficientSpace> { l.reserve("a", l.needsOf(lib, 300L * 1024 * 1024, pay, 300L * 1024 * 1024)) }
        assertTrue("library" in e.message!!, e.message)
        assertTrue(l.reserved().isEmpty(), "nothing is held after a refusal")
    }

    @Test fun twoTransfersCannotCountTheSameFreeSpace() {
        val l = ledger(mapOf("library" to 3 * GB, "payload" to 500 * GB))
        l.reserve("a", l.needsOf(lib, 600L * 1024 * 1024, pay, 600L * 1024 * 1024))
        assertFailsWith<SpaceLedger.InsufficientSpace> { l.reserve("b", l.needsOf(lib, 600L * 1024 * 1024, pay, 600L * 1024 * 1024)) }
        l.release("a")
        l.reserve("b", l.needsOf(lib, 600L * 1024 * 1024, pay, 600L * 1024 * 1024))
    }

    @Test fun onOneVolumeTheRequirementsAddUp() {
        val size = 400L * 1024 * 1024
        val l = ledger(mapOf("one" to 2 * GB + size + size / 2), sameVolume = true)
        // Library copy + payload on the same volume: 2 × size + reserve > free.
        assertFailsWith<SpaceLedger.InsufficientSpace> { l.reserve("a", l.needsOf(lib, size, pay, size)) }
        val l2 = ledger(mapOf("library" to 2 * GB + size + size / 2, "payload" to 500 * GB))
        l2.reserve("a", l2.needsOf(lib, size, pay, size))
    }

    @Test fun existingFilesAreNotCountedAgainAndSizesRoundToTheCluster() {
        val l = ledger(mapOf("library" to 10 * GB, "payload" to 10 * GB))
        assertEquals(8192, l.rounded(4097))
        l.reserve("a", l.needsOf(lib, 4097, pay, 0))
        assertEquals(8192L, l.reserved()["library"])
    }
}
