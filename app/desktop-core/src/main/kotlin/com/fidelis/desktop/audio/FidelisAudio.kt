package com.fidelis.desktop.audio

import com.sun.jna.Library
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.Structure
import com.sun.jna.ptr.PointerByReference

/** Mirrors `FaBuffer` in windows/fidelis-audio/src/ffi.rs. Field order is the ABI. */
@Structure.FieldOrder("bufferId", "capacityBytes", "data")
open class FaBuffer : Structure() {
    @JvmField var bufferId: Int = 0
    @JvmField var capacityBytes: Int = 0
    @JvmField var data: Pointer? = null
}

/** Mirrors `FaStatus` (ABI 2). */
@Structure.FieldOrder(
    "state", "exclusive", "deviceInvalidated", "sampleRate", "containerBits", "validBits", "channels",
    "periodFrames", "generation", "framesRendered", "silentFrames", "underrunEvents", "underrunFrames",
    "staleBuffersDropped", "discardedBuffers", "buffersPlayed", "buffersFree", "buffersProducer",
    "buffersQueued", "buffersRendering", "lastHresult",
    "paused", "audioFrames", "generationAudioFrames", "audioGeneration",
    "rawSupported", "rawApplied", "sysFxDisabled", "activeEffects",
    "shared", "mixRate", "mixBits", "mixChannels", "clockFrames", "deviceEvents",
)
open class FaStatus : Structure() {
    @JvmField var state: Int = 0
    @JvmField var exclusive: Int = 0
    @JvmField var deviceInvalidated: Int = 0
    @JvmField var sampleRate: Int = 0
    @JvmField var containerBits: Int = 0
    @JvmField var validBits: Int = 0
    @JvmField var channels: Int = 0
    @JvmField var periodFrames: Int = 0
    @JvmField var generation: Long = 0
    @JvmField var framesRendered: Long = 0
    @JvmField var silentFrames: Long = 0
    @JvmField var underrunEvents: Long = 0
    @JvmField var underrunFrames: Long = 0
    @JvmField var staleBuffersDropped: Long = 0
    @JvmField var discardedBuffers: Long = 0
    @JvmField var buffersPlayed: Long = 0
    @JvmField var buffersFree: Int = 0
    @JvmField var buffersProducer: Int = 0
    @JvmField var buffersQueued: Int = 0
    @JvmField var buffersRendering: Int = 0
    @JvmField var lastHresult: Int = 0
    @JvmField var paused: Int = 0
    @JvmField var audioFrames: Long = 0
    @JvmField var generationAudioFrames: Long = 0
    @JvmField var audioGeneration: Long = 0
    // ABI 3: Windows signal processing (0/1 or a count; -1 = unknown, FA_UNKNOWN as a signed int)
    @JvmField var rawSupported: Int = -1
    @JvmField var rawApplied: Int = -1
    @JvmField var sysFxDisabled: Int = -1
    @JvmField var activeEffects: Int = -1
    // ABI 4
    @JvmField var shared: Int = 0
    @JvmField var mixRate: Int = 0
    @JvmField var mixBits: Int = 0
    @JvmField var mixChannels: Int = 0
    @JvmField var clockFrames: Long = 0
    @JvmField var deviceEvents: Long = 0

    fun snapshot() = EngineStatus(
        state = when (state) { 1 -> EngineState.RUNNING; 2 -> EngineState.DEVICE_INVALIDATED; 3 -> EngineState.ERROR; else -> EngineState.CLOSED },
        exclusive = exclusive != 0, sampleRate = sampleRate, containerBits = containerBits, validBits = validBits, channels = channels,
        periodFrames = periodFrames, underrunEvents = underrunEvents, staleBuffersDropped = staleBuffersDropped,
        paused = paused != 0, audioFrames = audioFrames, generationAudioFrames = generationAudioFrames, audioGeneration = audioGeneration,
        processing = WindowsProcessing(flag(rawSupported), flag(rawApplied), flag(sysFxDisabled), activeEffects.takeIf { it >= 0 }),
        lastHresult = lastHresult,
        shared = shared != 0,
        mixFormat = if (mixRate > 0) "$mixBits-bit / $mixRate Hz / ${mixChannels}ch" else null,
        clockFrames = clockFrames, deviceEvents = deviceEvents,
    )
}

