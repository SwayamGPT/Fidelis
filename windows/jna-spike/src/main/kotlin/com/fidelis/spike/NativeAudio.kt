package com.fidelis.spike

import com.sun.jna.Library
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.Structure
import com.sun.jna.ptr.PointerByReference

/** Mirrors `FaBuffer` in fidelis-audio/src/ffi.rs. Field order is the ABI. */
@Structure.FieldOrder("bufferId", "capacityBytes", "data")
open class FaBuffer : Structure() {
    @JvmField var bufferId: Int = 0
    @JvmField var capacityBytes: Int = 0
    @JvmField var data: Pointer? = null
}

/** Mirrors `FaStatus`. Unsigned values arrive as signed JVM types; all are small in practice. */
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

    fun snapshot(): Status = Status(
        state, exclusive != 0, deviceInvalidated != 0, sampleRate, containerBits, validBits, channels,
        periodFrames, generation, framesRendered, silentFrames, underrunEvents, underrunFrames,
        staleBuffersDropped, discardedBuffers, buffersPlayed,
        intArrayOf(buffersFree, buffersProducer, buffersQueued, buffersRendering), lastHresult,
        paused != 0, audioFrames, generationAudioFrames, audioGeneration,
    )
}

data class Status(
    val state: Int, val exclusive: Boolean, val deviceInvalidated: Boolean, val sampleRate: Int,
    val containerBits: Int, val validBits: Int, val channels: Int, val periodFrames: Int,
    val generation: Long, val framesRendered: Long, val silentFrames: Long, val underrunEvents: Long,
    val underrunFrames: Long, val staleBuffersDropped: Long, val discardedBuffers: Long, val buffersPlayed: Long,
    /** free, producer, queued, rendering */
    val census: IntArray, val lastHresult: Int,
    val paused: Boolean = false, val audioFrames: Long = 0, val generationAudioFrames: Long = 0, val audioGeneration: Long = 0,
) {
    val stateName: String get() = when (state) { 0 -> "CLOSED"; 1 -> "RUNNING"; 2 -> "DEVICE_INVALIDATED"; 3 -> "ERROR"; else -> "?$state" }
    override fun toString() =
        "state=$stateName exclusive=$exclusive invalidated=$deviceInvalidated fmt=${validBits}/${containerBits}bit@$sampleRate ${channels}ch " +
            "period=$periodFrames gen=$generation frames=$framesRendered underruns=$underrunEvents(${underrunFrames}f) " +
            "stale=$staleBuffersDropped discarded=$discardedBuffers played=$buffersPlayed census=${census.toList()} hr=0x%08x".format(lastHresult)
}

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
    fun fa_mark_end_of_stream(e: Pointer, generation: Long): Int
    fun fa_acquire_buffer(e: Pointer, out: FaBuffer): Int
    fun fa_submit_buffer(e: Pointer, bufferId: Int, generation: Long, frameCount: Int): Int
    fun fa_release_buffer(e: Pointer, bufferId: Int): Int
    fun fa_get_status(e: Pointer, out: FaStatus): Int
    fun fa_set_paused(e: Pointer, paused: Int): Int
    fun fa_debug_simulate_device_loss()

    companion object {
        const val OK = 0
        const val NO_BUFFER = 1
        const val ERR_FORMAT_UNSUPPORTED = -4
        const val ABI_VERSION = 4

        val INSTANCE: FidelisAudioLib by lazy { Native.load("fidelis_audio", FidelisAudioLib::class.java) }
    }
}

class NativeError(val code: Int, msg: String) : RuntimeException("$msg (code $code)")

/** Kotlin wrapper: the control plane. Holds no audio thread of its own. */
class AudioEngine(val bufferCount: Int = 8, val bufferBytes: Int = 64 * 1024) : AutoCloseable {
    private val lib = FidelisAudioLib.INSTANCE
    val handle: Pointer
    private val statusStruct = FaStatus()

    init {
        val abi = lib.fa_abi_version()
        require(abi == FidelisAudioLib.ABI_VERSION) { "native ABI $abi, expected ${FidelisAudioLib.ABI_VERSION}" }
        val ref = PointerByReference()
        val rc = lib.fa_engine_create(bufferCount, bufferBytes, ref)
        if (rc != 0) throw NativeError(rc, "fa_engine_create")
        handle = ref.value
    }

    fun open(device: String?, format: PcmFormat): Int =
        lib.fa_open(handle, device, format.sampleRate, format.containerBits, format.validBits, format.channels)

    fun closeDevice() { lib.fa_close(handle) }

    fun lastMessage(): String = readString { b, l -> lib.fa_last_message(handle, b, l) }

    fun beginGeneration(): Long = lib.fa_begin_generation(handle)
    fun currentGeneration(): Long = lib.fa_current_generation(handle)
    fun markEndOfStream(gen: Long) { lib.fa_mark_end_of_stream(handle, gen) }

    /** Returns null on backpressure (all buffers in flight). */
    fun acquire(into: FaBuffer): FaBuffer? = when (val rc = lib.fa_acquire_buffer(handle, into)) {
        FidelisAudioLib.OK -> into
        FidelisAudioLib.NO_BUFFER -> null
        else -> throw NativeError(rc, "fa_acquire_buffer")
    }

    fun submit(bufferId: Int, generation: Long, frames: Int): Int = lib.fa_submit_buffer(handle, bufferId, generation, frames)
    fun release(bufferId: Int): Int = lib.fa_release_buffer(handle, bufferId)

    fun setPaused(paused: Boolean) { lib.fa_set_paused(handle, if (paused) 1 else 0) }

    fun status(): Status {
        lib.fa_get_status(handle, statusStruct)
        return statusStruct.snapshot()
    }

    override fun close() = destroy()

    private var destroyed = false
    fun destroy() {
        if (!destroyed) { destroyed = true; lib.fa_engine_destroy(handle) }
    }

    companion object {
        fun listDevicesJson(): String = readString { b, l -> FidelisAudioLib.INSTANCE.fa_list_devices(b, l) }
        fun simulateDeviceLoss() = FidelisAudioLib.INSTANCE.fa_debug_simulate_device_loss()

        private fun readString(call: (ByteArray?, Int) -> Int): String {
            var need = -call(null, 0)
            while (true) {
                val buf = ByteArray(need)
                val n = call(buf, buf.size)
                if (n >= 0) return String(buf, 0, n, Charsets.UTF_8)
                need = -n
            }
        }
    }
}
