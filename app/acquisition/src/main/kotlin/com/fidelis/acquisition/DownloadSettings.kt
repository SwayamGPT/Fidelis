package com.fidelis.acquisition

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * Settings → Downloads, shared by both apps (each persists [encode] in its own preferences):
 * format order, lossy as a last resort, minimum quality, and the Soulseek sharing controls.
 */
@Serializable
data class DownloadSettings(
    val formatOrder: List<String> = listOf("FLAC", "WAV", "AIFF"),
    val allowLossy: Boolean = false,
    val minBits: Int? = null,
    val minRate: Int? = null,
    val sharing: Boolean = true, // release 1 shared by default
    val shareFolders: List<String> = emptyList(),
    val shareFormats: Set<String> = emptySet(),
    val shareOnlyVerified: Boolean = true,
    val uploadsOnMobileData: Boolean = false,
    val uploadSlots: Int = 2,
    val uploadLimitKBps: Int = 0,
) {
    val formatPolicy get() = FormatPreferencePolicy(formatOrder.filter { it in KNOWN }.distinct().ifEmpty { listOf("FLAC") }, allowLossy, minBits, minRate)
    val shareSettings get() = ShareSettings(sharing, shareFolders, shareFormats, shareOnlyVerified, uploadsOnMobileData, uploadSlots, uploadLimitKBps * 1024L)

    fun encode(): String = json.encodeToString(serializer(), this)

    companion object {
        val KNOWN = listOf("FLAC", "WAV", "AIFF")
        private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
        /** Unreadable or missing settings fall back to the defaults (never a crash). */
        fun decode(s: String?): DownloadSettings = s?.let { runCatching { json.decodeFromString(serializer(), it) }.getOrNull() } ?: DownloadSettings()
    }
}
