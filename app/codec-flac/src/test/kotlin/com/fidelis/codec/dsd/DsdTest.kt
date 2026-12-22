package com.fidelis.codec.dsd

import com.fidelis.codec.flac.ByteArraySource
import com.fidelis.codec.flac.Decoders
import java.io.ByteArrayOutputStream
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Test fixtures: DSD from a 2nd-order sigma-delta modulator, wrapped as DSF or DFF. */
object DsdFixtures {
    /** [channels] × [seconds] of a [freq] Hz sine at [amp], DSD at [rate]; bytes per channel, oldest bit in the MSB. */
    fun modulate(rate: Int, seconds: Double, freq: Double, amp: Double, channels: Int = 2): Array<ByteArray> {
        val n = (rate * seconds).toInt() / 8 * 8
        return Array(channels) { c ->
            val out = ByteArray(n / 8)
            var i1 = 0.0; var i2 = 0.0; var y = 1.0
            for (k in 0 until n) {
                val x = amp * sin(2 * PI * freq * k / rate + c)
                i1 += x - y; i2 += i1 - y
                y = if (i2 >= 0) 1.0 else -1.0
                if (y > 0) out[k / 8] = (out[k / 8].toInt() or (0x80 ushr (k % 8))).toByte()
            }
            out
        }
    }

    private fun ByteArrayOutputStream.le(v: Long, n: Int) { for (i in 0 until n) write(((v shr (8 * i)) and 0xFF).toInt()) }
    private fun ByteArrayOutputStream.be(v: Long, n: Int) { for (i in n - 1 downTo 0) write(((v shr (8 * i)) and 0xFF).toInt()) }
    private fun ByteArrayOutputStream.id(s: String) = write(s.toByteArray(Charsets.ISO_8859_1))

    fun id3(vararg frames: Pair<String, String>): ByteArray {
        val body = ByteArrayOutputStream()
        for ((id, text) in frames) { val t = byteArrayOf(3) + text.toByteArray(); body.id(id); body.be(t.size.toLong(), 4); body.write(0); body.write(0); body.write(t) }
        val b = body.toByteArray()
        val o = ByteArrayOutputStream(); o.id("ID3"); o.write(3); o.write(0); o.write(0)
        val sz = b.size; o.write((sz shr 21) and 0x7F); o.write((sz shr 14) and 0x7F); o.write((sz shr 7) and 0x7F); o.write(sz and 0x7F)
        o.write(b); return o.toByteArray()
    }

    /** DSF: LSB-first bytes, 4096-byte blocks per channel, ID3 at the end. */
    fun dsf(rate: Int, data: Array<ByteArray>, tag: ByteArray? = null): ByteArray {
        val ch = data.size; val bytes = data[0].size; val bs = 4096
        val blocks = (bytes + bs - 1) / bs
        val dataLen = blocks.toLong() * bs * ch
        val o = ByteArrayOutputStream()
        val total = 28 + 52 + 12 + dataLen + (tag?.size ?: 0)
        o.id("DSD "); o.le(28, 8); o.le(total, 8); o.le(if (tag != null) 28 + 52 + 12 + dataLen else 0, 8)
        o.id("fmt "); o.le(52, 8); o.le(1, 4); o.le(0, 4); o.le(2, 4); o.le(ch.toLong(), 4); o.le(rate.toLong(), 4); o.le(1, 4)
        o.le(bytes * 8L, 8); o.le(bs.toLong(), 4); o.le(0, 4)
        o.id("data"); o.le(12 + dataLen, 8)
        for (b in 0 until blocks) for (c in 0 until ch) for (i in 0 until bs) {
            val k = b * bs + i
            o.write(if (k < bytes) DsdSource.REVERSE[data[c][k].toInt() and 0xFF].toInt() and 0xFF else 0x69)
        }
        tag?.let { o.write(it) }
        return o.toByteArray()
    }

    /** DFF: MSB-first, byte-interleaved, with a DIIN title. */
    fun dff(rate: Int, data: Array<ByteArray>, title: String? = null): ByteArray {
        val ch = data.size; val bytes = data[0].size
        val prop = ByteArrayOutputStream().apply {
            id("SND "); id("FS  "); be(4, 8); be(rate.toLong(), 4)
            id("CHNL"); be(2L + 4 * ch, 8); be(ch.toLong(), 2); repeat(ch) { id(if (it == 0) "SLFT" else "SRGT") }
            id("CMPR"); be(14, 8); id("DSD "); write(9); write("not compr".toByteArray())
        }.toByteArray()
        val diin = title?.let { t -> ByteArrayOutputStream().apply {
            val tb = t.toByteArray(); id("DITI"); be(4L + tb.size, 8); be(tb.size.toLong(), 4); write(tb); if ((4 + tb.size) % 2 == 1) write(0)
        }.toByteArray() }
        val body = ByteArrayOutputStream().apply {
            id("DSD ")
            id("FVER"); be(4, 8); be(0x01050000, 4)
            id("PROP"); be(prop.size.toLong(), 8); write(prop)
            diin?.let { id("DIIN"); be(it.size.toLong(), 8); write(it) }
            id("DSD "); be(bytes.toLong() * ch, 8)
            for (i in 0 until bytes) for (c in 0 until ch) write(data[c][i].toInt() and 0xFF)
        }.toByteArray()
        return ByteArrayOutputStream().apply { id("FRM8"); be(body.size.toLong(), 8); write(body) }.toByteArray()
    }
}

class DsdTest {
    private val rate = 2822400

