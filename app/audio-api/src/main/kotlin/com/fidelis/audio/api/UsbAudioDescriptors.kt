package com.fidelis.audio.api

/**
 * USB Audio Class 1 and 2 descriptor model, parsed from the raw configuration descriptors that
 * UsbDeviceConnection.getRawDescriptors() returns. Defensive: every read is bounds-checked, a
 * malformed descriptor ends the walk with an error recorded, and nothing assumes ordering beyond
 * "class-specific descriptors follow their interface or endpoint".
 */

enum class SyncType { NONE, ASYNC, ADAPTIVE, SYNC }

/** A standard endpoint descriptor. */
data class UsbEndpoint(
    val address: Int,
    val attributes: Int,
    val maxPacketRaw: Int,
    val interval: Int,
    /** UAC1 bSynchAddress (the feedback endpoint for async/adaptive), 0 = none. */
    val synchAddress: Int = 0,
) {
    val isIn get() = address and 0x80 != 0
    val number get() = address and 0x0F
    val isIsochronous get() = attributes and 0x03 == 0x01
    val syncType get() = when ((attributes shr 2) and 0x03) { 1 -> SyncType.ASYNC; 2 -> SyncType.ADAPTIVE; 3 -> SyncType.SYNC; else -> SyncType.NONE }
    /** 0 data, 1 explicit feedback, 2 implicit-feedback data. */
    val usage get() = (attributes shr 4) and 0x03
    /** Bytes per service interval, including high-bandwidth transactions (bits 11-12). */
    val maxBytes get() = (maxPacketRaw and 0x7FF) * (1 + ((maxPacketRaw shr 11) and 0x03))

    /** Service interval in microseconds: high speed 2^(bInterval-1) microframes, full speed 2^(bInterval-1) ms. */
    fun serviceIntervalUs(highSpeed: Boolean): Int {
        val exp = (interval.coerceIn(1, 16) - 1)
        return (if (highSpeed) 125 else 1000) shl exp
    }
}

/** One alternate setting of an AudioStreaming interface, with its format and endpoints. */
data class UsbAltSetting(
    val interfaceNumber: Int,
    val alternate: Int,
    val uacVersion: Int,
    val terminalLink: Int? = null,
    /** UAC1 wFormatTag (1 = PCM) or UAC2 bmFormats bit 0 = PCM. */
    val pcm: Boolean = false,
    /** UAC2 bmFormats bit 31 (TYPE_I_RAW_DATA, how DACs offer native DSD) or UAC1 tag 0x2001. */
    val rawData: Boolean = false,
    val formatType: Int? = null,
    val channels: Int? = null,
    val subslotBytes: Int? = null,
    val bitResolution: Int? = null,
    /** UAC1 only: discrete rates, or a continuous range. UAC2 rates come from the clock. */
    val uac1Rates: List<Int> = emptyList(),
    val uac1RateRange: IntRange? = null,
    val endpoints: List<UsbEndpoint> = emptyList(),
) {
    val dataEndpoint: UsbEndpoint? get() = endpoints.firstOrNull { !it.isIn && it.isIsochronous && it.usage != 1 }
    /** The explicit feedback endpoint: by bSynchAddress (UAC1) or the IN iso endpoint marked feedback (UAC2). */
    val feedbackEndpoint: UsbEndpoint? get() {
        val data = dataEndpoint ?: return null
        if (data.synchAddress != 0) return endpoints.firstOrNull { it.address == data.synchAddress }
        return endpoints.firstOrNull { it.isIn && it.isIsochronous && it.usage == 1 }
    }
}

data class UsbClockSource(val id: Int, val attributes: Int, val controls: Int, val terminal: Int) {
    /** 0 external, 1 internal fixed, 2 internal variable, 3 internal programmable. */
    val type get() = attributes and 0x03
    val frequencyControl get() = controls and 0x03
    val validityControl get() = (controls shr 2) and 0x03
}
data class UsbClockSelector(val id: Int, val inputs: List<Int>)
data class UsbClockMultiplier(val id: Int, val source: Int)

data class UsbTerminal(val id: Int, val type: Int, val input: Boolean, val sourceId: Int?, val clockId: Int?) {
    val isUsbStreaming get() = type == 0x0101
}

/**
 * A feature unit. [controls]\[0] is the master channel, then one entry per logical channel.
 * UAC1: bit 0 mute, bit 1 volume (present = writable). UAC2: two bits per control
 * (mute bits 0-1, volume bits 2-3; 0b01 read-only, 0b11 read-write).
 */