enum class EngineState { CLOSED, RUNNING, DEVICE_INVALIDATED, ERROR }

private fun flag(v: Int): Boolean? = when (v) { 0 -> false; 1 -> true; else -> null }

/**
 * What Windows granted about its own signal processing for the open stream (null = not observable).
 * An exclusive stream already skips the audio engine and its enhancement APOs; raw mode also asks
 * the endpoint to skip its own processing, except always-on processing.
 */
data class WindowsProcessing(
    /** The endpoint advertises raw mode. */
    val rawSupported: Boolean? = null,
    /** The stream was opened with AUDCLNT_STREAMOPTIONS_RAW. */
    val rawApplied: Boolean? = null,
    /** "Disable all enhancements" is set on the endpoint. */
    val sysFxDisabled: Boolean? = null,
    /** Effects Windows reports ON for this stream (Windows 11+). */
    val activeEffects: Int? = null,
)

data class EngineStatus(
    val state: EngineState, val exclusive: Boolean, val sampleRate: Int, val containerBits: Int, val validBits: Int, val channels: Int,
    val periodFrames: Int, val underrunEvents: Long, val staleBuffersDropped: Long,
    val paused: Boolean, val audioFrames: Long, val generationAudioFrames: Long, val audioGeneration: Long, val lastHresult: Int,
    val processing: WindowsProcessing = WindowsProcessing(),
    /** Shared mode: Windows mixes and converts (to [mixFormat]). Never bit-perfect. */
    val shared: Boolean = false,
    val mixFormat: String? = null,
    /** Device position from IAudioClock, in frames. */
    val clockFrames: Long = 0,
    /** Device notifications while open (removed, disabled, default changed). */
    val deviceEvents: Long = 0,
)

/** The endpoint's master volume (read only: Fidelis never changes the Windows volume). */
data class EndpointVolume(val db: Float, val scalar: Float, val muted: Boolean)

@Suppress("FunctionName")
interface FidelisAudioLib : Library {
    fun fa_abi_version(): Int
    fun fa_engine_create(bufferCount: Int, bufferBytes: Int, out: PointerByReference): Int
    fun fa_engine_destroy(e: Pointer)
    fun fa_list_devices(buf: ByteArray?, len: Int): Int
    fun fa_open(e: Pointer, deviceId: String?, sampleRate: Int, containerBits: Int, validBits: Int, channels: Int): Int
    fun fa_close(e: Pointer): Int
    fun fa_last_message(e: Pointer, buf: ByteArray?, len: Int): Int
    fun fa_begin_generation(e: Pointer): Long
    fun fa_current_generation(e: Pointer): Long
    fun fa_acquire_buffer(e: Pointer, out: FaBuffer): Int
    fun fa_submit_buffer(e: Pointer, bufferId: Int, generation: Long, frameCount: Int): Int
    fun fa_release_buffer(e: Pointer, bufferId: Int): Int
    fun fa_get_status(e: Pointer, out: FaStatus): Int
    fun fa_set_paused(e: Pointer, paused: Int): Int
    fun fa_mark_end_of_stream(e: Pointer, generation: Long): Int
    fun fa_open2(e: Pointer, deviceId: String?, sampleRate: Int, containerBits: Int, validBits: Int, channels: Int, flags: Int, bufferMs: Int): Int
    fun fa_probe(deviceId: String?, sampleRate: Int, containerBits: Int, validBits: Int, channels: Int, isFloat: Int): Int
    fun fa_endpoint_volume(deviceId: String?, db: com.sun.jna.ptr.FloatByReference, scalar: com.sun.jna.ptr.FloatByReference, muted: com.sun.jna.ptr.IntByReference): Int
    fun fa_debug_simulate_device_event(e: Pointer): Int

    companion object {
        const val OK = 0
        const val NO_BUFFER = 1
        const val ABI_VERSION = 4

        /** Loads fidelis_audio from `jna.library.path` (set by Main to the app's resources dir). */
        val INSTANCE: FidelisAudioLib by lazy { Native.load("fidelis_audio", FidelisAudioLib::class.java) }

        fun available(): Boolean = runCatching { INSTANCE.fa_abi_version() == ABI_VERSION }.getOrDefault(false)
    }
}

