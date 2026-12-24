package com.fidelis.codec.flac

import org.junit.Assume.assumeTrue
import java.io.File
import kotlin.io.path.createTempDirectory
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Streaming spec, remote seeking: no bisection over the network, same sample as a local seek. */
class RemoteSeekTest {
    private fun hasFlac() = runCatching { ProcessBuilder("flac", "--version").start().waitFor() == 0 }.getOrDefault(false)

    /** A source that counts jumps (reads that do not continue where the last one ended). */
    private class Counting(private val data: ByteArray, remote: Boolean) : ByteSource {
        var jumps = 0
        var bytesRead = 0L
        private var last = -1L
        override val length get() = data.size.toLong()
        override fun read(position: Long, dst: ByteArray, off: Int, len: Int): Int {
            if (position >= data.size) return -1
            if (last >= 0 && position != last) jumps++
            val n = minOf(len.toLong(), data.size - position).toInt()
            System.arraycopy(data, position.toInt(), dst, off, n)
            last = position + n; bytesRead += n
            return n
        }
        override fun close() {}
    }
    private class Remote(val c: Counting) : RemoteByteSource, ByteSource by c

    @Test fun a_remote_seek_lands_on_the_same_sample_without_bisecting() {
        assumeTrue(hasFlac())
        val dir = createTempDirectory("rseek").toFile()
        try {
            val rate = 44100; val frames = rate * 30
            val raw = ByteArray(frames * 4).also { Random(3).nextBytes(it) }
            // Low-entropy blocks too, so the bitrate varies (VBR) and the estimate is not trivial.
            for (i in raw.indices step 4096) if ((i / 4096) % 3 == 0) raw.fill(0, i, minOf(i + 2048, raw.size))
            val rf = File(dir, "a.raw").apply { writeBytes(raw) }
            val ff = File(dir, "a.flac")
            check(ProcessBuilder("flac", "-s", "-f", "--no-seektable", "--force-raw-format", "--endian=little", "--sign=signed", "--channels=2",
                "--bps=16", "--sample-rate=$rate", "-o", ff.path, rf.path).start().waitFor() == 0)
            val bytes = ff.readBytes()
            for (target in listOf(0L, 1L, rate * 3L + 17, rate * 15L, rate * 29L + 1000)) {
                val local = Counting(bytes, false)
                val ld = Decoders.open(local); ld.seek(0); local.jumps = 0
                val l = ld.seek(target)
                val lf = ld.decodeFrame()!!
                val remote = Counting(bytes, true)
                val rd = Decoders.open(Remote(remote)); remote.jumps = 0
                val r = rd.seek(target)
                val rf2 = rd.decodeFrame()!!
                assertEquals(l, r, "same frame start for $target")
                assertEquals(lf.firstSample, rf2.firstSample)
                for (c in 0 until lf.channels) for (i in 0 until lf.blockSize) assertEquals(lf.samples[c][i], rf2.samples[c][i])
                assertTrue(remote.jumps <= 3, "remote seek to $target: ${remote.jumps} jumps (local bisection: ${local.jumps})")
            }
        } finally { dir.deleteRecursively() }
    }
}
