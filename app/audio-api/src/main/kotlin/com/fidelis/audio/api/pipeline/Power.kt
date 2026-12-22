package com.fidelis.audio.api.pipeline

/**
 * Buffer sizing profiles (a setting). Balanced keeps the defaults; Low latency trades margin for
 * responsiveness; Battery uses larger buffers so the CPU wakes less often.
 */
enum class BufferProfile(val label: String, val directUsbMs: Int, val wasapiMs: Int) {
    LOW_LATENCY("Low latency", 100, 10),
    BALANCED("Balanced", 200, 0),
    BATTERY("Battery saver", 400, 50);
}

/**
 * When a CPU wake lock is needed: only while playing through an output whose feeding threads run
 * in Fidelis (Direct USB, AAudio exclusive). The system mixer keeps itself awake; a paused,
 * stopped or failed player never holds one.
 */
class WakePolicy(private val lock: Lock) {
    interface Lock { fun acquire(); fun release(); val held: Boolean }

    fun update(playing: Boolean, mode: com.fidelis.audio.api.OutputMode?) {
        val need = playing && (mode == com.fidelis.audio.api.OutputMode.DIRECT_USB || mode == com.fidelis.audio.api.OutputMode.EXCLUSIVE)
        if (need && !lock.held) lock.acquire() else if (!need && lock.held) lock.release()
    }

    /** The output went away (detach, error): always release. */
    fun releaseNow() { if (lock.held) lock.release() }
    val held get() = lock.held
}
