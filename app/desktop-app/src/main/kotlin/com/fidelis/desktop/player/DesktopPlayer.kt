package com.fidelis.desktop.player

import com.fidelis.audio.api.AudioOutputStatus
import com.fidelis.audio.api.OutputPlan
import com.fidelis.codec.flac.Md5Status
import com.fidelis.desktop.audio.DesktopOutputAssessor
import com.fidelis.desktop.audio.EngineState
import com.fidelis.desktop.audio.EngineStatus
import com.fidelis.desktop.audio.NativeEngine
import com.fidelis.desktop.audio.WasapiNegotiator
import com.fidelis.desktop.audio.WasapiSink
import com.fidelis.desktop.library.DesktopTrack
import com.fidelis.dsp.DspSettings
import com.fidelis.dsp.DspStore
import com.fidelis.playback.DspRenderer
import com.fidelis.playback.PlayState
import com.fidelis.playback.SignalPath
import com.fidelis.playback.SignalStage
import com.fidelis.playback.PlaybackEngine
import com.fidelis.playback.PlaybackListener
import com.fidelis.playback.QueueItem
import com.fidelis.playback.RepeatMode
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Tells the hub what the desktop player is doing (the hub never opens audio devices itself). */
fun interface PlaybackReporter {
    fun report(device: String?, mode: String?, verification: String?, format: String?)
}

data class PlayerUi(
    val state: PlayState = PlayState.IDLE,
    val queue: List<DesktopTrack> = emptyList(),
    val index: Int = -1,
    val positionMs: Long = 0,
    val durationMs: Long = 0,
    val repeat: RepeatMode = RepeatMode.OFF,
    val deviceId: String? = null,
    val deviceName: String? = null,
    val plan: OutputPlan? = null,
    val output: AudioOutputStatus? = null,
    val badge: String = "No output",
    /** The playback report of the segment playing now (the claim and its checks). */
    val report: com.fidelis.audio.api.pipeline.PlaybackReport? = null,
    val engine: EngineStatus? = null,
    /** Decode check per track key: VERIFIED = every sample matched the file's MD5. */
    val md5: Map<String, Md5Status> = emptyMap(),
    val error: String? = null,
    /** DSP settings of the current device (off = bit-perfect). */
    val dsp: DspSettings = DspSettings(),
    val signalPath: List<SignalStage> = emptyList(),
) {
    val current: DesktopTrack? get() = queue.getOrNull(index)
}

/**
 * The Windows player: [PlaybackEngine] (shared with Android) over the exclusive-mode WASAPI sink.
 * The UI observes [ui]; every command is forwarded to the engine thread.
 */
