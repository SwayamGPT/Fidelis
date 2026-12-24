package com.fidelis.stream

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** C9: only the bytes decoding needs, from each container's own structure. */
class HeaderProbeTest {
    private fun probe(file: ByteArray, available: Long = file.size.toLong()) =
        HeaderProbe.needed(available, file.size.toLong(), 999_999) { o, l -> file.copyOfRange(o.toInt(), o.toInt() + l) }

    private fun le() = ByteBuffer.allocate(64).order(ByteOrder.LITTLE_ENDIAN)

    @Test fun wav_needs_the_chunks_up_to_the_data_header_not_trailing_tags() {
        val fmt = le().put("fmt ".toByteArray()).putInt(16).putShort(1).putShort(2).putInt(44100).putInt(176400).putShort(4).putShort(16).array().copyOf(24)
        val list = "LIST".toByteArray() + le().putInt(5).array().copyOf(4) + ByteArray(6) // odd size: padded
        val data = "data".toByteArray() + le().putInt(1000).array().copyOf(4) + ByteArray(1000)
        val tail = "id3 ".toByteArray() + le().putInt(500).array().copyOf(4) + ByteArray(500)
        val f = "RIFF".toByteArray() + ByteArray(4) + "WAVE".toByteArray() + fmt + list + data + tail
        assertEquals(12L + 24 + 14 + 8, probe(f))
        assertNull(probe(f, available = 30), "the fmt chunk is not complete yet")
    }

    @Test fun flac_needs_all_metadata_blocks_including_a_large_picture() {
        val streaminfo = byteArrayOf(0, 0, 0, 34) + ByteArray(34)
        val picture = byteArrayOf((0x80 or 6).toByte(), 0x10, 0, 0) + ByteArray(0x100000) // last block, 1 MiB
        val f = "fLaC".toByteArray() + streaminfo + picture + ByteArray(5000)
        assertEquals(4L + 38 + 4 + 0x100000 + HeaderProbe.FRAME_MARGIN, probe(f))
        // Only the block headers are needed to know the total: the picture itself is counted, not read.
        assertEquals(4L + 38 + 4 + 0x100000 + HeaderProbe.FRAME_MARGIN, probe(f, available = 100))
        assertNull(probe(f, available = 30), "the second block header has not arrived")
    }

    @Test fun aiff_needs_up_to_ssnd_offset_fields() {
        val be = ByteBuffer.allocate(64)
        val comm = "COMM".toByteArray() + be.putInt(18).array().copyOf(4) + ByteArray(18)
        val ssnd = "SSND".toByteArray() + ByteBuffer.allocate(4).putInt(1008).array() + ByteArray(1008)
        val f = "FORM".toByteArray() + ByteArray(4) + "AIFF".toByteArray() + comm + ssnd
        assertEquals(12L + 26 + 16, probe(f))
    }

    @Test fun an_unknown_format_falls_back() {
        assertEquals(999_999L.coerceAtMost(2000), probe(ByteArray(2000) { 1 }))
    }
}
