package com.fidelis.playback.pipeline

import com.fidelis.audio.api.pipeline.PcmLayout
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.roundToLong
import kotlin.math.sin

/**
 * Optional crossfade between consecutive tracks of the same output format (equal-power, TPDF
 * dither). It holds back the last [frames] of what was rendered; at a track change the held
 * tail is mixed with the start of the next track. Off by default; when on, playback is reported
 * as processed ("crossfade"). A seek, flush or format change drops/flushes the hold.
 */
class Crossfade(private val layout: PcmLayout, val frames: Int) {
    private val nb = frames * layout.bytesPerFrame
    private var tail = ByteArray(nb)
    private var tailLen = 0
    private var mixWith: ByteArray? = null
    private var mixed = 0
    private var outBuf = ByteArray(0)
    private val a = IntArray(1024 * 8); private val b = IntArray(1024 * 8)
    private var rng = 0x2545F4914F6CDD1DL

    /** A seek or flush: everything held is discarded (it belongs to the old position). */
    fun reset() { tailLen = 0; mixWith = null; mixed = 0 }

    /**
     * C7: a track buffers during a crossfade, so the fade is abandoned. What is already mixed is kept (returned in
     * [result], to be written), the outgoing track's unmixed remainder is dropped, and the incoming track
     * continues with nothing of its own lost. Outside a fade nothing is dropped: the held-back end of the
     * playing track stays (it plays when the track resumes). Returns the bytes to write.
     */
    fun abandon(): Int {
        val prev = mixWith ?: return 0
        ensure(mixed)
        System.arraycopy(prev, 0, outBuf, 0, mixed)
        val k = mixed
        mixWith = null; mixed = 0
        return k
    }

    /** Passes a rendered chunk through; returns the bytes to write now (in [result], length returned). */
    fun process(chunk: ByteArray, len: Int): Int {
        var c = chunk; var cOff = 0; var cLen = len
        var outLen = 0
        ensure(len + nb * 2)
        // 1. Mix the start of this track into the previous track's held tail.
        mixWith?.let { prev ->
            val k = minOf(cLen, nb - mixed)
            mixInto(prev, mixed, c, cOff, k)
            mixed += k; cOff += k; cLen -= k
            if (mixed == nb) { System.arraycopy(prev, 0, outBuf, outLen, nb); outLen += nb; mixWith = null; mixed = 0 }
        }
        if (mixWith != null) return outLen
        // 2. Hold back the newest [frames]: emit (tail + chunk) minus its last nb bytes.
        val total = tailLen + cLen
        val emit = (total - nb).coerceAtLeast(0)
        val fromTail = minOf(emit, tailLen)
        System.arraycopy(tail, 0, outBuf, outLen, fromTail); outLen += fromTail
        val fromChunk = emit - fromTail
        System.arraycopy(c, cOff, outBuf, outLen, fromChunk); outLen += fromChunk
        // New tail = rest of old tail + rest of chunk.
        val keepTail = tailLen - fromTail
        val newTail = ByteArray(nb)
        System.arraycopy(tail, fromTail, newTail, 0, keepTail)
        System.arraycopy(c, cOff + fromChunk, newTail, keepTail, cLen - fromChunk)
        tail = newTail; tailLen = keepTail + cLen - fromChunk
        return outLen
    }

    /** The track ended: with [nextSameFormat] the tail waits to be mixed, else it is released (returned). */
    fun trackEnded(nextSameFormat: Boolean): Int {
        ensure(nb)
        if (nextSameFormat && tailLen == nb) { mixWith = tail.copyOf(); mixed = 0; tailLen = 0; return 0 }
        System.arraycopy(tail, 0, outBuf, 0, tailLen)
        val n = tailLen; tailLen = 0
        return n
    }

    fun result(): ByteArray = outBuf

    private fun ensure(n: Int) { if (outBuf.size < n) outBuf = ByteArray(n) }

    private fun uniform(): Double { rng = rng xor (rng shl 13); rng = rng xor (rng ushr 7); rng = rng xor (rng shl 17); return (rng ushr 11) * (1.0 / (1L shl 53)) - 0.5 }

    private fun mixInto(prev: ByteArray, at: Int, next: ByteArray, off: Int, len: Int) {
        val fb = layout.bytesPerFrame
        val ch = layout.channels
        var done = 0
        while (done < len) {
            val framesNow = minOf((len - done) / fb, a.size / ch)
            if (framesNow == 0) break
            layout.unpack(prev, at + done, framesNow, a)
            layout.unpack(next, off + done, framesNow, b)
            val max = (1L shl (layout.validBits - 1)) - 1; val min = -(1L shl (layout.validBits - 1))
            for (i in 0 until framesNow) {
                val t = ((at + done) / fb + i).toDouble() / frames
                val gOut = cos(t * PI / 2); val gIn = sin(t * PI / 2)
                for (c in 0 until ch) {
                    val k = i * ch + c
                    a[k] = (a[k] * gOut + b[k] * gIn + uniform() + uniform()).roundToLong().coerceIn(min, max).toInt()
                }
            }
            layout.pack(a, framesNow, prev, at + done)
            done += framesNow * fb
        }
    }
}

/**
 * Diagnoses underruns before acting: decode slower than real time, DSP slower than real time,
 * the decoder starved by its source, or scheduling (everything fast, the output still ran dry).
 * Strategies are bounded and applied once each: more decode-ahead, a lower DSP quality only if
 * the user allowed it, and a priority raise only when scheduling is the attributed cause.
 */
class Watchdog {
    enum class Cause(val label: String) { NONE("no underrun"), DECODE("decode slower than real time"), DSP("processing slower than real time"),
        SOURCE("the decoder waited on its source (I/O)"), SCHEDULING("decode and processing are fast, yet the output ran dry (scheduling)") }

    var cause = Cause.NONE; private set
    val actions = mutableListOf<String>()
    var starvations = 0L; private set
    private var prefetchRaised = false
    private var priorityRaised = false
    private var qualityLowered = false

    /**
     * One evaluation. [starved] = the output ran low while playing since the last call.
     * Returns the actions to take now (each at most once per session).
     */
    fun evaluate(starved: Boolean, decodeRt: Double, dspRt: Double, emptyPolls: Long, adaptiveAllowed: Boolean): List<String> {
        if (!starved) return emptyList()
        starvations++
        cause = when {
            decodeRt > 0.8 -> Cause.DECODE
            dspRt > 0.8 -> Cause.DSP
            emptyPolls > 10 -> Cause.SOURCE
            else -> Cause.SCHEDULING
        }
        val now = mutableListOf<String>()
        if ((cause == Cause.SOURCE || cause == Cause.DECODE) && !prefetchRaised) { prefetchRaised = true; now += "prefetch" }
        if (cause == Cause.DSP && adaptiveAllowed && !qualityLowered) { qualityLowered = true; now += "lower-quality" }
        if (cause == Cause.SCHEDULING && !priorityRaised) { priorityRaised = true; now += "raise-priority" }
        actions += now
        return now
    }
}
