package com.fidelis.codec.dsd

import com.fidelis.codec.flac.ByteSource
import com.fidelis.codec.flac.Frame
import com.fidelis.codec.flac.Md5Status
import com.fidelis.codec.flac.Picture
import com.fidelis.codec.flac.StreamInfo
import com.fidelis.codec.flac.TrackDecoder
import com.fidelis.codec.flac.VorbisComments
import kotlin.math.roundToInt

/**
 * DSD (DSF or DFF) for the player, in one of two modes chosen by the engine:
 *  - [Mode.Dop]: DSD over PCM, 24-bit at dsdRate/16. Unaltered DSD, but it must reach a DoP
 *    DAC bit-exactly (never a mixer, DSP or software volume: that is loud noise).
 *  - [Mode.Pcm]: converted to 24-bit PCM at a multiple of 44.1 kHz (processed, not bit-perfect).
 * The default is PCM at 88.2 kHz.
 */
class DsdDecoder(private val src: ByteSource) : TrackDecoder {
    override val capabilities get() = com.fidelis.codec.flac.DecoderCapabilities(
        codec = dsd.kind, decoder = "Fidelis DSD (${if (mode == Mode.Dop) "DoP" else "DSD→PCM two-stage FIR"})", version = "1.0",
        seek = com.fidelis.codec.flac.SeekCapability.SAMPLE_EXACT, integrity = com.fidelis.codec.flac.IntegrityCapability.CONTAINER_ONLY,
        // DoP is a pure repacking; the PCM conversion uses seeded dither, identical on every run.
        deterministic = true,
        sampleFormat = if (mode == Mode.Dop) "DoP words (24-bit: marker + 16 DSD bits)" else "signed 24-bit PCM (converted)",
    )
    sealed interface Mode {
        data object Dop : Mode
        data class Pcm(val rate: Int) : Mode
    }

    val dsd = DsdSource(src)
    val dsdRate get() = dsd.dsdRate
    /** "DSD64", "DSD128", ... */
    val dsdName get() = "DSD${dsd.dsdRate / 44100}"
    val dopRate get() = dsd.dsdRate / 16
    /** PCM rates a conversion can produce, highest first. */
    val pcmRates: List<Int> get() = listOf(352800, 176400, 88200, 44100).filter { (dsd.dsdRate / 8) % it == 0 && it <= dsd.dsdRate / 16 }

    var mode: Mode = Mode.Pcm(88200); private set
    override lateinit var info: StreamInfo; private set
    override val comments: VorbisComments? = dsd.tags.takeIf { it.isNotEmpty() }?.let { VorbisComments("ID3", it) }
    override val pictures: List<Picture> get() = dsd.pictures
    override val md5Status get() = Md5Status.NOT_PRESENT

    private val block = 4096
    private val frame = Frame(dsd.channels, 0, 0, Array(dsd.channels) { IntArray(block) })
    private var bytes = Array(dsd.channels) { ByteArray(0) }
    private var conv: Array<Dsd2Pcm> = emptyArray()
    private val pcm = Array(dsd.channels) { DoubleArray(block) }
    private var pos = 0L          // bytes per channel
    private var sample = 0L       // output samples
    private var dopPhaseA = true
    private val crc = java.util.zip.CRC32C()
    private var seed = SEED

    init { configure(Mode.Pcm(pcmRates.firstOrNull { it == 88200 } ?: pcmRates.last())) }

    /** Selects the output mode; resets to the start. */
    fun configure(m: Mode) {
        mode = m
        val rate = when (m) { Mode.Dop -> dopRate; is Mode.Pcm -> m.rate }
        val bytesPerSample = when (m) { Mode.Dop -> 2; is Mode.Pcm -> dsd.dsdRate / 8 / m.rate }
        info = StreamInfo(block, block, 0, 0, rate, dsd.channels, 24, dsd.totalBits / 8 / bytesPerSample, ByteArray(16))
        bytes = Array(dsd.channels) { ByteArray(block * bytesPerSample) }
        conv = if (m is Mode.Pcm) Array(dsd.channels) { Dsd2Pcm(dsd.dsdRate, m.rate) } else emptyArray()
        pos = 0; sample = 0; dopPhaseA = true; seed = SEED
    }

    override val description: String get() = when (val m = mode) {
        Mode.Dop -> "$dsdName (${"%.4f".format(java.util.Locale.ROOT, dsd.dsdRate / 1e6)} MHz) sent unaltered as DoP (DSD over PCM, 24-bit / ${dopRate / 100 / 10.0} kHz)"
        is Mode.Pcm -> "$dsdName converted to 24-bit / ${m.rate / 100 / 10.0} kHz PCM (two-stage FIR, 64-bit float, TPDF dither): processed, not bit-perfect"
    }

    private fun dither(): Double {
        seed = seed xor (seed shl 13); seed = seed xor (seed ushr 7); seed = seed xor (seed shl 17)
        return ((seed ushr 11).toDouble() / (1L shl 53).toDouble()) - 0.5
    }

    override fun decodeFrame(): Frame? {
        val m = mode
        if (sample >= info.totalSamples) return null
        val want = minOf(block.toLong(), info.totalSamples - sample).toInt()
        val bps = when (m) { Mode.Dop -> 2; is Mode.Pcm -> conv[0].decimation2 }
        val got = dsd.read(pos, want * bps, bytes)
        if (got <= 0) return null
        pos += got
        val n = got / bps
        when (m) {
            Mode.Dop -> for (c in 0 until dsd.channels) {
                val s = frame.samples[c]; val b = bytes[c]
                var a = dopPhaseA
                for (i in 0 until n) {
                    val v = ((if (a) 0x05 else 0xFA) shl 16) or ((b[2 * i].toInt() and 0xFF) shl 8) or (b[2 * i + 1].toInt() and 0xFF)
                    s[i] = if (v and 0x800000 != 0) v - 0x1000000 else v
                    a = !a
                }
                if (c == dsd.channels - 1) dopPhaseA = a
            }
            is Mode.Pcm -> for (c in 0 until dsd.channels) {
                val k = conv[c].process(bytes[c], n * bps, pcm[c], 0)
                val s = frame.samples[c]
                for (i in 0 until k) s[i] = (pcm[c][i] * 8388608.0 + dither() + dither()).roundToInt().coerceIn(-8388608, 8388607)
            }
        }
        frame.sourceCrc = if (m == Mode.Dop) {
            crc.reset()
            for (i in 0 until n) for (c in 0 until dsd.channels) crc.update(bytes[c], 2 * i, 2)
            crc.value
        } else -1
        frame.channels = dsd.channels; frame.blockSize = n; frame.firstSample = sample
        sample += n
        return frame
    }

    /** Seeks to [target]; PCM mode starts 2048 samples earlier so the filters settle (the engine skips them). */
    override fun seek(target: Long): Long {
        val m = mode
        val start = when (m) { Mode.Dop -> target and 1L.inv(); is Mode.Pcm -> (target - 2048).coerceAtLeast(0) }
        val bps = when (m) { Mode.Dop -> 2; is Mode.Pcm -> conv[0].decimation2 }
        conv.forEach { it.reset() }
        pos = start * bps; sample = start; dopPhaseA = true
        seed = SEED xor (start * 0x9E3779B97F4A7C15uL.toLong()).let { if (it == 0L) SEED else it }
        return start
    }

    override fun close() = src.close()

    private companion object { const val SEED = 0x2545F4914F6CDD1DL }
}
