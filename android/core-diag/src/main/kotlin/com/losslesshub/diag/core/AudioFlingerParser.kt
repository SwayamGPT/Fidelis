package com.losslesshub.diag.core

/**
 * Parses `dumpsys media.audio_flinger` output.
 *
 * Header format (frameworks/av Threads.cpp, Android 14+):
 *   "Output thread 0x7b4c0d40, name AudioOut_2D, tid 2345, type 8 (BIT_PERFECT):"
 * followed by indented "Key: value" lines such as "Sample rate: 96000 Hz",
 * "HAL format: 0x6 (AUDIO_FORMAT_PCM_24_BIT_PACKED)", "Standby: no", "Output devices: ...".
 *
 * The dump format is not a stable API, so parsing is deliberately lenient and the caller always
 * keeps the raw text. If nothing parses, verdicts become INCONCLUSIVE, never PASS.
 */
data class OutputThread(
    val header: String,
    val name: String?,
    val typeName: String?,
    val typeId: Int?,
    val sampleRate: Int?,
    val halFormat: String?,
    val channelCount: Int?,
    val standby: Boolean?,
    val outputDevices: String?,
) {
    val isBitPerfect: Boolean
        get() = typeName.equals("BIT_PERFECT", ignoreCase = true) ||
            (typeName == null && typeId == BIT_PERFECT_TYPE_ID)

    val isUsb: Boolean
        get() = outputDevices?.contains("USB", ignoreCase = true) == true

    /** Bits per sample implied by the HAL format string, if recognisable. */
    val halBits: Int?
        get() {
            val f = halFormat?.uppercase() ?: return null
            return when {
                "PCM_16_BIT" in f -> 16
                "PCM_24_BIT_PACKED" in f -> 24
                "PCM_8_24_BIT" in f -> 24
                "PCM_32_BIT" in f -> 32
                "PCM_FLOAT" in f -> null
                else -> null
            }
        }

    val halIsFloat: Boolean
        get() = halFormat?.contains("FLOAT", ignoreCase = true) == true

    companion object {
        /** ThreadBase::BIT_PERFECT in frameworks/av (MIXER=0 ... SPATIALIZER=7, BIT_PERFECT=8). */
        const val BIT_PERFECT_TYPE_ID = 8
    }
}

data class FlingerParse(
    val threads: List<OutputThread>,
    val permissionDenied: Boolean,
)

object AudioFlingerParser {
    private val headerRe = Regex("""^\s*Output thread\b.*$""")
    private val nameRe = Regex("""name\s+([A-Za-z0-9_]+)""")
    private val typeRe = Regex("""type\s+(\d+)\s*\(([A-Za-z_]+)\)""")
    private val rateRe = Regex("""^\s*Sample rate:\s*(\d+)""")
    private val halFormatRe = Regex("""^\s*HAL format:\s*(.+)$""")
    private val chCountRe = Regex("""^\s*Channel count:\s*(\d+)""")
    private val standbyRe = Regex("""^\s*Standby:\s*(yes|no|true|false)""", RegexOption.IGNORE_CASE)
    private val devicesRe = Regex("""^\s*Output devices?:\s*(.+)$""")
    private val anyThreadHeaderRe = Regex("""^\s*(Output|Input) thread\b""")

    fun parse(dump: String): FlingerParse {
        val denied = dump.contains("Permission Denial", ignoreCase = true) ||
            dump.contains("can't dump AudioFlinger", ignoreCase = true)
        val lines = dump.lines()
        val threads = mutableListOf<OutputThread>()
        var i = 0
        while (i < lines.size) {
            val line = lines[i]
            if (!headerRe.matches(line)) { i++; continue }
            val header = line.trim()
            val name = nameRe.find(header)?.groupValues?.get(1)
            val type = typeRe.find(header)
            var rate: Int? = null
            var hal: String? = null
            var ch: Int? = null
            var standby: Boolean? = null
            var devices: String? = null
            var j = i + 1
            while (j < lines.size && !anyThreadHeaderRe.containsMatchIn(lines[j])) {
                val l = lines[j]
                // Only take the first occurrence of each key: nested track tables come later.
                if (rate == null) rateRe.find(l)?.let { rate = it.groupValues[1].toInt() }
                if (hal == null) halFormatRe.find(l)?.let { hal = it.groupValues[1].trim() }
                if (ch == null) chCountRe.find(l)?.let { ch = it.groupValues[1].toInt() }
                if (standby == null) standbyRe.find(l)?.let {
                    standby = it.groupValues[1].lowercase().let { v -> v == "yes" || v == "true" }
                }
                if (devices == null) devicesRe.find(l)?.let { devices = it.groupValues[1].trim() }
                j++
            }
            threads += OutputThread(
                header = header,
                name = name,
                typeName = type?.groupValues?.get(2),
                typeId = type?.groupValues?.get(1)?.toIntOrNull(),
                sampleRate = rate,
                halFormat = hal,
                channelCount = ch,
                standby = standby,
                outputDevices = devices,
            )
            i = j
        }
        return FlingerParse(threads, denied)
    }
}
