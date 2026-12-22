package com.fidelis.codec.flac

import com.fidelis.codec.dsd.DsdDecoder

/**
 * A decoder the player can use: FLAC (bit-exact) or DSD (DoP or converted to PCM). Frames are
 * integer samples at [StreamInfo.bitsPerSample]; [seek] returns the sample actually reached
 * (at or before the target).
 */
enum class SeekCapability { SAMPLE_EXACT, APPROXIMATE, NONE }
enum class IntegrityCapability(val label: String) {
    MD5_AND_FRAME_CRC("frame CRCs on every frame, MD5 of the whole stream"),
    FRAME_CRC("frame CRCs"),
    CONTAINER_ONLY("container structure and length only (no checksum)"),
    NONE("none"),
}

/**
 * What a decoder guarantees. [deterministic] means identical PCM across repeated decodes on
 * this build and platform (the minimum contract); [crossPlatformDeterministic] is claimed only
 * once golden SHA-256 tests pass on every platform in CI.
 */
data class DecoderCapabilities(
    val codec: String,
    val decoder: String,
    val version: String,
    val seek: SeekCapability,
    val integrity: IntegrityCapability,
    val delayFrames: Int = 0,
    val paddingFrames: Int = 0,
    val deterministic: Boolean = true,
    val crossPlatformDeterministic: Boolean = false,
    /** What the decoder emits, e.g. "s24 integer" or "DoP words". */
    val sampleFormat: String,
)

interface TrackDecoder : AutoCloseable {
    val capabilities: DecoderCapabilities
    val info: StreamInfo
    val comments: VorbisComments?
    val pictures: List<Picture>
    val md5Status: Md5Status
    fun decodeFrame(): Frame?
    fun seek(sample: Long): Long
    /** What the decoder does to the audio, for the signal path (null = decoded exactly). */
    val description: String? get() = null
}

/**
 * A codec the player can open. New codecs plug in here without changing the engine; slots
 * that are declared but not implemented say so instead of failing obscurely.
 */
interface CodecProvider {
    val codec: String
    val implemented: Boolean get() = true
    /** True when the first bytes identify this codec. */
    fun sniff(head: ByteArray): Boolean
    fun open(src: ByteSource): TrackDecoder
}

object Codecs {
    private fun magic(head: ByteArray, m: String, at: Int = 0) =
        head.size >= at + m.length && String(head, at, m.length, Charsets.ISO_8859_1) == m

    val FLAC = object : CodecProvider {
        override val codec = "FLAC"
        override fun sniff(head: ByteArray) = magic(head, "fLaC")
        override fun open(src: ByteSource): TrackDecoder = FlacDecoder(src)
    }
    val DSD = object : CodecProvider {
        override val codec = "DSD"
        override fun sniff(head: ByteArray) = magic(head, "DSD ") || magic(head, "FRM8")
        override fun open(src: ByteSource): TrackDecoder = DsdDecoder(src)
    }
    private fun slot(name: String, test: (ByteArray) -> Boolean) = object : CodecProvider {
        override val codec = name
        override val implemented = false
        override fun sniff(head: ByteArray) = test(head)
        override fun open(src: ByteSource): TrackDecoder { src.close(); throw FlacFormatException("$name is recognised but not supported yet") }
    }
    /** RIFF/RF64/BW64 WAVE (decoder arrives in step 2). */
    val WAV: CodecProvider = slot("WAV") { (magic(it, "RIFF") || magic(it, "RF64") || magic(it, "BW64")) && magic(it, "WAVE", 8) }
    val AIFF: CodecProvider = slot("AIFF") { magic(it, "FORM") && (magic(it, "AIFF", 8) || magic(it, "AIFC", 8)) }

    /** Declared for the future; recognised so the library can say why a file is skipped. */
    val SLOTS = listOf(
        WAV,
        AIFF,
        slot("ALAC/AAC (MP4)") { magic(it, "ftyp", 4) },
        slot("Ogg (Vorbis/Opus)") { magic(it, "OggS") },
        slot("MP3") { magic(it, "ID3") || (it.size >= 2 && it[0] == 0xFF.toByte() && (it[1].toInt() and 0xE0) == 0xE0) },
    )
    val ALL: List<CodecProvider> = listOf(FLAC, DSD) + SLOTS

    fun head(src: ByteSource, n: Int = 12): ByteArray {
        val b = ByteArray(n); var got = 0
        while (got < n) { val r = src.read(got.toLong(), b, got, n - got); if (r <= 0) break; got += r }
        return b.copyOf(got)
    }

    fun find(src: ByteSource): CodecProvider? { val h = head(src); return ALL.firstOrNull { it.sniff(h) } }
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
    fun open(src: ByteSource): TrackDecoder {
        val p = Codecs.find(src) ?: run { src.close(); throw FlacFormatException("not a FLAC, DSF or DFF file") }
        return p.open(src)
    }

    /** Extensions of formats that can be played, from [AudioFormats]. */
    val EXTENSIONS: Set<String> get() = AudioFormats.playableExtensions
}
