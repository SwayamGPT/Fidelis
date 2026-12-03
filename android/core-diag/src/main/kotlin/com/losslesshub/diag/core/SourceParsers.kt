package com.losslesshub.diag.core

/** Reads the FLAC STREAMINFO block so we know the true source format before playback. */
data class FlacStreamInfo(val sampleRate: Int, val channels: Int, val bitsPerSample: Int, val totalSamples: Long) {
    fun toFormatSpec(): FormatSpec =
        FormatSpec(sampleRate, PcmEncoding.forSourceBits(bitsPerSample), channels, bitsPerSample)
}

object FlacHeader {
    /** [head] = first few KB of the file. Skips a leading ID3v2 tag if present. Returns null if not FLAC. */
    fun parse(head: ByteArray): FlacStreamInfo? {
        var p = 0
        if (head.size >= 10 && head[0] == 'I'.code.toByte() && head[1] == 'D'.code.toByte() && head[2] == '3'.code.toByte()) {
            val size = ((head[6].toInt() and 0x7F) shl 21) or ((head[7].toInt() and 0x7F) shl 14) or
                ((head[8].toInt() and 0x7F) shl 7) or (head[9].toInt() and 0x7F)
            p = 10 + size
        }
        if (p + 4 + 4 + 34 > head.size) return null
        if (String(head, p, 4, Charsets.US_ASCII) != "fLaC") return null
        val blockType = head[p + 4].toInt() and 0x7F
        if (blockType != 0) return null // STREAMINFO must be first
        val s = p + 8
        fun u(i: Int) = head[s + i].toLong() and 0xFF
        // bytes 10..17 of STREAMINFO: 20 bits rate | 3 bits ch-1 | 5 bits bps-1 | 36 bits total samples
        val packed = (u(10) shl 56) or (u(11) shl 48) or (u(12) shl 40) or (u(13) shl 32) or
            (u(14) shl 24) or (u(15) shl 16) or (u(16) shl 8) or u(17)
        val rate = (packed ushr 44).toInt() and 0xFFFFF
        val ch = ((packed ushr 41).toInt() and 0x7) + 1
        val bps = ((packed ushr 36).toInt() and 0x1F) + 1
        val total = packed and 0xFFFFFFFFFL
        if (rate == 0) return null
        return FlacStreamInfo(rate, ch, bps, total)
    }
}

/**
 * Parses /proc/asound/cardN/streamM (Linux snd-usb-audio). The "Momentary freq" of a running
 * playback stream is derived from the DAC's own feedback endpoint on async devices, and the
 * active altset's "Format:" is what goes over the USB wire (e.g. S24_3LE).
 */
data class AsoundStream(
    val running: Boolean,
    val momentaryFreqHz: Int?,
    val activeAltset: Int?,
    val activeInterface: Int?,
    val wireFormat: String?,
    val wireChannels: Int?,
) {
    val wireBits: Int?
        get() = when (wireFormat?.uppercase()) {
            "S16_LE" -> 16
            "S24_3LE", "S24_LE" -> 24
            "S32_LE" -> 32
            else -> null
        }
}

object AsoundParser {
    private val freqRe = Regex("""Momentary freq\s*=\s*(\d+)\s*Hz""")
    private val ifaceRe = Regex("""^\s*Interface\s*=\s*(\d+)""")
    private val altRe = Regex("""^\s*Altset\s*=\s*(\d+)""")

    /** Parses the Playback section of one stream file. */
    fun parsePlayback(text: String): AsoundStream? {
        val lines = text.lines()
        val start = lines.indexOfFirst { it.trim() == "Playback:" }
        if (start < 0) return null
        val end = lines.drop(start + 1).indexOfFirst { it.trim() == "Capture:" }.let { if (it < 0) lines.size else start + 1 + it }
        val sec = lines.subList(start + 1, end)
        val running = sec.any { it.trim().startsWith("Status:") && "Running" in it }
        var freq: Int? = null; var iface: Int? = null; var alt: Int? = null
        for (l in sec) {
            if (freq == null) freqRe.find(l)?.let { freq = it.groupValues[1].toInt() }
            if (iface == null) ifaceRe.find(l)?.let { iface = it.groupValues[1].toInt() }
            if (alt == null) altRe.find(l)?.let { alt = it.groupValues[1].toInt() }
        }
        // Static altset listing: "  Interface 1\n    Altset 1\n    Format: S24_3LE\n    Channels: 2"
        var format: String? = null; var channels: Int? = null
        var curIface: Int? = null; var curAlt: Int? = null
        for (l in sec) {
            val t = l.trim()
            Regex("""^Interface (\d+)$""").find(t)?.let { curIface = it.groupValues[1].toInt() }
            Regex("""^Altset (\d+)$""").find(t)?.let { curAlt = it.groupValues[1].toInt() }
            val isActive = (iface == null || curIface == iface) && (alt == null || curAlt == alt)
            if (isActive && format == null) Regex("""^Format:\s*(\S+)""").find(t)?.let { format = it.groupValues[1] }
            if (isActive && channels == null && format != null) Regex("""^Channels:\s*(\d+)""").find(t)?.let { channels = it.groupValues[1].toInt() }
        }
        return AsoundStream(running, freq, alt, iface, format, channels)
    }

    /** Momentary freq jitters slightly (e.g. 95999 Hz); accept within 0.3 %. */
    fun rateMatches(measured: Int, expected: Int): Boolean =
        kotlin.math.abs(measured - expected) <= expected * 0.003
}
