package com.fidelis.playback

import com.fidelis.audio.api.FormatSpec
import com.fidelis.audio.api.MixerSelection
import com.fidelis.audio.api.OutputMode
import com.fidelis.audio.api.OutputPlan
import com.fidelis.audio.api.PcmEncoding
import com.fidelis.audio.api.pipeline.PcmLayout
import com.fidelis.codec.flac.ByteArraySource
import com.fidelis.codec.flac.FlacWriter
import java.io.ByteArrayOutputStream
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Every channel arrives in its own slot: distinct signals per channel, 2 and 6 channels, packed and processed paths. */
class ChannelOrderTest {
    private class Fixed(val encoding: PcmEncoding, val mode: OutputMode) : OutputNegotiator {
        override fun plan(source: FormatSpec) = OutputPlan(mode, source, FormatSpec(source.sampleRate, encoding, source.channels, source.sourceBits), MixerSelection.None("t"), "test")
    }

    /** Channel c carries a level of (c+1)·step with a small ramp, so each slot is recognisable. */
    private fun level(c: Int) = (c + 1) * 400_000
    private fun flac(ch: Int): ByteArray {
        val frames = 44100 / 2
        val s = IntArray(frames * ch) { k -> level(k % ch) + (k / ch) % 11 }
        return ByteArrayOutputStream().also { FlacWriter.write(it, s, 44100, ch, 24) }.toByteArray()
    }

    private fun play(ch: Int, enc: PcmEncoding, mode: OutputMode, dsp: DspRendererFactory?): IntArray {
        val sink = FakeSink(speed = 200.0)
        val states = java.util.concurrent.CopyOnWriteArrayList<PlayState>()
        PlaybackEngine(sink, Fixed(enc, mode), object : PlaybackListener { override fun onState(state: PlayState) { states += state } }, dsp = dsp).use { e ->
            e.setQueue(listOf(QueueItem("t", "ch$ch") { ByteArraySource(flac(ch)) }))
            val until = System.currentTimeMillis() + 20_000
            while (PlayState.ENDED !in states && System.currentTimeMillis() < until) Thread.sleep(10)
            assertTrue(PlayState.ENDED in states)
        }
        val bytes = sink.played.single().toByteArray()
        val layout = PcmLayout.of(FormatSpec(44100, enc, ch, 24))
        val out = IntArray(bytes.size / layout.bytesPerFrame * ch)
        layout.unpack(bytes, 0, bytes.size / layout.bytesPerFrame, out)
        return out
    }

    private fun assertSlots(ch: Int, out: IntArray, tolerance: Int) {
        val frames = out.size / ch
        for (c in 0 until ch) {
            var sum = 0.0
            for (i in frames / 4 until frames * 3 / 4) sum += out[i * ch + c]
            val mean = sum / (frames / 2)
            assertTrue(abs(mean - level(c) - 5) <= tolerance + 0.5, "channel $c of $ch: mean $mean, expected about ${level(c)}")
        }
    }

    @Test fun packedPathKeepsEveryChannelInItsSlot() {
        for (ch in listOf(2, 6)) for (enc in listOf(PcmEncoding.PCM_24_PACKED, PcmEncoding.PCM_32)) {
            val out = play(ch, enc, OutputMode.BIT_PERFECT, null)
            assertSlots(ch, out, 0)
            // And exactly: frame k, channel c.
            for (k in 0 until 50) for (c in 0 until ch) assertEquals(level(c) + (k * ch + c) / ch % 11, out[k * ch + c], "$ch ch $enc frame $k channel $c")
        }
    }

    @Test fun processedPathKeepsEveryChannelInItsSlot() {
        for (ch in listOf(2, 6)) {
            val out = play(ch, PcmEncoding.PCM_24_PACKED, OutputMode.DSP, DspRenderer.factory {
                com.fidelis.dsp.DspSettings(enabled = true, preset = com.fidelis.dsp.EqPreset("flat", 0.0), headroomDb = 0.0) })
            assertSlots(ch, out, 2) // TPDF dither: ±1 LSB around the level
        }
    }
}
