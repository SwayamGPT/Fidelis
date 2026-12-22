package com.fidelis.codec.flac

import com.fidelis.codec.dsd.DsdDecoder

/**
 * A decoder the player can use: FLAC (bit-exact) or DSD (DoP or converted to PCM). Frames are
 * integer samples at [StreamInfo.bitsPerSample]; [seek] returns the sample actually reached
 * (at or before the target).
 */
interface TrackDecoder : AutoCloseable {
    val info: StreamInfo
    val comments: VorbisComments?
    val pictures: List<Picture>
    val md5Status: Md5Status
    fun decodeFrame(): Frame?
    fun seek(sample: Long): Long
    /** What the decoder does to the audio, for the signal path (null = decoded exactly). */
    val description: String? get() = null
}

/** Opens a supported file by its content (not its name). */
object Decoders {
    enum class Kind { FLAC, DSF, DFF, UNKNOWN }

    fun sniff(src: ByteSource): Kind {
        val b = ByteArray(4)
        if (src.read(0, b, 0, 4) < 4) return Kind.UNKNOWN
        return when (String(b, Charsets.ISO_8859_1)) {
            "fLaC" -> Kind.FLAC
            "DSD " -> Kind.DSF
            "FRM8" -> Kind.DFF
            else -> Kind.UNKNOWN
        }
    }

    /** FLAC, or DSD (DSF/DFF) in its default mode (PCM conversion at [DsdDecoder.DEFAULT_PCM_RATE]-ish). */
    fun open(src: ByteSource): TrackDecoder = when (sniff(src)) {
        Kind.FLAC -> FlacDecoder(src)
        Kind.DSF, Kind.DFF -> DsdDecoder(src)
        Kind.UNKNOWN -> { src.close(); throw FlacFormatException("not a FLAC, DSF or DFF file") }
    }

    val EXTENSIONS = setOf("flac", "dsf", "dff")
}
