package com.fidelis.codec.flac

import org.junit.Assume.assumeTrue
import java.io.File
import kotlin.io.path.createTempDirectory
import kotlin.math.PI
import kotlin.math.sin
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class FlacDecoderTest {
    private val tmp = createTempDirectory("fidelis-flac").toFile()
    @AfterTest fun cleanup() { tmp.deleteRecursively() }

    private fun hasFlac() = runCatching { ProcessBuilder("flac", "--version").start().waitFor() == 0 }.getOrDefault(false)

    enum class Signal { NOISE, SINE, SILENCE, MIXED, WASTED_BITS, CORRELATED }

    /** Raw interleaved little-endian signed PCM, [bytes] per sample. */
    private fun pcm(signal: Signal, frames: Int, channels: Int, bits: Int, rate: Int, seed: Int = 1): ByteArray {
        val bytes = (bits + 7) / 8
        val out = ByteArray(frames * channels * bytes)
        val max = (1 shl (bits - 1)) - 1
        val min = -(1 shl (bits - 1))
        val rnd = Random(seed)
        var p = 0
        for (i in 0 until frames) {
            val base = when (signal) {
                Signal.NOISE -> 0
                Signal.SINE, Signal.CORRELATED -> (sin(2 * PI * 997.0 * i / rate) * max * 0.8).toInt()
                Signal.SILENCE -> 0
                Signal.MIXED -> if ((i / 4096) % 3 == 0) 0 else (sin(2 * PI * 440.0 * i / rate) * max * 0.5).toInt() + rnd.nextInt(-64, 64)
                Signal.WASTED_BITS -> ((sin(2 * PI * 300.0 * i / rate) * max * 0.7).toInt() shr 4) shl 4
            }
            for (c in 0 until channels) {
                var v = when (signal) {
                    Signal.NOISE -> rnd.nextInt(min, max + 1)
                    Signal.CORRELATED -> base + c * 3 + rnd.nextInt(-2, 3)
                    else -> base
                }
                v = v.coerceIn(min, max)
                for (b in 0 until bytes) out[p++] = (v shr (8 * b)).toByte()
            }
        }
        return out
    }

    private fun encode(raw: ByteArray, channels: Int, bits: Int, rate: Int, vararg extra: String): File {
        val rawF = File(tmp, "in-${System.nanoTime()}.raw").apply { writeBytes(raw) }
        val out = File(tmp, rawF.nameWithoutExtension + ".flac")
        val cmd = listOf("flac", "-s", "-f", "--force-raw-format", "--endian=little", "--sign=signed",
            "--channels=$channels", "--bps=$bits", "--sample-rate=$rate", *extra, "-o", out.path, rawF.path)
        val p = ProcessBuilder(cmd).redirectErrorStream(true).start()
        val msg = p.inputStream.readBytes().decodeToString()
        check(p.waitFor() == 0) { "flac failed: $msg\n$cmd" }
        return out
    }

    private fun decodeAll(f: File): Pair<ByteArray, FlacDecoder> {
        val d = FlacDecoder(ChannelSource.open(f))
        val out = java.io.ByteArrayOutputStream()
        var buf = ByteArray(0)
        while (true) {
            val fr = d.decodeFrame() ?: break
            val need = fr.blockSize * fr.channels * d.info.bytesPerSample
            if (buf.size < need) buf = ByteArray(need)
            out.write(buf, 0, d.interleave(fr, buf, 0, 0, fr.blockSize))
        }
        return out.toByteArray() to d
    }

    private fun roundTrip(signal: Signal, channels: Int, bits: Int, rate: Int, frames: Int, vararg extra: String) {
        val raw = pcm(signal, frames, channels, bits, rate)
        val f = encode(raw, channels, bits, rate, *extra)
        val (out, d) = decodeAll(f)
        d.use {
            assertEquals(bits, d.info.bitsPerSample); assertEquals(channels, d.info.channels); assertEquals(rate, d.info.sampleRate)
            assertEquals(frames.toLong(), d.info.totalSamples)
            assertContentEquals(raw, out, "$signal ${channels}ch ${bits}bit ${rate}Hz ${extra.toList()}: decoded PCM differs")
            assertEquals(Md5Status.VERIFIED, d.md5Status)
        }
    }

    @Test fun matrixOfFormatsAndSettingsIsBitExact() {
        assumeTrue("flac CLI not installed", hasFlac())
        for (bits in listOf(16, 24)) for (level in listOf("-0", "-5", "-8")) for (signal in Signal.entries) {
            roundTrip(signal, 2, bits, 44_100, 20_000, level)
        }
    }

    @Test fun hiResRatesAndOddDepths() {
        assumeTrue(hasFlac())
        roundTrip(Signal.SINE, 2, 24, 96_000, 50_000, "-8")
        roundTrip(Signal.MIXED, 2, 24, 192_000, 70_000, "-5")
        roundTrip(Signal.SINE, 2, 24, 352_800, 40_000, "--lax", "-5")
        roundTrip(Signal.NOISE, 2, 24, 48_000, 10_000)
        roundTrip(Signal.SINE, 1, 16, 22_050, 10_000)
        roundTrip(Signal.SINE, 2, 8, 8_000, 5_000)
        roundTrip(Signal.SINE, 2, 16, 12_345, 9_000) // non-standard rate coded in the frame header
    }

    @Test fun multichannelAndBlockSizes() {
        assumeTrue(hasFlac())
        roundTrip(Signal.CORRELATED, 6, 24, 48_000, 20_000)
        roundTrip(Signal.MIXED, 3, 16, 44_100, 15_000)
        roundTrip(Signal.SINE, 2, 16, 44_100, 30_000, "-b", "192")
        roundTrip(Signal.CORRELATED, 2, 24, 96_000, 70_000, "--lax", "-b", "16384", "-l", "32", "-r", "15")
        roundTrip(Signal.SINE, 1, 16, 44_100, 1) // a single sample
    }

    @Test fun tagsAndPicture() {
        assumeTrue(hasFlac())
        val png = File(tmp, "c.png").apply { writeBytes(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A) + ByteArray(64)) }
        val f = encode(pcm(Signal.SINE, 1000, 2, 16, 44_100), 2, 16, 44_100,
            "-T", "ARTIST=Daft Punk", "-T", "TITLE=Get Lucky", "-T", "artist=Pharrell", "--picture=3|image/png|front|16x16x24|${png.path}")
        FlacDecoder(ChannelSource.open(f)).use { d ->
            assertEquals(listOf("Daft Punk", "Pharrell"), d.comments!!.tags["ARTIST"])
            assertEquals("Get Lucky", d.comments!!.first("title"))
            assertTrue(d.pictures.single().isFrontCover)
            assertEquals("image/png", d.pictures.single().mimeType)
        }
    }

    @Test fun seekingLandsOnTheRightSamples() {
        assumeTrue(hasFlac())
        val rate = 96_000; val frames = 400_000; val bpf = 2 * 3
        val raw = pcm(Signal.MIXED, frames, 2, 24, rate)
        for (extra in listOf(arrayOf("-5"), arrayOf("-5", "--no-seektable"))) {
            val f = encode(raw, 2, 24, rate, *extra)
            FlacDecoder(ChannelSource.open(f)).use { d ->
                val buf = ByteArray(65536 * bpf)
                for (target in listOf(0L, 1L, 4095L, 4096L, 123_457L, 250_000L, 399_999L, 17L)) {
                    val start = d.seek(target)
                    assertTrue(start <= target)
                    var skip = (target - start).toInt()
                    val fr = d.decodeFrame()!!
                    assertEquals(start, fr.firstSample)
                    // Frames are decoded whole; drop the samples before the target.
                    while (skip >= fr.blockSize) error("seek returned a frame that does not contain the target")
                    val n = d.interleave(fr, buf, 0, skip, minOf(32, fr.blockSize - skip))
                    val expected = raw.copyOfRange((target * bpf).toInt(), (target * bpf).toInt() + n)
                    assertContentEquals(expected, buf.copyOf(n), "seek to $target (${extra.toList()})")
                }
                assertEquals(Md5Status.INCOMPLETE, d.md5Status, "after seeking the MD5 is not claimed")
                d.seek(0)
                while (d.decodeFrame() != null) { }
                assertEquals(Md5Status.VERIFIED, d.md5Status, "decoding again from 0 re-verifies")
            }
        }
    }

    @Test fun corruptionIsDetected() {
        assumeTrue(hasFlac())
        val f = encode(pcm(Signal.SINE, 50_000, 2, 16, 44_100), 2, 16, 44_100)
        val b = f.readBytes()
        b[b.size / 2] = (b[b.size / 2].toInt() xor 0x10).toByte()
        assertFailsWith<FlacFormatException> {
            FlacDecoder(ByteArraySource(b)).use { d -> while (d.decodeFrame() != null) { } }
        }
    }

    @Test fun missingMd5IsReportedNotVerified() {
        assumeTrue(hasFlac())
        val raw = pcm(Signal.SINE, 5000, 2, 16, 44_100)
        val f = encode(raw, 2, 16, 44_100, "--no-md5-sum")
        val (out, d) = decodeAll(f)
        assertContentEquals(raw, out)
        assertEquals(Md5Status.NOT_PRESENT, d.md5Status)
    }

    @Test fun notFlacIsRejected() {
        assertFailsWith<FlacFormatException> { FlacDecoder(ByteArraySource("ID3\u0004 not a flac".toByteArray())) }
    }
}

