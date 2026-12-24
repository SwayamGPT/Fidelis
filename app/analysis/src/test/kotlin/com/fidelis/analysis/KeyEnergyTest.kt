package com.fidelis.analysis

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Gate 7: key, energy, edges, resume and the streaming path. */
class KeyEnergyTest {
    private val analyzer = TrackAnalyzer()

    /** I–IV–V–I (or i–iv–V–i) in [tonic], each chord 2 s, with a melody of scale tones. */
    private fun progression(tonic: Int, minor: Boolean, cents: Double = 0.0, seconds: Double = 40.0): Synth {
        val s = Synth(seconds = seconds)
        val third = if (minor) 3 else 4
        val chords = listOf(listOf(0, third, 7), listOf(5, if (minor) 8 else 9, 12), listOf(7, 11, 14), listOf(0, third, 7))
        val scale = if (minor) listOf(0, 2, 3, 5, 7, 8, 11) else listOf(0, 2, 4, 5, 7, 9, 11)
        var t = 0.0; var i = 0
        while (t < seconds) {
            s.chord(t, 2.1, chords[i % 4].map { 48 + tonic + it }, 0.12, cents)
            for (n in 0 until 4) s.tone(t + n * 0.5, 0.45, Synth.hz(72 + tonic + scale[(i * 3 + n) % scale.size], cents), 0.08)
            t += 2.0; i++
        }
        return s
    }

    @Test fun keys_of_chord_progressions_are_found_including_detuned_ones() {
        for ((tonic, minor) in listOf(0 to false, 7 to false, 2 to false, 9 to true, 4 to true, 5 to false)) {
            for (cents in listOf(0.0, 30.0, -30.0)) {
                val f = analyzer.analyze(progression(tonic, minor, cents).input())
                val want = Key.NAMES[tonic] + if (minor) " minor" else " major"
                val got = f.key?.let { Key.NAMES[it] + if (f.minor == true) " minor" else " major" }
                assertEquals(want, got, "detuned ${cents} cents (tuning measured ${f.tuningCents}, confidence ${f.keyConfidence})")
                assertTrue(Math.abs(f.tuningCents!! - cents) < 12, "tuning ${f.tuningCents} for $cents")
            }
        }
    }

    @Test fun ambiguous_input_is_unknown() {
        val chromatic = Synth(seconds = 40.0).apply { var t = 0.0; var k = 0; while (t < 40) { tone(t, 0.3, Synth.hz(60 + k % 12), 0.1); t += 0.25; k++ } }
        assertNull(analyzer.analyze(chromatic.input()).key, "a chromatic scale has no key")
        val noise = Synth(seconds = 40.0).apply { noise(0.0, 40.0, 0.2) }
        assertNull(analyzer.analyze(noise.input()).key, "noise has no key")
        assertNull(analyzer.analyze(Synth(seconds = 40.0).input()).key, "silence has no key")
        for (bpm in listOf(90.0, 120.0, 174.0)) assertNull(analyzer.analyze(Synth.drums(bpm, 40.0).input()).key, "drums alone have no key ($bpm)")
    }

    @Test fun camelot_codes() {
        assertEquals("8B", Key.camelot(0, false)); assertEquals("9B", Key.camelot(7, false)); assertEquals("7B", Key.camelot(5, false))
        assertEquals("8A", Key.camelot(9, true)); assertEquals("9A", Key.camelot(4, true)); assertEquals("5A", Key.camelot(0, true))
    }

    @Test fun energy_orders_quiet_to_driving_and_variation_tells_a_drop_from_steady() {
        val pad = Synth(seconds = 120.0).apply { var t = 0.0; while (t < 120) { chord(t, 8.5, listOf(57, 60, 64), 0.05); t += 8.0 } }
        val groove = Synth.drums(100.0, 120.0).apply { var t = 0.0; while (t < 120) { chord(t, 2.0, listOf(45, 57, 60), 0.08); t += 2.0 } }
        val loud = Synth.drums(174.0, 120.0, hats = (0 until 16).map { it * 0.25 }).apply {
            var t = 0.0; while (t < 120) { chord(t, 0.5, listOf(33, 45), 0.35); t += 0.5 }; noise(0.0, 120.0, 0.05) }
        val e = listOf(pad, groove, loud).map { analyzer.analyze(it.input()) }
        assertTrue(e[0].energy!! < e[1].energy!! && e[1].energy!! < e[2].energy!!, "energy ${e.map { it.energy }}")
        // A quiet intro with a big drop at the end versus the same groove throughout.
        val drop = Synth(seconds = 120.0).apply { var t = 0.0; while (t < 90) { chord(t, 8.5, listOf(57, 60, 64), 0.04); t += 8.0 } }
        Synth.drums(174.0, 120.0, start = 90.0, hats = (0 until 16).map { it * 0.25 }, s = drop).apply { var t = 90.0; while (t < 120) { chord(t, 0.5, listOf(33, 45), 0.35); t += 0.5 } }
        val d = analyzer.analyze(drop.input())
        assertTrue(d.energyVariation!! > 3 * (e[1].energyVariation ?: 0.0) && d.energyVariation!! > 10, "variation ${d.energyVariation} vs steady ${e[1].energyVariation}")
        assertTrue(d.windows.first().energy!! < d.windows.last().energy!!)
        for (f in e + d) assertTrue(f.energyConfidence in 0.0..1.0)
    }

