package com.fidelis.audio.api.pipeline

import java.security.MessageDigest

/** Every way Fidelis can deliver audio. */
enum class OutputBackend(val label: String) {
    ANDROID_MIXER("Android mixer"),
    ANDROID_BIT_PERFECT_MIXER("Android bit-perfect mixer"),
    DIRECT_USB("Direct USB"),
    AAUDIO_EXCLUSIVE("AAudio exclusive"),
    WASAPI_EXCLUSIVE("WASAPI exclusive"),
    WASAPI_SHARED("WASAPI shared"),
    CAST("Cast"),
    TEST("Test sink"),
}

/**
 * What the OS or device actually granted (authoritative), as opposed to what was requested.
 * [capabilities] carries an evidence state per capability ("exclusive" → VERIFIED, ...).
 */
data class OutputGrant(
    val backend: OutputBackend,
    val device: String?,
    val route: String? = null,
    val sharing: String? = null,
    val sampleRate: Int,
    val layout: PcmLayout?,
    val identity: DeviceIdentity? = null,
    val capabilities: Map<String, EvidenceState> = emptyMap(),
    val notes: List<String> = emptyList(),
)

/**
 * A device's identity for profiles, failures and remembered settings: never VID/PID alone.
 * [layout] lists interfaces/alt settings/endpoints; [descriptorSha256] pins firmware variants.
 */
data class DeviceIdentity(
    val vendorId: Int,
    val productId: Int,
    val bcdDevice: Int?,
    val audioClass: String,
    val layout: List<String>,
    val descriptorSha256: String,
) {
    val key: String get() = "%04x:%04x:%s".format(vendorId, productId, descriptorSha256.take(16))

    companion object {
        fun sha256(raw: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(raw).joinToString("") { "%02x".format(it) }

        /** From USB descriptors: audio class, and each streaming alt setting with its endpoints. */
        fun usb(vendorId: Int, productId: Int, bcdDevice: Int?, raw: ByteArray): DeviceIdentity {
            val d = com.fidelis.audio.api.UsbAudioDescriptors.parse(raw)
            val layout = d.altSettings.map { a ->
                "if${a.interfaceNumber}/alt${a.alternate}: " + a.endpoints.joinToString { e ->
                    "ep%02x %s %dB/%d".format(e.address, e.syncType.name.lowercase(), e.maxBytes, e.interval)
                } + (a.bitResolution?.let { " $it/${a.subslotBytes}" } ?: "")
            }
            return DeviceIdentity(vendorId, productId, bcdDevice, d.uacVersion?.let { "UAC$it" } ?: "unknown", layout, sha256(raw))
        }
    }
}
