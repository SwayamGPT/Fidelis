package com.fidelis.audio.api

/** One stage of the direct-USB probe: what was tried, whether it worked, errno and timing. */
data class ProbeStage(val name: String, val ok: Boolean, val detail: String, val errno: Int? = null, val micros: Long? = null)

data class UsbProbeResult(val stages: List<ProbeStage>) {
    val passed get() = stages.isNotEmpty() && stages.all { it.ok }
    val failedStage get() = stages.firstOrNull { !it.ok }
}

/** Identity of the attached DAC, from Android's UsbDevice. */
data class UsbDacIdentity(
    val name: String,
    val manufacturer: String?,
    val vendorId: Int,
    val productId: Int,
    val bcdDevice: Int?,
    val serial: String?,
    val busPath: String?,
)

/**
 * The structured "USB DAC report" (Sound → Copy USB DAC report): identity, parsed descriptors,
 * capabilities, the chooser's decision for common formats, volume capability, the probe result
 * and the raw descriptors. [redact] removes the serial number and the USB bus path.
 */
object UsbDacReport {
    fun build(
        id: UsbDacIdentity,
        raw: ByteArray,
        desc: UsbAudioDescription,
        caps: List<UsbAudioCapability>,
        android: String,
        probe: UsbProbeResult? = null,
        profile: DacProfile? = null,
        redact: Boolean = false,
        /** Live playback section (stream stats, volume, setup) while Fidelis holds the DAC. */
        live: List<String> = emptyList(),
    ): String = buildString {
        appendLine("Fidelis USB DAC report")
        appendLine("Device: ${id.name}" + (id.manufacturer?.let { " · $it" } ?: ""))
        appendLine("VID:PID %04x:%04x".format(id.vendorId, id.productId) + (id.bcdDevice?.let { " · bcdDevice %04x".format(it) } ?: ""))
        appendLine("Serial: " + if (redact) "[redacted]" else (id.serial ?: "none"))
        appendLine("USB path: " + if (redact) "[redacted]" else (id.busPath ?: "unknown"))
        appendLine("Android: $android")
        appendLine("Descriptor fingerprint: ${DacProfile.fingerprint(raw)}")
        appendLine("Profile: " + (profile?.let { "${it.name} (schema ${it.schemaVersion}${if (it.confirmed) ", confirmed" else ""})" } ?: "none"))
        appendLine()
        appendLine("Audio class: " + (desc.uacVersion?.let { "UAC$it" } ?: "not a USB audio device") + " · control interface ${desc.controlInterface ?: "?"}")
        if (desc.errors.isNotEmpty()) appendLine("Parse problems: " + desc.errors.joinToString("; "))
        desc.clockSources.forEach { appendLine("Clock source ${it.id}: type ${it.type}, frequency control ${it.frequencyControl}, validity control ${it.validityControl}") }
        desc.clockSelectors.forEach { appendLine("Clock selector ${it.id}: inputs ${it.inputs}") }
        desc.clockMultipliers.forEach { appendLine("Clock multiplier ${it.id}: source ${it.source}") }
        desc.terminals.forEach { appendLine("Terminal ${it.id}: ${if (it.input) "input" else "output"} type 0x%04x".format(it.type) + (it.sourceId?.let { s -> ", source $s" } ?: "") + (it.clockId?.let { c -> ", clock $c" } ?: "")) }
        desc.featureUnits.forEach { appendLine("Feature unit ${it.id} (source ${it.sourceId}): master volume ${if (it.masterVolumeWritable) "writable" else "no"}, channel volume ${if (it.channelVolumeWritable) "writable" else "no"}, mute ${if (it.masterMuteWritable) "writable" else "no"}") }
        val streaming = desc.terminals.firstOrNull { it.input && it.isUsbStreaming }?.id
        appendLine("Hardware volume: " + (desc.featureUnitFor(streaming)?.let { if (it.hasWritableVolume) "available (feature unit ${it.id})" else "feature unit ${it.id} has no writable volume" } ?: "none (no feature unit)"))
        appendLine()
        appendLine("Capabilities:")
        caps.forEach { c ->
            appendLine(" - if ${c.interfaceNumber} ${c.label} · ep 0x%02x max %d B interval %d".format(c.endpointAddress, c.endpointMaxBytes, c.endpointInterval) +
                (c.feedbackEndpoint?.let { " · ${c.feedbackKind.name.lowercase()} feedback 0x%02x".format(it) + (c.feedbackInterface?.let { i -> " on if $i alt ${c.feedbackAlternate}" } ?: "") } ?: "") +
                " · rates " + (if (c.rates.isEmpty()) "unknown" else c.rates.joinToString { r -> if (r.first == r.last) "${r.first}" else "${r.first}-${r.last}" }) +
                (c.clockSourceId?.let { " · clock $it via ${c.clockPath}" } ?: "") +
                (c.unsupported?.let { " · UNSUPPORTED: $it" } ?: ""))
        }
        appendLine("DSD: " + DopPacker.support(caps))
        appendLine()
        appendLine("Chooser:")
        for ((rate, bits) in listOf(44100 to 16, 44100 to 24, 48000 to 24, 96000 to 24, 192000 to 24)) {
            val c = UsbFormatChooser.choose(caps, rate, bits, 2)
            appendLine(" - $bits/$rate: " + (c.capability?.let { "${it.label}${if (c.zeroPadded) " (zero-padded)" else " (exact)"}" } ?: "none · ${c.explanation.last()}"))
        }
        if (probe != null) {
            appendLine()
            appendLine("Direct USB probe: " + if (probe.passed) "PASSED" else "FAILED at ${probe.failedStage?.name}")
            probe.stages.forEach { s ->
                appendLine(" ${if (s.ok) "✓" else "✗"} ${s.name}: ${s.detail}" + (s.errno?.let { " (errno $it)" } ?: "") + (s.micros?.let { " [${it} µs]" } ?: ""))
            }
            appendLine("Note: URB completion means the host controller finished the transfer, not that the DAC played it.")
        }
        if (live.isNotEmpty()) {
            appendLine()
            appendLine("Live direct USB playback:")
            live.forEach { appendLine(" - $it") }
        }
        appendLine()
        appendLine("Raw descriptors (${raw.size} bytes):")
        raw.toList().chunked(32).forEach { line -> appendLine(line.joinToString(" ") { "%02x".format(it) }) }
    }
}
