package com.fidelis.playback

import com.fidelis.audio.api.FormatSpec
import com.fidelis.audio.api.MixerSelection
import com.fidelis.audio.api.OutputMode
import com.fidelis.audio.api.OutputPlan
import com.fidelis.audio.api.PcmEncoding
import com.fidelis.codec.flac.ByteArraySource
import com.fidelis.codec.flac.FlacWriter
import java.io.ByteArrayOutputStream
import java.util.Collections
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * A DJ session changes the queue while it plays: on every track change it appends the next segment and may
 * insert a short spoken intro. A user saw tracks change after only part of them with crossfade on; every song
 * must still play to its end.
 */
class DjQueueTest {
    private val rate = 44100
    private class Fixed : OutputNegotiator {
        override fun plan(source: FormatSpec) = OutputPlan(OutputMode.BIT_PERFECT, source, FormatSpec(source.sampleRate, PcmEncoding.PCM_16, source.channels, source.sourceBits), MixerSelection.None("t"), "test")
    }
    /** A track whose every sample is its own marker value, so the output shows which track each frame came from. */
    private fun track(marker: Int, frames: Int) = ByteArrayOutputStream().also { FlacWriter.write(it, IntArray(frames * 2) { marker }, rate, 2, 16) }.toByteArray()
    private fun item(id: String, marker: Int, frames: Int) = QueueItem(id, id) { ByteArraySource(track(marker, frames)) }

    private class Run(val frames: Map<Int, Int>, val errors: List<String>, val changes: List<String>)

    /** A spoken intro as Android's text-to-speech writes it: mono, 22.05 kHz, half a second. */
    private fun ttsIntro(id: String) = QueueItem(id, "DJ") { ByteArraySource(ByteArrayOutputStream().also { FlacWriter.write(it, IntArray(11025) { 7 }, 22050, 1, 16) }.toByteArray()) }

    private fun session(crossfadeMs: Int, intros: Boolean, duplicate: Boolean = false, tts: Boolean = false): Run {
        val sink = FakeSink(speed = 4.0)
        val errors = Collections.synchronizedList(mutableListOf<String>())
        val changes = Collections.synchronizedList(mutableListOf<String>())
        val states = Collections.synchronizedList(mutableListOf<PlayState>())
        val next = java.util.concurrent.atomic.AtomicInteger(5)
        lateinit var engine: PlaybackEngine
        engine = PlaybackEngine(sink, Fixed(), object : PlaybackListener {
            override fun onState(state: PlayState) { states += state }
            override fun onError(index: Int, item: QueueItem?, error: Throwable) { errors += "${item?.id}: $error" }
            override fun onTrackChanged(index: Int, item: QueueItem, plan: OutputPlan) {
                changes += item.id
                if (item.id.startsWith("intro")) return
                // As PlayerService does for a DJ session: extend the queue, then insert the next pick's intro.
                val n = next.getAndIncrement()
                if (n < 9) engine.append(listOf(item("song$n", 1000 + n, rate)) + if (duplicate) listOf(item("song${n - 1}", 1000 + n - 1, rate)) else emptyList())
                if (intros) engine.insertNext(listOf(if (tts) ttsIntro("intro$n") else item("intro$n", 7, rate / 20))) // shorter than the crossfade
            }
        }, crossfadeMs = { crossfadeMs }, positionIntervalMs = 20)
        engine.use { e ->
            e.setQueue((0 until 5).map { item("song$it", 1000 + it, rate) })
            val until = System.currentTimeMillis() + 60_000
            while (PlayState.ENDED !in states && System.currentTimeMillis() < until) Thread.sleep(10)
            assertTrue(PlayState.ENDED in states, "the session played to the end (changes: $changes)")
        }
        val counts = HashMap<Int, Int>()
        for ((k, chunk) in sink.played.withIndex()) {
          val bytes = chunk.toByteArray()
          val stereo = sink.opens.getOrNull(k)?.channels != 1
          val step = if (stereo) 4 else 2
          for (i in 0 until bytes.size / step) { // left (or only) sample of each frame
            val v = ((bytes[step * i].toInt() and 0xFF) or (bytes[step * i + 1].toInt() shl 8)).toShort().toInt()
            counts.merge(v, 1, Int::plus)
          }
        }
        return Run(counts, errors.toList(), changes.toList())
    }

    private fun assertEverySongWhole(r: Run, crossfadeFrames: Int) {
        println("dj queue: changes ${r.changes}; frames per marker ${r.frames.toSortedMap()}")
        assertTrue(r.errors.isEmpty(), "no track failed: ${r.errors}")
        for (n in 0 until 9) {
            val got = r.frames[1000 + n] ?: 0
            // Unmixed frames of a song: all of it except the fades at either end.
            assertTrue(got >= rate - 2 * crossfadeFrames, "song$n heard for $got of $rate frames (changes: ${r.changes})")
        }
    }

    @Test fun gapless_with_the_queue_extended_on_every_track_change() = assertEverySongWhole(session(0, intros = false), 0)
    @Test fun crossfade_with_the_queue_extended_on_every_track_change() = assertEverySongWhole(session(100, intros = false), rate / 10)
    @Test fun crossfade_with_short_intros_inserted_on_every_track_change() = assertEverySongWhole(session(100, intros = true), rate / 10)
    @Test fun a_segment_repeating_a_queued_track_does_not_cut_the_current_one() = assertEverySongWhole(session(100, intros = true, duplicate = true), rate / 10)
    @Test fun crossfade_with_spoken_intros_in_another_format() = assertEverySongWhole(session(100, intros = true, tts = true), rate / 10)
}
