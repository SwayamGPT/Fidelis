package com.fidelis.playback

import com.fidelis.audio.api.FormatSpec
import com.fidelis.audio.api.OutputPlan
import com.fidelis.codec.flac.ByteSource
import com.fidelis.codec.flac.Decoders
import com.fidelis.codec.flac.TrackDecoder
import com.fidelis.codec.flac.Md5Status
import java.util.concurrent.LinkedBlockingQueue
import com.fidelis.audio.api.pipeline.EvidenceState as E
import com.fidelis.audio.api.pipeline.VerificationScope as S
import java.util.concurrent.TimeUnit

/** A playable local file. [open] is called on the engine thread. */
data class QueueItem(
    val id: String,
    val title: String,
    val artist: String = "",
    val album: String = "",
    /** Set for a track streamed from the network (spec §4, C7); null for local and cached files. */
    val stream: StreamingSource? = null,
    val open: () -> ByteSource,
)

/**
 * BUFFERING: waiting for data (not an error, never a skip). RETRY_REQUIRED: the source is very slow or
 * not responding; the transfer keeps going (C2). SOURCE_UNAVAILABLE: the source is known to be gone, or
 * the file failed its integrity check; Retry or skip (C7).
 */
enum class PlayState { IDLE, PLAYING, PAUSED, ENDED, ERROR, BUFFERING, RETRY_REQUIRED, SOURCE_UNAVAILABLE }

enum class StreamCondition { ACTIVE, RETRY_REQUIRED, UNAVAILABLE, INTEGRITY_FAILURE, COMPLETE }

/**
 * What the engine needs from a streamed track (C7). Implemented by the streaming layer; every call is
 * cheap and never blocks.
 */
interface StreamingSource {
    /** The header region is here, so opening the decoder will not wait on the network. */
    fun canOpen(): Boolean
    /**
     * Audio buffered ahead of the playhead ÷ the current buffer target; ≥ 1 means ready (C6).
     * [engineSeconds] is the audio the engine already holds (decoded, not yet played): the source
     * measures from its read position, which runs ahead of what is heard.
     */
    fun headroom(engineSeconds: Double = 0.0): Double
    fun condition(): StreamCondition
    /** A seek or flush: abandon reads of the current generation; the transfer continues (C1). */
    fun abandonReads()
    /** Start or keep the transfer for the next track (pre-buffering). */
    fun prefetch()
    /** Retry a stalled or lost source. */
    fun retry()
    /** No longer current or next: close it (C5 roles). */
    fun release()
}

enum class RepeatMode { OFF, ALL, ONE }