    @Test fun clipping_lowers_energy_confidence_but_loud_masters_are_not_penalised() {
        val clean = Synth.drums(120.0, 40.0)
        val clipped = Synth.drums(120.0, 40.0).apply { for (i in buf.indices) buf[i] *= 6.0 } // hard clipping at the integer conversion
        val a = analyzer.analyze(clean.input()); val b = analyzer.analyze(clipped.input())
        assertTrue(b.clipping > 0.0 && a.clipping == 0.0)
        assertTrue(b.energyConfidence < a.energyConfidence, "${b.energyConfidence} < ${a.energyConfidence}")
    }

    @Test fun edges_find_silence_activity_and_the_first_and_last_beats() {
        val s = Synth(seconds = 120.0)
        Synth.drums(120.0, 115.0, start = 4.0, s = s) // 4 s of silence, then whole 2 s bars: the last starts at 114 s, its last beat at 115.5 s
        val f = analyzer.analyze(s.input())
        val all = "lead ${f.leadSilenceMs} activity ${f.firstActivityMs} first beat ${f.firstBeatMs} last beat ${f.lastBeatMs} trail ${f.trailSilenceMs} bpm ${f.bpm} windows ${f.windows.map { "${it.index}:${it.bpm}/${it.firstBeatMs}/${it.lastBeatMs}/${it.lastSoundMs}" }}"
        listOf(f.leadSilenceMs, f.firstActivityMs, f.firstBeatMs, f.lastBeatMs, f.trailSilenceMs).forEach { assertTrue(it != null, all) }
        assertTrue(Math.abs(f.leadSilenceMs!! - 4000) <= 100, "lead ${f.leadSilenceMs}")
        assertTrue(f.firstActivityMs!! in 3000..4100, "activity ${f.firstActivityMs}")
        assertTrue(Math.abs(f.firstBeatMs!! - 4000) <= 120, "first beat ${f.firstBeatMs}")
        assertTrue(Math.abs(f.lastBeatMs!! - 115_500) <= 120, "last beat ${f.lastBeatMs}")
        assertTrue(f.trailSilenceMs!! in 3_800..4_600, "trail ${f.trailSilenceMs} (the last hit decays for ~0.3 s)")
    }

    @Test fun an_interrupted_track_resumes_at_its_next_window_without_rework() {
        val s = Synth.drums(120.0, 120.0)
        val saved = HashMap<Int, WindowResult>()
        var calls = 0
        runCatching { analyzer.analyze(s.input(), checkpoint = { saved[it.index] = WindowResult.fromJson(it.toJson()) }, cancelled = { calls++; saved.size >= 2 }) }
        assertEquals(setOf(0, 1), saved.keys, "two windows checkpointed before the interruption")
        var analysed = 0
        val f = analyzer.analyze(s.input(), done = saved, checkpoint = { analysed++ })
        assertEquals(1, analysed, "only the remaining window")
        val whole = analyzer.analyze(s.input())
        assertEquals(whole.bpm!!, f.bpm!!, 1e-9); assertEquals(whole.energy!!, f.energy!!, 1e-9)
    }

    @Test fun the_streaming_resampler_equals_the_whole_array() {
        val rnd = java.util.Random(1)
        for ((a, b) in listOf(44100 to 11025, 48000 to 22050, 8000 to 11025, 96000 to 11025)) {
            val x = DoubleArray(20_000) { rnd.nextGaussian() * 0.3 }
            val whole = Resampler.of(a, b).process(x)
            val st = Resampler.of(a, b).Stream()
            var i = 0; val sizes = intArrayOf(1, 7, 333, 4096, 64, 1000)
            var k = 0
            while (i < x.size) { val n = minOf(sizes[k++ % sizes.size], x.size - i); st.feed(x.copyOfRange(i, i + n)); i += n }
            val got = st.finish()
            assertEquals(whole.size, got.size, "$a→$b")
            for (j in whole.indices) assertEquals(whole[j], got[j], "$a→$b at $j")
        }
    }

    @Test fun a_44100_stereo_track_gives_the_same_tempo_and_key_as_its_11025_mono_version() {
        val mono = progression(7, false).also { Synth.drums(120.0, 40.0, s = it) }
        val rate = 44100
        // The same signal at 44.1 kHz stereo (linear interpolation is enough: the content is band-limited).
        val n = mono.buf.size * 4
        val st = IntArray(n * 2) { j -> val f = j / 2; val pos = f / 4.0; val i = pos.toInt(); val fr = pos - i
            val v = mono.buf[minOf(i, mono.buf.size - 1)] * (1 - fr) + mono.buf[minOf(i + 1, mono.buf.size - 1)] * fr
            (v * 32767).toInt().coerceIn(-32768, 32767) }
        val a = analyzer.analyze(ArrayPcmInput(st, rate, 2, 16)); val b = analyzer.analyze(mono.input())
        assertEquals(b.key, a.key); assertEquals(b.minor, a.minor)
        assertTrue(Math.abs(a.bpm!! - b.bpm!!) <= 0.5, "${a.bpm} vs ${b.bpm}")
    }
}