class FlacThroughputTest {
    @Test fun decodesHiResFarFasterThanRealtime() {
        assumeTrue(runCatching { ProcessBuilder("flac", "--version").start().waitFor() == 0 }.getOrDefault(false))
        val dir = createTempDirectory("fidelis-perf").toFile()
        try {
            val rate = 192_000; val secs = 20; val frames = rate * secs
            val raw = ByteArray(frames * 6)
            var p = 0
            val rnd = Random(7)
            for (i in 0 until frames) {
                val v = (sin(2 * PI * 1000.0 * i / rate) * 4_000_000).toInt() + rnd.nextInt(-500, 500)
                repeat(2) { raw[p++] = v.toByte(); raw[p++] = (v shr 8).toByte(); raw[p++] = (v shr 16).toByte() }
            }
            val rawF = File(dir, "p.raw").apply { writeBytes(raw) }
            val f = File(dir, "p.flac")
            check(ProcessBuilder("flac", "-s", "-8", "--force-raw-format", "--endian=little", "--sign=signed", "--channels=2",
                "--bps=24", "--sample-rate=$rate", "-o", f.path, rawF.path).start().waitFor() == 0)
            var best = Long.MAX_VALUE
            repeat(3) {
                val t0 = System.nanoTime()
                FlacDecoder(ChannelSource.open(f)).use { d -> while (d.decodeFrame() != null) { }; assertEquals(Md5Status.VERIFIED, d.md5Status) }
                best = minOf(best, System.nanoTime() - t0)
            }
            val factor = secs * 1e9 / best
            println("24/192 stereo -8: %.0fx realtime".format(factor))
            assertTrue(factor > 20, "only %.1fx realtime".format(factor))
        } finally { dir.deleteRecursively() }
    }
}
