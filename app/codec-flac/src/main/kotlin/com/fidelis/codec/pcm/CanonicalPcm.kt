package com.fidelis.codec.pcm

import java.security.MessageDigest

/**
 * Canonical PCM v1: the container-independent identity of decoded audio (see docs/canonical-pcm.md).
 * Equal samples, rate, precision and normalised channel layout give the same [PcmIdentity.sha256]
 * whether the file is FLAC, WAV or AIFF. Equivalent layouts are normalised to identical header bytes,
 * so identity is plain byte equality: there is no separate "compatible layout" rule.
 */
object CanonicalPcm {
    const val VERSION = 1
    const val MAX_CHANNELS = 32
    const val BASE_HEADER_BYTES = 32
    const val DIGEST_EXTENSION_BYTES = 32
    private val MAGIC = byteArrayOf('F'.code.toByte(), 'P'.code.toByte(), 'C'.code.toByte(), 'M'.code.toByte())

    /** The header for [format] and [frames]: 32 bytes for layout kinds 0-2, 64 for kind 3. */
    fun header(format: PcmFormat, frames: Long): ByteArray {
        require(frames >= 0) { "frame count must not be negative" }
        val l = format.layout
        val out = ByteArray(BASE_HEADER_BYTES + if (l.kind == LayoutKind.DESCRIPTIONS) DIGEST_EXTENSION_BYTES else 0)
        var p = 0
        fun u8(v: Int) { out[p++] = v.toByte() }
        fun u16(v: Int) { u8(v and 0xFF); u8((v ushr 8) and 0xFF) }
        fun u32(v: Long) { for (i in 0 until 4) u8(((v ushr (8 * i)) and 0xFF).toInt()) }
        fun u64(v: Long) { for (i in 0 until 8) u8(((v ushr (8 * i)) and 0xFF).toInt()) }
        MAGIC.forEach { u8(it.toInt()) }
        u16(VERSION)
        u16(format.channels)
        u32(format.sampleRate.toLong())
        u16(format.validBits)
        u8(l.kind.code)
        u8(0)
        u32(l.value)
        u32(0)
        u64(frames)
        if (l.kind == LayoutKind.DESCRIPTIONS) l.descriptionDigest!!.copyInto(out, p)
        return out
    }

    /** Parses and validates a header; the length must match its layout kind exactly. */
    fun parseHeader(h: ByteArray): Pair<PcmFormat, Long> {
        require(h.size >= BASE_HEADER_BYTES) { "header too short" }
        require(h.copyOfRange(0, 4).contentEquals(MAGIC)) { "bad magic" }
        fun u16(o: Int) = (h[o].toInt() and 0xFF) or ((h[o + 1].toInt() and 0xFF) shl 8)
        fun u32(o: Int): Long { var v = 0L; for (i in 3 downTo 0) v = (v shl 8) or (h[o + i].toLong() and 0xFF); return v }
        fun u64(o: Int): Long { var v = 0L; for (i in 7 downTo 0) v = (v shl 8) or (h[o + i].toLong() and 0xFF); return v }
        require(u16(4) == VERSION) { "unsupported version ${u16(4)}" }
        val kind = LayoutKind.of(h[14].toInt() and 0xFF)
        require(h[15].toInt() == 0 && u32(20) == 0L) { "reserved bytes must be zero" }
        val expected = BASE_HEADER_BYTES + if (kind == LayoutKind.DESCRIPTIONS) DIGEST_EXTENSION_BYTES else 0
        require(h.size == expected) { "header length ${h.size} does not match layout kind ${kind.code} (expected $expected)" }
        val layout = when (kind) {
            LayoutKind.DESCRIPTIONS -> IdentityLayout.descriptions(h.copyOfRange(BASE_HEADER_BYTES, expected))
            else -> IdentityLayout(kind, u32(16))
        }
        require(layout.value == u32(16)) { "layout value does not match the digest" }
        val fmt = PcmFormat(sampleRate = u32(8).toInt(), channels = u16(6), validBits = u16(12), layout = layout)
        return fmt to u64(24)
    }

    fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }
    fun unhex(s: String): ByteArray {
        require(s.length % 2 == 0 && s.all { it in '0'..'9' || it in 'a'..'f' }) { "not lowercase hex" }
        return ByteArray(s.length / 2) { s.substring(2 * it, 2 * it + 2).toInt(16).toByte() }
    }

    /**
     * Writes signed value [v] at [validBits] precision: sign-extended to whole bytes, little-endian,
     * two's complement, `ceil(validBits/8)` bytes. Returns the new offset.
     */
    fun putSample(v: Int, validBits: Int, out: ByteArray, off: Int): Int {
        val n = (validBits + 7) / 8
        for (i in 0 until n) out[off + i] = (v shr (8 * i)).toByte()   // shr keeps the sign: sign-extension into padding bytes
        return off + n
    }
}

