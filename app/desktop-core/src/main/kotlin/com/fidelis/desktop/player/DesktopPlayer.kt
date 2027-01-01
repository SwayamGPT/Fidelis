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
    val shuffle: Boolean = false,
    /** Sleep timer: pause at this wall-clock time (ms), or at the end of the track. */
    val sleepAt: Long? = null,
    val sleepAtTrackEnd: Boolean = false,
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
    /** Songs Autoplay added to the queue: key → why it was picked. */
    val autoplay: Map<String, String> = emptyMap(),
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
    val sink = WasapiSink(nativeEngine, deviceId, deviceName)
    private fun dspSettings(): DspSettings = dspStore?.settings(sink.deviceId) ?: DspSettings()
    private val negotiator = WasapiNegotiator(sink) { dspSettings() }
    private val _ui = MutableStateFlow(PlayerUi(deviceId = deviceId, deviceName = deviceName))
    val ui: StateFlow<PlayerUi> = _ui.asStateFlow()
    @Volatile private var lostDevice = false
    @Volatile private var lostWhilePlaying = false
    @Volatile private var lostAt = 0L
    /** Looks up an active output by name: (id, name), or null (set by the app). */
    @Volatile var findDevice: ((String) -> Pair<String, String>?)? = null
    /** Shows a short message (set by the app). */
    @Volatile var message: ((String) -> Unit)? = null
    private var lastReport: List<String?>? = null
    private val background = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "fidelis-desktop-status").apply { isDaemon = true } }

    private val listener = object : PlaybackListener {
        override fun onState(state: PlayState) {
            if (state == PlayState.ENDED) listens?.queueEnded(_ui.value.durationMs)
            _ui.update { it.copy(state = state) }
        }
        override fun onTrackChanged(index: Int, item: QueueItem, plan: OutputPlan) {
            listens?.trackChanged(item.id, _ui.value.queue.firstOrNull { it.key == item.id }?.durationMs?.takeIf { it > 0 }, plan.mode.name)
            onDjTrack?.invoke(index, _ui.value.queue.size, djSession)
            _ui.value.queue.firstOrNull { it.key == item.id }?.let { onTrackStarted?.invoke(it, plan.mode.name) }
            if (_ui.value.sleepAtTrackEnd && index != _ui.value.index) sleepAtTrackEnd()
            _ui.update { it.copy(index = index, plan = plan, error = null) }
        }
        override fun onQueueChanged(items: List<QueueItem>, index: Int) {
            val byKey = (_ui.value.queue + originalQueue).associateBy { it.key }
            _ui.update { it.copy(queue = items.mapNotNull { q -> byKey[q.id] }, index = index) }
        }
        override fun onPosition(index: Int, positionMs: Long, durationMs: Long) { listens?.position(positionMs); _ui.update { it.copy(positionMs = positionMs, durationMs = durationMs) } }
        override fun onTrackDecoded(index: Int, item: QueueItem, md5: Md5Status) = _ui.update { it.copy(md5 = it.md5 + (item.id to md5)) }
        override fun onError(index: Int, item: QueueItem?, error: Throwable) {
            if (index == _ui.value.index) listens?.error()
            _ui.update { it.copy(error = (item?.let { i -> "${i.title}: " } ?: "") + (error.message ?: error.javaClass.simpleName)) }
        }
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
    var adaptiveQuality: Boolean
        get() = prefs.getBoolean("adaptive_quality", false)
        set(v) { prefs.putBoolean("adaptive_quality", v) }
    var bufferProfile: com.fidelis.audio.api.pipeline.BufferProfile
        get() = runCatching { com.fidelis.audio.api.pipeline.BufferProfile.valueOf(prefs.get("buffer_profile", "BALANCED")) }.getOrDefault(com.fidelis.audio.api.pipeline.BufferProfile.BALANCED)
        set(v) { prefs.put("buffer_profile", v.name); bufferMs = v.wasapiMs }

    @Volatile var crossfadeMs: Int = java.util.prefs.Preferences.userRoot().node("fidelis/playback").getInt("crossfade_ms", 0)
        set(v) { field = v; java.util.prefs.Preferences.userRoot().node("fidelis/playback").putInt("crossfade_ms", v) }
    private val loudnessCache = com.fidelis.library.LoudnessCache(java.io.File(System.getProperty("user.home"), ".fidelis/loudness.tsv"))
    private fun cacheKey(t: DesktopTrack): Triple<String, Long, Long> =
        if (t.key.startsWith("path:")) java.io.File(t.key.removePrefix("path:")).let { Triple(it.path, it.length(), it.lastModified()) } else Triple(t.key, 0L, 0L)

    /** R128 gain for [item] when normalisation is on and its (album's) tracks are measured. */
    private fun loudnessFor(item: com.fidelis.playback.QueueItem): Pair<Double, String>? {
        val mode = dspSettings().normalize
        if (mode == com.fidelis.dsp.NormalizeMode.OFF) return null
        val q = _ui.value.queue
        val t = q.firstOrNull { it.key == item.id } ?: return null
        val tracks = if (mode == com.fidelis.dsp.NormalizeMode.ALBUM) q.filter { it.album == t.album && it.album.isNotEmpty() }.ifEmpty { listOf(t) } else listOf(t)
        val entries = tracks.map { tr -> cacheKey(tr).let { (p, s, m) -> loudnessCache.get(p, s, m) } ?: return null }
        return com.fidelis.library.LoudnessCache.gain(entries)?.let { it to mode.label }
    }

    /** Measures the queue's loudness in the background (once per file) when normalisation is on. */
    private fun measureQueue() {
        if (dspSettings().normalize == com.fidelis.dsp.NormalizeMode.OFF) return
        val tracks = _ui.value.queue
        Thread({ for (t in tracks) cacheKey(t).let { (p, s, m) -> runCatching { loudnessCache.measure(p, s, m, t.open) } } }, "fidelis-loudness").apply { isDaemon = true; start() }
    }

    private val playback = PlaybackEngine(sink, negotiator, listener, dsp = DspRenderer.factory { dspSettings() }, resampleQuality = { dspSettings().quality },
        crossfadeMs = { crossfadeMs }, loudness = { loudnessFor(it) },
        adaptiveQuality = { prefs.getBoolean("adaptive_quality", false) },
        environment = { mapOf("buffer profile" to bufferProfile.label) }, normalizeRequested = { dspSettings().normalize != com.fidelis.dsp.NormalizeMode.OFF })

    private val lyricsPrefs = java.util.prefs.Preferences.userRoot().node("fidelis/lyrics")
    var lyricsOnline: Boolean
        get() = lyricsPrefs.getBoolean("online", false)
        set(v) { lyricsPrefs.putBoolean("online", v) }
    private val lyricsFinder = com.fidelis.library.lyrics.LyricsFinder(java.io.File(System.getProperty("user.home"), ".fidelis/lyrics")) { lyricsOnline }

    /** Lyrics for [t]: embedded tags, a .lrc next to the file, then LRCLIB if enabled. Blocking. */
    fun loadLyrics(t: DesktopTrack): com.fidelis.library.lyrics.Lyrics? {
        val tags = runCatching { com.fidelis.codec.flac.Decoders.open(t.open()).use { it.comments?.tags } }.getOrNull()
        tags?.let { lyricsFinder.embedded(it) }?.let { return it }
        if (t.key.startsWith("path:")) {
            val f = java.io.File(t.key.removePrefix("path:"))
            val lrc = java.io.File(f.parentFile, f.nameWithoutExtension + ".lrc")
            if (lrc.isFile) lyricsFinder.sidecar(lrc.readText())?.let { return it }
        }
        return lyricsFinder.lrclib(t.artist, t.title, t.album, t.durationMs / 1000)
    }

    private val _cast = MutableStateFlow<com.fidelis.cast.CastState?>(null)
    val castState: StateFlow<com.fidelis.cast.CastState?> = _cast.asStateFlow()
    val cast by lazy { com.fidelis.cast.CastController { _cast.value = it } }

    /** Casts [t] to [r] from [positionMs]; local playback pauses. Blocking. */
    fun castTo(r: com.fidelis.cast.Renderer, t: DesktopTrack, positionMs: Long): com.fidelis.cast.CastFormat {
        playback.pause()
        val q = _ui.value.queue.ifEmpty { listOf(t) }
        val at = q.indexOfFirst { it.key == t.key }.coerceAtLeast(0)
        return cast.start(r, q.map { com.fidelis.cast.CastItem(it.title, it.artist, it.album, it.open) }, at, positionMs)
    }

    /** Inspects the current file (full decode and measurements): the report, or null when nothing plays. */
    fun inspectCurrent(): com.fidelis.library.inspect.InspectionReport? {
        val t = _ui.value.current ?: return null
        return t.toQueueItem().open().use { src ->
            if (com.fidelis.codec.flac.Decoders.sniff(src) !in setOf(com.fidelis.codec.flac.Decoders.Kind.FLAC, com.fidelis.codec.flac.Decoders.Kind.WAV, com.fidelis.codec.flac.Decoders.Kind.AIFF)) null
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
        measureQueue()
        if (_ui.value.index >= 0) playback.reconfigure()
    }

    init { background.scheduleWithFixedDelay(::poll, pollMs, pollMs, TimeUnit.MILLISECONDS) }

    /** Listening history (spec §9): set by the app. */
    @Volatile var listens: com.fidelis.dj.PlaybackListens? = null
    /** The DJ session the queue comes from; [onDjTrack] lets the DJ extend it. */
    @Volatile var djSession: String? = null
    @Volatile var onDjTrack: ((index: Int, size: Int, session: String?) -> Unit)? = null
    /** A new queue was set (Autoplay starts a new run from its end). */
    @Volatile var onNewQueue: (() -> Unit)? = null
    /** Autoplay (Settings → Playback): when the queue runs out with repeat off, similar library songs follow. */
    @Volatile var autoplay: Boolean = java.util.prefs.Preferences.userRoot().node("fidelis/playback").getBoolean("autoplay", true)
        set(v) { field = v; java.util.prefs.Preferences.userRoot().node("fidelis/playback").putBoolean("autoplay", v) }

    fun markAutoplay(reasons: Map<String, String>) = _ui.update { it.copy(autoplay = reasons) }
    /** Swaps the upcoming songs whose keys are in [remove] for [add] (Autoplay re-picking after a skip). */
    fun swapUpcoming(remove: Set<String>, add: List<DesktopTrack>) {
        val u = _ui.value
        val q = u.queue.filter { it.key !in remove } + add
        originalQueue = originalQueue.filter { it.key !in remove } + add
        _ui.update { it.copy(queue = q) }
        playback.replaceQueue(q.map { it.toQueueItem() })
    }

    fun playQueue(tracks: List<DesktopTrack>, start: Int, djSession: String? = null) {
        originalQueue = tracks
        val shuffleOn = _ui.value.shuffle
        this.djSession = djSession
        onNewQueue?.invoke()
        listens?.queueSet(tracks.getOrNull(start)?.key, shuffleOn, djSession)
        val order = if (shuffleOn) listOfNotNull(tracks.getOrNull(start)) + tracks.filterIndexed { i, _ -> i != start }.shuffled() else tracks
        val at = if (shuffleOn) 0 else start
        _ui.update { it.copy(queue = order, index = at, positionMs = 0, durationMs = order.getOrNull(at)?.durationMs ?: 0, error = null) }
        playback.setQueue(order.map { it.toQueueItem() }, at, play = true)
        measureQueue()
    }

    /**
     * Starts a DJ session. While a song plays it begins after that song (never cut off part-way; its listen
     * continues); otherwise, or with [now], it plays at once. True when it was queued after the current song.
     */
    fun playDj(tracks: List<DesktopTrack>, djSession: String, now: Boolean = false): Boolean {
        val u = _ui.value
        if (now || u.state != PlayState.PLAYING || u.current == null) { playQueue(tracks, 0, djSession); return false }
        this.djSession = djSession
        listens?.sessionAfterCurrent(djSession)
        replaceUpcoming(tracks)
        return true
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
    /** Plays streamed items now (spec §8). */
    fun playStreams(items: List<com.fidelis.playback.QueueItem>) { if (items.isNotEmpty()) playQueue(items.map { DesktopTrack.streamed(it) }, 0) }
    /** Retry the current stream (RETRY_REQUIRED or SOURCE_UNAVAILABLE). */
    fun retryStream() = playback.retry()

    /** Evidence for "Certify this output device" (formats verified while playing). */
    val certification = com.fidelis.audio.api.pipeline.CertificationLog()

    /** Probes the current device's exclusive formats (no open) and writes a profile draft. */
    fun certificationYaml(): String {
        val dev = sink.deviceId
        val probes = buildList {
            for (rate in listOf(44100, 48000, 88200, 96000, 176400, 192000, 352800, 384000))
                for ((c, v) in listOf(16 to 16, 32 to 24, 32 to 32))
                    com.fidelis.desktop.audio.NativeEngine.probe(dev, rate, c, v, 2)?.let { add(com.fidelis.audio.api.pipeline.HardwareProfile.Probe(rate, c, v, it)) }
        }
        return com.fidelis.audio.api.pipeline.HardwareProfile.draftWasapi(dev ?: "default", _ui.value.deviceName ?: "Default device", probes, certification.entries(),
            "Windows ${System.getProperty("os.version")}", "Fidelis", java.time.LocalDate.now().toString())
    }

    /** Called when a track becomes audible (for the listening history). */
    @Volatile var onTrackStarted: ((DesktopTrack, String) -> Unit)? = null

    private var originalQueue: List<DesktopTrack> = emptyList()
    private fun apply(order: List<DesktopTrack>) = playback.replaceQueue(order.map { it.toQueueItem() })

    /** Plays [tracks] in random order with shuffle on. */
    fun shufflePlay(tracks: List<DesktopTrack>) { if (tracks.isEmpty()) return; _ui.update { it.copy(shuffle = true) }; playQueue(tracks, kotlin.random.Random.nextInt(tracks.size)) }

    fun toggleShuffle() {
        val u = _ui.value; val on = !u.shuffle
        _ui.update { it.copy(shuffle = on) }
        if (u.queue.isEmpty()) return
        if (on) { originalQueue = u.queue; apply(listOfNotNull(u.queue.getOrNull(u.index)) + u.queue.filterIndexed { i, _ -> i != u.index }.shuffled()) }
        else { val present = u.queue.map { it.key }.toSet(); apply(originalQueue.filter { it.key in present } + u.queue.filter { q -> originalQueue.none { it.key == q.key } }) }
    }

    fun playNext(tracks: List<DesktopTrack>) {
        val u = _ui.value
        if (u.queue.isEmpty()) { playQueue(tracks, 0); return }
        originalQueue = originalQueue + tracks
        playback.insertNext(tracks.map { it.toQueueItem() }) // placed by the engine, after the track it is actually playing
    }
    fun addToQueue(tracks: List<DesktopTrack>) { val u = _ui.value; if (u.queue.isEmpty()) playQueue(tracks, 0) else { originalQueue = originalQueue + tracks; playback.append(tracks.map { it.toQueueItem() }) } }
    fun removeFromQueue(i: Int) { val u = _ui.value; if (i != u.index && i in u.queue.indices) apply(u.queue.filterIndexed { k, _ -> k != i }) }
    fun moveInQueue(from: Int, to: Int) { val q = _ui.value.queue.toMutableList(); if (from in q.indices && to in q.indices) { q.add(to, q.removeAt(from)); apply(q) } }

    /** Tracks removed from the library (deleted): out of the queue; the playing one stops. */
    fun removeTracks(keys: Set<String>) {
        val u = _ui.value
        originalQueue = originalQueue.filter { it.key !in keys }
        if (u.queue.getOrNull(u.index)?.key in keys) {
            val rest = u.queue.filter { it.key !in keys }
            if (rest.isEmpty()) { playback.stop(); _ui.update { it.copy(queue = emptyList(), index = -1) } } else playQueue(rest, 0)
        } else apply(u.queue.filter { it.key !in keys })
    }

    private fun sleepAtTrackEnd() { Thread { pause(); setSleepTimer(null) }.start() }
    private val sleepTimer = java.util.Timer("fidelis-sleep", true)
    private var sleepTask: java.util.TimerTask? = null
    fun setSleepTimer(minutes: Int?, endOfTrack: Boolean = false) {
        sleepTask?.cancel(); sleepTask = null
        if (minutes != null) sleepTask = object : java.util.TimerTask() { override fun run() { playback.pause(); _ui.update { it.copy(sleepAt = null) } } }.also { sleepTimer.schedule(it, minutes * 60_000L) }
        _ui.update { it.copy(sleepAt = minutes?.let { m -> System.currentTimeMillis() + m * 60_000L }, sleepAtTrackEnd = endOfTrack) }
    }
    /** Local audio can be heard: playing, or a pause not yet applied by the engine thread. */
    fun audible(): Boolean = _ui.value.state == PlayState.PLAYING

    fun next() { listens?.userSkipped(); playback.next() }
    fun previous() { if (_ui.value.positionMs <= 3000) listens?.userSkipped(); playback.previous() }
    fun seek(ms: Long) { listens?.userSought(_ui.value.positionMs, ms); playback.seekTo(ms) }
    fun jumpTo(index: Int) { if (index != _ui.value.index) listens?.userSkipped(); playback.jumpTo(index) }
    fun stop() { listens?.userStopped(); playback.stop() }
    /** DJ: replace what follows the playing track, or add to the end. */
    fun replaceUpcoming(tracks: List<DesktopTrack>) {
        val u = _ui.value
        val keep = u.queue.take(u.index + 1)
        originalQueue = keep + tracks
        _ui.update { it.copy(queue = keep + tracks) }
        playback.replaceQueue((keep + tracks).map { it.toQueueItem() })
    }
    /** Plays [t] right after the current track (a DJ intro, between tracks). */
    fun insertNextTrack(t: DesktopTrack) {
        val u = _ui.value
        _ui.update { it.copy(queue = u.queue.take(u.index + 1) + t + u.queue.drop(u.index + 1)) }
        playback.insertNext(listOf(t.toQueueItem()))
    }
    fun appendTracks(tracks: List<DesktopTrack>) {
        originalQueue = originalQueue + tracks
        _ui.update { it.copy(queue = it.queue + tracks) }
        playback.append(tracks.map { it.toQueueItem() })
    }
    fun setRepeat(mode: RepeatMode) { playback.setRepeat(mode); _ui.update { it.copy(repeat = mode) } }

    /** Moves output to another device: the stream is reopened there, paused at the same position. */
    fun setDevice(id: String?, name: String?) {
        sink.deviceId = id; sink.deviceName = name
        negotiator.forgetDevice()
        _ui.update { it.copy(deviceId = id, deviceName = name, dsp = dspSettings()) }
        if (_ui.value.index >= 0) playback.reopen()
    }

    private var lastReportAt = 0L

    private fun poll() {
        val st = runCatching { sink.status() }.getOrNull()
        if (st?.state == EngineState.DEVICE_INVALIDATED && !lostDevice) {
            // Nothing plays through a device that is gone or was taken over. If the same DAC comes
            // back within a few seconds (a USB reset or a brief disconnect), playback resumes on it
            // at the same position; any other device waits for the user (never rerouted).
            lostDevice = true
            lostWhilePlaying = _ui.value.state == PlayState.PLAYING
            lostAt = System.currentTimeMillis()
            playback.pause()
            _ui.update { it.copy(error = "Output device lost. Playback paused" + if (lostWhilePlaying) "; it resumes if the same DAC comes back within a few seconds." else "; press play to reopen it.") }
        }
        if (lostDevice && lostWhilePlaying && System.currentTimeMillis() - lostAt < 10_000 && System.currentTimeMillis() - lostAt > 700) {
            val name = _ui.value.deviceName
            val back = name?.let { n -> findDevice?.invoke(n) }
            if (back != null) {
                lostDevice = false; lostWhilePlaying = false
                setDevice(back.first, name)
                playback.reopen(); playback.play()
                _ui.update { it.copy(error = null) }
                message?.invoke("$name dropped out for a moment and came back; playback resumed where it stopped.")
            }
        } else if (lostDevice && lostWhilePlaying && System.currentTimeMillis() - lostAt >= 10_000) {
            lostWhilePlaying = false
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
        if (rep != null && rep !== u.report) certification.observeWasapi(rep)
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
        if (_cast.value != null) runCatching { cast.close() }
        playback.close()
    }
}
