package com.fidelis.acquisition

/**
 * What this device shares on Soulseek (plan step 9). Library availability, Soulseek sharing and
 * torrent seeding are independent switches.
 */
data class ShareSettings(
    val enabled: Boolean = false,
    /** Library folders (path prefixes) to share; empty = the whole library. */
    val folders: List<String> = emptyList(),
    /** Codecs to share (FLAC, WAV, AIFF, DSD); empty = every shareable codec. */
    val formats: Set<String> = emptySet(),
    /** Share only files whose verification passed (default). */
    val onlyVerified: Boolean = true,
    val uploadsOnMobileData: Boolean = false,
    val uploadSlots: Int = 2,
    /** Total upload speed limit in bytes per second (0 = unlimited). */
    val uploadLimitBps: Long = 0,
) {
    fun allows(path: String, codec: String, verificationState: String): Boolean {
        if (formats.isNotEmpty() && formats.none { it.equals(codec, ignoreCase = true) }) return false
        if (onlyVerified && verificationState != "VERIFIED" && !(codec == "DSD" && verificationState == "NOT_APPLICABLE")) return false
        if (folders.isNotEmpty() && folders.none { f -> path.startsWith(f.trimEnd('/', '\\')) && (path.length == f.trimEnd('/', '\\').length || path[f.trimEnd('/', '\\').length] in "/\\") }) return false
        return true
    }
}