enum class LayoutKind(val code: Int) {
    UNSPECIFIED(0), KNOWN(1), DESCRIBED_UNMAPPED(2), DESCRIPTIONS(3);
    companion object { fun of(code: Int) = entries.firstOrNull { it.code == code } ?: throw IllegalArgumentException("unknown layout kind $code") }
}

/**
 * The normalised identity layout. [value] is a u32: the WAVE speaker mask (KNOWN), the CoreAudio
 * layout tag (DESCRIBED_UNMAPPED), the first 4 digest bytes (DESCRIPTIONS) or 0 (UNSPECIFIED).
 */
class IdentityLayout(val kind: LayoutKind, val value: Long, val descriptionDigest: ByteArray? = null) {
    init {
        require(value in 0..0xFFFFFFFFL) { "layout value must fit in u32" }
        require((kind == LayoutKind.DESCRIPTIONS) == (descriptionDigest != null)) { "a digest is required exactly for kind 3" }
        if (kind == LayoutKind.UNSPECIFIED) require(value == 0L) { "unspecified layout has value 0" }
        descriptionDigest?.let { require(it.size == 32) { "description digest is 32 bytes" } }
    }

    override fun equals(other: Any?) = other is IdentityLayout && kind == other.kind && value == other.value &&
        (descriptionDigest?.contentEquals(other.descriptionDigest) ?: (other.descriptionDigest == null))
    override fun hashCode() = 31 * (31 * kind.hashCode() + value.hashCode()) + (descriptionDigest?.contentHashCode() ?: 0)
    override fun toString() = "IdentityLayout(${kind.code}:${text()})"

    internal fun text() = if (kind == LayoutKind.DESCRIPTIONS) CanonicalPcm.hex(descriptionDigest!!) else "%08x".format(value)

    companion object {
        const val FL = 0x1L; const val FR = 0x2L; const val FC = 0x4L; const val LFE = 0x8L
        const val BL = 0x10L; const val BR = 0x20L; const val FLC = 0x40L; const val FRC = 0x80L
        const val BC = 0x100L; const val SL = 0x200L; const val SR = 0x400L
        /** Speaker bits 0-17 are the only defined ones. */
        const val DEFINED_BITS = 0x3FFFFL

        val UNSPECIFIED = IdentityLayout(LayoutKind.UNSPECIFIED, 0)
        fun mask(m: Long) = IdentityLayout(LayoutKind.KNOWN, m)
        fun tag(t: Long) = IdentityLayout(LayoutKind.DESCRIBED_UNMAPPED, t)
        fun descriptions(digest: ByteArray): IdentityLayout {
            require(digest.size == 32)
            val v = (0 until 4).fold(0L) { acc, i -> (acc shl 8) or (digest[i].toLong() and 0xFF) }
            return IdentityLayout(LayoutKind.DESCRIPTIONS, v, digest.copyOf())
        }
        /** Conventional layouts for containers without layout information: 1 ch = FC, 2 ch = FL|FR, more = unspecified. */
        fun conventional(channels: Int) = when (channels) { 1 -> mask(FC); 2 -> mask(FL or FR); else -> UNSPECIFIED }

        /** The one channel-mask rule for every container: nonzero masks use only bits 0-17 and have one bit per channel. */
        fun checkMask(m: Long, channels: Int) {
            if (m == 0L) return
            if (m and DEFINED_BITS.inv() != 0L) throw PcmFormatException("channel mask 0x%x uses undefined speaker bits".format(m))
            if (java.lang.Long.bitCount(m) != channels) throw PcmFormatException("channel mask 0x%x has ${java.lang.Long.bitCount(m)} speakers for $channels channels".format(m))
        }
    }
}

/** The identity-relevant format. Its text form is derived from the header, which stays authoritative. */
data class PcmFormat(val sampleRate: Int, val channels: Int, val validBits: Int, val layout: IdentityLayout) {
    init {
        if (channels !in 1..CanonicalPcm.MAX_CHANNELS) throw PcmFormatException("$channels channels (1..${CanonicalPcm.MAX_CHANNELS} supported)")
        if (validBits !in 1..32) throw PcmFormatException("$validBits valid bits (1..32 supported)")
        if (sampleRate <= 0) throw PcmFormatException("sample rate $sampleRate")
        if (layout.kind == LayoutKind.KNOWN && layout.value != 0L) IdentityLayout.checkMask(layout.value, channels)
    }

    /** `v1;rate=<u32>;ch=<u16>;bits=<u16>;layout=<kind>:<8 hex | 64 hex for kind 3>` */
    fun text() = "v1;rate=$sampleRate;ch=$channels;bits=$validBits;layout=${layout.kind.code}:${layout.text()}"

