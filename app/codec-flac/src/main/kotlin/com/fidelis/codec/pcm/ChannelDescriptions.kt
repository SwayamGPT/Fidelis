package com.fidelis.codec.pcm

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest

/**
 * CoreAudio channel descriptions (AIFF `CHAN` with `UseChannelDescriptions`) and their canonical
 * digest (layout kind 3). Every field is serialised big-endian in a fixed order:
 * label u32, flags u32, then x, y, z as IEEE-754 f32 bit patterns only when the coordinates are
 * meaningful (Rectangular or Spherical set), with -0 normalised to +0.
 */
data class ChannelDescription(val label: Long, val flags: Long, val x: Float, val y: Float, val z: Float)

object ChannelDescriptions {
    const val RECTANGULAR = 1L
    const val SPHERICAL = 2L
    const val METERS = 4L
    private const val DEFINED = RECTANGULAR or SPHERICAL or METERS

    /** Validates one description; throws [PcmFormatException] for anything malformed. */
    fun validate(d: ChannelDescription) {
        if (d.flags and DEFINED.inv() != 0L) throw PcmFormatException("undefined channel-description flag bits 0x%x".format(d.flags))
        val rect = d.flags and RECTANGULAR != 0L
        val sph = d.flags and SPHERICAL != 0L
        if (rect && sph) throw PcmFormatException("both coordinate flags set")
        if (d.flags and METERS != 0L && !rect && !sph) throw PcmFormatException("Meters flag without coordinates")
        if (meaningful(d) && listOf(d.x, d.y, d.z).any { !it.isFinite() }) throw PcmFormatException("non-finite channel coordinate")
    }

    fun meaningful(d: ChannelDescription) = d.flags and (RECTANGULAR or SPHERICAL) != 0L

    /** The exact bytes hashed for [list] (exposed for spec test vectors). */
    fun canonicalBytes(list: List<ChannelDescription>): ByteArray {
        val bb = ByteBuffer.allocate(list.size * 20).order(ByteOrder.BIG_ENDIAN)
        for (d in list) {
            validate(d)
            bb.putInt(d.label.toInt())
            bb.putInt(d.flags.toInt())
            if (meaningful(d)) for (v in floatArrayOf(d.x, d.y, d.z)) bb.putInt(java.lang.Float.floatToRawIntBits(if (v == 0f) 0f else v))
        }
        return bb.array().copyOf(bb.position())
    }

    fun digest(list: List<ChannelDescription>): ByteArray = MessageDigest.getInstance("SHA-256").digest(canonicalBytes(list))

    fun layout(list: List<ChannelDescription>) = IdentityLayout.descriptions(digest(list))
}
