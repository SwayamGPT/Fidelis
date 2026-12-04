package com.fidelis.hub.client

import com.fidelis.codec.flac.ByteSource
import java.io.IOException

/** Reads ranges of a hub file. [HubClient.audio] in the app; a fake in tests. */
fun interface RangeReader {
    /** Reads up to [len] bytes at [position] into [dst]; returns bytes read (0 only at end). */
    fun read(position: Long, dst: ByteArray, off: Int, len: Int): Int
}

/**
 * A hub file as a random-access [ByteSource] for the decoder (HUB_STREAM). Fetches aligned
 * blocks over HTTP Range and keeps a few in memory, so seeking costs one request. Nothing is
 * written to disk: offline copies go through [OfflineStore] instead.
 */
class HubStreamSource(
    override val length: Long,
    private val reader: RangeReader,
    private val blockSize: Int = 256 * 1024,
    private val maxBlocks: Int = 8,
) : ByteSource {
    private val blocks = object : LinkedHashMap<Long, ByteArray>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, ByteArray>?) = size > maxBlocks
    }
    var requests = 0; private set

    private fun block(index: Long): ByteArray = blocks[index] ?: run {
        val start = index * blockSize
        val n = minOf(blockSize.toLong(), length - start).toInt()
        val buf = ByteArray(n)
        var got = 0
        var attempts = 0
        while (got < n) {
            val r = try { requests++; reader.read(start + got, buf, got, n - got) } catch (e: IOException) {
                if (++attempts >= 3) throw e else { Thread.sleep(200L * attempts); continue }
            }
            if (r <= 0) throw IOException("hub stream ended at ${start + got} of $length")
            got += r
        }
        buf.also { blocks[index] = it }
    }

    @Synchronized
    override fun read(position: Long, dst: ByteArray, off: Int, len: Int): Int {
        if (position >= length) return -1
        val b = block(position / blockSize)
        val within = (position % blockSize).toInt()
        val n = minOf(len, b.size - within)
        System.arraycopy(b, within, dst, off, n)
        return n
    }

    override fun close() { synchronized(this) { blocks.clear() } }

    companion object {
        fun reader(client: HubClient, fileId: Long) = RangeReader { pos, dst, off, len ->
            client.audio(fileId, pos, len.toLong()).use { s ->
                var got = 0
                while (got < len) { val r = s.read(dst, off + got, len - got); if (r < 0) break; got += r }
                got
            }
        }
    }
}