class DesktopPlayer(
    nativeEngine: NativeEngine,
    deviceId: String?,
    deviceName: String?,
    private val reporter: PlaybackReporter? = null,
    pollMs: Long = 300,
    /** Per-device DSP; null = no DSP store (always bit-perfect). */
    private val dspStore: DspStore? = null,
) : AutoCloseable {
    val sink = WasapiSink(nativeEngine, deviceId)
    private fun dspSettings(): DspSettings = dspStore?.settings(sink.deviceId) ?: DspSettings()
    private val negotiator = WasapiNegotiator(sink) { dspSettings() }
    private val _ui = MutableStateFlow(PlayerUi(deviceId = deviceId, deviceName = deviceName))
    val ui: StateFlow<PlayerUi> = _ui.asStateFlow()
    @Volatile private var lostDevice = false
    private var lastReport: List<String?>? = null
    private val background = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "fidelis-desktop-status").apply { isDaemon = true } }

    private val listener = object : PlaybackListener {
        override fun onState(state: PlayState) = _ui.update { it.copy(state = state) }
        override fun onTrackChanged(index: Int, item: QueueItem, plan: OutputPlan) = _ui.update { it.copy(index = index, plan = plan, error = null) }
        override fun onPosition(index: Int, positionMs: Long, durationMs: Long) = _ui.update { it.copy(positionMs = positionMs, durationMs = durationMs) }
        override fun onTrackDecoded(index: Int, item: QueueItem, md5: Md5Status) = _ui.update { it.copy(md5 = it.md5 + (item.id to md5)) }
        override fun onError(index: Int, item: QueueItem?, error: Throwable) =
            _ui.update { it.copy(error = (item?.let { i -> "${i.title}: " } ?: "") + (error.message ?: error.javaClass.simpleName)) }
    }

    private val prefs = java.util.prefs.Preferences.userRoot().node("fidelis/output")
    init { sink.bufferMs = prefs.getInt("buffer_ms", 0); sink.sharedFallback = prefs.getBoolean("shared_fallback", false) }
    /** Device buffer (0 = driver default): applies at the next open. */
    var bufferMs: Int
        get() = sink.bufferMs
        set(v) { sink.bufferMs = v; prefs.putInt("buffer_ms", v); if (_ui.value.index >= 0) playback.reopen() }
    /** Allow WASAPI shared mode when the device refuses exclusive mode (reported as processed). */
    var sharedFallback: Boolean
        get() = sink.sharedFallback
        set(v) { sink.sharedFallback = v; prefs.putBoolean("shared_fallback", v); negotiator.forgetDevice() }
    private var seenDeviceEvents = 0L

    @Volatile var crossfadeMs: Int = java.util.prefs.Preferences.userRoot().node("fidelis/playback").getInt("crossfade_ms", 0)
        set(v) { field = v; java.util.prefs.Preferences.userRoot().node("fidelis/playback").putInt("crossfade_ms", v) }
    private val playback = PlaybackEngine(sink, negotiator, listener, dsp = DspRenderer.factory { dspSettings() }, resampleQuality = { dspSettings().quality },
        crossfadeMs = { crossfadeMs })

    /** Inspects the current file (full decode and measurements): the report, or null when nothing plays. */
    fun inspectCurrent(): com.fidelis.library.inspect.InspectionReport? {
        val t = _ui.value.current ?: return null
        return t.toQueueItem().open().use { src ->
            if (com.fidelis.codec.flac.Decoders.sniff(src) != com.fidelis.codec.flac.Decoders.Kind.FLAC) null
            else com.fidelis.library.inspect.Inspector.inspect(src)
        }
    }

    /** The playback report of the segment playing now (text or JSON), or null. */
    fun playbackReport(json: Boolean): String? = playback.report()?.let { if (json) it.toJson() else it.toText() }

    init { _ui.update { it.copy(dsp = dspSettings()) } }

    /** Saves DSP settings for the current device and re-plans the stream at the same position. */
    fun setDsp(s: DspSettings) {
        val id = sink.deviceId ?: return
        dspStore?.setSettings(id, s)
        _ui.update { it.copy(dsp = s) }
        if (_ui.value.index >= 0) playback.reconfigure()
    }

    init { background.scheduleWithFixedDelay(::poll, pollMs, pollMs, TimeUnit.MILLISECONDS) }

    fun playQueue(tracks: List<DesktopTrack>, start: Int) {
        _ui.update { it.copy(queue = tracks, index = start, positionMs = 0, durationMs = tracks.getOrNull(start)?.durationMs ?: 0, error = null) }
        playback.setQueue(tracks.map { it.toQueueItem() }, start, play = true)
    }

    fun toggle() {
        when (_ui.value.state) {
            PlayState.PLAYING -> playback.pause()
            else -> {
                if (lostDevice) { lostDevice = false; playback.reopen() }
                playback.play()
            }
        }
    }

    fun pause() = playback.pause()
    /** Local audio can be heard: playing, or a pause not yet applied by the engine thread. */
    fun audible(): Boolean = _ui.value.state == PlayState.PLAYING

    fun next() = playback.next()
    fun previous() = playback.previous()
    fun seek(ms: Long) = playback.seekTo(ms)
    fun jumpTo(index: Int) = playback.jumpTo(index)
    fun stop() = playback.stop()
    fun setRepeat(mode: RepeatMode) { playback.setRepeat(mode); _ui.update { it.copy(repeat = mode) } }

    /** Moves output to another device: the stream is reopened there, paused at the same position. */
    fun setDevice(id: String?, name: String?) {
        sink.deviceId = id
        negotiator.forgetDevice()
        _ui.update { it.copy(deviceId = id, deviceName = name, dsp = dspSettings()) }
        if (_ui.value.index >= 0) playback.reopen()
    }

    private var lastReportAt = 0L

    private fun poll() {
        val st = runCatching { sink.status() }.getOrNull()
        if (st?.state == EngineState.DEVICE_INVALIDATED && !lostDevice) {
            // Nothing plays through a device that is gone or was taken over; the user decides when to resume.
            lostDevice = true
            playback.pause()
            _ui.update { it.copy(error = "Output device lost. Playback paused; press play to reopen it.") }
        }
        // Hot-plug: when following the Windows default device, a default-device change pauses
        // (nothing is rerouted). Removal of the open device arrives as DEVICE_INVALIDATED above.
        if (st != null && st.deviceEvents > seenDeviceEvents) {
            if (sink.deviceId == null && _ui.value.state == PlayState.PLAYING) {
                playback.pause()
                _ui.update { it.copy(error = "The Windows output device changed. Playback paused; press play to continue on the new device.") }
                lostDevice = true
            }
            seenDeviceEvents = st.deviceEvents
        } else if (st != null && st.deviceEvents < seenDeviceEvents) seenDeviceEvents = st.deviceEvents
        val u = _ui.value
        val out = if (u.index >= 0 && u.state != PlayState.IDLE) DesktopOutputAssessor.assess(u.plan, st, u.deviceId, u.deviceName) else null
        val path = if (out != null) SignalPath.build(u.plan, u.current?.let { u.md5[it.key] }, playback.dspDescription, playback.dspReport(), out,
            "WASAPI exclusive · ${u.deviceName ?: u.deviceId ?: "device"}", st?.underrunEvents, processingStage(st)) else emptyList()
        // The claim comes from the playback report (one rule everywhere), refreshed every ~2 s.
        val rep = if (out != null && System.currentTimeMillis() - lastReportAt > 2000) { lastReportAt = System.currentTimeMillis(); playback.report(500) } else if (out == null) null else u.report
        _ui.update { it.copy(engine = st, output = out, report = rep, badge = rep?.badge ?: out?.let(DesktopOutputAssessor::badge) ?: "No output", signalPath = path) }
        report(out, u)
    }

    private fun processingStage(st: com.fidelis.desktop.audio.EngineStatus?): SignalStage? {
        val p = st?.processing ?: return null
        val text = DesktopOutputAssessor.processingSummary(p, st.exclusive) ?: return SignalStage("Windows", "Not observable on this device", null)
        val ok = when {
            (p.activeEffects ?: 0) > 0 -> false
            p.rawApplied == true && p.activeEffects == 0 -> true
            else -> null
        }
        return SignalStage("Windows", text, ok)
    }

    private fun report(out: AudioOutputStatus?, u: PlayerUi) {
        val r = reporter ?: return
        val f = out?.output
        val row = listOf(u.deviceName ?: u.deviceId, out?.mode?.name, out?.level?.name,
            f?.let { "${it.sourceBits}/${it.encoding.containerBits}-bit ${it.sampleRate} Hz ${it.channels}ch" })
        if (row == lastReport) return
        lastReport = row
        runCatching { r.report(row[0], row[1], row[2], row[3]) }
    }

    override fun close() {
        background.shutdownNow()
        playback.close()
    }
}
