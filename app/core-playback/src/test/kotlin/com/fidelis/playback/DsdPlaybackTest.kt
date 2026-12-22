package com.fidelis.playback

import com.fidelis.audio.api.FormatSpec
import com.fidelis.audio.api.MixerSelection
import com.fidelis.audio.api.OutputMode
import com.fidelis.audio.api.OutputPlan
import com.fidelis.audio.api.PcmEncoding
import com.fidelis.codec.dsd.DsdDecoder
import com.fidelis.codec.flac.ByteArraySource
import com.fidelis.codec.flac.Decoders
import java.io.ByteArrayOutputStream
import kotlin.math.PI
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** A minimal DSF (DSD64, stereo) from a 2nd-order sigma-delta modulator. */
private fun dsf(seconds: Double, freq: Double = 1000.0, amp: Double = 0.5): ByteArray {
    val rate = 2822400; val n = (rate * seconds).toInt() / 8 * 8; val bs = 4096; val ch = 2
    val data = Array(ch) { c ->
        val out = ByteArray(n / 8); var i1 = 0.0; var i2 = 0.0; var y = 1.0
        for (k in 0 until n) {
            val x = amp * sin(2 * PI * freq * k / rate + c); i1 += x - y; i2 += i1 - y; y = if (i2 >= 0) 1.0 else -1.0
            if (y > 0) out[k / 8] = (out[k / 8].toInt() or (1 shl (k % 8))).toByte()     // DSF: LSB first
        }
        out
    }
    val blocks = (n / 8 + bs - 1) / bs; val dataLen = blocks.toLong() * bs * ch
    val o = ByteArrayOutputStream()
    fun le(v: Long, k: Int) { for (i in 0 until k) o.write(((v shr (8 * i)) and 0xFF).toInt()) }
    o.write("DSD ".toByteArray()); le(28, 8); le(92 + dataLen, 8); le(0, 8)
    o.write("fmt ".toByteArray()); le(52, 8); le(1, 4); le(0, 4); le(2, 4); le(ch.toLong(), 4); le(rate.toLong(), 4); le(1, 4); le(n.toLong(), 8); le(bs.toLong(), 4); le(0, 4)
    o.write("data".toByteArray()); le(12 + dataLen, 8)
    for (b in 0 until blocks) for (c in 0 until ch) for (i in 0 until bs) { val k = b * bs + i; o.write(if (k < n / 8) data[c][k].toInt() and 0xFF else 0x96) }
    return o.toByteArray()
}

/** An output that takes some formats exactly (as direct USB would) and mixes the rest. */
private class FakeOutput(val exactRates: Set<Int>, val takesDop: Boolean, val dsp: Boolean = false) : OutputNegotiator {
    override fun plan(source: FormatSpec): OutputPlan {
        val mode = when {
            dsp -> OutputMode.DSP
            source.dop && !takesDop -> OutputMode.SHARED
            source.sampleRate in exactRates -> OutputMode.DIRECT_USB
            else -> OutputMode.SHARED
        }
        return OutputPlan(mode, source, source, MixerSelection.None("fake"), mode.name)
    }
}

class DsdPlaybackTest {
    private fun dec() = Decoders.open(ByteArraySource(dsf(0.05))) as DsdDecoder

    @Test fun dopOnlyWhenTheOutputCarriesItExactly() {
        val d = dec()
        val p = planDsd(d, FakeOutput(setOf(176400, 44100), takesDop = true))
        assertEquals(DsdDecoder.Mode.Dop, d.mode); assertTrue(p.trackFormat.dop); assertEquals(176400, p.trackFormat.sampleRate)
    }

    @Test fun theDdhifiGetsPcmAt441() {
        // No 176.4/88.2 kHz: no DoP; PCM at the highest exact rate, 44.1 kHz.
        val d = dec()
        val p = planDsd(d, FakeOutput(setOf(44100, 48000, 96000, 192000, 384000), takesDop = true))
        assertEquals(DsdDecoder.Mode.Pcm(44100), d.mode); assertFalse(p.trackFormat.dop)
        assertEquals(OutputMode.DIRECT_USB, p.mode)
    }

    @Test fun neverDopThroughAMixerOrDsp() {
        val shared = dec(); val p = planDsd(shared, FakeOutput(emptySet(), takesDop = false))
        assertEquals(DsdDecoder.Mode.Pcm(88200), shared.mode); assertFalse(p.trackFormat.dop)
        val viaDsp = dec(); planDsd(viaDsp, FakeOutput(setOf(176400), takesDop = true, dsp = true))
        assertEquals(DsdDecoder.Mode.Pcm(88200), viaDsp.mode)
    }

    @Test fun engineConvertsAndPlaysADsfTrack() {
        val file = dsf(0.5)
        val sink = FakeSink(speed = 50.0)
        val states = java.util.Collections.synchronizedList(mutableListOf<PlayState>())
        var described: String? = null
        val listener = object : PlaybackListener { override fun onState(state: PlayState) { states += state } }
        PlaybackEngine(sink, FakeOutput(setOf(44100), takesDop = false), listener).use { e ->
            e.setQueue(listOf(QueueItem("1", "dsd") { ByteArraySource(file) }))
            val until = System.currentTimeMillis() + 20_000
            while (PlayState.ENDED !in states && System.currentTimeMillis() < until) Thread.sleep(20)
            described = e.dspDescription
        }
        assertTrue(PlayState.ENDED in states, "played to the end: $states")
        assertEquals(FormatSpec(44100, PcmEncoding.PCM_24_PACKED, 2, 24), sink.opens.single())
        assertTrue(described!!.contains("DSD64 converted to 24-bit / 44.1 kHz"), described)
        // 0.5 s of DSD64 → 22050 frames of 24-bit stereo, with a 1 kHz tone at about −6 dBFS.
        val bytes = sink.played.single().toByteArray()
        assertEquals(22050 * 6, bytes.size)
        var peak = 0
        for (i in 6 * 5000 until bytes.size - 6 * 5000 step 6) { val v = (bytes[i].toInt() and 0xFF) or ((bytes[i + 1].toInt() and 0xFF) shl 8) or (bytes[i + 2].toInt() shl 16); peak = maxOf(peak, kotlin.math.abs(v)) }
        assertTrue(peak in 4_000_000..4_400_000, "peak $peak (≈ 0.5 × full scale)")
    }
}