    /** Amplitude of [freq] in [x] (rate [fs]) and the RMS of everything else. */
    private fun analyse(x: DoubleArray, fs: Int, freq: Double): Pair<Double, Double> {
        var s = 0.0; var c = 0.0
        for (i in x.indices) { s += x[i] * sin(2 * PI * freq * i / fs); c += x[i] * kotlin.math.cos(2 * PI * freq * i / fs) }
        s *= 2.0 / x.size; c *= 2.0 / x.size
        val amp = sqrt(s * s + c * c)
        var res = 0.0
        for (i in x.indices) { val r = x[i] - s * sin(2 * PI * freq * i / fs) - c * kotlin.math.cos(2 * PI * freq * i / fs); res += r * r }
        return amp to sqrt(res / x.size)
    }

    private fun decodePcm(file: ByteArray, outRate: Int, channel: Int = 0): DoubleArray {
        val d = Decoders.open(ByteArraySource(file)) as DsdDecoder
        d.configure(DsdDecoder.Mode.Pcm(outRate))
        val out = ArrayList<Double>()
        while (true) { val f = d.decodeFrame() ?: break; for (i in 0 until f.blockSize) out += f.samples[channel][i] / 8388608.0 }
        return out.toDoubleArray()
    }

    @Test fun pcmConversionKeepsTheToneAndRemovesTheNoise() {
        val data = DsdFixtures.modulate(rate, 0.5, 1000.0, 0.5)
        for (out in listOf(44100, 88200, 176400)) {
            val pcm = decodePcm(DsdFixtures.dsf(rate, data), out)
            val steady = pcm.copyOfRange(pcm.size / 4, pcm.size * 3 / 4)
            val (amp, res) = analyse(steady, out, 1000.0)
            assertEquals(0.5, amp, 0.01, "1 kHz at $out Hz")
            assertTrue(20 * log10(res / amp) < -60, "residual ${20 * log10(res / amp)} dB at $out Hz")
        }
    }

    @Test fun dsfAndDffDecodeIdentically() {
        val data = DsdFixtures.modulate(rate, 0.1, 440.0, 0.3)
        val a = decodePcm(DsdFixtures.dsf(rate, data), 88200)
        val b = decodePcm(DsdFixtures.dff(rate, data, "Song"), 88200)
        assertEquals(a.size, b.size)
        // Same DSD in, same PCM out (dither aside: within 2 LSB).
        for (i in a.indices) assertTrue(abs(a[i] - b[i]) * 8388608 <= 2.5, "sample $i")
        val d = Decoders.open(ByteArraySource(DsdFixtures.dff(rate, data, "Song")))
        assertEquals("Song", d.comments?.first("TITLE"))
    }

    @Test fun dopCarriesTheDsdBytesUntouched() {
        val data = DsdFixtures.modulate(rate, 0.05, 1000.0, 0.5)
        val d = Decoders.open(ByteArraySource(DsdFixtures.dsf(rate, data))) as DsdDecoder
        d.configure(DsdDecoder.Mode.Dop)
        assertEquals(176400, d.info.sampleRate); assertEquals(24, d.info.bitsPerSample)
        val f = d.decodeFrame()!!
        for (c in 0 until 2) for (i in 0 until 100) {
            val v = f.samples[c][i] and 0xFFFFFF
            assertEquals(if (i % 2 == 0) 0x05 else 0xFA, v ushr 16, "marker $i")
            assertEquals(data[c][2 * i].toInt() and 0xFF, (v ushr 8) and 0xFF)
            assertEquals(data[c][2 * i + 1].toInt() and 0xFF, v and 0xFF)
        }
        assertTrue(d.description.contains("DSD64") && d.description.contains("DoP"))
    }

    @Test fun tagsAndSniffing() {
        val tag = DsdFixtures.id3("TIT2" to "Title", "TPE1" to "Artist", "TALB" to "Album", "TRCK" to "3/12")
        val file = DsdFixtures.dsf(rate, DsdFixtures.modulate(rate, 0.01, 1000.0, 0.1), tag)
        assertEquals(Decoders.Kind.DSF, Decoders.sniff(ByteArraySource(file)))
        val d = Decoders.open(ByteArraySource(file)) as DsdDecoder
        assertEquals("Title", d.comments?.first("TITLE")); assertEquals("Artist", d.comments?.first("ARTIST"))
        assertEquals("3", d.comments?.first("TRACKNUMBER")); assertEquals("DSD64", d.dsdName)
        assertEquals(listOf(176400, 88200, 44100), d.pcmRates)
    }

    @Test fun seekLandsOnTheSameSamples() {
        val file = DsdFixtures.dsf(rate, DsdFixtures.modulate(rate, 0.3, 1000.0, 0.5))
        val whole = decodePcm(file, 44100)
        val d = Decoders.open(ByteArraySource(file)) as DsdDecoder
        d.configure(DsdDecoder.Mode.Pcm(44100))
        val target = 9000L
        val start = d.seek(target)
        assertTrue(start <= target && target - start <= 2048)
        val got = ArrayList<Double>()
        while (got.size < (target - start) + 500) { val f = d.decodeFrame() ?: break; for (i in 0 until f.blockSize) got += f.samples[0][i] / 8388608.0 }
        for (i in 0 until 500) assertTrue(abs(got[(target - start).toInt() + i] - whole[target.toInt() + i]) * 8388608 <= 2.5, "sample ${target + i}")
    }

    @Test fun decimationFilterResponse() {
        val h = Dsd2Pcm.lowpass(505, 21168.0 / 352800, 7.0)
        assertEquals(1.0, Dsd2Pcm.gainAt(h, 1000.0 / 352800), 0.001)
        assertTrue(20 * log10(Dsd2Pcm.gainAt(h, 23500.0 / 352800)) < -60, "stopband")
    }
}
