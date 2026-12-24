package com.fidelis.playback.pipeline

import com.fidelis.codec.flac.Frame
import com.fidelis.codec.flac.TrackDecoder
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * The decoder thread: decodes ahead into a bounded pool of reused frame copies, so a slow read
 * (network, card) or a slow decode does not starve the output. The engine thread consumes
 * [poll] results and hands frames back with [recycle]. No allocation per block once warm.
 */
class DecodeAhead(private val dec: TrackDecoder, blocks: Int = 16, private val name: String = "fidelis-decode",
                  private val onStart: () -> Unit = {}, private val onWork: (workNs: Long, audioNs: Long) -> Unit = { _, _ -> }) {
    sealed interface Item
    class Data(val frame: Frame) : Item
    data object End : Item
    class Failed(val error: Throwable) : Item

    private val ready = ArrayBlockingQueue<Item>(blocks + 2)
    private val free = ArrayBlockingQueue<Frame>(blocks)
    @Volatile private var running = false
    private var thread: Thread? = null

    /** Time spent inside decodeFrame and the frames it produced (for the watchdog). */
    @Volatile var decodeNanos = 0L; private set
    @Volatile var decodedFrames = 0L; private set
    /** Times the engine asked and nothing was ready (the decoder fell behind). */
    @Volatile var emptyPolls = 0L; private set
    /** Decoded frames waiting for the engine (audio already safe from the source). Two threads update it. */
    private val queued = java.util.concurrent.atomic.AtomicLong()
    val queuedFrames: Long get() = queued.get()

    init { repeat(blocks) { free.add(Frame(0, 0, 0, Array(8) { IntArray(0) })) } }

    fun start(): DecodeAhead {
        running = true
        thread = Thread({ loop() }, name).apply { isDaemon = true; priority = Thread.MAX_PRIORITY - 1; start() }
        return this
    }

    private fun loop() {
        runCatching { onStart() }
        try {
            while (running) {
                val slot = free.poll(50, TimeUnit.MILLISECONDS) ?: continue
                val t0 = System.nanoTime()
                val f = dec.decodeFrame()
                decodeNanos += System.nanoTime() - t0
                if (f == null) { free.put(slot); put(End); return }
                // Copy into the slot (arrays grow once to the stream's block size, then are reused).
                for (c in 0 until f.channels) {
                    if (slot.samples[c].size < f.blockSize) slot.samples[c] = IntArray(maxOf(f.blockSize, 4096))
                    System.arraycopy(f.samples[c], 0, slot.samples[c], 0, f.blockSize)
                }
                slot.channels = f.channels; slot.blockSize = f.blockSize; slot.firstSample = f.firstSample; slot.sourceCrc = f.sourceCrc
                decodedFrames += f.blockSize
                queued.addAndGet(f.blockSize.toLong())
                val rate = dec.info.sampleRate
                if (rate > 0) runCatching { onWork(System.nanoTime() - t0, f.blockSize * 1_000_000_000L / rate) }
                put(Data(slot))
            }
        } catch (_: InterruptedException) {
        } catch (t: Throwable) {
            put(Failed(t))
        }
    }

    private fun put(i: Item) { while (running && !ready.offer(i, 50, TimeUnit.MILLISECONDS)) { /* wait for the engine */ } }

    /** The next item, waiting at most [waitMs]; null when nothing is ready yet. */
    fun poll(waitMs: Long = 2): Item? = (ready.poll(waitMs, TimeUnit.MILLISECONDS) ?: run { emptyPolls++; null })
        ?.also { if (it is Data) queued.addAndGet(-it.frame.blockSize.toLong()) }

    fun recycle(f: Frame) { free.offer(f) }

    /** Stops the thread; the decoder can be seeked afterwards. Idempotent. */
    fun stop() {
        running = false
        thread?.let { it.interrupt(); it.join(2000) }
        thread = null
        ready.clear()
        queued.set(0)
    }

    /** Decode cost as a fraction of real time at [rate] (1.0 = just keeping up). */
    fun realtimeFactor(rate: Int): Double = if (decodedFrames == 0L) 0.0 else decodeNanos / (decodedFrames * 1e9 / rate)
}
