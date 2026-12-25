package com.fidelis.playback

import com.fidelis.audio.api.pipeline.PcmLayout
import com.fidelis.playback.pipeline.Crossfade
import kotlin.test.Test
import kotlin.test.assertEquals

/** C7: buffering never loses audio; an abandoned fade drops only the outgoing remainder. */
class CrossfadeTest {
    private val layout = PcmLayout.source(16, 2)
    private val fb = layout.bytesPerFrame

    private fun frames(n: Int, v: Short): ByteArray = ByteArray(n * fb).also { b -> for (i in 0 until n * 2) { b[i * 2] = (v.toInt() and 0xff).toByte(); b[i * 2 + 1] = (v.toInt() shr 8).toByte() } }

    @Test fun an_abandoned_fade_keeps_the_mixed_part_and_all_of_the_incoming_track() {
        val cf = Crossfade(layout, 100)
        var out = 0
        out += cf.process(frames(1000, 1000), 1000 * fb)           // A: 900 frames out, 100 held
        assertEquals(900 * fb, out)
        assertEquals(0, cf.trackEnded(nextSameFormat = true))      // the tail waits for B
        out += cf.process(frames(40, 2000), 40 * fb)                // B's first 40 frames mix into A's tail
        assertEquals(900 * fb, out, "mixing: nothing out yet")
        out += cf.abandon()                                         // B buffers: the fade is abandoned
        assertEquals(940 * fb, out, "the 40 mixed frames are kept")
        out += cf.process(frames(500, 2000), 500 * fb)              // B continues
        out += cf.trackEnded(nextSameFormat = false)                // B's held end at the queue's end
        // A alone 900, the 40 mixed frames (A's first 40 tail frames with B's first 40), then B's other 500:
        // A lost only its unmixed 60 frames; B lost nothing.
        assertEquals((900 + 40 + 500) * fb, out)
    }

    @Test fun outside_a_fade_buffering_drops_nothing() {
        val cf = Crossfade(layout, 100)
        var out = cf.process(frames(1000, 1000), 1000 * fb)
        out += cf.abandon()                                         // the track buffers mid-track
        out += cf.process(frames(300, 1000), 300 * fb)              // and resumes
        out += cf.trackEnded(nextSameFormat = false)
        assertEquals(1300 * fb, out, "every frame of the track")
    }
}
