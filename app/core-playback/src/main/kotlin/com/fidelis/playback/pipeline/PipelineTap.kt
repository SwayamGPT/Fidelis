package com.fidelis.playback.pipeline

import com.fidelis.audio.api.pipeline.OutputGrant
import com.fidelis.audio.api.pipeline.PcmLayout
import com.fidelis.audio.api.pipeline.Transformation
import com.fidelis.codec.flac.Frame
import java.util.zip.CRC32C

/** A running CRC32C over bytes passed on, and how many. */
data class TransportDigest(val crc: Long, val bytes: Long)

/**
 * What an output reports about itself for verification. Implemented by sinks; optional.
 * [submitted] is the digest of bytes the sink passed on (to the OS, driver or USB stack)
 * unchanged since open/flush, or null when it changed them (then it lists [transformations]).
 */
interface TransportTap {
    fun grant(): OutputGrant?
    fun submitted(): TransportDigest?
    fun transformations(): List<Transformation> = emptyList()
    /** Checks only the transport can make (e.g. USB transfer completion). */
    fun transportChecks(): List<com.fidelis.audio.api.pipeline.Check> = emptyList()
    fun transportStats(): Map<String, String> = emptyMap()
}

/** CRC32C accumulator for sinks: call [update] with the bytes passed on, [reset] on open/flush. */
class SubmittedDigest {
    private val crc = CRC32C()
    @Volatile private var snapshot = TransportDigest(0, 0)
    private var bytes = 0L
    @Synchronized fun reset() { crc.reset(); bytes = 0; snapshot = TransportDigest(crc.value, 0) }
    @Synchronized fun update(b: ByteArray, off: Int, len: Int) { if (len <= 0) return; crc.update(b, off, len); bytes += len; snapshot = TransportDigest(crc.value, bytes) }
    fun digest(): TransportDigest = snapshot
}

/**
 * Observes the engine's pipeline without changing it. Per segment (open/flush to now):
 *  - sample equivalence: the decoded samples and the samples recovered by reversing the
 *    formatter's packing hash the same (so lossless repacking passes and real changes fail);
 *  - the bytes the engine handed the sink, to compare with what the sink says it passed on.
 * Runs on the engine thread; scratch buffers are reused (no allocation per block once warm).
 */
class PipelineTap {
    private val decoded = CRC32C()
    private val formatted = CRC32C()
    private val handed = CRC32C()
    var decodedSamples = 0L; private set
    var formattedSamples = 0L; private set
    var handedBytes = 0L; private set
    /** Equivalence was measured for every block of this segment (no processing stage). */
    var measured = true; private set
    private var ints = IntArray(0)
    private var bytes = ByteArray(0)

    // DoP: payload equality with the source DSD bytes, and marker alternation, per rendered frame.
    private val dopCrc = CRC32C()
    private var dopBytes = ByteArray(0)
    var dopFramesChecked = 0L; private set
    var dopFramesUnchecked = 0L; private set
    var dopPayloadMismatches = 0L; private set
    var dopMarkerErrors = 0L; private set
    private var lastMarker = -1

    fun reset() {
        decoded.reset(); formatted.reset(); handed.reset(); decodedSamples = 0; formattedSamples = 0; handedBytes = 0; measured = true
        dopFramesChecked = 0; dopFramesUnchecked = 0; dopPayloadMismatches = 0; dopMarkerErrors = 0; lastMarker = -1
    }

    /**
     * DoP block check: [words] are the DoP words recovered from the formatter's output (unpacked),
     * [count] frames of [ch] channels. Markers must be 0x05/0xFA, equal across channels and
     * alternating frame to frame; the payload (earlier byte, later byte) must hash like the
     * decoder's source DSD bytes ([sourceCrc]), checked when the whole decoded frame was rendered.
     */
    private fun checkDop(words: IntArray, count: Int, ch: Int, sourceCrc: Long, whole: Boolean) {
        if (dopBytes.size < count * ch * 2) dopBytes = ByteArray(count * ch * 2)
        var p = 0
        for (i in 0 until count) {
            val m = (words[i * ch] shr 16) and 0xFF
            if ((m != 0x05 && m != 0xFA) || (lastMarker >= 0 && m == lastMarker)) dopMarkerErrors++
            for (c in 0 until ch) {
                val v = words[i * ch + c]
                if (((v shr 16) and 0xFF) != m) dopMarkerErrors++
                dopBytes[p++] = (v shr 8).toByte(); dopBytes[p++] = v.toByte()
            }
            lastMarker = m
        }
        if (!whole || sourceCrc < 0) { dopFramesUnchecked += count; return }
        dopCrc.reset(); dopCrc.update(dopBytes, 0, p)
        if (dopCrc.value != sourceCrc) dopPayloadMismatches++
        dopFramesChecked += count
    }

    private fun ensure(samples: Int) {
        if (ints.size < samples) ints = IntArray(samples)
        if (bytes.size < samples * 4) bytes = ByteArray(samples * 4)
    }

    private fun canonical(crc: CRC32C, n: Int) {
        var p = 0
        for (i in 0 until n) { val v = ints[i]; bytes[p] = v.toByte(); bytes[p + 1] = (v shr 8).toByte(); bytes[p + 2] = (v shr 16).toByte(); bytes[p + 3] = (v shr 24).toByte(); p += 4 }
        crc.update(bytes, 0, n * 4)
    }

    /**
     * A block was rendered. [layout] is the formatter's output layout when the formatter alone
     * produced it (lossless path), else null: equivalence is then not applicable to the segment.
     */
    fun onRendered(f: Frame, from: Int, count: Int, out: ByteArray, outLen: Int, layout: PcmLayout?) {
        if (layout == null) { measured = false; return }
        val ch = f.channels
        val n = count * ch
        ensure(n)
        var k = 0
        for (i in from until from + count) for (c in 0 until ch) ints[k++] = f.samples[c][i]
        canonical(decoded, n); decodedSamples += n
        val frames = outLen / layout.bytesPerFrame
        layout.unpack(out, 0, frames, ints)
        if (f.sourceCrc >= 0) checkDop(ints, frames, layout.channels, f.sourceCrc, from == 0 && count == f.blockSize && frames == count)
        canonical(formatted, frames * layout.channels); formattedSamples += frames * layout.channels
    }

    fun onHanded(b: ByteArray, off: Int, len: Int) { if (len > 0) { handed.update(b, off, len); handedBytes += len } }

    fun equivalent() = measured && decodedSamples == formattedSamples && decoded.value == formatted.value
    fun handedDigest() = TransportDigest(handed.value, handedBytes)
    fun decodedCrc() = decoded.value
    fun formattedCrc() = formatted.value

}
