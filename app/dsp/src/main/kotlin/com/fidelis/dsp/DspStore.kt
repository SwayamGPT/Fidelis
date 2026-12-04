package com.fidelis.dsp

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/** Saved DSP state: one setting per output device (the EQ belongs to the headphone/DAC), plus imported presets. */
@Serializable
data class DspProfiles(
    val devices: Map<String, DspSettings> = emptyMap(),
    val presets: List<EqPreset> = emptyList(),
)

/**
 * Per-device DSP settings in a JSON file, written atomically. Devices with no entry play
 * bit-perfect: DSP is never on unless the user switched it on for that device.
 */
class DspStore(private val file: File) {
    private val json = Json { ignoreUnknownKeys = true; prettyPrint = true; encodeDefaults = true }
    @Volatile private var cache: DspProfiles = load()
    private val listeners = java.util.concurrent.CopyOnWriteArrayList<() -> Unit>()

    private fun load(): DspProfiles = runCatching { json.decodeFromString(DspProfiles.serializer(), file.readText()) }.getOrElse { DspProfiles() }

    fun profiles(): DspProfiles = cache
    fun settings(device: String?): DspSettings = device?.let { cache.devices[it] } ?: DspSettings()

    @Synchronized fun setSettings(device: String, s: DspSettings) = save(cache.copy(devices = cache.devices + (device to s)))

    /** Adds or replaces a preset by name. */
    @Synchronized fun savePreset(p: EqPreset) = save(cache.copy(presets = cache.presets.filter { it.name != p.name } + p))

    @Synchronized fun deletePreset(name: String) = save(cache.copy(presets = cache.presets.filter { it.name != name }))

    /** Called after every change (from the caller's thread). */
    fun onChange(l: () -> Unit) { listeners += l }

    private fun save(p: DspProfiles) {
        file.parentFile?.mkdirs()
        val tmp = File(file.path + ".tmp")
        tmp.writeText(json.encodeToString(DspProfiles.serializer(), p))
        Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        cache = p
        listeners.forEach { it() }
    }
}
