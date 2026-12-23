package com.fidelis.codec.pcm

import com.fidelis.codec.flac.ByteSource
import com.fidelis.codec.flac.DecoderCapabilities
import com.fidelis.codec.flac.Frame
import com.fidelis.codec.flac.IntegrityCapability
import com.fidelis.codec.flac.Md5Status
import com.fidelis.codec.flac.Picture
import com.fidelis.codec.flac.SeekCapability
import com.fidelis.codec.flac.StreamInfo
import com.fidelis.codec.flac.TrackDecoder
import com.fidelis.codec.flac.VorbisComments

/** A decoder whose files take part in canonical PCM identity and can report structural damage. */
interface PcmTrack {
    val pcmFormat: PcmFormat
    /** Frames the container declares (or implies by its data size). */
    val declaredFrames: Long
    /** Structural damage found while parsing (truncation, partial frames, count mismatch). Empty = intact. */
    val problems: List<String>
    /** Harmless irregularities that do not make the file damaged (reported only). */
    val warnings: List<String>
    /** As written in the file, for reports only; never part of the identity. */
    val sourceLayout: String
}

/** Where the samples are and how they are stored, as parsed from a WAV or AIFF container. */
class PcmLayoutSpec(
    val codec: String,
    val dataOffset: Long,
    /** Whole frames that are actually present and playable. */
    val playableFrames: Long,
    val declaredFrames: Long,
    val channels: Int,
    val sampleRate: Int,
    val containerBits: Int,
    val validBits: Int,
    val bigEndian: Boolean,
    /** WAV 8-bit containers are unsigned offset-binary. */
    val unsigned8: Boolean,
    val layout: IdentityLayout,
    val sourceLayout: String,
    val tags: Map<String, List<String>>,
    val pictures: List<Picture>,
    val problems: List<String>,
    val warnings: List<String>,
)

/**
 * Decodes uncompressed PCM from a parsed container: removes padding (left-justified, zero low bits),
 * handles byte order and WAV's unsigned 8-bit, and emits signed values at the valid precision.
 * Seeking is sample-exact. A nonzero padding bit throws [PcmFormatException] (the file is malformed).
 */
open class PcmContainerDecoder(private val src: ByteSource, val spec: PcmLayoutSpec) : TrackDecoder, PcmTrack {
    override val capabilities = DecoderCapabilities(
        codec = spec.codec, decoder = "Fidelis ${spec.codec} (pure Kotlin)", version = VERSION,
        seek = SeekCapability.SAMPLE_EXACT, integrity = IntegrityCapability.CONTAINER_ONLY,
        sampleFormat = "signed integer at the valid bit depth (container padding removed)",
        crossPlatformDeterministic = true,
    )
    override val pcmFormat = PcmFormat(spec.sampleRate, spec.channels, spec.validBits, spec.layout)
    override val declaredFrames get() = spec.declaredFrames
    override val problems get() = spec.problems
    override val warnings get() = spec.warnings
    override val sourceLayout get() = spec.sourceLayout
    override val info = StreamInfo(BLOCK, BLOCK, 0, 0, spec.sampleRate, spec.channels, spec.validBits, spec.playableFrames, ByteArray(16))
    override val comments: VorbisComments? = spec.tags.takeIf { it.isNotEmpty() }?.let { VorbisComments(spec.codec, it) }
    override val pictures: List<Picture> get() = spec.pictures
    override val md5Status get() = Md5Status.NOT_PRESENT

    private val bytesPerSample = spec.containerBits / 8
    private val blockAlign = bytesPerSample * spec.channels
    private val frame = Frame(spec.channels, 0, 0, Array(spec.channels) { IntArray(BLOCK) })
    private val raw = ByteArray(BLOCK * blockAlign)
    private var next = 0L

    override fun decodeFrame(): Frame? {
        if (next >= spec.playableFrames) return null
        val n = minOf(BLOCK.toLong(), spec.playableFrames - next).toInt()
        val want = n * blockAlign
        var got = 0
        val pos = spec.dataOffset + next * blockAlign
        while (got < want) {
            val r = src.read(pos + got, raw, got, want - got)
            if (r <= 0) throw java.io.IOException("short read at byte ${pos + got} (the file changed or became unreadable)")
            got += r
        }
        var p = 0
        val pad = spec.containerBits - spec.validBits
        for (i in 0 until n) for (c in 0 until spec.channels) {
            val v: Int = if (spec.unsigned8) {
                PcmNormalise.wavUnsigned8(raw[p].toInt() and 0xFF, spec.validBits)
            } else {
                var x = 0
                if (spec.bigEndian) for (k in 0 until bytesPerSample) x = (x shl 8) or (raw[p + k].toInt() and 0xFF)
                else for (k in bytesPerSample - 1 downTo 0) x = (x shl 8) or (raw[p + k].toInt() and 0xFF)
                val sh = 32 - spec.containerBits
                x = (x shl sh) shr sh                      // sign-extend from the container width
                if (pad == 0) x else PcmNormalise.signed(x, spec.containerBits, spec.validBits)
            }
            frame.samples[c][i] = v
            p += bytesPerSample
        }
        frame.channels = spec.channels; frame.blockSize = n; frame.firstSample = next
        next += n
        return frame
    }

    override fun seek(sample: Long): Long {
        next = sample.coerceIn(0, spec.playableFrames)
        return next
    }

    override fun close() = src.close()

    companion object {
        const val BLOCK = 4096
        const val VERSION = "1.0"
    }
}

/** Little helpers for chunk parsing with checked arithmetic. */
internal class ChunkReader(private val src: ByteSource) {
    val length = src.length
    fun bytes(pos: Long, n: Int): ByteArray {
        require(n >= 0)
        val b = ByteArray(n); var got = 0
        while (got < n) { val r = src.read(pos + got, b, got, n - got); if (r <= 0) break; got += r }
        return if (got == n) b else b.copyOf(got)
    }
    fun exact(pos: Long, n: Int, what: String): ByteArray {
        val b = bytes(pos, n)
        if (b.size != n) throw PcmFormatException("$what is cut off at the end of the file")
        return b
    }
}

internal fun ByteArray.le16(o: Int) = (this[o].toInt() and 0xFF) or ((this[o + 1].toInt() and 0xFF) shl 8)
internal fun ByteArray.le32(o: Int): Long = (le16(o).toLong()) or (le16(o + 2).toLong() shl 16)
internal fun ByteArray.le64(o: Int): Long = le32(o) or (le32(o + 4) shl 32)
internal fun ByteArray.be16(o: Int) = ((this[o].toInt() and 0xFF) shl 8) or (this[o + 1].toInt() and 0xFF)
internal fun ByteArray.be32(o: Int): Long = (be16(o).toLong() shl 16) or be16(o + 2).toLong()
internal fun ByteArray.id(o: Int) = String(this, o, 4, Charsets.ISO_8859_1)
