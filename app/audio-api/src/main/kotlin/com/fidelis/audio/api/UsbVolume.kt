package com.fidelis.audio.api

import kotlin.math.abs
import kotlin.math.roundToInt

/** A USB control transfer (UsbDeviceConnection.controlTransfer on Android, a fake in tests). */
fun interface UsbControl {
    fun transfer(requestType: Int, request: Int, value: Int, index: Int, buf: ByteArray, len: Int): Int
}

/**
 * The DAC's own (hardware) volume: a UAC1/UAC2 feature unit on the path from the USB streaming
 * terminal. While Fidelis drives the DAC directly, Android's volume no longer applies, so this
 * is the only volume there is: nothing is used until a level has been set AND read back.
 * Levels are dB (UAC units of 1/256 dB). The samples are never touched.
 */
class UsbVolume private constructor(
    private val ctl: UsbControl,
    private val uac: Int,
    private val unit: Int,
    private val acInterface: Int,
    /** Channels with a writable volume control: 0 = master, else logical channels. */
    val channels: List<Int>,
    val minDb: Double,
    val maxDb: Double,
    val resDb: Double,
    private val muteChannel: Int?,
) {
    private var original: Map<Int, Int>? = null
    private var originalMute: Int? = null

    /** The range offered to the user: never above 0 dB, never below -80 dB. */
    val floorDb get() = maxOf(minDb, -80.0)
    val ceilingDb get() = minOf(maxDb, 0.0)

    private fun idx() = (unit shl 8) or acInterface

    private fun get16(selector: Int, ch: Int, request: Int): Int? {
        val b = ByteArray(2)
        val n = ctl.transfer(0xA1, request, (selector shl 8) or ch, idx(), b, 2)
        return if (n == 2) ((b[0].toInt() and 0xFF) or ((b[1].toInt() and 0xFF) shl 8)).toShort().toInt() else null
    }
    private fun set16(selector: Int, ch: Int, v: Int): Boolean =
        ctl.transfer(0x21, 0x01, (selector shl 8) or ch, idx(), byteArrayOf(v.toByte(), (v shr 8).toByte()), 2) == 2

    private val getCur get() = if (uac == 2) 0x01 else 0x81

    /** Current level per channel (dB), or null if unreadable. */
    fun current(): Map<Int, Double>? = channels.associateWith { ch -> (get16(VOLUME, ch, getCur) ?: return null) / 256.0 }

    /** Remembers the DAC's levels (and mute) so [restore] can hand the DAC back as it was. */
    fun saveOriginal() {
        original = channels.mapNotNull { ch -> get16(VOLUME, ch, getCur)?.let { ch to it } }.toMap()
        originalMute = muteChannel?.let { ch -> getMute(ch) }
    }

    private fun getMute(ch: Int): Int? {
        val b = ByteArray(1)
        return if (ctl.transfer(0xA1, getCur, (MUTE shl 8) or ch, idx(), b, 1) == 1) b[0].toInt() and 0xFF else null
    }
    private fun setMute(ch: Int, on: Boolean) = ctl.transfer(0x21, 0x01, (MUTE shl 8) or ch, idx(), byteArrayOf(if (on) 1 else 0), 1) == 1

    /**
     * Sets every channel to [db] (clamped to [floorDb]..[ceilingDb], snapped to the DAC's step),
     * unmutes, and verifies with GET_CUR. Returns the verified level, or null if any channel did
     * not read back within one step.
     */
    fun set(db: Double): Double? {
        val target = db.coerceIn(floorDb, ceilingDb)
        val res = if (resDb > 0) resDb else 1.0 / 256
        val snapped = minDb + ((target - minDb) / res).roundToInt() * res
        val raw = (snapped.coerceIn(minDb, maxDb) * 256).roundToInt()
        for (ch in channels) if (!set16(VOLUME, ch, raw)) return null
        muteChannel?.let { if (getMute(it) == 1) setMute(it, false) }
        val back = current() ?: return null
        val tol = res * 256 + 1
        if (back.values.any { abs(it * 256 - raw) > tol }) return null
        if (muteChannel != null && getMute(muteChannel) == 1) return null
        return back.values.average()
    }

    /**
     * Before the first audio: lowers each channel to at most [db], never raising one, so a DAC
     * already quieter (or a knob turned down) stays as it is. Each channel is written and read
     * back on its own; mute is checked separately (cleared only if set, then verified).
     * Returns the resulting level (the loudest channel), or null if any read-back failed.
     */
    fun lowerTo(db: Double): Double? {
        val res = if (resDb > 0) resDb else 1.0 / 256
        val levels = mutableListOf<Double>()
        for (ch in channels) {
            val cur = get16(VOLUME, ch, getCur)?.let { it / 256.0 } ?: return null
            val want = minOf(cur, db.coerceIn(floorDb, ceilingDb))
            if (want < cur - res / 2) {
                val snapped = minDb + ((want - minDb) / res).roundToInt() * res
                val raw = (snapped.coerceIn(minDb, maxDb) * 256).roundToInt()
                if (!set16(VOLUME, ch, raw)) return null
                val back = get16(VOLUME, ch, getCur) ?: return null
                if (abs(back - raw) > res * 256 + 1) return null
                levels += back / 256.0
            } else levels += cur
        }
        muteChannel?.let { if (getMute(it) == 1) { setMute(it, false); if (getMute(it) != 0) return null } }
        return levels.maxOrNull()
    }

    /** Puts back the levels and mute found by [saveOriginal]. */
    fun restore() {
        original?.forEach { (ch, v) -> set16(VOLUME, ch, v) }
        originalMute?.let { m -> muteChannel?.let { setMute(it, m == 1) } }
    }

    companion object {
        private const val MUTE = 0x01
        private const val VOLUME = 0x02

        /**
         * Finds the feature unit on the streaming path and reads its range. Null when the DAC has
         * no writable volume (then Fidelis does not use the direct path: there would be no volume).
         */
        fun discover(ctl: UsbControl, d: UsbAudioDescription, streamingTerminal: Int?): UsbVolume? {
            val uac = d.uacVersion ?: return null
            val ac = d.controlInterface ?: return null
            val fu = d.featureUnitFor(streamingTerminal) ?: return null
            val chans = when {
                fu.masterVolumeWritable -> listOf(0)
                fu.channelVolumeWritable -> (1 until fu.controls.size).toList()
                else -> return null
            }
            val idx = (fu.id shl 8) or ac
            val ch0 = chans.first()
            val (mn, mx, rs) = if (uac == 2) {
                val b = ByteArray(8)
                val n = ctl.transfer(0xA1, 0x02, (VOLUME shl 8) or ch0, idx, b, 8)
                if (n < 8) return null
                fun s16(o: Int) = ((b[o].toInt() and 0xFF) or ((b[o + 1].toInt() and 0xFF) shl 8)).toShort().toInt()
                Triple(s16(2), s16(4), s16(6))
            } else {
                fun g(req: Int): Int? { val b = ByteArray(2); return if (ctl.transfer(0xA1, req, (VOLUME shl 8) or ch0, idx, b, 2) == 2) ((b[0].toInt() and 0xFF) or ((b[1].toInt() and 0xFF) shl 8)).toShort().toInt() else null }
                Triple(g(0x82) ?: return null, g(0x83) ?: return null, g(0x84) ?: 256)
            }
            // A sane range: MIN < MAX, RES > 0 and at least one step wide; otherwise unverified.
            if (mx <= mn || rs <= 0 || mx - mn < rs) return null
            // Per-channel controls must agree on the range (no channel left behind).
            if (uac == 2 && chans.size > 1) for (ch in chans.drop(1)) {
                val b = ByteArray(8)
                if (ctl.transfer(0xA1, 0x02, (VOLUME shl 8) or ch, idx, b, 8) < 8) return null
                fun s16(o: Int) = ((b[o].toInt() and 0xFF) or ((b[o + 1].toInt() and 0xFF) shl 8)).toShort().toInt()
                if (s16(2) != mn || s16(4) != mx) return null
            }
            val mute = if (fu.masterMuteWritable) 0 else null
            return UsbVolume(ctl, uac, fu.id, ac, chans, mn / 256.0, mx / 256.0, rs / 256.0, mute)
        }
    }
}
