package com.fidelis.spike

import org.junit.Assume.assumeTrue
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class SpikeTest {
    private fun hasFlac() = runCatching { ProcessBuilder("flac", "--version").start().waitFor() == 0 }.getOrDefault(false)

    /** Writes a raw PCM file, encodes it with the reference encoder, decodes with jFLAC, compares bit-for-bit. */
    private fun roundTrip(bits: Int, rate: Int) {
        assumeTrue("flac CLI not installed", hasFlac())
        val dir = createTempDirectoryFile()
        val fmt = PcmFormat(rate, bits, bits, 2)
        val frames = rate / 2 + 1234 // not a multiple of the FLAC block size
        val raw = ByteArray(frames * fmt.bytesPerFrame)
        // Full-scale pseudo-random content: exercises every bit, unlike a quiet tone.
        var x = 0x2545F4914F6CDD1DL
        for (i in raw.indices) { x = x xor (x shl 13); x = x xor (x ushr 7); x = x xor (x shl 17); raw[i] = x.toByte() }
        val rawFile = File(dir, "in.raw").apply { writeBytes(raw) }
        val flacFile = File(dir, "in.flac")
        val p = ProcessBuilder("flac", "-s", "-f", "--force-raw-format", "--endian=little", "--sign=signed",
            "--channels=2", "--bps=$bits", "--sample-rate=$rate", "-o", flacFile.path, rawFile.path)
            .redirectErrorStream(true).start()
        assertEquals(0, p.waitFor(), p.inputStream.readBytes().decodeToString())
        FlacSource(flacFile).use { src ->
            assertEquals(fmt, src.format)
            val out = java.io.ByteArrayOutputStream()
            val buf = ByteArray(4096 * fmt.bytesPerFrame)
            while (true) { val n = src.read(buf, 4096); if (n == 0) break; out.write(buf, 0, n * fmt.bytesPerFrame) }
            assertContentEquals(raw, out.toByteArray(), "jFLAC output is not bit-identical to the source PCM")
        }
        dir.deleteRecursively()
    }

    private fun createTempDirectoryFile(): File = kotlin.io.path.createTempDirectory("fidelis").toFile()

    @Test fun flac16BitIdentical() = roundTrip(16, 44_100)
    @Test fun flac24BitIdentical() = roundTrip(24, 96_000)

    @Test fun toneIsLeftJustifiedAndQuiet() {
        val fmt = PcmFormat(48_000, 32, 24, 2)
        val src = ToneSource(fmt, totalFrames = 480)
        val buf = ByteArray(1000 * fmt.bytesPerFrame)
        assertEquals(480, src.read(buf, 1000))
        assertEquals(0, src.read(buf, 1000))
        val bb = ByteBuffer.wrap(buf).order(ByteOrder.LITTLE_ENDIAN)
        var peak = 0
        for (i in 0 until 480 * 2) {
            val s = bb.getInt(i * 4)
            assertEquals(0, s and 0xFF, "24 valid bits must be left-justified in the 32-bit container")
            peak = maxOf(peak, kotlin.math.abs(s))
        }
        val dbfs = 20 * kotlin.math.log10(peak / Int.MAX_VALUE.toDouble())
        assertTrue(dbfs in -30.5..-29.5, "tone peak $dbfs dBFS")
    }

    // ---- Native engine through JNA, null backend (FIDELIS_AUDIO_BACKEND=null set by Gradle) ----

    @Test fun abiAndDeviceList() {
        assertEquals(FidelisAudioLib.ABI_VERSION, FidelisAudioLib.INSTANCE.fa_abi_version())
        assertTrue(AudioEngine.listDevicesJson().trim().startsWith("["))
    }

    @Test fun ratesPass() {
        val r = Phase0Tests("null").rates(secondsEach = 0.5)
        assertEquals(Verdict.PASS, r.verdict, r.evidence.joinToString("\n"))
    }

    @Test fun starvationDetectedAndStalePcmDropped() {
        val r = Phase0Tests("null").starvation()
        assertEquals(Verdict.PASS, r.verdict, r.evidence.joinToString("\n"))
    }

    @Test fun deviceLossInvalidates() {
        val r = Phase0Tests("null").deviceLoss(waitSeconds = 5)
        assertEquals(Verdict.PASS, r.verdict, r.evidence.joinToString("\n"))
    }

    @Test fun shortSoakWithSeeksAndSwitches() {
        val r = Phase0Tests("null").soak(minutes = 0.25, seekEverySec = 2, switchEverySec = 6)
        assertEquals(Verdict.PASS, r.verdict, r.evidence.joinToString("\n"))
    }

    @Test fun reportIsJson() {
        val j = reportJson("null", listOf(TestOutcome("B9", "x \"q\"", Verdict.PASS, listOf("a\nb"))))
        assertTrue(j.contains("\"schema\": \"fidelis/phase0-windows/1\""))
        assertTrue(j.contains("x \\\"q\\\"") && j.contains("a\\nb"))
    }
}