data class UsbFeatureUnit(val id: Int, val sourceId: Int, val uacVersion: Int, val controls: List<Int>) {
    private fun vol(c: Int) = if (uacVersion == 2) (c shr 2) and 0x03 else if (c and 0x02 != 0) 0x03 else 0
    private fun mute(c: Int) = if (uacVersion == 2) c and 0x03 else if (c and 0x01 != 0) 0x03 else 0
    val masterVolumeWritable get() = controls.firstOrNull()?.let { vol(it) == 0x03 } == true
    val channelVolumeWritable get() = controls.drop(1).isNotEmpty() && controls.drop(1).all { vol(it) == 0x03 }
    val masterMuteWritable get() = controls.firstOrNull()?.let { mute(it) == 0x03 } == true
    val hasWritableVolume get() = masterVolumeWritable || channelVolumeWritable
}

data class UsbAudioDescription(
    val uacVersion: Int?,
    val controlInterface: Int?,
    val clockSources: List<UsbClockSource>,
    val clockSelectors: List<UsbClockSelector>,
    val clockMultipliers: List<UsbClockMultiplier>,
    val terminals: List<UsbTerminal>,
    val featureUnits: List<UsbFeatureUnit>,
    val altSettings: List<UsbAltSetting>,
    /** Parse problems: the walk stops at the first malformed descriptor. */
    val errors: List<String>,
) {
    /** Feature unit on the path from the given USB-streaming input terminal to an output terminal. */
    fun featureUnitFor(streamingTerminal: Int?): UsbFeatureUnit? {
        if (streamingTerminal == null) return featureUnits.firstOrNull()
        // Walk the output side: units whose source chain reaches the streaming terminal.
        fun reaches(id: Int, depth: Int = 0): Boolean {
            if (depth > 16) return false
            if (id == streamingTerminal) return true
            val fu = featureUnits.firstOrNull { it.id == id } ?: return false
            return reaches(fu.sourceId, depth + 1)
        }
        return featureUnits.firstOrNull { reaches(it.sourceId) }
    }
}

object UsbAudioDescriptors {
    private const val DT_INTERFACE = 0x04
    private const val DT_ENDPOINT = 0x05
    private const val DT_CS_INTERFACE = 0x24
    private const val CLASS_AUDIO = 0x01
    private const val SUB_CONTROL = 0x01
    private const val SUB_STREAMING = 0x02

    private class Iface(val number: Int, val alternate: Int, val subclass: Int, val protocol: Int)

