package com.fidelis.desktop.audio

import com.fidelis.audio.api.FormatSpec
import com.fidelis.audio.api.PcmEncoding
import com.fidelis.playback.PcmSink
import com.fidelis.audio.api.pipeline.EvidenceState as E
import com.fidelis.audio.api.pipeline.VerificationScope as S

/** What the negotiator needs from the output: the open format and a way to try one. */
interface FormatProber {
    /** Device the next open goes to ("null" = simulated; null = system default). */
    val deviceId: String?
    /** Format the device is open in right now, if any. */
    fun currentFormat(): FormatSpec?
    /** True while audio is queued and would be cut by reopening the device. */
    fun busy(): Boolean
    /** Opens the device exclusively in exactly [format]. False = the device refused. Leaves it open on success. */
    fun tryOpen(format: FormatSpec): Boolean
    fun lastMessage(): String
}

/**
 * [PcmSink] over the Rust WASAPI exclusive-mode engine. The engine never converts: the device is
 * opened in exactly the negotiated format and every byte written reaches the driver unchanged.
 * Positions come from the engine's per-generation counter of real audio frames delivered.
 */
class WasapiSink(private val engine: NativeEngine, @Volatile override var deviceId: String? = null) : PcmSink, FormatProber,
    com.fidelis.playback.pipeline.TransportTap {
    private val digest = com.fidelis.playback.pipeline.SubmittedDigest()
    private var format: FormatSpec? = null
    private var bytesPerFrame = 0
    private var generation = 0L
    private var submittedFrames = 0L
    private val buf = FaBuffer()

    val currentGeneration: Long get() = generation

    /** The open format, or null once the device was lost (the dead stream is closed first). */
    override fun currentFormat(): FormatSpec? {
        if (format != null && !alive()) closeDevice()
        return format
    }

    private fun alive() = engine.status().state == EngineState.RUNNING

    override fun busy(): Boolean = format != null && pendingFrames() > 0

    override fun tryOpen(format: FormatSpec): Boolean {
        if (this.format == format && alive()) return true
        closeDevice()
        val rc = engine.open(deviceId, format.sampleRate, format.encoding.containerBits, format.sourceBits, format.channels)
        if (rc != FidelisAudioLib.OK) return false
        engine.setPaused(true)
        this.format = format
        bytesPerFrame = format.encoding.containerBits / 8 * format.channels
        generation = engine.beginGeneration()
        submittedFrames = 0
        return true
    }

    override fun lastMessage(): String = engine.lastMessage()

    override fun open(format: FormatSpec) {
        require(format.encoding != PcmEncoding.FLOAT && format.encoding != PcmEncoding.PCM_8) { "exclusive output takes integer PCM only, not $format" }
        if (this.format == format && alive()) {
            // Same stream: keep the device open (no rate switch on the DAC), start a clean generation.
            engine.setPaused(true)
            generation = engine.beginGeneration()
            submittedFrames = 0
            digest.reset()
            return
        }
        digest.reset()
        if (!tryOpen(format)) throw IllegalStateException("The device refused $format in exclusive mode: ${lastMessage()}")
    }

    override fun write(data: ByteArray, off: Int, len: Int): Int {
        if (format == null || len < bytesPerFrame) return 0
        if (!engine.acquire(buf)) {
            Thread.sleep(2)
            if (!engine.acquire(buf)) return 0
        }
        val n = minOf(len, buf.capacityBytes) / bytesPerFrame * bytesPerFrame
        if (n == 0) { engine.release(buf.bufferId); return 0 }
        buf.data!!.write(0, data, off, n)
        val frames = n / bytesPerFrame
        val rc = engine.submit(buf.bufferId, generation, frames)
        if (rc != FidelisAudioLib.OK) { engine.release(buf.bufferId); return 0 }
        digest.update(data, off, n)
        submittedFrames += frames
        return n
    }

    override fun endOfStream() { if (format != null) engine.markEndOfStream(generation) }

    override fun play() { engine.setPaused(false) }
    override fun pause() { engine.setPaused(true) }

    override fun flush() {
        if (format == null) return
        generation = engine.beginGeneration()
        submittedFrames = 0
        digest.reset()
    }

    override fun playedFrames(): Long {
        if (format == null) return 0
        val s = engine.status()
        return if (s.audioGeneration == generation) s.generationAudioFrames else 0
    }

    override fun pendingFrames(): Long = (submittedFrames - playedFrames()).coerceAtLeast(0)

    override fun close() = closeDevice()

    private fun closeDevice() {
        if (format != null) { engine.closeDevice(); format = null; submittedFrames = 0 }
    }

    fun status(): EngineStatus = engine.status()

    // ---- verification ------------------------------------------------------------------------
    override fun grant(): com.fidelis.audio.api.pipeline.OutputGrant? {
        val f = format ?: return null
        val simulated = deviceId == "null"
        return com.fidelis.audio.api.pipeline.OutputGrant(
            backend = com.fidelis.audio.api.pipeline.OutputBackend.WASAPI_EXCLUSIVE,
            device = if (simulated) "Simulated device" else (deviceId ?: "Default device"),
            route = "WASAPI",
            sharing = "exclusive (event mode)",
            sampleRate = f.sampleRate,
            layout = com.fidelis.audio.api.pipeline.PcmLayout.of(f),
            capabilities = engine.status().let { st -> mapOf("exclusive access" to if (alive() && st.exclusive) E.VERIFIED else E.FAILED, "submitted format" to if (st.sampleRate == f.sampleRate && st.channels == f.channels) E.VERIFIED else E.FAILED) },
            notes = listOfNotNull("Driver or device processing after WASAPI is not verifiable.", if (simulated) "Simulated device: no audio leaves the computer." else null),
        )
    }

    override fun submitted() = digest.digest()

    override fun transportStats(): Map<String, String> {
        val s = engine.status()
        return mapOf("engine" to s.state.name, "delivered frames" to "${s.generationAudioFrames}")
    }
}