class NativeError(val code: Int, msg: String) : RuntimeException("$msg (code $code)")

/** One native engine instance. Calls are serialised: the engine thread and the UI's status poll share it. */
class NativeEngine(bufferCount: Int = 16, bufferBytes: Int = 32 * 1024) : AutoCloseable {
    private val lib = FidelisAudioLib.INSTANCE
    private val handle: Pointer
    private val statusStruct = FaStatus()
    private var destroyed = false

    init {
        val abi = lib.fa_abi_version()
        require(abi == FidelisAudioLib.ABI_VERSION) { "native audio engine ABI $abi, this app needs ${FidelisAudioLib.ABI_VERSION}" }
        val ref = PointerByReference()
        val rc = lib.fa_engine_create(bufferCount, bufferBytes, ref)
        if (rc != 0) throw NativeError(rc, "fa_engine_create")
        handle = ref.value
    }

    @Synchronized fun open(device: String?, sampleRate: Int, containerBits: Int, validBits: Int, channels: Int, shared: Boolean = false, bufferMs: Int = 0): Int =
        lib.fa_open2(handle, device, sampleRate, containerBits, validBits, channels, if (shared) 1 else 0, bufferMs)
    @Synchronized fun simulateDeviceEvent() { lib.fa_debug_simulate_device_event(handle) }
    @Synchronized fun closeDevice() { lib.fa_close(handle) }
    @Synchronized fun lastMessage(): String = readString { b, l -> lib.fa_last_message(handle, b, l) }
    @Synchronized fun beginGeneration(): Long = lib.fa_begin_generation(handle)
    @Synchronized fun markEndOfStream(generation: Long) { lib.fa_mark_end_of_stream(handle, generation) }
    @Synchronized fun setPaused(paused: Boolean) { lib.fa_set_paused(handle, if (paused) 1 else 0) }
    @Synchronized fun acquire(into: FaBuffer): Boolean = when (val rc = lib.fa_acquire_buffer(handle, into)) {
        FidelisAudioLib.OK -> true
        FidelisAudioLib.NO_BUFFER -> false
        else -> throw NativeError(rc, "fa_acquire_buffer")
    }
    @Synchronized fun submit(bufferId: Int, generation: Long, frames: Int): Int = lib.fa_submit_buffer(handle, bufferId, generation, frames)
    @Synchronized fun release(bufferId: Int): Int = lib.fa_release_buffer(handle, bufferId)
    @Synchronized fun status(): EngineStatus { lib.fa_get_status(handle, statusStruct); return statusStruct.snapshot() }

    @Synchronized override fun close() {
        if (!destroyed) { destroyed = true; lib.fa_engine_destroy(handle) }
    }

    companion object {
        /** JSON array of {id, name, default, backend}. Always includes the simulated "null" device. */
        fun listDevicesJson(): String = readString { b, l -> FidelisAudioLib.INSTANCE.fa_list_devices(b, l) }

        /** IsFormatSupported (exclusive) without opening: true / false, or null if the driver could not be asked. */
        fun probe(device: String?, sampleRate: Int, containerBits: Int, validBits: Int, channels: Int, float: Boolean = false): Boolean? =
            when (FidelisAudioLib.INSTANCE.fa_probe(device, sampleRate, containerBits, validBits, channels, if (float) 1 else 0)) { 1 -> true; 0 -> false; else -> null }

        fun endpointVolume(device: String?): EndpointVolume? {
            val db = com.sun.jna.ptr.FloatByReference(); val sc = com.sun.jna.ptr.FloatByReference(); val m = com.sun.jna.ptr.IntByReference()
            return if (FidelisAudioLib.INSTANCE.fa_endpoint_volume(device, db, sc, m) == FidelisAudioLib.OK) EndpointVolume(db.value, sc.value, m.value != 0) else null
        }

        private fun readString(call: (ByteArray?, Int) -> Int): String {
            var need = -call(null, 0)
            while (true) {
                val buf = ByteArray(need.coerceAtLeast(1))
                val n = call(buf, buf.size)
                if (n >= 0) return String(buf, 0, n, Charsets.UTF_8)
                need = -n
            }
        }
    }
}
