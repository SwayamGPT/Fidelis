package com.fidelis.playback

import com.fidelis.audio.api.FormatSpec
import com.fidelis.audio.api.OutputPlan
import com.fidelis.codec.flac.ByteSource
import com.fidelis.codec.flac.Decoders
import com.fidelis.codec.flac.TrackDecoder
import com.fidelis.codec.flac.Md5Status
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/** A playable local file. [open] is called on the engine thread. */
data class QueueItem(
    val id: String,
    val title: String,
    val artist: String = "",
    val album: String = "",
    val open: () -> ByteSource,
)

enum class PlayState { IDLE, PLAYING, PAUSED, ENDED, ERROR }

enum class RepeatMode { OFF, ALL, ONE }

interface PlaybackListener {
    fun onState(state: PlayState) {}
    /** The audible track changed (fires when the DAC reaches it, not when decoding starts). */
    fun onTrackChanged(index: Int, item: QueueItem, plan: OutputPlan) {}
    fun onPosition(index: Int, positionMs: Long, durationMs: Long) {}
    /** Decode of a track finished; [md5] is VERIFIED only for a complete, unseeked, bit-exact decode. */
    fun onTrackDecoded(index: Int, item: QueueItem, md5: Md5Status) {}
    fun onError(index: Int, item: QueueItem?, error: Throwable) {}
}

/**
 * The player. One engine thread owns the decoder and the sink; all commands are queued to it,
 * so there are no races between seeking, decoding and writing. Gapless: consecutive tracks
 * with the same output format share one open stream; a format change drains and reopens
 * (a rate switch on the DAC).
 *
 * Every seek / track change increments [generation]; audio decoded for an older generation
 * is never written (the sink is flushed first).
 */
