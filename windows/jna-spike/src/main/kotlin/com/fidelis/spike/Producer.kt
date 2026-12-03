package com.fidelis.spike

import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Decoder worker: pulls PCM from a source and hands it to the native engine, tagged with the
 * generation it was started for. One worker per generation; a seek/track change cancels it and
 * starts a new one. Cancellation releases any buffer still held, so nothing leaks.
 */
class ProducerWorker(
    private val engine: AudioEngine,
    private val source: PcmSource,
    val generation: Long,
    private val stopOnEos: Boolean = true,
) {
    private val cancelled = AtomicBoolean(false)
    private val pausedUntil = AtomicLong(0)
    @Volatile var finished = false; private set
    @Volatile var error: Throwable? = null; private set
    val framesSubmitted = AtomicLong(0)
    val submitRejections = AtomicLong(0)

    /** For the starvation test: stop delivering for [ms] while the device keeps playing. */
    fun pause(ms: Long) = pausedUntil.set(System.currentTimeMillis() + ms)

    private val thread = Thread({ loop() }, "fidelis-producer-g$generation").apply { isDaemon = true }

    fun start(): ProducerWorker { thread.start(); return this }

    fun cancel(join: Boolean = true) {
        cancelled.set(true)
        if (join) thread.join(5000)
    }

    private fun loop() {
        val buf = FaBuffer()
        val scratch = ByteArray(engine.bufferBytes) // allocated once per worker
        try {
            while (!cancelled.get()) {
                val pause = pausedUntil.get() - System.currentTimeMillis()
                if (pause > 0) { Thread.sleep(minOf(pause, 20)); continue }
                val b = engine.acquire(buf)
                if (b == null) { Thread.sleep(2); continue } // backpressure: engine is full
                val maxFrames = b.capacityBytes / source.format.bytesPerFrame
                val frames = source.read(scratch, maxFrames)
                if (frames == 0 || cancelled.get()) {
                    engine.release(b.bufferId) // never leak an acquired buffer
                    if (frames == 0) {
                        engine.markEndOfStream(generation)
                        if (stopOnEos) break
                    }
                    continue
                }
                b.data!!.write(0, scratch, 0, frames * source.format.bytesPerFrame)
                val rc = engine.submit(b.bufferId, generation, frames)
                if (rc != 0) { submitRejections.incrementAndGet(); engine.release(b.bufferId) }
                else framesSubmitted.addAndGet(frames.toLong())
            }
        } catch (t: Throwable) {
            error = t
        } finally {
            finished = true
        }
    }
}