    companion object {
        private val RE = Regex("""v1;rate=(0|[1-9][0-9]*);ch=(0|[1-9][0-9]*);bits=(0|[1-9][0-9]*);layout=([0-3]):([0-9a-f]+)""")
        fun parse(s: String): PcmFormat {
            val m = RE.matchEntire(s) ?: throw IllegalArgumentException("not a v1 pcm_format: $s")
            val (rate, ch, bits, kind, v) = m.destructured
            val k = LayoutKind.of(kind.toInt())
            val layout = if (k == LayoutKind.DESCRIPTIONS) {
                require(v.length == 64) { "kind 3 needs a 64-hex digest" }
                IdentityLayout.descriptions(CanonicalPcm.unhex(v))
            } else {
                require(v.length == 8) { "kinds 0-2 need 8 hex digits" }
                IdentityLayout(k, v.toLong(16))
            }
            return PcmFormat(rate.toInt(), ch.toInt(), bits.toInt(), layout)
        }
    }
}

class PcmFormatException(message: String) : Exception(message)

/** A complete, clean decode's identity: SHA-256 over header ‖ samples, plus the header itself. */
class PcmIdentity(val format: PcmFormat, val frames: Long, val header: ByteArray, val sha256: ByteArray, val md5: ByteArray?) {
    val sha256Hex get() = CanonicalPcm.hex(sha256)
    val headerHex get() = CanonicalPcm.hex(header)
    override fun equals(other: Any?) = other is PcmIdentity && sha256.contentEquals(other.sha256) && header.contentEquals(other.header)
    override fun hashCode() = sha256.contentHashCode()
    override fun toString() = "PcmIdentity(${format.text()}, frames=$frames, sha256=$sha256Hex)"
}

/**
 * Streams decoded samples into the canonical digest. Samples are signed integers already at the
 * format's valid precision (decoders remove container padding first). [declaredFrames] goes in
 * the header; [finish] returns null when the decoded frame count differs (no identity for a
 * partial decode).
 */
class PcmHasher(val format: PcmFormat, private val declaredFrames: Long, withMd5: Boolean = false) {
    private val sha = MessageDigest.getInstance("SHA-256").apply { update(CanonicalPcm.header(format, declaredFrames)) }
    private val md5 = if (withMd5) MessageDigest.getInstance("MD5") else null
    private val bytesPerSample = (format.validBits + 7) / 8
    private var buf = ByteArray(4096 * bytesPerSample * format.channels)
    private val lo = if (format.validBits == 32) Int.MIN_VALUE.toLong() else -(1L shl (format.validBits - 1))
    private val hi = if (format.validBits == 32) Int.MAX_VALUE.toLong() else (1L shl (format.validBits - 1)) - 1
    var frames = 0L
        private set

    /** Feeds [count] frames of planar samples `samples[channel][i]`. */
    fun update(samples: Array<IntArray>, count: Int) {
        require(samples.size >= format.channels)
        val need = count * bytesPerSample * format.channels
        if (buf.size < need) buf = ByteArray(need)
        var p = 0
        for (i in 0 until count) for (c in 0 until format.channels) {
            val v = samples[c][i]
            if (v < lo || v > hi) throw PcmFormatException("sample $v out of range for ${format.validBits}-bit")
            p = CanonicalPcm.putSample(v, format.validBits, buf, p)
        }
        sha.update(buf, 0, p)
        md5?.update(buf, 0, p)
        frames += count
    }

    fun finish(): PcmIdentity? {
        if (frames != declaredFrames) return null
        return PcmIdentity(format, frames, CanonicalPcm.header(format, frames), sha.digest(), md5?.digest())
    }
}

/** Sample normalisation from stored container values (docs/canonical-pcm.md §3). */
object PcmNormalise {
    /**
     * A signed, left-justified container value [raw] (already sign-extended from [containerBits])
     * to its value at [validBits]: arithmetic shift right; the padding bits must be zero.
     */
    fun signed(raw: Int, containerBits: Int, validBits: Int): Int {
        val pad = containerBits - validBits
        if (pad == 0) return raw
        if (raw and ((1 shl pad) - 1) != 0) throw PcmFormatException("nonzero padding bits in a $validBits-in-$containerBits sample")
        return raw shr pad
    }

    /** WAV 8-bit containers are unsigned offset-binary: logical shift, then recentre. */
    fun wavUnsigned8(u: Int, validBits: Int): Int {
        require(u in 0..255 && validBits in 1..8)
        val pad = 8 - validBits
        if (u and ((1 shl pad) - 1) != 0) throw PcmFormatException("nonzero padding bits in a $validBits-in-8 sample")
        return (u ushr pad) - (1 shl (validBits - 1))
    }
}
