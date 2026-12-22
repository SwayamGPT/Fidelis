package com.fidelis.audio.api.pipeline

import com.fidelis.audio.api.UsbAudioCapability

/** One certified capability: what was shown, how, and when. */
data class CertEvidence(val capability: String, val state: EvidenceState, val how: String, val at: Long)

/**
 * Evidence gathered during real use of one device ("Certify this device"). Descriptors give
 * Supported; only an observed result gives Verified (or Failed). Nothing is inferred.
 */
class CertificationLog(private val clock: () -> Long = System::currentTimeMillis) {
    private val items = LinkedHashMap<String, CertEvidence>()
    private var verifiedMs = 0L
    private var lastVerifiedAt = 0L

    @Synchronized fun record(capability: String, state: EvidenceState, how: String) {
        val old = items[capability]
        // Failed is sticky (a failure is never hidden by a later pass); otherwise the newest wins.
        if (old?.state == EvidenceState.FAILED && state != EvidenceState.FAILED) return
        items[capability] = CertEvidence(capability, state, how, clock())
    }

    /** Feeds a playback report taken while playing (every few seconds). */
    @Synchronized fun observe(r: PlaybackReport) {
        val g = r.grant ?: return
        if (g.backend != OutputBackend.DIRECT_USB) return
        val fmt = "pcm ${r.layout.validBits}-bit/${g.sampleRate} Hz ${r.layout.channels}ch"
        when (r.assessment.bitPerfect) {
            EvidenceState.FAILED -> record(fmt, EvidenceState.FAILED, r.assessment.summary)
            EvidenceState.VERIFIED -> if (r.assessment.scopeReached == VerificationScope.TRANSFER_COMPLETION) {
                record(fmt, EvidenceState.VERIFIED, "played through Direct USB, verified to USB transfer completion")
                if (r.processing.any { it is Transformation.DopEncapsulation }) record("dop", EvidenceState.VERIFIED, "DoP markers and payload verified while playing")
                val now = clock()
                verifiedMs += if (lastVerifiedAt > 0 && now - lastVerifiedAt < 15_000) now - lastVerifiedAt else 0
                lastVerifiedAt = now
                if (verifiedMs >= 30 * 60_000L) record("long duration (30 min)", EvidenceState.VERIFIED, "${verifiedMs / 60_000} min verified without a failed check")
            }
            else -> {}
        }
    }

    @Synchronized fun entries(): List<CertEvidence> = items.values.toList()
    val verifiedMinutes: Long get() = verifiedMs / 60_000
}

/** Writes a `docs/hardware/<identity>.yaml` draft from the descriptors and the gathered evidence. */
object HardwareProfile {
    /** The guided run: what to do for each capability to become Verified. */
    val GUIDE = listOf(
        "pcm 16-bit/44100 Hz 2ch" to "Play a 16-bit / 44.1 kHz track for a minute with Direct USB on",
        "pcm 24-bit/96000 Hz 2ch" to "Play a 24-bit / 96 kHz track for a minute",
        "pcm 24-bit/192000 Hz 2ch" to "Play a 24-bit / 192 kHz track (if the DAC offers it)",
        "hot unplug" to "Unplug the DAC while playing: playback must pause, the speaker must stay silent",
        "hardware volume" to "Change the volume with the phone's keys while on Direct USB",
        "long duration (30 min)" to "Play 30 minutes in a row with Direct USB",
        "dop" to "Only if the DAC decodes DoP and you turned DoP on: play a DSD file",
    )

    private fun q(s: String) = "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\""

    fun draft(
        vid: Int, pid: Int, bcdDevice: Int?, product: String?, manufacturer: String?, descriptorSha256: String?,
        caps: List<UsbAudioCapability>, evidence: List<CertEvidence>, platform: String, app: String, date: String,
    ): String = buildString {
        appendLine("# Fidelis hardware profile (draft from \"Certify this device\"). Review before committing.")
        appendLine("identity:")
        appendLine("  vid_pid: \"%04x:%04x\"".format(vid, pid))
        bcdDevice?.let { appendLine("  bcd_device: \"%04x\"".format(it)) }
        product?.let { appendLine("  product: ${q(it)}") }
        manufacturer?.let { appendLine("  manufacturer: ${q(it)}") }
        descriptorSha256?.let { appendLine("  descriptor_sha256: $it") }
        appendLine("  interfaces:")
        for (c in caps) {
            appendLine("    - interface: ${c.interfaceNumber}")
            appendLine("      alt: ${c.alternate}")
            appendLine("      uac: ${c.uacVersion}")
            appendLine("      sync: ${c.syncType.name.lowercase()}")
            appendLine("      bits: ${c.bitResolution}")
            appendLine("      subslot_bytes: ${c.subslotBytes}")
            appendLine("      channels: ${c.channels}")
            appendLine("      rates: [${c.rates.joinToString { r -> if (r.first == r.last) "${r.first}" else "\"${r.first}-${r.last}\"" }}]")
        }
        appendLine("tested_on:")
        appendLine("  platform: ${q(platform)}")
        appendLine("  app: ${q(app)}")
        appendLine("  date: $date")
        appendLine("capabilities:")
        val seen = HashSet<String>()
        for (e in evidence) {
            seen += e.capability
            appendLine("  - capability: ${q(e.capability)}")
            appendLine("    state: ${e.state.name.lowercase()}")
            appendLine("    how: ${q(e.how)}")
            appendLine("    test: hardware")
        }
        for (c in caps) for (r in c.rates) {
            val name = "pcm ${c.bitResolution}-bit/${r.first} Hz ${c.channels}ch"
            if (name in seen) continue
            seen += name
            appendLine("  - capability: ${q(name)}")
            appendLine("    state: supported")
            appendLine("    how: \"listed in the USB descriptors; not played yet\"")
            appendLine("    test: descriptors")
        }
        for ((cap, _) in GUIDE) if (cap !in seen && !cap.startsWith("pcm")) {
            appendLine("  - capability: ${q(cap)}")
            appendLine("    state: unknown")
            appendLine("    how: \"not tested\"")
        }
    }
}
