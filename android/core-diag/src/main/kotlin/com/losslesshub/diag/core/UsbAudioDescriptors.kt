package com.losslesshub.diag.core

/**
 * Minimal USB Audio Class (UAC1/UAC2) descriptor parser for the raw configuration descriptors
 * returned by UsbDeviceConnection.getRawDescriptors(). Read-only, used only for logging and for
 * finding the UAC2 clock source to query the DAC's current sample rate.
 */
data class UsbAudioInterface(
    val number: Int,
    val alternate: Int,
    val subclass: Int,      // 1 = AudioControl, 2 = AudioStreaming
    val protocol: Int,      // 0x00 = UAC1, 0x20 = UAC2
)

data class StreamingFormat(
    val interfaceNumber: Int,
    val alternate: Int,
    val uacVersion: Int,
    val subslotBytes: Int?,
    val bitResolution: Int?,
    val channels: Int?,
    /** UAC1 lists discrete rates in the descriptor; UAC2 does not (they come from the clock). */
    val uac1Rates: List<Int>,
)

data class UsbAudioInfo(
    val uacVersion: Int?,
    val audioControlInterface: Int?,
    val clockSourceIds: List<Int>,
    val streamingFormats: List<StreamingFormat>,
)

object UsbAudioDescriptors {
    private const val DT_INTERFACE = 0x04
    private const val DT_CS_INTERFACE = 0x24
    private const val CLASS_AUDIO = 0x01
    private const val SUB_CONTROL = 0x01
    private const val SUB_STREAMING = 0x02
    private const val UAC2_CLOCK_SOURCE = 0x0A
    private const val AS_FORMAT_TYPE = 0x02

    fun parse(raw: ByteArray): UsbAudioInfo {
        var current: UsbAudioInterface? = null
        var acIface: Int? = null
        var uac: Int? = null
        val clocks = mutableListOf<Int>()
        val formats = mutableListOf<StreamingFormat>()

        var p = 0
        while (p + 1 < raw.size) {
            val len = raw[p].u()
            if (len < 2 || p + len > raw.size) break
            val type = raw[p + 1].u()
            val d = raw.copyOfRange(p, p + len)
            when {
                type == DT_INTERFACE && len >= 9 -> {
                    current = if (d[5].u() == CLASS_AUDIO) {
                        UsbAudioInterface(d[2].u(), d[3].u(), d[6].u(), d[7].u()).also {
                            if (it.subclass == SUB_CONTROL) {
                                acIface = it.number
                                uac = if (it.protocol == 0x20) 2 else 1
                            }
                        }
                    } else null
                }
                type == DT_CS_INTERFACE && current != null && len >= 3 -> {
                    val sub = d[2].u()
                    val cur = current!!
                    if (cur.subclass == SUB_CONTROL && cur.protocol == 0x20 && sub == UAC2_CLOCK_SOURCE && len >= 4) {
                        clocks += d[3].u()
                    }
                    if (cur.subclass == SUB_STREAMING && sub == AS_FORMAT_TYPE) {
                        formats += if (cur.protocol == 0x20) {
                            // UAC2 Type I: bLength, type, subtype, bFormatType, bSubslotSize, bBitResolution
                            StreamingFormat(cur.number, cur.alternate, 2,
                                d.getOrNull(4)?.u(), d.getOrNull(5)?.u(), null, emptyList())
                        } else {
                            // UAC1 Type I: ..., bFormatType, bNrChannels, bSubframeSize, bBitResolution, bSamFreqType, freqs
                            val nFreq = d.getOrNull(7)?.u() ?: 0
                            val rates = if (nFreq > 0) (0 until nFreq).mapNotNull { k ->
                                val o = 8 + 3 * k
                                if (o + 2 < d.size) d[o].u() or (d[o + 1].u() shl 8) or (d[o + 2].u() shl 16) else null
                            } else emptyList()
                            StreamingFormat(cur.number, cur.alternate, 1,
                                d.getOrNull(5)?.u(), d.getOrNull(6)?.u(), d.getOrNull(4)?.u(), rates)
                        }
                    }
                }
            }
            p += len
        }
        return UsbAudioInfo(uac, acIface, clocks.distinct(), formats)
    }

    /** Decode a UAC2 GET RANGE response for a sample-frequency control (layout 3: 32-bit triplets). */
    fun parseFrequencyRanges(buf: ByteArray, length: Int): List<IntRange> {
        if (length < 2) return emptyList()
        val n = buf[0].u() or (buf[1].u() shl 8)
        val out = mutableListOf<IntRange>()
        for (k in 0 until n) {
            val o = 2 + 12 * k
            if (o + 12 > length) break
            val min = le32(buf, o)
            val max = le32(buf, o + 4)
            out += min..max
        }
        return out
    }

    fun le32(b: ByteArray, o: Int): Int =
        b[o].u() or (b[o + 1].u() shl 8) or (b[o + 2].u() shl 16) or (b[o + 3].u() shl 24)

    private fun Byte.u(): Int = toInt() and 0xFF
}