class PlaybackEngine(
    private val sink: PcmSink,
    private val negotiator: OutputNegotiator,
    private val listener: PlaybackListener,
    private val positionIntervalMs: Long = 250,
    /** Builds the DSP renderer when the negotiator plans [com.fidelis.audio.api.OutputMode.DSP]. */
    private val dsp: DspRendererFactory? = null,
) : AutoCloseable {
    private sealed interface Cmd {
        data class SetQueue(val items: List<QueueItem>, val start: Int, val play: Boolean) : Cmd
        data class Jump(val index: Int) : Cmd
        data object Play : Cmd
        data object Pause : Cmd
        data class Seek(val ms: Long) : Cmd
        data object Next : Cmd
        data object Previous : Cmd
        data class Repeat(val mode: RepeatMode) : Cmd
        data object Stop : Cmd
        data object Reopen : Cmd
        data object Reconfigure : Cmd
        data object Quit : Cmd
    }

    private val cmds = LinkedBlockingQueue<Cmd>()
    private val thread = Thread(::loop, "fidelis-playback").apply { isDaemon = true; priority = Thread.MAX_PRIORITY }

    // Engine-thread state.
    private var queue: List<QueueItem> = emptyList()
    private var repeat = RepeatMode.OFF
    private var state = PlayState.IDLE
    @Volatile var generation = 0L; private set

    /** Track being decoded. */
    private var decIndex = -1
    private var decoder: TrackDecoder? = null
    @Volatile private var renderer: FrameRenderer? = null
    /** What the current renderer was built for: reused across tracks (gapless, filter state kept). */
    private var rendererKey: Triple<OutputPlan, Int, Int>? = null
    @Volatile var dspDescription: String? = null; private set
    /** What each queue entry's file is ("FLAC 24-bit / 96 kHz", "DSD64 · 2.8224 MHz"), once opened. */
    private val sourceLabels = java.util.concurrent.ConcurrentHashMap<String, String>()
    fun sourceLabel(item: QueueItem): String? = sourceLabels[item.id]
    private var skipFrames = 0
    private var sinkFormat: FormatSpec? = null
    private var plan: OutputPlan? = null
    private var out = ByteArray(0)
    private var outLen = 0
    private var outOff = 0

    /**
     * Where each decoded track starts in the sink's frame count, so position follows what is heard.
     * [rate] is the source rate (start and duration); [sinkRate] converts sink frames to time (they
     * differ when DSP resamples).
     */
    private data class Boundary(val sinkFrame: Long, val index: Int, val startSample: Long, val rate: Int, val totalSamples: Long, val plan: OutputPlan) {
        val sinkRate: Int get() = plan.trackFormat.sampleRate
        fun positionMs(played: Long) = startSample * 1000 / rate + (played - sinkFrame) * 1000 / sinkRate
    }
    private val boundaries = ArrayDeque<Boundary>()
    private var writtenFrames = 0L
    private var audibleIndex = -1
    private var lastPositionAt = 0L
    private var draining = false
    private var eosSignalled = false
    /** Next track waiting for the current stream to play out (format change), with its format. */
    private var pendingNext: Int? = null
    private var pendingNextFormat: FormatSpec? = null

    init { thread.start() }

    // ---- public API (any thread) -----------------------------------------------------------
    fun setQueue(items: List<QueueItem>, start: Int = 0, play: Boolean = true) = cmds.put(Cmd.SetQueue(items.toList(), start, play))
    fun jumpTo(index: Int) = cmds.put(Cmd.Jump(index))
    fun play() = cmds.put(Cmd.Play)
    fun pause() = cmds.put(Cmd.Pause)
    fun seekTo(ms: Long) = cmds.put(Cmd.Seek(ms))
    fun next() = cmds.put(Cmd.Next)
    fun previous() = cmds.put(Cmd.Previous)
    fun setRepeat(mode: RepeatMode) = cmds.put(Cmd.Repeat(mode))
    fun stop() = cmds.put(Cmd.Stop)
    /**
     * The output device changed: re-negotiate and reopen the sink, keep the position, stay
     * paused. Nothing is played through a route that was chosen for another device.
     */
    fun reopen() = cmds.put(Cmd.Reopen)
    /** DSP settings changed: re-plan and rebuild the renderer at the current position; keeps playing if it was. */
    fun reconfigure() = cmds.put(Cmd.Reconfigure)
    /** Clipping and peak of the active DSP path (null when bit-perfect). */
    fun dspReport(): com.fidelis.dsp.DspReport? = (renderer as? DspRenderer)?.report()
    override fun close() { cmds.put(Cmd.Quit); thread.join(3000) }

    // ---- engine thread ---------------------------------------------------------------------
    private fun loop() {
        try {
            while (true) {
                val wait = if (state == PlayState.PLAYING) 0L else positionIntervalMs
                val c = if (wait == 0L) cmds.poll() else cmds.poll(wait, TimeUnit.MILLISECONDS)
                if (c != null) { if (!handle(c)) break; continue }
                if (state == PlayState.PLAYING) pump()
                reportPosition()
            }
        } finally {
            closeDecoder()
            runCatching { sink.close() }
        }
    }

    private fun setState(s: PlayState) { if (s != state) { state = s; listener.onState(s) } }

    private fun handle(c: Cmd): Boolean {
        when (c) {
            is Cmd.SetQueue -> { queue = c.items; startTrack(c.start.coerceIn(0, (queue.size - 1).coerceAtLeast(0)), c.play) }
            is Cmd.Jump -> if (c.index in queue.indices) startTrack(c.index, true)
            Cmd.Play -> when (state) {
                PlayState.PAUSED -> { sink.play(); setState(PlayState.PLAYING) }
                PlayState.ENDED, PlayState.IDLE -> if (queue.isNotEmpty()) startTrack(if (audibleIndex in queue.indices) audibleIndex else 0, true)
                else -> {}
            }
            Cmd.Pause -> if (state == PlayState.PLAYING) { sink.pause(); setState(PlayState.PAUSED) }
            is Cmd.Seek -> seek(c.ms)
            Cmd.Next -> nextIndex(userInitiated = true)?.let { startTrack(it, state != PlayState.PAUSED) }
            Cmd.Previous -> {
                // Like every player: restart the track unless we are within the first 3 s.
                if (currentPositionMs() > 3000 || audibleIndex <= 0) seek(0) else startTrack(audibleIndex - 1, true)
            }
            is Cmd.Repeat -> repeat = c.mode
            Cmd.Stop -> { generation++; sink.pause(); sink.flush(); closeDecoder(); boundaries.clear(); pendingNext = null; draining = false; eosSignalled = false; setState(PlayState.IDLE) }
            Cmd.Reopen -> {
                val idx = audibleIndex.takeIf { it in queue.indices } ?: decIndex
                if (idx in queue.indices) {
                    val pos = currentPositionMs()
                    sink.pause(); sink.close(); sinkFormat = null
                    startTrack(idx, play = false)
                    if (pos > 0) seek(pos)
                    setState(PlayState.PAUSED)
                }
            }
            Cmd.Reconfigure -> {
                rendererKey = null
                val idx = audibleIndex.takeIf { it in queue.indices } ?: decIndex
                if (idx in queue.indices && state != PlayState.IDLE) {
                    val playing = state == PlayState.PLAYING
                    val pos = currentPositionMs()
                    startTrack(idx, play = false)
                    if (pos > 0) seek(pos)
                    if (playing) { sink.play(); setState(PlayState.PLAYING) }
                }
            }
            Cmd.Quit -> return false
        }
        return true
    }

    private fun nextIndex(userInitiated: Boolean): Int? {
        val cur = if (userInitiated) audibleIndex else decIndex
        return when {
            !userInitiated && repeat == RepeatMode.ONE -> cur
            cur + 1 < queue.size -> cur + 1
            repeat != RepeatMode.OFF -> 0
            else -> null
        }
    }

    /** Hard start: flush everything, open [index] from the beginning. */
    private fun startTrack(index: Int, play: Boolean) {
        generation++
        sink.pause(); sink.flush()
        boundaries.clear(); writtenFrames = 0; outLen = 0; outOff = 0; draining = false; pendingNext = null; eosSignalled = false
        if (!openDecoder(index, 0)) return
        audibleIndex = -1
        if (play) { sink.play(); setState(PlayState.PLAYING) } else setState(PlayState.PAUSED)
    }

    private fun seek(ms: Long) {
        val d = decoder
        val index = audibleIndex.takeIf { it >= 0 } ?: decIndex
        if (index !in queue.indices) return
        generation++
        val wasPlaying = state == PlayState.PLAYING
        sink.pause(); sink.flush()
        boundaries.clear(); writtenFrames = 0; outLen = 0; outOff = 0; draining = false; pendingNext = null; eosSignalled = false
        // The audible track may differ from the decoding one (gapless lookahead): reopen if so.
        if (d == null || decIndex != index) { if (!openDecoder(index, 0)) return }
        val dec = decoder!!
        val rate = dec.info.sampleRate
        val target = (ms.coerceAtLeast(0) * rate / 1000).let { if (dec.info.totalSamples > 0) it.coerceAtMost(dec.info.totalSamples - 1) else it }
        val start = dec.seek(target)
        skipFrames = (target - start).toInt()
        renderer?.reset()
        boundaries.clear()
        boundaries.addLast(Boundary(0, index, target, rate, dec.info.totalSamples, plan!!))
        if (audibleIndex != index) { audibleIndex = index; listener.onTrackChanged(index, queue[index], plan!!) }
        if (wasPlaying || state == PlayState.ENDED) { sink.play(); setState(PlayState.PLAYING) }
        reportPosition(force = true)
    }

    /** Opens [index] for decoding. Reopens the sink only if the output format changes. */
    private fun openDecoder(index: Int, sinkFrameAtStart: Long): Boolean {
        closeDecoder()
        val item = queue[index]
        return try {
            val dec = Decoders.open(item.open())
            val p = try { planFor(dec, negotiator) } catch (t: Throwable) { dec.close(); throw t }
            sourceLabels[item.id] = if (dec is com.fidelis.codec.dsd.DsdDecoder) "${dec.dsdName} · ${"%.4f".format(java.util.Locale.ROOT, dec.dsdRate / 1e6)} MHz"
                else "FLAC ${dec.info.bitsPerSample}-bit / ${"%.1f".format(java.util.Locale.ROOT, dec.info.sampleRate / 1000.0).removeSuffix(".0")} kHz"
            if (p.trackFormat != sinkFormat) {
                sink.open(p.trackFormat)
                sinkFormat = p.trackFormat
                if (state == PlayState.PLAYING) sink.play()
                writtenFrames = 0
                boundaries.clear()
            }
            decoder = dec; decIndex = index; plan = p
            val key = Triple(p, dec.info.bitsPerSample, dec.info.sampleRate)
            if (key != rendererKey || renderer == null) {
                renderer = if (p.mode == com.fidelis.audio.api.OutputMode.DSP) (dsp ?: error("DSP planned but no DSP renderer configured")).create(p, dec.info)
                    else PackingRenderer(dec.info.bitsPerSample, p.trackFormat)
                rendererKey = key
            }
            // The decoder's own processing (DSD conversion or DoP) comes first in the signal path.
            dspDescription = listOfNotNull(dec.description, renderer!!.description).joinToString(" · ").ifEmpty { null }
            skipFrames = 0
            boundaries.addLast(Boundary(if (boundaries.isEmpty()) 0 else sinkFrameAtStart, index, 0, dec.info.sampleRate, dec.info.totalSamples, p))
            true
        } catch (t: Throwable) {
            listener.onError(index, item, t)
            // Skip unplayable files rather than stopping the whole queue.
            val n = if (index + 1 < queue.size) index + 1 else null
            if (n != null && n != index) openDecoder(n, sinkFrameAtStart) else { setState(PlayState.ERROR); false }
        }
    }

    private fun closeDecoder() { runCatching { decoder?.close() }; decoder = null }

    /** Decode + write one chunk. Never blocks for long, so commands stay responsive. */
    private fun pump() {
        if (outOff < outLen) {
            val n = sink.write(out, outOff, outLen - outOff)
            outOff += n
            writtenFrames += n / renderer!!.bytesPerFrame
            if (n == 0) Thread.sleep(2)
            return
        }
        pendingNext?.let { n ->
            if (pendingNextFormat != sinkFormat && !eosSignalled) { sink.endOfStream(); eosSignalled = true }
            if (pendingNextFormat == sinkFormat || sink.pendingFrames() <= 0) { pendingNext = null; eosSignalled = false; openDecoder(n, writtenFrames) }
            else Thread.sleep(5)
            return
        }
        if (draining) {
            if (!eosSignalled) { sink.endOfStream(); eosSignalled = true }
            if (sink.pendingFrames() <= 0) { draining = false; setState(PlayState.ENDED); reportPosition(force = true) }
            else Thread.sleep(5)
            return
        }
        val dec = decoder ?: return
        val f = try { dec.decodeFrame() } catch (t: Throwable) {
            listener.onError(decIndex, queue.getOrNull(decIndex), t); null.also { finishTrack(dec, error = true) }; return
        }
        if (f == null) { finishTrack(dec, error = false); return }
        val from = skipFrames.coerceAtMost(f.blockSize)
        skipFrames -= from
        val count = f.blockSize - from
        if (count == 0) return
        val r = renderer!!
        val n = r.render(f, from, count)
        if (out.size < n) out = ByteArray(n)
        System.arraycopy(r.buffer(), 0, out, 0, n)
        outLen = n; outOff = 0
    }

    private fun finishTrack(dec: TrackDecoder, error: Boolean) {
        val idx = decIndex
        if (!error) listener.onTrackDecoded(idx, queue[idx], dec.md5Status)
        closeDecoder()
        val n = nextIndex(userInitiated = false)
        if (n == null) { draining = true; return }
        // Gapless when the format matches; otherwise the old stream plays out first (see pump).
        pendingNext = n
        pendingNextFormat = runCatching { Decoders.open(queue[n].open()).use { planFor(it, negotiator).trackFormat } }.getOrNull()
    }

    private fun currentPositionMs(): Long {
        val played = sink.playedFrames()
        val b = boundaries.lastOrNull { it.sinkFrame <= played } ?: return 0
        return b.positionMs(played)
    }

    private fun reportPosition(force: Boolean = false) {
        val now = System.currentTimeMillis()
        if (!force && now - lastPositionAt < positionIntervalMs) return
        lastPositionAt = now
        val played = sink.playedFrames()
        // Drop boundaries of tracks that have finished playing.
        while (boundaries.size > 1 && boundaries[1].sinkFrame <= played) boundaries.removeFirst()
        val b = boundaries.firstOrNull() ?: return
        if (b.index != audibleIndex) {
            audibleIndex = b.index
            listener.onTrackChanged(b.index, queue[b.index], b.plan)
        }
        val pos = b.positionMs(played).coerceAtLeast(0)
        val dur = if (b.totalSamples > 0) b.totalSamples * 1000 / b.rate else 0
        listener.onPosition(b.index, if (dur > 0) pos.coerceAtMost(dur) else pos, dur)
    }
}