    fun parse(raw: ByteArray): UsbAudioDescription {
        val errors = mutableListOf<String>()
        var iface: Iface? = null
        var acIface: Int? = null
        var uac: Int? = null
        val clocks = mutableListOf<UsbClockSource>()
        val selectors = mutableListOf<UsbClockSelector>()
        val multipliers = mutableListOf<UsbClockMultiplier>()
        val terminals = mutableListOf<UsbTerminal>()
        val units = mutableListOf<UsbFeatureUnit>()
        val alts = mutableListOf<UsbAltSetting>()
        var alt: UsbAltSetting? = null
        fun flushAlt() { alt?.let { alts += it }; alt = null }

        var p = 0
        while (p < raw.size) {
            if (p + 2 > raw.size) { errors += "truncated descriptor header at $p"; break }
            val len = raw[p].u()
            val type = raw[p + 1].u()
            if (len < 2) { errors += "invalid descriptor length $len at $p"; break }
            if (p + len > raw.size) { errors += "descriptor at $p (type 0x%02x) runs past the end".format(type); break }
            val d = raw.copyOfRange(p, p + len)
            fun b(i: Int): Int? = if (i < len) d[i].u() else null
            fun w(i: Int): Int? = if (i + 1 < len) d[i].u() or (d[i + 1].u() shl 8) else null
            fun t3(i: Int): Int? = if (i + 2 < len) d[i].u() or (d[i + 1].u() shl 8) or (d[i + 2].u() shl 16) else null
            fun dw(i: Int): Int? = if (i + 3 < len) le32(d, i) else null
            when (type) {
                DT_INTERFACE -> {
                    flushAlt()
                    if (len < 9) { errors += "short interface descriptor at $p"; iface = null }
                    else {
                        iface = if (d[5].u() == CLASS_AUDIO) Iface(d[2].u(), d[3].u(), d[6].u(), d[7].u()) else null
                        val i = iface
                        if (i != null && i.subclass == SUB_CONTROL) { acIface = i.number; uac = if (i.protocol == 0x20) 2 else 1 }
                        if (i != null && i.subclass == SUB_STREAMING) alt = UsbAltSetting(i.number, i.alternate, if (i.protocol == 0x20) 2 else 1)
                    }
                }
                DT_ENDPOINT -> {
                    val a = alt
                    if (a != null) {
                        if (len < 7) errors += "short endpoint descriptor at $p"
                        else alt = a.copy(endpoints = a.endpoints + UsbEndpoint(d[2].u(), d[3].u(), w(4)!!, d[6].u(), if (len >= 9) d[8].u() else 0))
                    }
                }
                DT_CS_INTERFACE -> {
                    val i = iface
                    val sub = b(2)
                    if (i != null && sub != null) {
                        val v2 = i.protocol == 0x20
                        if (i.subclass == SUB_CONTROL) when (sub) {
                            0x02 -> b(3)?.let { id -> w(4)?.let { tt -> terminals += UsbTerminal(id, tt, true, null, if (v2) b(7) else null) } }
                            0x03 -> b(3)?.let { id -> w(4)?.let { tt -> terminals += UsbTerminal(id, tt, false, b(7), if (v2) b(8) else null) } }
                            0x06 -> {
                                val id = b(3); val src = b(4)
                                if (id != null && src != null) {
                                    val ctrls = if (v2) {
                                        // UAC2: 4-byte bitmaps from offset 5, the last byte is iFeature.
                                        (0 until ((len - 6) / 4).coerceAtLeast(0)).mapNotNull { k -> dw(5 + 4 * k) }
                                    } else {
                                        val size = b(5) ?: 0
                                        if (size == 0) emptyList()
                                        else (0 until ((len - 7) / size).coerceAtLeast(0)).map { k ->
                                            var v = 0; for (j in 0 until size) v = v or ((b(6 + k * size + j) ?: 0) shl (8 * j)); v
                                        }
                                    }
                                    units += UsbFeatureUnit(id, src, if (v2) 2 else 1, ctrls)
                                }
                            }
                            0x0A -> if (v2) b(3)?.let { id -> clocks += UsbClockSource(id, b(4) ?: 0, b(5) ?: 0, b(6) ?: 0) }
                            0x0B -> if (v2) b(3)?.let { id -> val n = b(4) ?: 0; selectors += UsbClockSelector(id, (0 until n).mapNotNull { k -> b(5 + k) }) }
                            0x0C -> if (v2) b(3)?.let { id -> b(4)?.let { src -> multipliers += UsbClockMultiplier(id, src) } }
                        }
                        val a = alt
                        if (i.subclass == SUB_STREAMING && a != null) when (sub) {
                            0x01 -> alt = if (v2) a.copy(terminalLink = b(3), formatType = b(5), pcm = (dw(6) ?: 0) and 0x01 != 0,
                                          rawData = (dw(6) ?: 0) and Int.MIN_VALUE != 0, channels = b(10))
                                      else a.copy(terminalLink = b(3), pcm = w(5) == 0x0001, rawData = w(5) == 0x2001)
                            0x02 -> alt = if (v2) a.copy(formatType = b(3), subslotBytes = b(4), bitResolution = b(5))
                                      else {
                                          val nFreq = b(7) ?: 0
                                          if (nFreq == 0) a.copy(formatType = b(3), channels = b(4), subslotBytes = b(5), bitResolution = b(6),
                                              uac1RateRange = t3(8)?.let { lo -> t3(11)?.let { hi -> lo..hi } })
                                          else a.copy(formatType = b(3), channels = b(4), subslotBytes = b(5), bitResolution = b(6),
                                              uac1Rates = (0 until nFreq).mapNotNull { k -> t3(8 + 3 * k) })
                                      }
                        }
                    }
                }
            }
            p += len
        }
        flushAlt()
        return UsbAudioDescription(uac, acIface, clocks, selectors, multipliers, terminals, units, alts.filter { it.alternate > 0 || it.endpoints.isNotEmpty() }, errors)
    }

    /** Decode a UAC2 GET RANGE response for a sample-frequency control (layout 3: 32-bit triplets). */
    fun parseFrequencyRanges(buf: ByteArray, length: Int): List<IntRange> {
        if (length < 2) return emptyList()
        val n = buf[0].u() or (buf[1].u() shl 8)
        val out = mutableListOf<IntRange>()
        for (k in 0 until n) {
            val o = 2 + 12 * k
            if (o + 12 > length) break
            out += le32(buf, o)..le32(buf, o + 4)
        }
        return out
    }

    fun le32(b: ByteArray, o: Int): Int =
        b[o].u() or (b[o + 1].u() shl 8) or (b[o + 2].u() shl 16) or (b[o + 3].u() shl 24)

    private fun Byte.u(): Int = toInt() and 0xFF
}