interface PlaybackListener {
    fun onState(state: PlayState) {}
    /** The audible track changed (fires when the DAC reaches it, not when decoding starts). */
    fun onTrackChanged(index: Int, item: QueueItem, plan: OutputPlan) {}
    fun onPosition(index: Int, positionMs: Long, durationMs: Long) {}
    /** Decode of a track finished; [md5] is VERIFIED only for a complete, unseeked, bit-exact decode. */
    fun onTrackDecoded(index: Int, item: QueueItem, md5: Md5Status) {}
    fun onError(index: Int, item: QueueItem?, error: Throwable) {}
    /** The queue was reordered or edited ([replaceQueue]); [index] is where the audible track now is. */
    fun onQueueChanged(items: List<QueueItem>, index: Int) {}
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
    /** Quality for resampling an output that refuses the source rate (not DSP mode). */
    private val resampleQuality: () -> com.fidelis.dsp.ResampleQuality = { com.fidelis.dsp.ResampleQuality.HIGH },
    /** Crossfade between same-format tracks, in ms (0 = off; on = processed). */
    private val crossfadeMs: () -> Int = { 0 },
    /** The user allows lowering DSP quality when processing cannot keep up (always disclosed). */
    private val adaptiveQuality: () -> Boolean = { false },
    /** Raises the engine threads' priority (platform-specific); true if granted. */
    private val raisePriority: () -> Boolean = { false },
    /**
     * Runs first on each audio thread the engine starts (the engine thread and every decode-ahead
     * thread), so the platform can give them real-time treatment from the start (Android:
     * urgent-audio priority and a CPU performance hint), not only after a dropout.
     */
    private val onAudioThread: (role: String) -> Unit = {},
    /** Time one decode took, in ns, and the audio it produced, in ns (for a CPU performance hint). */
    private val onDecodeWork: (workNs: Long, audioNs: Long) -> Unit = { _, _ -> },
    /** Platform facts for the report (thermal state, battery, wake lock). */
    private val environment: () -> Map<String, String> = { emptyMap() },
    /**
     * Loudness normalisation for a track when the user enabled it: (gain dB, "track"/"album"), or
     * null when off or not measured yet. Applied only on processed (DSP) paths.
     */
    private val loudness: (QueueItem) -> Pair<Double, String>? = { null },
    /** The user enabled normalisation (to report that a bit-perfect path bypasses it). */
    private val normalizeRequested: () -> Boolean = { false },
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
        data class ReplaceQueue(val items: List<QueueItem>) : Cmd
        data class InsertNext(val items: List<QueueItem>) : Cmd
        data class Append(val items: List<QueueItem>) : Cmd
        data object Stop : Cmd
        data object Reopen : Cmd
        data object ReleaseOutput : Cmd
        class After(val block: () -> Unit) : Cmd
        data object Reconfigure : Cmd
        data object Retry : Cmd
        data object Quit : Cmd
        class Report(val result: java.util.concurrent.CompletableFuture<com.fidelis.audio.api.pipeline.PlaybackReport?>) : Cmd
    }

    private val cmds = LinkedBlockingQueue<Cmd>()

    // ---- verification (observes the pipeline, never changes it) ----------------------------
    private val tap = com.fidelis.playback.pipeline.PipelineTap()
    /** The formatter's output layout while the formatter alone renders (lossless path), else null. */
    private var tapLayout: com.fidelis.audio.api.pipeline.PcmLayout? = null
    private class TrackMeta(
        val title: String,
        val caps: com.fidelis.codec.flac.DecoderCapabilities,
        val info: com.fidelis.codec.flac.StreamInfo,
        val label: String,
        val plan: OutputPlan,
        val negotiated: com.fidelis.audio.api.pipeline.Negotiated,
        val decoderTransforms: List<com.fidelis.audio.api.pipeline.Transformation>,
        val dsp: String?,
    ) { var md5: Md5Status? = null }
    private val meta = HashMap<Int, TrackMeta>()

    // ---- decode-ahead, crossfade, watchdog ----------------------------------------------------
    private var ahead: com.fidelis.playback.pipeline.DecodeAhead? = null
    private var aheadBlocks = 16
    private var crossfade: com.fidelis.playback.pipeline.Crossfade? = null
    private val watchdog = com.fidelis.playback.pipeline.Watchdog()
    private var renderNanos = 0L
    private var renderFrames = 0L
    private var starvedSinceCheck = false
    private var lastWatch = 0L
    private var lastEmptyPolls = 0L
    @Volatile private var qualityLowered = false
    private var transportOpens = 0
    private var formatGapStart = 0L
    private var lastFormatGapMs: Long? = null
    private var priorityRaised: Boolean? = null

    private fun startAhead(dec: TrackDecoder) {
        ahead?.stop()
        ahead = com.fidelis.playback.pipeline.DecodeAhead(dec, aheadBlocks, onStart = { onAudioThread("decode") }, onWork = onDecodeWork).start()
    }
    /** The output failed; it is reopened before playing again. */
    private var outputFault = false
    private fun sinkFlush() { sink.flush(); tap.reset(); crossfade?.reset() }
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
    private data class Boundary(val sinkFrame: Long, val index: Int, val startSample: Long, val rate: Int, val totalSamples: Long, val plan: OutputPlan, val timeScale: Double = 1.0) {
        val sinkRate: Int get() = plan.trackFormat.sampleRate
        fun positionMs(played: Long) = startSample * 1000 / rate + ((played - sinkFrame) * 1000 * timeScale / sinkRate).toLong()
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

    // ---- streaming (C7) -----------------------------------------------------------------------
    /** A streamed track whose header has not arrived: (index, sink frame at its start). */
    private var waitingOpen: Pair<Int, Long>? = null
    /** A seek requested while [waitingOpen]. */
    private var pendingSeekMs: Long? = null
    /** Streams the engine holds open (current, next, waiting); others are released. */
    private val heldStreams = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<StreamingSource, Boolean>())
    private var prefetchedFor = -1
    private val streamStates = setOf(PlayState.BUFFERING, PlayState.RETRY_REQUIRED, PlayState.SOURCE_UNAVAILABLE)
    private fun streamOf(i: Int): StreamingSource? = queue.getOrNull(i)?.stream
    private fun ready(s: StreamingSource) = s.condition() == StreamCondition.COMPLETE || (s.condition() == StreamCondition.ACTIVE && s.headroom(engineSeconds()) >= 1.0)

    /** Audio the engine holds for the current track: decoded and queued, plus what the sink has not played. */
    private fun engineSeconds(): Double {
        val rate = decoder?.info?.sampleRate ?: return 0.0
        if (rate <= 0) return 0.0
        return ((ahead?.queuedFrames ?: 0L) + sink.pendingFrames()).toDouble() / rate
    }

    /** Plays now if the source is ready; otherwise waits in BUFFERING (C7: never a decoder error). */
    private fun wantPlay() {
        val s = streamOf(waitingOpen?.first ?: decIndex)
        if (waitingOpen != null || (s != null && !ready(s))) { sink.pause(); setState(PlayState.BUFFERING); return }
        sink.play(); setState(PlayState.PLAYING)
    }

    /** Releases the streams that are no longer current, next or waiting. */
    private fun manageStreams() {
        val keep = listOfNotNull(audibleIndex.takeIf { it >= 0 }, decIndex.takeIf { it >= 0 }, waitingOpen?.first, pendingNext,
            if (queue.isNotEmpty() && decIndex >= 0) nextIndex(false) else null).mapNotNull { streamOf(it) }
            .let { java.util.Collections.newSetFromMap(java.util.IdentityHashMap<StreamingSource, Boolean>()).apply { addAll(it) } }
        for (s in heldStreams.toList()) if (s !in keep) { runCatching { s.release() }; heldStreams.remove(s) }
        heldStreams.addAll(keep)
    }

    private fun releaseAllStreams() { for (s in heldStreams.toList()) runCatching { s.release() }; heldStreams.clear(); prefetchedFor = -1 }

    /** BUFFERING, RETRY_REQUIRED, SOURCE_UNAVAILABLE: wait for the stream, then play (engine thread). */
    private fun bufferTick() {
        val idx = waitingOpen?.first ?: decIndex
        val s = streamOf(idx) ?: run { wantPlay(); return }
        when (s.condition()) {
            StreamCondition.UNAVAILABLE, StreamCondition.INTEGRITY_FAILURE -> {
                val w = waitingOpen
                if (w != null) {
                    // Nothing of this track played yet (e.g. the next track at a transition): skip it with a
                    // notice, like an unplayable file; the queue goes on (C7).
                    waitingOpen = null; pendingSeekMs = null
                    listener.onError(w.first, queue[w.first], java.io.IOException("stream unavailable: skipped"))
                    val n = if (w.first + 1 < queue.size) w.first + 1 else null
                    if (n == null) { setState(PlayState.ERROR); return }
                    if (!openDecoder(n, w.second)) return
                    if (decoder != null && audibleIndex < 0) { audibleIndex = n; listener.onTrackChanged(n, queue[n], plan!!) }
                    return
                }
                sink.pause(); setState(PlayState.SOURCE_UNAVAILABLE); return
            }
            StreamCondition.RETRY_REQUIRED -> { sink.pause(); setState(PlayState.RETRY_REQUIRED); return }
            else -> {}
        }
        waitingOpen?.let { (i, at) ->
            if (!s.canOpen()) { setState(PlayState.BUFFERING); return }
            waitingOpen = null
            if (!openDecoder(i, at)) return
            if (decoder == null) return
            if (audibleIndex < 0) { audibleIndex = i; listener.onTrackChanged(i, queue[i], plan!!) }
            pendingSeekMs?.let { ms -> pendingSeekMs = null; seek(ms, intendPlay = true); return }
        }
        if (ready(s)) { sink.play(); setState(PlayState.PLAYING) } else setState(PlayState.BUFFERING)
    }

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

    /**
     * Replaces the queue without interrupting playback (shuffle, reorder, remove, play next, add).
     * The playing track keeps playing; tracks already decoded ahead stay right after it, so gapless
     * output is never cut. Items are matched by [QueueItem.id]. The final order is reported
     * through [PlaybackListener.onQueueChanged].
     */
    fun replaceQueue(items: List<QueueItem>) = cmds.put(Cmd.ReplaceQueue(items.toList()))
    /**
     * "Play next": inserts [items] right after the track playing now, as the engine itself knows it
     * (a caller's copy of the index can be stale, which used to put the tracks before the current one,
     * where they never played). Tracks already handed to the gapless pipeline stay first.
     */
    fun insertNext(items: List<QueueItem>) = cmds.put(Cmd.InsertNext(items.toList()))
    /** "Add to queue": appends [items] to the engine's own queue. */
    fun append(items: List<QueueItem>) = cmds.put(Cmd.Append(items.toList()))
    fun stop() = cmds.put(Cmd.Stop)
    /**
     * The output device changed: re-negotiate and reopen the sink, keep the position, stay
     * paused. Nothing is played through a route that was chosen for another device.
     */
    fun reopen() = cmds.put(Cmd.Reopen)
    /**
     * While not playing: closes the output so other apps can use the device (for example a USB DAC
     * Fidelis drives directly), without reopening it. The next play reopens it at the same
     * position. Ignored while playing.
     */
    fun releaseOutput() = cmds.put(Cmd.ReleaseOutput)
    /** Runs [block] on the engine thread once every command sent before it has been handled (e.g. the output closed). */
    fun afterCommands(block: () -> Unit) = cmds.put(Cmd.After(block))
    /** Retry the current stream (RETRY_REQUIRED or SOURCE_UNAVAILABLE): reopens it at the same position. */
    fun retry() = cmds.put(Cmd.Retry)
    /** DSP settings changed: re-plan and rebuild the renderer at the current position; keeps playing if it was. */
    fun reconfigure() = cmds.put(Cmd.Reconfigure)
    /** Clipping and peak of the active DSP path (null when bit-perfect). */
    fun dspReport(): com.fidelis.dsp.DspReport? = (renderer as? DspRenderer)?.report()
    override fun close() { cmds.put(Cmd.Quit); thread.join(3000) }

    /**
     * The playback report for the segment playing now (built on the engine thread, so every
     * counter is consistent), or null when nothing is open or the engine did not answer.
     */
    fun report(timeoutMs: Long = 2000): com.fidelis.audio.api.pipeline.PlaybackReport? {
        val f = java.util.concurrent.CompletableFuture<com.fidelis.audio.api.pipeline.PlaybackReport?>()
        cmds.put(Cmd.Report(f))
        return runCatching { f.get(timeoutMs, TimeUnit.MILLISECONDS) }.getOrNull()
    }

    private fun loudnessNote(): Map<String, String> {
        if (!normalizeRequested()) return emptyMap()
        val item = queue.getOrNull(audibleIndex) ?: return emptyMap()
        val l = loudness(item)
        val text = when {
            renderer !is DspRenderer || plan?.mode != com.fidelis.audio.api.OutputMode.DSP -> "bypassed: this path is bit-perfect (turn on processing to normalise)"
            l == null -> "not measured yet (scanning in the background)"
            else -> "%+.1f dB (%s gain to -18 LUFS, capped at -1 dBTP)".format(java.util.Locale.ROOT, l.first, l.second)
        }
        return mapOf("loudness normalisation" to text)
    }

    /** At a track end: the crossfade keeps its tail for the next track, or releases it to be written. */
    private fun releaseCrossfade(nextSameFormat: Boolean) {
        val cf = crossfade ?: return
        val k = cf.trackEnded(nextSameFormat)
        if (k > 0) { if (out.size < k) out = ByteArray(k); System.arraycopy(cf.result(), 0, out, 0, k); outLen = k; outOff = 0 }
    }

    /** The watchdog: every 2 s, diagnose any starvation and apply bounded strategies. */
    private fun watch() {
        if (state == PlayState.PLAYING && !draining && pendingNext == null && writtenFrames > (sinkFormat?.sampleRate ?: 44100) && sink.pendingFrames() <= 0)
            starvedSinceCheck = true
        val now = System.nanoTime()
        if (now - lastWatch < 2_000_000_000L) return
        lastWatch = now
        val rate = decoder?.info?.sampleRate ?: return
        val a = ahead
        val emptyDelta = (a?.emptyPolls ?: 0L) - lastEmptyPolls
        lastEmptyPolls = a?.emptyPolls ?: 0L
        val dspRt = if (renderFrames == 0L || renderer !is DspRenderer) 0.0 else renderNanos / (renderFrames * 1e9 / rate)
        for (act in watchdog.evaluate(starvedSinceCheck, a?.realtimeFactor(rate) ?: 0.0, dspRt, emptyDelta, adaptiveQuality())) when (act) {
            "prefetch" -> aheadBlocks = 32
            "lower-quality" -> { qualityLowered = true; rendererKey = null }
            "raise-priority" -> priorityRaised = raisePriority()
        }
        starvedSinceCheck = false
    }

    private fun buildReport(): com.fidelis.audio.api.pipeline.PlaybackReport? {
        val idx = audibleIndex.takeIf { it in meta } ?: decIndex
        val m = meta[idx] ?: return null
        val tt = sink as? com.fidelis.playback.pipeline.TransportTap
        val grant = tt?.grant()
        val checks = mutableListOf<com.fidelis.audio.api.pipeline.Check>()
        fun check(s: com.fidelis.audio.api.pipeline.VerificationScope, e: com.fidelis.audio.api.pipeline.EvidenceState, d: String) { checks += com.fidelis.audio.api.pipeline.Check(s, e, d) }
        val isFlac = m.caps.integrity == com.fidelis.codec.flac.IntegrityCapability.MD5_AND_FRAME_CRC
        when {
            !isFlac -> check(S.FILE_INTEGRITY, E.UNKNOWN, "${m.caps.codec} has no checksum: ${m.caps.integrity.label}")
            m.md5 == Md5Status.VERIFIED -> check(S.FILE_INTEGRITY, E.VERIFIED, "MD5 of the decoded audio matches the file")
            m.md5 == Md5Status.MISMATCH -> check(S.FILE_INTEGRITY, E.FAILED, "MD5 of the decoded audio does not match the file")
            m.md5 == Md5Status.NOT_PRESENT -> check(S.FILE_INTEGRITY, E.UNKNOWN, "the file carries no MD5; every frame CRC passed")
            else -> check(S.FILE_INTEGRITY, E.ASSUMED, "every frame CRC so far passed; the MD5 is compared after a complete, unseeked decode")
        }
        val dsdMode = m.decoderTransforms.firstOrNull()
        when {
            isFlac -> check(S.DECODED_PCM, E.VERIFIED, "every decoded frame passed its CRC; decoder ${m.caps.decoder} ${m.caps.version} is deterministic")
            // DSD rules: no checksum exists. DoP is a repacking (payload = source DSD bytes, markers
            // alternating), tested against fixtures in CI; a conversion is reported by its configuration.
            dsdMode is com.fidelis.audio.api.pipeline.Transformation.DopEncapsulation -> when {
                tap.dopPayloadMismatches > 0 || tap.dopMarkerErrors > 0 -> check(S.DECODED_PCM, E.FAILED,
                    "DoP check failed: ${tap.dopPayloadMismatches} block(s) whose payload differs from the source DSD bytes, ${tap.dopMarkerErrors} marker error(s)")
                tap.dopFramesChecked > 0 -> check(S.DECODED_PCM, E.VERIFIED,
                    "DoP payload of ${tap.dopFramesChecked} frames equals the source DSD bytes (CRC32C per block); 05/FA markers alternate" +
                        (if (tap.dopFramesUnchecked > 0) " (${tap.dopFramesUnchecked} frames after a seek were checked for markers only)" else ""))
                else -> check(S.DECODED_PCM, E.UNKNOWN, "DoP: nothing checked in this segment yet")
            }
            dsdMode is com.fidelis.audio.api.pipeline.Transformation.DsdToPcm ->
                check(S.DECODED_PCM, E.SUPPORTED, "DSD converted to PCM: ${dsdMode.detail} (filter response and golden output tested in CI)")
            else -> check(S.DECODED_PCM, E.UNKNOWN, "no checksum to compare the decode with (${m.caps.sampleFormat})")
        }
        when {
            tap.decodedSamples == 0L && tap.measured -> check(S.BACKEND_INPUT, E.UNKNOWN, "nothing rendered in this segment yet")
            !tap.measured -> check(S.BACKEND_INPUT, E.UNKNOWN, "processed segment: sample equivalence does not apply")
            tap.equivalent() -> check(S.BACKEND_INPUT, E.VERIFIED, "%d decoded samples equal the samples recovered from the bytes handed to the output (CRC32C %08x, layout %s)".format(
                tap.decodedSamples, tap.decodedCrc(), m.negotiated.targetLayout.label))
            else -> check(S.BACKEND_INPUT, E.FAILED, "decoded and delivered samples differ (CRC32C %08x vs %08x, %d vs %d samples)".format(
                tap.decodedCrc(), tap.formattedCrc(), tap.decodedSamples, tap.formattedSamples))
        }
        val handed = tap.handedDigest()
        val sub = tt?.submitted()
        when {
            tt == null -> check(S.HOST_SUBMISSION, E.UNKNOWN, "this output does not report what it submits")
            sub == null -> check(S.HOST_SUBMISSION, E.UNKNOWN, "this output changes the samples before submitting them (see processing)")
            // The engine's side was not counted for this segment (its counter restarted without the
            // output's): nothing was compared, so nothing is claimed either way.
            handed.bytes == 0L && sub.bytes > 0 -> check(S.HOST_SUBMISSION, E.UNKNOWN, "not evaluated in this segment (the engine's count restarted; %d bytes submitted)".format(sub.bytes))
            sub == handed -> check(S.HOST_SUBMISSION, E.VERIFIED, "the %d bytes submitted equal the bytes handed over (CRC32C %08x)".format(sub.bytes, sub.crc))
            else -> check(S.HOST_SUBMISSION, E.FAILED, "submitted %d bytes (CRC32C %08x), handed %d bytes (CRC32C %08x)".format(sub.bytes, sub.crc, handed.bytes, handed.crc))
        }
        val tc = tt?.transportChecks().orEmpty()
        checks += tc
        if (tc.none { it.scope == S.TRANSFER_COMPLETION }) check(S.TRANSFER_COMPLETION, E.UNKNOWN, "this output does not report transfer completion")
        check(S.DAC_RECEPTION, E.UNKNOWN, "not verifiable in software without the DAC's acknowledgement or a measurement")
        val processing = m.decoderTransforms + m.negotiated.transformations.filter { !it.lossless || it is com.fidelis.audio.api.pipeline.Transformation.Repack } +
            listOfNotNull(m.dsp?.let { com.fidelis.audio.api.pipeline.Transformation.Other(it, lossless = false) }).filter { m.negotiated.transformations.none { t -> t is com.fidelis.audio.api.pipeline.Transformation.Other } } +
            tt?.transformations().orEmpty() +
            listOfNotNull(crossfade?.let { com.fidelis.audio.api.pipeline.Transformation.Other("crossfade ${it.frames * 1000L / m.info.sampleRate} ms at track changes", lossless = false) })
        val src = com.fidelis.audio.api.pipeline.SourceReport(m.caps.codec, m.info.sampleRate, m.info.bitsPerSample, m.info.channels,
            "${m.caps.decoder} ${m.caps.version}", m.caps.deterministic, m.caps.crossPlatformDeterministic, m.caps.integrity.label, m.caps.seek.name.lowercase().replace('_', '-'), m.label)
        val rate = m.info.sampleRate
        val transport = linkedMapOf("handed" to "${handed.bytes} B") + tt?.transportStats().orEmpty() + linkedMapOf(
            "decode-ahead" to "${ahead?.let { "%.2f×".format(java.util.Locale.ROOT, it.realtimeFactor(rate)) } ?: "-"} of real time, $aheadBlocks blocks",
            "processing cost" to if (renderFrames == 0L) "-" else "%.3f× real time".format(java.util.Locale.ROOT, renderNanos / (renderFrames * 1e9 / rate)),
            "decoder delay/padding" to "${m.caps.delayFrames}/${m.caps.paddingFrames} frames" + if (m.caps.delayFrames == 0 && m.caps.paddingFrames == 0) " (${m.caps.codec}: none)" else " (removed)",
            "transport opens" to "$transportOpens this session" + (lastFormatGapMs?.let { ", last format change gap $it ms" } ?: ""),
            "watchdog" to (if (watchdog.starvations == 0L) "no underrun" else "${watchdog.starvations} starvation(s): ${watchdog.cause.label}" +
                (if (watchdog.actions.isNotEmpty()) " · applied: ${watchdog.actions.joinToString()}" else "") +
                (priorityRaised?.let { if (it) " · priority raised" else " · priority raise refused" } ?: "") +
                (if (qualityLowered) " · DSP quality lowered (allowed in settings)" else "")),
        ) + environment() + loudnessNote()
        return com.fidelis.audio.api.pipeline.PlaybackReport(m.title, src, processing, m.plan.mode.label, grant, m.negotiated.targetLayout, transport, checks,
            com.fidelis.audio.api.pipeline.PlaybackReport.assess(processing, checks, grant?.backend))
    }

    // ---- engine thread ---------------------------------------------------------------------
    private fun loop() {
        runCatching { onAudioThread("engine") }
        try {
            while (true) {
                val wait = when (state) { PlayState.PLAYING -> 0L; in streamStates -> 20L; else -> positionIntervalMs }
                val c = if (wait == 0L) cmds.poll() else cmds.poll(wait, TimeUnit.MILLISECONDS)
                try {
                    if (c != null) { if (!handle(c)) break; continue }
                    if (state == PlayState.PLAYING) pump() else if (state in streamStates) bufferTick()
                    reportPosition()
                } catch (t: Throwable) {
                    // An output fault pauses playback (never reroutes); the next play reopens the
                    // output at the same position. The engine thread keeps running.
                    listener.onError(audibleIndex.takeIf { it in queue.indices } ?: decIndex, queue.getOrNull(decIndex), t)
                    runCatching { sink.pause() }
                    outputFault = true
                    setState(PlayState.PAUSED)
                }
            }
        } finally {
            closeDecoder()
            releaseAllStreams()
            runCatching { sink.close() }
        }
    }

    private fun setState(s: PlayState) { if (s != state) { state = s; listener.onState(s) } }

    private fun handle(c: Cmd): Boolean {
        when (c) {
            is Cmd.SetQueue -> { queue = c.items; startTrack(c.start.coerceIn(0, (queue.size - 1).coerceAtLeast(0)), c.play) }
            is Cmd.Jump -> if (c.index in queue.indices) startTrack(c.index, true)
            Cmd.Play -> when (state) {
                PlayState.PAUSED -> if (outputFault) {
                    outputFault = false
                    handle(Cmd.Reopen)
                    sink.play(); setState(PlayState.PLAYING)
                } else wantPlay()
                PlayState.ENDED, PlayState.IDLE -> if (queue.isNotEmpty()) startTrack(if (audibleIndex in queue.indices) audibleIndex else 0, true)
                PlayState.RETRY_REQUIRED, PlayState.SOURCE_UNAVAILABLE -> handle(Cmd.Retry)
                else -> {}
            }
            Cmd.Pause -> if (state == PlayState.PLAYING || state in streamStates) { sink.pause(); setState(PlayState.PAUSED) }
            Cmd.Retry -> {
                val idx = waitingOpen?.first ?: decIndex
                streamOf(idx)?.let { s ->
                    // The decoder reads through the old handle: close it, retry the source, then reopen the
                    // decoder on the new one at the same position (applied once the header is here).
                    val pos = if (waitingOpen == null) currentPositionMs() else pendingSeekMs ?: 0
                    val at = waitingOpen?.second ?: 0
                    generation++
                    sink.pause(); sinkFlush()
                    closeDecoder()
                    s.retry()
                    boundaries.clear(); writtenFrames = 0; outLen = 0; outOff = 0; draining = false; pendingNext = null; eosSignalled = false
                    waitingOpen = idx to at; decIndex = idx; pendingSeekMs = pos
                    setState(PlayState.BUFFERING)
                }
            }
            is Cmd.Seek -> seek(c.ms)
            Cmd.Next -> nextIndex(userInitiated = true)?.let { startTrack(it, state != PlayState.PAUSED) }
            Cmd.Previous -> {
                // Like every player: restart the track unless we are within the first 3 s.
                if (currentPositionMs() > 3000 || audibleIndex <= 0) seek(0) else startTrack(audibleIndex - 1, true)
            }
            is Cmd.Repeat -> repeat = c.mode
            is Cmd.ReplaceQueue -> replace(c.items)
            is Cmd.InsertNext -> {
                val cur = audibleIndex.takeIf { it in queue.indices } ?: decIndex.takeIf { it in queue.indices } ?: -1
                replace(QueueOrder.playNext(queue, cur, c.items))
            }
            is Cmd.Append -> replace(queue + c.items)
            is Cmd.Report -> c.result.complete(runCatching { buildReport() }.getOrNull())
            Cmd.Stop -> { generation++; sink.pause(); sinkFlush(); closeDecoder(); boundaries.clear(); pendingNext = null; draining = false; eosSignalled = false
                waitingOpen = null; pendingSeekMs = null; releaseAllStreams(); setState(PlayState.IDLE) }
            is Cmd.After -> runCatching { c.block() }
            Cmd.ReleaseOutput -> if (state != PlayState.PLAYING && sinkFormat != null) {
                sink.pause(); sink.close(); sinkFormat = null
                tap.reset() // the next output starts its own byte counts; keep both sides of check 4a in step
                if (state == PlayState.PAUSED) outputFault = true // reopened (and re-cued) on the next play
            }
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

    private fun replace(items: List<QueueItem>) {
        val old = queue
        if (old.isEmpty() || audibleIndex !in old.indices) {
            queue = items
            listener.onQueueChanged(queue, audibleIndex.coerceAtMost(queue.size - 1))
            return
        }
        // Items already in the pipeline: the audible one, any later boundaries, the decoding one, the pending next.
        val committed = (listOf(audibleIndex) + boundaries.map { it.index } + listOfNotNull(decIndex.takeIf { it >= 0 }, pendingNext))
            .filter { it in old.indices }.distinct().map { old[it] }
        val ids = committed.map { it.id }.toSet()
        val rest = items.filter { it.id !in ids }
        val anchor = items.indexOfFirst { it.id == old[audibleIndex].id }.let { if (it < 0) 0 else items.take(it).count { x -> x.id !in ids } }
        val next = rest.take(anchor) + committed + rest.drop(anchor)
        val pos = HashMap<String, Int>(); next.forEachIndexed { i, q -> pos.putIfAbsent(q.id, i) }
        fun map(i: Int): Int = old.getOrNull(i)?.let { pos[it.id] } ?: -1
        val newMeta = HashMap<Int, TrackMeta>(); meta.forEach { (k, v) -> map(k).takeIf { it >= 0 }?.let { newMeta[it] = v } }
        meta.clear(); meta.putAll(newMeta)
        val bs = boundaries.map { it.copy(index = map(it.index)) }
        boundaries.clear(); boundaries.addAll(bs)
        decIndex = if (decIndex >= 0) map(decIndex) else decIndex
        pendingNext = pendingNext?.let { map(it) }
        audibleIndex = map(audibleIndex)
        queue = next
        listener.onQueueChanged(queue, audibleIndex)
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
        sink.pause(); sinkFlush()
        boundaries.clear(); writtenFrames = 0; outLen = 0; outOff = 0; draining = false; pendingNext = null; eosSignalled = false
        waitingOpen = null; pendingSeekMs = null; prefetchedFor = -1
        if (!openDecoder(index, 0)) return
        audibleIndex = -1
        manageStreams()
        if (play) wantPlay() else setState(PlayState.PAUSED)
    }

    private fun seek(ms: Long, intendPlay: Boolean = false) {
        if (waitingOpen != null) { pendingSeekMs = ms; return } // applied once the header is here
        val d = decoder
        val index = audibleIndex.takeIf { it >= 0 } ?: decIndex
        if (index !in queue.indices) return
        generation++
        val wasPlaying = intendPlay || state == PlayState.PLAYING || state in streamStates
        streamOf(index)?.abandonReads() // reads of the old position stop; the transfer continues (C1)
        sink.pause(); sinkFlush()
        boundaries.clear(); writtenFrames = 0; outLen = 0; outOff = 0; draining = false; pendingNext = null; eosSignalled = false
        // The audible track may differ from the decoding one (gapless lookahead): reopen if so.
        if (d == null || decIndex != index) { if (!openDecoder(index, 0)) return }
        if (decoder == null) { pendingSeekMs = ms; if (wasPlaying) setState(PlayState.BUFFERING); return }
        val dec = decoder!!
        val rate = dec.info.sampleRate
        val target = (ms.coerceAtLeast(0) * rate / 1000).let { if (dec.info.totalSamples > 0) it.coerceAtMost(dec.info.totalSamples - 1) else it }
        ahead?.stop()
        val start = dec.seek(target)
        startAhead(dec)
        skipFrames = (target - start).toInt()
        renderer?.reset()
        crossfade?.reset()
        boundaries.clear()
        boundaries.addLast(Boundary(0, index, target, rate, dec.info.totalSamples, plan!!, (renderer as? DspRenderer)?.timeScale ?: 1.0))
        if (audibleIndex != index) { audibleIndex = index; listener.onTrackChanged(index, queue[index], plan!!) }
        if (wasPlaying || state == PlayState.ENDED) wantPlay()
        reportPosition(force = true)
    }

    /** Opens [index] for decoding. Reopens the sink only if the output format changes. */
    private fun openDecoder(index: Int, sinkFrameAtStart: Long): Boolean {
        closeDecoder()
        val item = queue[index]
        item.stream?.let { s ->
            heldStreams += s
            if (!s.canOpen()) {
                // The header is still on its way: wait (BUFFERING) without blocking the engine thread.
                waitingOpen = index to sinkFrameAtStart; decIndex = index
                if (state == PlayState.PLAYING) { sink.pause(); setState(PlayState.BUFFERING) }
                return true
            }
        }
        return try {
            val dec = Decoders.open(item.open())
            val p = try { planFor(dec, negotiator) } catch (t: Throwable) { dec.close(); throw t }
            sourceLabels[item.id] = if (dec is com.fidelis.codec.dsd.DsdDecoder) "${dec.dsdName} · ${"%.4f".format(java.util.Locale.ROOT, dec.dsdRate / 1e6)} MHz"
                else "${dec.capabilities.codec} ${dec.info.bitsPerSample}-bit${if (dec.info.bitsPerSample <= 8) " (in 16)" else ""} / ${"%.1f".format(java.util.Locale.ROOT, dec.info.sampleRate / 1000.0).removeSuffix(".0")} kHz"
            if (p.trackFormat != sinkFormat) {
                sink.open(p.trackFormat)
                transportOpens++
                tap.reset()
                crossfade = null
                sinkFormat = p.trackFormat
                if (state == PlayState.PLAYING) sink.play()
                writtenFrames = 0
                boundaries.clear()
            }
            decoder = dec; decIndex = index; plan = p
            val key = Triple(p, dec.info.bitsPerSample, dec.info.sampleRate)
            if (key != rendererKey || renderer == null) {
                renderer = when {
                    p.mode == com.fidelis.audio.api.OutputMode.DSP -> (dsp ?: error("DSP planned but no DSP renderer configured"))
                        .create(p, dec.info, loudness(queue[index])?.first)
                    // The output refuses the source rate (e.g. direct USB): resample only, nothing else.
                    p.trackFormat.sampleRate != dec.info.sampleRate -> DspRenderer(com.fidelis.dsp.DspChain(
                        com.fidelis.dsp.DspSettings(enabled = true, outputRate = p.trackFormat.sampleRate,
                            quality = if (qualityLowered) com.fidelis.dsp.ResampleQuality.STANDARD else resampleQuality()),
                        dec.info.sampleRate, dec.info.channels, dec.info.bitsPerSample), p.trackFormat)
                    else -> PackingRenderer(dec.info.bitsPerSample, p.trackFormat)
                }
                rendererKey = key
            }
            // The decoder's own processing (DSD conversion or DoP) comes first in the signal path.
            dspDescription = listOfNotNull(dec.description, renderer!!.description).joinToString(" · ").ifEmpty { null }
            val neg = com.fidelis.audio.api.pipeline.FormatNegotiator.negotiate(dec.info.bitsPerSample, dec.info.channels, dec.info.sampleRate, p)
            tapLayout = if (renderer is PackingRenderer && neg.formatterOnly) neg.targetLayout else null
            val decT = (dec as? com.fidelis.codec.dsd.DsdDecoder)?.let { d ->
                listOf(if (d.mode == com.fidelis.codec.dsd.DsdDecoder.Mode.Dop) com.fidelis.audio.api.pipeline.Transformation.DopEncapsulation(d.description)
                    else com.fidelis.audio.api.pipeline.Transformation.DsdToPcm(d.description))
            }.orEmpty()
            meta[index] = TrackMeta(item.title, dec.capabilities, dec.info, sourceLabels[item.id] ?: dec.capabilities.codec, p, neg, decT,
                (renderer as? DspRenderer)?.description)
            if (meta.size > 64) meta.keys.filter { it != index && it != audibleIndex }.take(meta.size - 64).forEach { meta.remove(it) }
            val cfMs = crossfadeMs()
            val layout = com.fidelis.audio.api.pipeline.PcmLayout.of(p.trackFormat)
            crossfade = if (cfMs > 0)
                crossfade?.takeIf { it.frames == p.trackFormat.sampleRate * cfMs / 1000 } ?: com.fidelis.playback.pipeline.Crossfade(layout, p.trackFormat.sampleRate * cfMs / 1000)
                else null
            startAhead(dec)
            skipFrames = 0
            manageStreams()
            boundaries.addLast(Boundary(if (boundaries.isEmpty()) 0 else sinkFrameAtStart, index, 0, dec.info.sampleRate, dec.info.totalSamples, p,
                (renderer as? DspRenderer)?.timeScale ?: 1.0))
            true
        } catch (t: Throwable) {
            // The output, not the file, failed: pause (the loop handles it), never skip or reroute.
            if (t is OutputUnavailableException) throw t
            listener.onError(index, item, t)
            // Skip unplayable files rather than stopping the whole queue.
            val n = if (index + 1 < queue.size) index + 1 else null
            if (n != null && n != index) openDecoder(n, sinkFrameAtStart) else { setState(PlayState.ERROR); false }
        }
    }

    private fun closeDecoder() { ahead?.stop(); ahead = null; runCatching { decoder?.close() }; decoder = null }

    /** Decode + write one chunk. Never blocks for long, so commands stay responsive. */
    private fun pump() {
        watch()
        if (outOff < outLen) {
            val n = sink.write(out, outOff, outLen - outOff)
            tap.onHanded(out, outOff, n)
            if (n > 0 && formatGapStart > 0) { lastFormatGapMs = (System.nanoTime() - formatGapStart) / 1_000_000; formatGapStart = 0 }
            outOff += n
            writtenFrames += n / renderer!!.bytesPerFrame
            if (n == 0) Thread.sleep(2)
            return
        }
        pendingNext?.let { n ->
            if (pendingNextFormat != sinkFormat && !eosSignalled) { sink.endOfStream(); eosSignalled = true }
            if (pendingNextFormat == sinkFormat || sink.pendingFrames() <= 0) {
                if (pendingNextFormat != sinkFormat) formatGapStart = System.nanoTime()
                pendingNext = null; eosSignalled = false; openDecoder(n, writtenFrames)
            }
            else Thread.sleep(5)
            return
        }
        if (draining) {
            if (!eosSignalled) { sink.endOfStream(); eosSignalled = true }
            if (sink.pendingFrames() <= 0) { draining = false; setState(PlayState.ENDED); reportPosition(force = true) }
            else Thread.sleep(5)
            return
        }
        // Nothing to decode while "playing" (e.g. after an output fault): wait, never spin a core.
        val dec = decoder ?: run { Thread.sleep(10); return }
        val a = ahead ?: run { Thread.sleep(10); return }
        val polled = a.poll(2)
        val cur = streamOf(decIndex)
        if (polled == null) {
            // Out of decoded audio on a stream that is not ready: BUFFERING (C7), never an underrun fault.
            if (cur != null && !ready(cur) && sink.pendingFrames() < (sinkFormat?.sampleRate ?: 44100) / 10) {
                // A fade in progress is abandoned (its mixed part still plays); outside a fade nothing is dropped.
                crossfade?.abandon()?.takeIf { it > 0 }?.let { k -> if (out.size < k) out = ByteArray(k); System.arraycopy(crossfade!!.result(), 0, out, 0, k); outLen = k; outOff = 0 }
                sink.pause(); setState(PlayState.BUFFERING)
            }
            return
        }
        // Pre-buffer the next track's stream once the current source is healthy (C7).
        val nx = nextIndex(false)
        if (nx != null && nx != prefetchedFor && (cur == null || ready(cur))) {
            prefetchedFor = nx
            streamOf(nx)?.let { heldStreams += it; runCatching { it.prefetch() } }
        }
        val f = when (val item: com.fidelis.playback.pipeline.DecodeAhead.Item = polled) {
            is com.fidelis.playback.pipeline.DecodeAhead.End -> { finishTrack(dec, error = false); return }
            is com.fidelis.playback.pipeline.DecodeAhead.Failed -> {
                // A read cancelled under the decoder (not by the engine, which stops decode-ahead first): the
                // stream needs a retry; shown, never silently ignored.
                if (cur != null && item.error is java.io.InterruptedIOException) { sink.pause(); setState(PlayState.RETRY_REQUIRED); return }
                // A stream that is lost, stalled or failed its integrity check: wait for Retry, never skip (C7).
                if (cur != null && cur.condition() != StreamCondition.ACTIVE && cur.condition() != StreamCondition.COMPLETE) {
                    listener.onError(decIndex, queue.getOrNull(decIndex), item.error)
                    sink.pause(); setState(if (cur.condition() == StreamCondition.RETRY_REQUIRED) PlayState.RETRY_REQUIRED else PlayState.SOURCE_UNAVAILABLE)
                    return
                }
                listener.onError(decIndex, queue.getOrNull(decIndex), item.error); finishTrack(dec, error = true); return
            }
            is com.fidelis.playback.pipeline.DecodeAhead.Data -> item.frame
        }
        val from = skipFrames.coerceAtMost(f.blockSize)
        skipFrames -= from
        val count = f.blockSize - from
        if (count == 0) { a.recycle(f); return }
        val r = renderer!!
        val t0 = System.nanoTime()
        val n = r.render(f, from, count)
        renderNanos += System.nanoTime() - t0; renderFrames += count
        tap.onRendered(f, from, count, r.buffer(), n, tapLayout)
        a.recycle(f)
        val cf = crossfade
        val (src, len) = if (cf != null) { val k = cf.process(r.buffer(), n); cf.result() to k } else r.buffer() to n
        if (out.size < len) out = ByteArray(len)
        System.arraycopy(src, 0, out, 0, len)
        outLen = len; outOff = 0
    }

    private fun finishTrack(dec: TrackDecoder, error: Boolean) {
        val idx = decIndex
        if (!error) { listener.onTrackDecoded(idx, queue[idx], dec.md5Status); meta[idx]?.md5 = dec.md5Status }
        closeDecoder()
        val n = nextIndex(userInitiated = false)
        if (n == null) { releaseCrossfade(false); draining = true; return }
        // Gapless when the format matches; otherwise the old stream plays out first (see pump).
        pendingNext = n
        pendingNextFormat = if (queue[n].stream?.canOpen() == false) null
            else runCatching { Decoders.open(queue[n].open()).use { planFor(it, negotiator).trackFormat } }.getOrNull()
        releaseCrossfade(pendingNextFormat == sinkFormat)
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
