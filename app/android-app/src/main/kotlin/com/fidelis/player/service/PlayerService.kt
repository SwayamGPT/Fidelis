package com.fidelis.player.service

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import com.fidelis.player.spotify.AndroidSpotify
import com.fidelis.spotify.LocalSession
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Binder
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import com.fidelis.audio.api.AudioOutputStatus
import com.fidelis.audio.api.OutputPlan
import com.fidelis.codec.flac.Md5Status
import com.fidelis.player.MainActivity
import com.fidelis.player.R
import com.fidelis.player.audio.AndroidAudioOutput
import com.fidelis.player.audio.MEDIA_ATTRS
import com.fidelis.player.audio.OutputVerifier
import com.fidelis.playback.PlayState
import com.fidelis.playback.PlaybackEngine
import com.fidelis.playback.PlaybackListener
import com.fidelis.playback.QueueItem
import com.fidelis.playback.RepeatMode
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/** Everything the UI shows about playback. */
data class PlayerUiState(
    val queue: List<QueueItem> = emptyList(),
    val index: Int = -1,
    val state: PlayState = PlayState.IDLE,
    val positionMs: Long = 0,
    val durationMs: Long = 0,
    val plan: OutputPlan? = null,
    val output: AudioOutputStatus? = null,
    /** Decode integrity of the current track (VERIFIED = MD5 matched after a full decode). */
    val md5: Md5Status? = null,
    val repeat: RepeatMode = RepeatMode.OFF,
    /** Shuffle on: [queue] is in shuffled order; turning it off restores the original order. */
    val shuffle: Boolean = false,
    /** Sleep timer: playback pauses at this wall-clock time (ms), or at the end of the track when [sleepAtTrackEnd]. */
    val sleepAt: Long? = null,
    val sleepAtTrackEnd: Boolean = false,
    /** The playing track is in Favourites. */
    val favourite: Boolean = false,
    val dumpGranted: Boolean = false,
    val error: String? = null,
    /** DSP settings of the current output (USB DAC by product name, or the phone): off = bit-perfect path. */
    val dsp: com.fidelis.dsp.DspSettings = com.fidelis.dsp.DspSettings(),
    val dspDevice: String = "Phone",
    val signalPath: List<com.fidelis.playback.SignalStage> = emptyList(),
    val direct: DirectUi = DirectUi(),
    /** The audible file's own format ("DSD64 · 2.8224 MHz" even when it plays as PCM). */
    val sourceLabel: String? = null,
    /** The playback report of the segment playing now: checks, transformations, the claim. */
    val report: com.fidelis.audio.api.pipeline.PlaybackReport? = null,
    /** A USB DAC is attached, the mixer is not bit-perfect and Direct USB is off: its name, for the hint. */
    val directHint: String? = null,
    /** Crossfade between tracks (ms, 0 = off: gapless). Loaded from the saved choice when the service starts. */
    val crossfadeMs: Int = 0,
    /** What a notification sound does to the music (Settings → Playback), as saved. */
    val notificationBehaviour: String = "PAUSE",
    /** Autoplay: when the queue runs out (repeat off), similar songs from the library keep playing. */
    val autoplay: Boolean = true,
)

/** Direct USB (experimental): settings and, while Fidelis holds the DAC, its hardware volume. */
data class DirectUi(
    val enabled: Boolean = false,
    val bufferMs: Int = 200,
    val initialDb: Float = -30f,
    val held: Boolean = false,
    val device: String? = null,
    val volumeDb: Double? = null,
    val floorDb: Double = -80.0,
    val ceilingDb: Double = 0.0,
    val lastFailure: String? = null,
    val stats: com.fidelis.audio.api.UsbStreamStats? = null,
    /** No controllable DAC volume: Fidelis attenuates digitally (dithered). */
    val softwareVolume: Boolean = false,
    val note: String? = null,
)

/**
 * Foreground media service. Owns the [PlaybackEngine] (which owns decode + AudioTrack on its
 * own thread), the media session (lock screen, headset buttons, Bluetooth controls), audio focus,
 * and the output verifier.
 */
class PlayerService : Service() {
    inner class LocalBinder : Binder() { val service get() = this@PlayerService }

    private val _ui = MutableStateFlow(PlayerUiState())
    val ui: StateFlow<PlayerUiState> = _ui.asStateFlow()

    private lateinit var output: AndroidAudioOutput
    private lateinit var direct: com.fidelis.player.audio.usb.DirectUsbOutput
    private lateinit var verifier: OutputVerifier
    private lateinit var engine: PlaybackEngine
    private lateinit var session: MediaSession
    private lateinit var am: AudioManager
    private val main = Handler(Looper.getMainLooper())
    private val verifyThread = HandlerThread("fidelis-verify").apply { start() }
    private val verifyHandler by lazy { Handler(verifyThread.looper) }
    private var focusRequest: AudioFocusRequest? = null
    private var foreground = false

    /** Per-device EQ / resampler settings and imported AutoEQ presets. */
    lateinit var dspStore: com.fidelis.dsp.DspStore; private set

    /** The EQ belongs to the headphone chain, so settings are kept per USB DAC (by product name). */
    private fun dspDevice(): Pair<String, String> = output.findUsbOutput()?.let { "usb:${it.productName}" to it.productName.toString() } ?: ("phone" to "Phone")
    private fun dspSettings(): com.fidelis.dsp.DspSettings = dspStore.settings(dspDevice().first)
    private fun refreshDsp() { val (_, name) = dspDevice(); _ui.update { it.copy(dsp = dspSettings(), dspDevice = name) } }

    /** Saves DSP settings for the current output and re-plans the stream at the same position. */
    fun setDsp(s: com.fidelis.dsp.DspSettings) {
        dspStore.setSettings(dspDevice().first, s)
        refreshDsp()
        if (_ui.value.index >= 0) { engine.reconfigure(); _ui.update { it.copy(output = null) }; scheduleVerify(1500) }
    }

    private fun refreshPath() {
        val u = _ui.value
        val name = if (u.plan?.mode == com.fidelis.audio.api.OutputMode.DIRECT_USB)
            "USB · ${direct.heldSession?.device?.productName ?: output.usbDevice?.productName ?: "DAC"} (Fidelis driver)"
            else output.usbDevice?.productName?.toString()?.let { "USB · $it" } ?: "Phone"
        _ui.update { it.copy(signalPath = com.fidelis.playback.SignalPath.build(u.plan, u.md5, engine.dspDescription, engine.dspReport(), u.output, name)) }
    }

    /** Spotify (optional). Local and Spotify playback never overlap: local starts go through its arbiter. */
    lateinit var spotify: AndroidSpotify; private set
    /** The paired hub: synced catalog, offline copies, play-time resolution. */
    lateinit var hub: com.fidelis.player.hub.HubRepository; private set

    /** Android needs memory: give back image caches first, so playback is the last thing it takes. */
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        val critical = level >= android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL && level < android.content.ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN ||
            level >= android.content.ComponentCallbacks2.TRIM_MEMORY_BACKGROUND
        if (level >= android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW || critical) {
            com.fidelis.player.ui.ArtCache.trim(all = critical); com.fidelis.player.ui.BackdropCache.trim()
            com.fidelis.player.ui.RemoteArtCache.images.evictAll()
        }
    }

    /** The DJ session the queue comes from (null for ordinary queues). */
    @Volatile private var djSession: String? = null
    private val listens get() = com.fidelis.player.dj.DjController.listens

    override fun onCreate() {
        com.fidelis.player.dj.DjController.init(this)
        com.fidelis.player.dj.DjModelController.init(this)
        running = this
        super.onCreate()
        // The screens show these from the state, so it must start from what is saved (it started at 0, and choosing
        // "off" then changed nothing the screen could see: the button kept showing the old crossfade).
        _ui.update { it.copy(crossfadeMs = crossfadeMs(), notificationBehaviour = notificationBehaviour().name,
            autoplay = getSharedPreferences("playback", MODE_PRIVATE).getBoolean("autoplay", true)) }
        com.fidelis.player.dj.DjController.autoplay.let { ap ->
            ap.upcoming = { _ui.value.let { u -> u.queue.drop(u.index + 1).map { it.id } } }
            ap.replaceUpcoming = { remove, add -> engine.replaceQueue(_ui.value.queue.filter { it.id !in remove } + add) }
        }
        spotify = AndroidSpotify(this, object : LocalSession {
            override fun pauseLocal() = engine.pause()
            override fun localAudible() = _ui.value.state == PlayState.PLAYING
        })
        hub = com.fidelis.player.hub.HubRepository(this)
        pendingSpotifyRedirect?.let { pendingSpotifyRedirect = null; spotify.completeLogin(it) }
        am = getSystemService(AudioManager::class.java)
        // Calls: pause and hand the DAC back while the phone is in a call.
        runCatching { am.addOnModeChangedListener(java.util.concurrent.Executors.newSingleThreadExecutor(), modeListener) }
        dspStore = com.fidelis.dsp.DspStore(java.io.File(filesDir, "dsp.json"))
        output = AndroidAudioOutput(this) { dspSettings() }
        com.fidelis.player.audio.AudioBoost.init(this)
        direct = com.fidelis.player.audio.usb.DirectUsbOutput(this, output, com.fidelis.player.audio.usb.DirectUsbPrefs(this), { dspSettings().active },
            onChange = { main.post { refreshDirect(); updateVolumeRouting() } },
            // Reopen through the mixer once Android has re-attached the DAC (its own driver takes a moment).
            onFellBack = { main.postDelayed({ reopenKeepingState() }, 1500) })
        verifier = OutputVerifier(this, output)
        engine = PlaybackEngine(direct, direct, listener, dsp = com.fidelis.playback.DspRenderer.factory { dspSettings() },
            resampleQuality = { dspSettings().quality },
            crossfadeMs = { crossfadeMs() },
            adaptiveQuality = { getSharedPreferences("playback", MODE_PRIVATE).getBoolean("adaptive_quality", false) },
            raisePriority = { runCatching { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_AUDIO); true }.getOrDefault(false) },
            onAudioThread = { com.fidelis.player.audio.AudioBoost.onAudioThread() },
            onDecodeWork = { w, a -> com.fidelis.player.audio.AudioBoost.report(w, a) },
            environment = { powerFacts() },
            loudness = { item ->
                val mode = dspSettings().normalize
                if (mode == com.fidelis.dsp.NormalizeMode.OFF) null
                else runCatching { com.fidelis.player.library.LocalLibrary.get(this).loudnessGain(item.id, mode == com.fidelis.dsp.NormalizeMode.ALBUM) }.getOrNull()?.let { it to mode.label }
            },
            normalizeRequested = { dspSettings().normalize != com.fidelis.dsp.NormalizeMode.OFF })
        refreshDirect()
        refreshDsp()
        session = MediaSession(this, "Fidelis").apply {
            setCallback(sessionCallback)
            setSessionActivity(PendingIntent.getActivity(this@PlayerService, 0, Intent(this@PlayerService, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE))
            isActive = true
        }
        am.registerAudioDeviceCallback(deviceCallback, main)
        registerReceiver(noisyReceiver, IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY), RECEIVER_NOT_EXPORTED)
        registerReceiver(usbDetachReceiver, IntentFilter(android.hardware.usb.UsbManager.ACTION_USB_DEVICE_DETACHED), RECEIVER_NOT_EXPORTED)
        registerReceiver(usbAttachReceiver, IntentFilter(android.hardware.usb.UsbManager.ACTION_USB_DEVICE_ATTACHED), RECEIVER_NOT_EXPORTED)
        registerReceiver(usbPermissionReceiver, IntentFilter(USB_PERMISSION), RECEIVER_NOT_EXPORTED)
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, "Playback", NotificationManager.IMPORTANCE_LOW))
        _ui.update { it.copy(dumpGranted = verifier.dumpGranted()) }
    }

    override fun onBind(intent: Intent?): IBinder = LocalBinder()

    override fun onDestroy() {
        runCatching { listens.interrupted() }
        running = null
        runCatching { am.removeOnModeChangedListener(modeListener) }
        com.fidelis.player.service.LockScreenArt.clear(this)
        hub.close()
        spotify.close()
        engine.close()
        output.releasePreference()
        session.release()
        am.unregisterAudioDeviceCallback(deviceCallback)
        unregisterReceiver(noisyReceiver)
        unregisterReceiver(usbDetachReceiver)
        unregisterReceiver(usbAttachReceiver)
        unregisterReceiver(usbPermissionReceiver)
        abandonFocus()
        verifyThread.quitSafely()
        super.onDestroy()
    }

    // ---- commands from the UI ----------------------------------------------------------------
    fun playQueue(items: List<QueueItem>, start: Int, djSession: String? = null) = startLocal {
        requestDirectPermission()
        if (!requestFocus()) return@startLocal
        originalQueue = items
        val shuffleOn = _ui.value.shuffle
        this.djSession = djSession
        com.fidelis.player.dj.DjController.autoplay.reset()
        listens.queueSet(items.getOrNull(start)?.id, shuffleOn, djSession)
        val order = if (shuffleOn) com.fidelis.playback.QueueOrder.shuffled(items, start) else items
        val at = if (shuffleOn) 0 else start
        _ui.update { it.copy(queue = order, index = at, error = null, md5 = null, output = null) }
        engine.setQueue(order, at, play = true)
    }

    /**
     * Starts a DJ session. While a song is playing the session begins after it, so the song is never cut off
     * part-way; otherwise it plays now. Returns true when it was queued after the current song.
     */
    fun playDj(items: List<QueueItem>, djSession: String, now: Boolean = false): Boolean {
        val u = _ui.value
        if (now || u.state != PlayState.PLAYING || u.queue.getOrNull(u.index) == null) { playQueue(items, 0, djSession); return false }
        this.djSession = djSession
        listens.sessionAfterCurrent(djSession)
        engine.replaceQueue(u.queue.take(u.index + 1) + items)
        return true
    }

    /** The queue in its original (unshuffled) order. */
    private var originalQueue: List<QueueItem> = emptyList()

    /** Plays [items] in random order with shuffle on ("Shuffle all", "Shuffle album"). */
    fun shufflePlay(items: List<QueueItem>) {
        if (items.isEmpty()) return
        _ui.update { it.copy(shuffle = true) }
        playQueue(items, kotlin.random.Random.nextInt(items.size))
    }

    fun toggleShuffle() {
        val u = _ui.value
        val on = !u.shuffle
        _ui.update { it.copy(shuffle = on) }
        if (u.queue.isEmpty()) return
        if (on) { originalQueue = u.queue; engine.replaceQueue(com.fidelis.playback.QueueOrder.shuffled(u.queue, u.index)) }
        else engine.replaceQueue(com.fidelis.playback.QueueOrder.unshuffled(originalQueue, u.queue))
    }

    /** Files deleted from the phone: drop them from the queue (the playing one stops if it was deleted). */
    fun removeFromLibrary(ids: Set<String>) {
        val u = _ui.value
        val cur = u.queue.getOrNull(u.index)
        originalQueue = originalQueue.filter { it.id !in ids }
        if (cur != null && cur.id in ids) {
            val rest = u.queue.filter { it.id !in ids }
            if (rest.isEmpty()) { listens.userStopped(); engine.stop(); _ui.update { it.copy(queue = emptyList(), index = -1) } }
            else { val next = u.queue.drop(u.index + 1).firstOrNull { it.id !in ids }; playQueue(rest, next?.let { rest.indexOf(it) } ?: 0) }
        } else engine.replaceQueue(u.queue.filter { it.id !in ids })
    }

    fun playNext(items: List<QueueItem>) {
        val u = _ui.value
        if (u.queue.isEmpty()) { playQueue(items, 0); return }
        originalQueue = com.fidelis.playback.QueueOrder.playNext(originalQueue, originalQueue.indexOfFirst { it.id == u.queue.getOrNull(u.index)?.id }, items)
        engine.insertNext(items) // placed by the engine, after the track it is actually playing
    }

    fun addToQueue(items: List<QueueItem>) {
        val u = _ui.value
        if (u.queue.isEmpty()) { playQueue(items, 0); return }
        originalQueue = originalQueue + items
        engine.append(items)
    }

    fun removeFromQueue(index: Int) {
        val u = _ui.value
        if (index == u.index || index !in u.queue.indices) return
        val id = u.queue[index].id
        originalQueue = originalQueue.filter { it.id != id }
        engine.replaceQueue(com.fidelis.playback.QueueOrder.remove(u.queue, index))
    }

    fun moveInQueue(from: Int, to: Int) = engine.replaceQueue(com.fidelis.playback.QueueOrder.move(_ui.value.queue, from, to))

    // ---- sleep timer ---------------------------------------------------------------------------
    private val sleepRunnable = Runnable { pause(); _ui.update { it.copy(sleepAt = null) } }
    /** Pauses after [minutes] (null = cancel); [endOfTrack] pauses when the current track ends instead. */
    fun setSleepTimer(minutes: Int?, endOfTrack: Boolean = false) {
        main.removeCallbacks(sleepRunnable)
        if (minutes != null) main.postDelayed(sleepRunnable, minutes * 60_000L)
        _ui.update { it.copy(sleepAt = minutes?.let { m -> System.currentTimeMillis() + m * 60_000L }, sleepAtTrackEnd = endOfTrack) }
    }
    fun toggle() {
        pausedByFocus = false
        if (_ui.value.state == PlayState.PLAYING) engine.pause() else startLocal { requestDirectPermission(); if (requestFocus()) engine.play() }
    }

    /** Starts local audio only after Spotify confirmed it stopped (frozen decision 8). */
    private fun startLocal(block: () -> Unit) =
        spotify.beforeLocal({ why -> _ui.update { it.copy(error = why) } }) { main.post(block) }

    fun handleSpotifyRedirect(uri: android.net.Uri) = spotify.completeLogin(uri)
    fun pause() { pausedByFocus = false; engine.pause() }
    /** Retry the current stream (RETRY_REQUIRED or SOURCE_UNAVAILABLE). */
    fun retryStream() = engine.retry()
    fun next() { listens.userSkipped(); engine.next() }
    fun jumpTo(index: Int) { if (index != _ui.value.index) listens.userSkipped(); engine.jumpTo(index) }
    fun previous() { if (_ui.value.positionMs <= 3000) listens.userSkipped(); engine.previous() }
    fun seekTo(ms: Long) { listens.userSought(_ui.value.positionMs, ms); engine.seekTo(ms) }
    /** DJ: the next segment replaces what is left of the queue after the playing track. */
    fun replaceUpcoming(items: List<QueueItem>) { val u = _ui.value; engine.replaceQueue(u.queue.take(u.index + 1) + items) }
    fun appendToQueue(items: List<QueueItem>) = engine.append(items)
    fun cycleRepeat() {
        val r = RepeatMode.entries[(_ui.value.repeat.ordinal + 1) % RepeatMode.entries.size]
        engine.setRepeat(r); _ui.update { it.copy(repeat = r) }
    }
    fun recheckOutput() = scheduleVerify(0)

    // ---- Direct USB (experimental) -------------------------------------------------------------
    /** True while Fidelis itself holds the DAC (the probe and report must not run then). */
    val directHolding get() = direct.holding

    /** Re-opens the output at the same position, keeping it playing if it was. */
    private fun reopenKeepingState() {
        if (_ui.value.index < 0) return
        val playing = _ui.value.state == PlayState.PLAYING
        engine.reopen(); if (playing) startLocal { if (requestFocus()) engine.play() }
        _ui.update { it.copy(output = null) }
    }

    fun setDirectEnabled(on: Boolean) { direct.prefs.enabled = on; direct.clearFailures(); refreshDirect(); reopenKeepingState(); requestDirectPermission() }

    /**
     * Direct USB needs Android's USB permission. Asked when playback starts, when a DAC is
     * plugged in and when Direct USB is switched on; once granted, the current track moves to
     * Direct USB at the same position (it was planned through the mixer meanwhile).
     */
    private var permissionAsked = false
    private fun requestDirectPermission() {
        val dev = direct.needsPermission() ?: return
        if (permissionAsked) return
        permissionAsked = true
        val pi = PendingIntent.getBroadcast(this, 11, Intent(USB_PERMISSION).setPackage(packageName), PendingIntent.FLAG_MUTABLE)
        getSystemService(android.hardware.usb.UsbManager::class.java).requestPermission(dev, pi)
    }
    private val usbPermissionReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            permissionAsked = false
            if (i.getBooleanExtra(android.hardware.usb.UsbManager.EXTRA_PERMISSION_GRANTED, false)) { direct.clearFailures(); reopenKeepingState() }
            refreshDirect()
        }
    }
    private val usbAttachReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) { permissionAsked = false; main.postDelayed({ requestDirectPermission() }, 500) }
    }
    fun setDirectBuffer(ms: Int) { direct.prefs.bufferMs = ms; refreshDirect(); if (direct.holding) reopenKeepingState() }
    fun setDirectInitialDb(db: Float) { direct.prefs.initialDb = db; refreshDirect() }
    fun setDirectVolume(db: Double) { direct.setVolumeDb(db); refreshDirect(); volumeProvider?.let { it.currentVolume = volumeStep() } }

    /** AAudio exclusive output (phones and DAPs): off by default. */
    var exclusiveEnabled: Boolean
        get() = output.exclusiveEnabled
        set(v) { output.exclusiveEnabled = v; reopenKeepingState() }
    val exclusiveNote: String? get() = output.exclusiveNote

    /** "This DAC decodes DoP": per device identity, off by default. */
    fun directDopEnabled(): Boolean? = direct.currentFingerprint()?.let { direct.prefs.dopEnabled(it) }
    // ---- collections: favourites, history ---------------------------------------------------------
    val collections by lazy { com.fidelis.library.Collections(com.fidelis.player.library.LocalLibrary.get(this)) }
    private val collectionsIo = java.util.concurrent.Executors.newSingleThreadExecutor { r -> Thread(r, "fidelis-collections").apply { isDaemon = true } }
    private fun trackFor(id: String): com.fidelis.library.db.AllTracks? =
        runCatching { com.fidelis.player.library.LocalLibrary.get(this).db.catalogQueries.allTracks().executeAsList().firstOrNull { it.path == id } }.getOrNull()

    /** Adds or removes the playing track from Favourites. */
    fun toggleFavourite() {
        val item = _ui.value.queue.getOrNull(_ui.value.index) ?: return
        collectionsIo.execute {
            val t = trackFor(item.id)
            when {
                t != null -> { val on = collections.toggleFavourite(t); _ui.update { it.copy(favourite = on) } }
                // A streamed song: liking it saves it to the library, and it joins Favourites once imported.
                item.stream != null && !_ui.value.favourite -> { com.fidelis.player.acquire.AcquireController.saveStream(item, favourite = true); _ui.update { it.copy(favourite = true) } }
            }
        }
    }

    /** Adds the song playing now to playlist [id]: at once from the library, or once a streamed song is saved. */
    fun addCurrentToPlaylist(id: Long) {
        val item = _ui.value.queue.getOrNull(_ui.value.index) ?: return
        collectionsIo.execute {
            val t = trackFor(item.id)
            if (t != null) collections.add(id, listOf(t))
            else if (item.stream != null) com.fidelis.player.acquire.AcquireController.saveStream(item, playlist = id)
        }
    }

    private fun onTrackForCollections(item: QueueItem, mode: String?) = collectionsIo.execute {
        val t = trackFor(item.id) ?: run {
            // A streamed song already on its way to Favourites shows as liked.
            val src = com.fidelis.player.acquire.StreamingController.hub?.saveSource(item)
            val path = (src as? com.fidelis.torrent.stream.StreamingHub.SaveSource.Soulseek)?.path
            val liked = path != null && com.fidelis.player.acquire.AcquireController.saves.pending().any { it.path == path && it.favourite }
            _ui.update { it.copy(favourite = liked) }; return@execute
        }
        _ui.update { it.copy(favourite = collections.isFavourite(t)) }
    }

    // ---- power -------------------------------------------------------------------------------------
    /** CPU wake lock only while Fidelis itself feeds the output (Direct USB, AAudio exclusive). */
    private val wake by lazy {
        val wl = getSystemService(android.os.PowerManager::class.java).newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "fidelis:playback").apply { setReferenceCounted(false) }
        com.fidelis.audio.api.pipeline.WakePolicy(object : com.fidelis.audio.api.pipeline.WakePolicy.Lock {
            override fun acquire() = wl.acquire(6 * 60 * 60 * 1000L)
            override fun release() = wl.release()
            override val held get() = wl.isHeld
        })
    }
    private fun updateWake() = runCatching { wake.update(_ui.value.state == PlayState.PLAYING, _ui.value.plan?.mode) }

    fun bufferProfile(): com.fidelis.audio.api.pipeline.BufferProfile =
        runCatching { com.fidelis.audio.api.pipeline.BufferProfile.valueOf(uiPrefs.getString("buffer_profile", "BALANCED")!!) }.getOrDefault(com.fidelis.audio.api.pipeline.BufferProfile.BALANCED)
    fun setBufferProfile(p: com.fidelis.audio.api.pipeline.BufferProfile) {
        uiPrefs.edit().putString("buffer_profile", p.name).apply()
        setDirectBuffer(p.directUsbMs)
    }
    fun adaptiveQuality(): Boolean = getSharedPreferences("playback", MODE_PRIVATE).getBoolean("adaptive_quality", false)
    fun setAdaptiveQuality(on: Boolean) = getSharedPreferences("playback", MODE_PRIVATE).edit().putBoolean("adaptive_quality", on).apply()

    // ---- settings ------------------------------------------------------------------------------
    private val uiPrefs by lazy { getSharedPreferences("ui", MODE_PRIVATE) }
    private val _advanced by lazy { kotlinx.coroutines.flow.MutableStateFlow(uiPrefs.getBoolean("advanced", false)) }
    /** "Show technical details": signal path, checks, diagnostics. Off by default; in Settings. */
    val advanced: kotlinx.coroutines.flow.StateFlow<Boolean> get() = _advanced
    fun setAdvanced(on: Boolean) { uiPrefs.edit().putBoolean("advanced", on).apply(); _advanced.value = on }

    // ---- casting (DLNA/UPnP) ---------------------------------------------------------------------
    private val _cast = kotlinx.coroutines.flow.MutableStateFlow<com.fidelis.cast.CastState?>(null)
    val castState: kotlinx.coroutines.flow.StateFlow<com.fidelis.cast.CastState?> = _cast
    val cast by lazy { com.fidelis.cast.CastController { _cast.value = it } }

    /** SSDP search on Wi-Fi (holds a multicast lock while searching). Blocking. */
    fun discoverRenderers(): List<com.fidelis.cast.Renderer> {
        val wifi = applicationContext.getSystemService(android.net.wifi.WifiManager::class.java)
        val lock = wifi?.createMulticastLock("fidelis-ssdp")?.apply { setReferenceCounted(false); acquire() }
        try { return cast.discover() } finally { lock?.release() }
    }

    /** Casts the current track to [r] from the current position; local playback pauses. Blocking. */
    fun castTo(r: com.fidelis.cast.Renderer): com.fidelis.cast.CastFormat? {
        val u = ui.value
        if (u.queue.getOrNull(u.index) == null) return null
        engine.pause()
        return cast.start(r, u.queue.map { com.fidelis.cast.CastItem(it.title, it.artist, it.album, it.open) }, u.index, u.positionMs)
    }

    /** Network sources (Subsonic, WebDAV, SMB): configs in preferences, passwords in the Keystore. */
    val sources: com.fidelis.netsource.SourceManager by lazy {
        val prefs = getSharedPreferences("netsources", MODE_PRIVATE)
        val secrets = com.fidelis.player.acquire.SecretStore(this)
        com.fidelis.netsource.SourceManager({ prefs.getString("list", null) }, { prefs.edit().putString("list", it).apply() },
            object : com.fidelis.netsource.SecretVault {
                override fun get(id: String) = secrets.get(id)
                override fun put(id: String, value: String?) = secrets.put(id, value)
            }, java.io.File(cacheDir, "netsource"))
    }

    // ---- lyrics -------------------------------------------------------------------------------
    private val lyricsFinder by lazy { com.fidelis.library.lyrics.LyricsFinder(java.io.File(cacheDir, "lyrics")) { lyricsOnline() } }
    fun lyricsOnline(): Boolean = getSharedPreferences("playback", MODE_PRIVATE).getBoolean("lyrics_online", false)
    fun setLyricsOnline(on: Boolean) { getSharedPreferences("playback", MODE_PRIVATE).edit().putBoolean("lyrics_online", on).apply() }

    /** Lyrics for [item]: embedded tags, a sidecar .lrc in the same folder, then LRCLIB if enabled. Blocking. */
    fun loadLyrics(item: QueueItem): com.fidelis.library.lyrics.Lyrics? {
        val tags = runCatching { com.fidelis.codec.flac.Decoders.open(item.open()).use { it.comments?.tags } }.getOrNull()
        tags?.let { lyricsFinder.embedded(it) }?.let { return it }
        lyricsFinder.sidecar(sidecarLrc(item.id))?.let { return it }
        return lyricsFinder.lrclib(item.artist, item.title, item.album, ui.value.durationMs.takeIf { it > 0 }?.div(1000))
    }

    /** A .lrc with the same name in the same folder (MediaStore; only files this app can see). */
    private fun sidecarLrc(uri: String): String? = runCatching {
        val u = android.net.Uri.parse(uri)
        val proj = arrayOf(android.provider.MediaStore.MediaColumns.RELATIVE_PATH, android.provider.MediaStore.MediaColumns.DISPLAY_NAME)
        val (dir, name) = contentResolver.query(u, proj, null, null, null)?.use { c -> if (c.moveToFirst()) (c.getString(0) to c.getString(1)) else null } ?: return null
        val files = android.provider.MediaStore.Files.getContentUri(android.provider.MediaStore.VOLUME_EXTERNAL)
        val lrc = name.substringBeforeLast('.') + ".lrc"
        contentResolver.query(files, arrayOf(android.provider.MediaStore.MediaColumns._ID),
            "${android.provider.MediaStore.MediaColumns.RELATIVE_PATH} = ? AND ${android.provider.MediaStore.MediaColumns.DISPLAY_NAME} = ?", arrayOf(dir, lrc), null)?.use { c ->
            if (!c.moveToFirst()) null
            else contentResolver.openInputStream(android.content.ContentUris.withAppendedId(files, c.getLong(0)))?.use { it.readBytes().toString(Charsets.UTF_8) }
        }
    }.getOrNull()

    /** Evidence for "Certify this device", gathered while playing through Direct USB. */
    val certification = com.fidelis.audio.api.pipeline.CertificationLog()

    /** A docs/hardware/<identity>.yaml draft for the attached DAC, or null without one. */
    fun certificationYaml(): String? {
        val i = direct.certInfo() ?: return null
        val app = runCatching { packageManager.getPackageInfo(packageName, 0).versionName }.getOrNull() ?: "?"
        return com.fidelis.audio.api.pipeline.HardwareProfile.draft(i.vid, i.pid, null, i.product, i.manufacturer, i.fingerprint, i.caps,
            certification.entries(), "Android ${android.os.Build.VERSION.RELEASE} (${android.os.Build.MODEL})", "Fidelis $app",
            java.time.LocalDate.now().toString())
    }

    fun crossfadeMs(): Int = getSharedPreferences("playback", MODE_PRIVATE).getInt("crossfade_ms", 0)
    fun setAutoplay(on: Boolean) {
        getSharedPreferences("playback", MODE_PRIVATE).edit().putBoolean("autoplay", on).apply()
        _ui.update { it.copy(autoplay = on) }
        // Turned on while the last song plays: top up now rather than at the next song.
        val u = _ui.value
        if (on) u.queue.getOrNull(u.index)?.let { com.fidelis.player.dj.DjController.autoplay.trackChanged(u.index, u.queue.map { it.id }, true, u.repeat == RepeatMode.OFF, djSession) { more -> engine.append(more) } }
    }
    fun setCrossfade(ms: Int) {
        getSharedPreferences("playback", MODE_PRIVATE).edit().putInt("crossfade_ms", ms).apply()
        _ui.update { it.copy(crossfadeMs = ms) }
    }

    /** Power, thermal and wake-lock facts for the playback report (diagnostics only; quality never follows them). */
    private fun powerFacts(): Map<String, String> {
        val pm = getSystemService(android.os.PowerManager::class.java)
        val thermal = when (pm.currentThermalStatus) {
            android.os.PowerManager.THERMAL_STATUS_NONE -> "none"; android.os.PowerManager.THERMAL_STATUS_LIGHT -> "light"
            android.os.PowerManager.THERMAL_STATUS_MODERATE -> "moderate"; android.os.PowerManager.THERMAL_STATUS_SEVERE -> "severe"
            android.os.PowerManager.THERMAL_STATUS_CRITICAL -> "critical"; android.os.PowerManager.THERMAL_STATUS_EMERGENCY -> "emergency"
            else -> "shutdown"
        }
        val bm = getSystemService(android.os.BatteryManager::class.java)
        return linkedMapOf(
            "thermal" to thermal,
            "battery" to "${bm.getIntProperty(android.os.BatteryManager.BATTERY_PROPERTY_CAPACITY)}%" + (if (bm.isCharging) ", charging" else ""),
            "power saver" to if (pm.isPowerSaveMode) "on (quality unchanged)" else "off",
            "wake lock" to if (runCatching { wake.held }.getOrDefault(false)) "held (Fidelis feeds the output)" else "released",
            "buffer profile" to bufferProfile().label,
            "cpu performance hint" to if (com.fidelis.player.audio.AudioBoost.hinting) "on (audio threads report their work; Android keeps the CPU fast enough)" else "not available on this phone",
            "battery optimisation" to if (pm.isIgnoringBatteryOptimizations(packageName)) "exempt" else "applies (playback runs in a foreground service)",
        )
    }

    fun setDirectDop(on: Boolean) { direct.currentFingerprint()?.let { direct.prefs.setDopEnabled(it, on); reopenKeepingState() } }

    /** The playback report of the segment playing now (text or JSON), or null. */
    fun playbackReport(json: Boolean): String? = engine.report()?.let { if (json) it.toJson() else it.toText() }

    /** The USB DAC report with live playback stats while Fidelis holds the DAC, else null. */
    fun directReport(redact: Boolean): String? = direct.liveReport(redact)

    private var bufferNote: String? = null
    private fun refreshDirect() {
        val s = direct.heldSession
        val p = direct.prefs
        val st = direct.stats()
        _ui.update { it.copy(direct = DirectUi(p.enabled, p.bufferMs, p.initialDb, s != null, s?.device?.productName,
            s?.currentDb, s?.floorDb ?: -80.0, s?.ceilingDb ?: 0.0, direct.lastFailure, st, s?.softwareVolume == true,
            listOfNotNull(bufferNote, direct.lastNote).joinToString(" · ").ifBlank { null })) }
    }

    /**
     * Android rarely grants an app real-time priority, so the stream may run at "urgent audio"
     * priority: if it underruns, the buffer is raised one step for the next stream.
     */
    private var underrunsSeen = 0L
    private fun adaptBuffer(st: com.fidelis.audio.api.UsbStreamStats?) {
        if (st == null) return
        if (st.underruns > underrunsSeen) {
            underrunsSeen = st.underruns
            val p = direct.prefs
            val next = com.fidelis.player.audio.usb.DirectUsbPrefs.BUFFERS.firstOrNull { it > p.bufferMs }
            if (next != null) { p.bufferMs = next; bufferNote = "buffer raised to $next ms after an underrun (from the next track)" }
        }
    }

    /** While Fidelis holds the DAC, the volume keys move the DAC's own volume (Android's no longer applies). */
    private var volumeProvider: android.media.VolumeProvider? = null
    private fun volumeStep(): Int {
        val s = direct.heldSession ?: return 0
        return (s.currentDb - s.floorDb).toInt().coerceIn(0, (s.ceilingDb - s.floorDb).toInt())
    }
    private fun updateVolumeRouting() {
        val s = direct.heldSession
        if (s == null) {
            if (volumeProvider != null) { session.setPlaybackToLocal(MEDIA_ATTRS); volumeProvider = null }
            return
        }
        val max = (s.ceilingDb - s.floorDb).toInt().coerceAtLeast(1)
        val vp = volumeProvider?.takeIf { it.maxVolume == max } ?: object : android.media.VolumeProvider(VOLUME_CONTROL_ABSOLUTE, max, volumeStep()) {
            override fun onSetVolumeTo(volume: Int) { setDirectVolume((direct.heldSession ?: s).floorDb + volume) }
            override fun onAdjustVolume(direction: Int) { if (direction != 0) setDirectVolume((direct.heldSession?.currentDb ?: s.currentDb) + direction) }
        }.also { session.setPlaybackToRemote(it); volumeProvider = it }
        vp.currentVolume = volumeStep()
    }

    /** Paused for a while: give the DAC back to Android (and to other apps) on every output path. */
    private val idleRelease = Runnable { if (_ui.value.state != PlayState.PLAYING) releaseForOthers() }

    /**
     * Pauses and gives the DAC to Android at once (another app's sound, a call); the next play takes it back.
     * Both holds must go: Direct USB's claim on the DAC, and the bit-perfect mixer preference, while which Android
     * mutes every other app on the USB output, calls included, even with Fidelis paused.
     */
    private fun handBackOutput() {
        engine.pause()
        if (direct.holding) direct.resetOnRelease = true
        releaseForOthers()
    }

    /**
     * Closes the output (the next play reopens and re-plans it, which sets the bit-perfect preference again) and
     * clears the preference. Never one without the other: clearing it under an open track would quietly leave
     * bit-perfect. The engine closes the output on its own thread first; the preference is cleared after.
     */
    private fun releaseForOthers() {
        engine.releaseOutput()
        engine.afterCommands { output.releasePreference() }
    }

    // ---- calls ----------------------------------------------------------------------------------
    /**
     * Incoming and outgoing calls: as soon as the phone is in a call, Fidelis pauses and hands the
     * DAC back, so the call can use your earphones (Direct USB would otherwise keep them). When the
     * call ends it resumes if it was playing, a moment later.
     */
    @Volatile private var pausedByCall = false
    private fun inCall(mode: Int) = mode == AudioManager.MODE_IN_CALL || mode == AudioManager.MODE_IN_COMMUNICATION ||
        mode == AudioManager.MODE_CALL_SCREENING || mode == AudioManager.MODE_CALL_REDIRECT || mode == AudioManager.MODE_COMMUNICATION_REDIRECT || mode == AudioManager.MODE_RINGTONE
    private val modeListener = AudioManager.OnModeChangedListener { mode ->
        main.post {
            if (inCall(mode)) {
                if (_ui.value.state == PlayState.PLAYING || pausedByFocus) pausedByCall = true
                pausedByFocus = false
                handBackOutput()
            } else if (pausedByCall) {
                pausedByCall = false
                // Give Android a moment to move the call audio off the DAC, then resume (and reclaim it).
                main.postDelayed({ if (!inCall(am.mode)) engine.play() }, 1500)
            }
        }
    }

    // ---- engine events (engine thread) --------------------------------------------------------
    private val listener = object : PlaybackListener {
        override fun onState(state: PlayState) {
            if (state == PlayState.ENDED) listens.queueEnded(_ui.value.durationMs)
            _ui.update { it.copy(state = state) }
            updateWake()
            main.post {
                updateSession(); updateForeground()
                main.removeCallbacks(idleRelease)
                if (state != PlayState.PLAYING) main.postDelayed(idleRelease, 15_000)
                main.removeCallbacks(clearLockArt)
                if (state == PlayState.PLAYING) _ui.value.queue.getOrNull(_ui.value.index)?.let { item -> NowPlayingArt.bitmapFor(item.id)?.let { b -> collectionsIo.execute { LockScreenArt.show(this@PlayerService, item.id, b) } } }
                else main.postDelayed(clearLockArt, if (state == PlayState.PAUSED) 30_000 else 0)
            }
            if (state == PlayState.PLAYING) scheduleVerify(1500)
        }
        override fun onQueueChanged(items: List<QueueItem>, index: Int) { _ui.update { it.copy(queue = items, index = index) } }
        override fun onTrackChanged(index: Int, item: QueueItem, plan: OutputPlan) {
            listens.trackChanged(item.id, null, plan.mode.name)
            com.fidelis.player.dj.DjController.sessionReachedPlayback() // a session queued after a song has begun
            com.fidelis.player.dj.DjController.maybeExtend(index, _ui.value.queue.size, djSession) { more -> engine.append(more) }
            _ui.value.let { u -> com.fidelis.player.dj.DjController.autoplay.trackChanged(index, u.queue.map { it.id }, u.autoplay, u.repeat == RepeatMode.OFF, djSession) { more -> engine.append(more) } }
            if (djSession != null && !item.id.startsWith("intro:")) collectionsIo.execute {
                // The next pick's intro (spec §15): text always; spoken only between tracks, on shared outputs, if ready in time.
                val fileId = trackFor(item.id)?.file_id
                com.fidelis.player.dj.DjController.pickAfter(fileId)?.let { (next, prev) ->
                    com.fidelis.player.dj.DjModelController.prepareIntro(next, prev, plan.mode.name, { _ui.value.queue.getOrNull(_ui.value.index)?.id }, item.id) { wav ->
                        engine.insertNext(listOf(QueueItem("intro:${wav.lastModified()}", "DJ", "", "", open = { com.fidelis.codec.flac.ChannelSource.open(wav) })))
                    }
                }
            }
            onTrackForCollections(item, plan.mode.name)
            main.post { updateWake() }
            if (_ui.value.sleepAtTrackEnd && index != _ui.value.index) { main.post { pause(); setSleepTimer(null) } }
            _ui.update { it.copy(index = index, plan = plan, output = null, md5 = null, sourceLabel = engine.sourceLabel(item), report = null) }
            refreshPath()
            main.post { updateSession(); updateForeground() }
            // The cover for the notification, media controls, lock screen and widget (once per track, off the main thread).
            collectionsIo.execute {
                val art = NowPlayingArt.load(item)
                main.post { if (_ui.value.queue.getOrNull(_ui.value.index)?.id == item.id) { updateSession(); updateForeground() } }
                if (art != null && _ui.value.state == PlayState.PLAYING) LockScreenArt.show(this@PlayerService, item.id, art)
            }
            scheduleVerify(1500)
        }
        override fun onPosition(index: Int, positionMs: Long, durationMs: Long) {
            listens.position(positionMs)
            _ui.update { it.copy(positionMs = positionMs, durationMs = durationMs) }
        }
        override fun onTrackDecoded(index: Int, item: QueueItem, md5: Md5Status) {
            _ui.update { if (it.index == index || it.index == -1) it.copy(md5 = md5) else it }
            refreshPath()
        }
        override fun onError(index: Int, item: QueueItem?, error: Throwable) {
            if (index == _ui.value.index) listens.error()
            _ui.update { it.copy(error = "${item?.title ?: "Track"}: ${error.message}") }
        }
    }

    private fun scheduleVerify(delayMs: Long) {
        verifyHandler.removeCallbacksAndMessages(null)
        verifyHandler.postDelayed({
            val plan = _ui.value.plan ?: return@postDelayed
            if (_ui.value.state != PlayState.PLAYING) return@postDelayed
            direct.healthCheck()
            adaptBuffer(direct.stats())
            val status = direct.status(plan) ?: verifier.assess(plan)
            val report = engine.report(1000)
            report?.let { r ->
                certification.observe(r)
                val g = r.grant
                if (g?.backend == com.fidelis.audio.api.pipeline.OutputBackend.DIRECT_USB)
                    g.capabilities["hardware volume"]?.let { st -> certification.record("hardware volume", st,
                        if (st == com.fidelis.audio.api.pipeline.EvidenceState.VERIFIED) "set per channel and read back from the DAC" else "not usable: software volume used") }
            }
            val hint = direct.attachedDacName()?.takeIf { !direct.prefs.enabled && status?.mode != com.fidelis.audio.api.OutputMode.BIT_PERFECT }
            _ui.update { it.copy(output = status, dumpGranted = verifier.dumpGranted(), report = report ?: it.report, directHint = hint) }
            main.post { refreshDirect() }
            refreshPath()
            // Keep watching: routing or the mixer can change under us (other apps, unplug).
            scheduleVerify(5_000)
        }, delayMs)
    }

    // ---- focus, noisy, device changes --------------------------------------------------------
    private fun requestFocus(): Boolean {
        val req = focusRequest ?: AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(MEDIA_ATTRS)
            .setOnAudioFocusChangeListener { change -> onFocusChange(change) }
            .setWillPauseWhenDucked(true)
            .build().also { focusRequest = it }
        return am.requestAudioFocus(req) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
    }
    /**
     * Focus follows the shared playback policy: a short interruption (notification sound,
     * navigation prompt, call) pauses and resumes afterwards if Fidelis was playing; a permanent
     * loss (another player) only pauses. Never ducks: lowering the level would alter the samples.
     */
    @Volatile private var pausedByFocus = false
    @Volatile private var duckedByFocus = false

    /** What a notification sound does to the music (Settings → Playback). */
    enum class NotificationBehaviour(val label: String) { PAUSE("Pause"), LOWER_VOLUME("Lower the volume"), KEEP_PLAYING("Keep playing") }
    fun notificationBehaviour(): NotificationBehaviour =
        runCatching { NotificationBehaviour.valueOf(uiPrefs.getString("notification_behaviour", "PAUSE")!!) }.getOrDefault(NotificationBehaviour.PAUSE)
    fun setNotificationBehaviour(b: NotificationBehaviour) {
        uiPrefs.edit().putString("notification_behaviour", b.name).apply()
        _ui.update { it.copy(notificationBehaviour = b.name) }
    }

    /** Lowers (or restores) the level for a notification: the DAC's own volume on Direct USB, else the stream's. */
    private fun duck(on: Boolean): Boolean = if (direct.holding) direct.duck(on) else output.duck(on)
    private fun onFocusChange(change: Int) {
        // Notification sounds (focus loss that allows ducking) follow the user's choice.
        if (change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK && _ui.value.state == PlayState.PLAYING) {
            when (notificationBehaviour()) {
                NotificationBehaviour.KEEP_PLAYING -> return
                NotificationBehaviour.LOWER_VOLUME -> if (duck(true)) { duckedByFocus = true; return }
                NotificationBehaviour.PAUSE -> {}
            }
        }
        if (change == AudioManager.AUDIOFOCUS_GAIN && duckedByFocus) { duckedByFocus = false; duck(false); return }
        val event = when (change) {
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT, AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> com.fidelis.audio.api.pipeline.PlaybackPolicy.Event.FOCUS_LOST_TRANSIENT
            AudioManager.AUDIOFOCUS_LOSS -> com.fidelis.audio.api.pipeline.PlaybackPolicy.Event.FOCUS_LOST
            AudioManager.AUDIOFOCUS_GAIN -> com.fidelis.audio.api.pipeline.PlaybackPolicy.Event.FOCUS_REGAINED
            else -> return
        }
        when (com.fidelis.audio.api.pipeline.PlaybackPolicy.decide(event)) {
            com.fidelis.audio.api.pipeline.PlaybackPolicy.Action.PAUSE_TRANSIENT ->
                // A short interruption (a voice note, a video, a game sound, a call) must be heard too: hand the
                // DAC back, and resume (reclaiming it) when the interruption ends, as before.
                if (_ui.value.state == PlayState.PLAYING) { pausedByFocus = true; handBackOutput() }
            com.fidelis.audio.api.pipeline.PlaybackPolicy.Action.RESUME_IF_PAUSED_BY_POLICY ->
                // During a call the call decides: resume happens when the call ends.
                if (pausedByFocus && !inCall(am.mode)) { pausedByFocus = false; engine.play() }
            else -> {
                // Another player took over: pause and hand the DAC back to Android at once
                // (Direct USB would otherwise keep it, and the other app would play silence).
                pausedByFocus = false; handBackOutput()
            }
        }
    }

    private fun abandonFocus() { focusRequest?.let { am.abandonAudioFocusRequest(it) } }

    private val noisyReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            // Claiming the DAC for direct USB makes Android think it was unplugged: that one is ours.
            if (!direct.ownsAudioDeviceEvents()) engine.pause() // DAC/headphones unplugged
        }
    }

    /** A real unplug while Fidelis holds the DAC (Android's audio events are suppressed then). */
    private val usbDetachReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            runCatching { wake.releaseNow() }
            if (direct.holding) {
                val wasPlaying = _ui.value.state == PlayState.PLAYING
                direct.deviceDetached(); engine.pause(); engine.reopen(); _ui.update { it.copy(output = null) }
                if (wasPlaying) main.postDelayed({
                    val paused = _ui.value.state != PlayState.PLAYING
                    certification.record("hot unplug", if (paused) com.fidelis.audio.api.pipeline.EvidenceState.VERIFIED else com.fidelis.audio.api.pipeline.EvidenceState.FAILED,
                        if (paused) "unplugged while playing: playback paused and no other output was opened" else "playback continued after the DAC was unplugged")
                }, 800)
            }
            refreshDirect()
        }
    }

    /** AAudio exclusive and the outputs changed: pause (policy ROUTE_CHANGED), never move the stream elsewhere. */
    private fun routeChangedWhileExclusive() {
        if (_ui.value.plan?.mode != com.fidelis.audio.api.OutputMode.EXCLUSIVE || _ui.value.state != PlayState.PLAYING) return
        if (com.fidelis.audio.api.pipeline.PlaybackPolicy.decide(com.fidelis.audio.api.pipeline.PlaybackPolicy.Event.ROUTE_CHANGED) ==
            com.fidelis.audio.api.pipeline.PlaybackPolicy.Action.PAUSE_NEVER_REROUTE) {
            engine.pause(); engine.reopen()
            _ui.update { it.copy(error = "The audio output changed: paused. Press play to continue on the current output.") }
        }
    }

    private val deviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesRemoved(removed: Array<out AudioDeviceInfo>) {
            routeChangedWhileExclusive()
            // Bluetooth went away: Android pauses media (becoming noisy); the next play may use direct USB again.
            if (direct.ownsAudioDeviceEvents()) return
            if (removed.any { it.type == AudioDeviceInfo.TYPE_USB_HEADSET || it.type == AudioDeviceInfo.TYPE_USB_DEVICE }) {
                // Never fall through to the phone speaker at full digital level: pause, re-plan.
                engine.pause(); engine.reopen()
                _ui.update { it.copy(output = null) }
                refreshDsp()
            }
        }
        override fun onAudioDevicesAdded(added: Array<out AudioDeviceInfo>) {
            routeChangedWhileExclusive()
            // Bluetooth headphones connected while Fidelis drives the DAC: hand the DAC back and
            // continue on Bluetooth through Android (direct USB is not planned while Bluetooth is connected).
            if (added.any { it.type in com.fidelis.player.audio.BLUETOOTH_TYPES } &&
                (direct.holding || _ui.value.plan?.mode == com.fidelis.audio.api.OutputMode.DIRECT_USB)) {
                reopenKeepingState(); return
            }
            if (direct.ownsAudioDeviceEvents()) return
            if (added.any { it.type == AudioDeviceInfo.TYPE_USB_HEADSET || it.type == AudioDeviceInfo.TYPE_USB_DEVICE }) {
                // Re-negotiate for the new DAC at the current position; the user presses play.
                refreshDsp()
                if (_ui.value.index >= 0) { engine.pause(); engine.reopen() }
            }
        }
    }

    // ---- session + notification ---------------------------------------------------------------
    private val sessionCallback = object : MediaSession.Callback() {
        override fun onPlay() = startLocal { if (requestFocus()) engine.play() }
        override fun onPause() = pause()
        override fun onSkipToNext() = engine.next()
        override fun onSkipToPrevious() = engine.previous()
        override fun onSeekTo(pos: Long) = engine.seekTo(pos)
        override fun onStop() { listens.userStopped(); engine.stop() }
    }

    private fun updateSession() {
        val s = _ui.value
        val item = s.queue.getOrNull(s.index)
        session.setMetadata(MediaMetadata.Builder()
            .putString(MediaMetadata.METADATA_KEY_TITLE, item?.title ?: "")
            .putString(MediaMetadata.METADATA_KEY_ARTIST, item?.artist ?: "")
            .putString(MediaMetadata.METADATA_KEY_ALBUM, item?.album ?: "")
            .putLong(MediaMetadata.METADATA_KEY_DURATION, s.durationMs)
            .apply { NowPlayingArt.bitmapFor(item?.id)?.let { putBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART, it); putBitmap(MediaMetadata.METADATA_KEY_ART, it) } }
            .build())
        PlayerWidget.push(this, if (item == null) PlayerWidget.current(this).copy(playing = false)
            else PlayerWidget.State(item.title, item.artist, s.state == PlayState.PLAYING, NowPlayingArt.bitmapFor(item.id), item.album, item.id))
        val st = when (s.state) {
            PlayState.PLAYING -> PlaybackState.STATE_PLAYING; PlayState.PAUSED -> PlaybackState.STATE_PAUSED
            PlayState.BUFFERING, PlayState.RETRY_REQUIRED -> PlaybackState.STATE_BUFFERING
            PlayState.ERROR, PlayState.SOURCE_UNAVAILABLE -> PlaybackState.STATE_ERROR
            else -> PlaybackState.STATE_STOPPED
        }
        session.setPlaybackState(PlaybackState.Builder()
            .setActions(PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE or PlaybackState.ACTION_PLAY_PAUSE or
                PlaybackState.ACTION_SKIP_TO_NEXT or PlaybackState.ACTION_SKIP_TO_PREVIOUS or PlaybackState.ACTION_SEEK_TO or PlaybackState.ACTION_STOP)
            .setState(st, s.positionMs, if (s.state == PlayState.PLAYING) 1f else 0f)
            .build())
    }

    // Lint misreads the debug-only manifest (src/debug) and misses this service's foregroundServiceType, which the
    // main manifest declares; ForegroundServiceTypeTest checks the attribute instead.
    @SuppressLint("ForegroundServiceType")
    private fun updateForeground() {
        val s = _ui.value
        val item = s.queue.getOrNull(s.index)
        val playing = s.state == PlayState.PLAYING
        val n = Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_fidelis)
            .setContentTitle(item?.title ?: "Fidelis")
            .setContentText(listOfNotNull(item?.artist, s.plan?.source?.toString()).joinToString(" · "))
            .setContentIntent(session.controller.sessionActivity)
            .setLargeIcon(NowPlayingArt.bitmapFor(_ui.value.queue.getOrNull(_ui.value.index)?.id))
            .addAction(Notification.Action.Builder(android.graphics.drawable.Icon.createWithResource(this, R.drawable.ic_ctl_prev), "Previous", controlIntent(PlayerWidget.ACTION_PREV, 11)).build())
            .addAction(Notification.Action.Builder(android.graphics.drawable.Icon.createWithResource(this, if (playing) R.drawable.ic_ctl_pause else R.drawable.ic_ctl_play),
                if (playing) "Pause" else "Play", controlIntent(PlayerWidget.ACTION_TOGGLE, 12)).build())
            .addAction(Notification.Action.Builder(android.graphics.drawable.Icon.createWithResource(this, R.drawable.ic_ctl_next), "Next", controlIntent(PlayerWidget.ACTION_NEXT, 13)).build())
            .setStyle(Notification.MediaStyle().setMediaSession(session.sessionToken).setShowActionsInCompactView(0, 1, 2))
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setOngoing(playing)
            .build()
        main.removeCallbacks(leaveForeground)
        if (playing || foreground) {
            // Already foreground: only the notification changes (starting the service again from the
            // background is not allowed and used to crash). Paused: stay foreground for a while, so a
            // resume from the background (after a call, a notification, a headset button) stays legal.
            try {
                if (!foreground) startForegroundService(Intent(this, PlayerService::class.java))
                startForeground(NOTIFICATION_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
                foreground = true
            } catch (e: Exception) {
                // Android refused (app in the background, no exemption). Playing on without the
                // foreground service would get Fidelis throttled or killed: pause, keep the notification.
                android.util.Log.w("Fidelis", "foreground not allowed: ${e.message}")
                if (playing) engine.pause()
                getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, n)
                return
            }
            if (!playing) main.postDelayed(leaveForeground, 10 * 60_000L)
        }
    }

    private fun controlIntent(action: String, code: Int) = android.app.PendingIntent.getBroadcast(this, code,
        Intent(this, PlayerWidget::class.java).setAction(action), android.app.PendingIntent.FLAG_IMMUTABLE or android.app.PendingIntent.FLAG_UPDATE_CURRENT)

    /** Paused for a while: take Fidelis' picture off the lock screen. */
    private val clearLockArt = Runnable { if (_ui.value.state != PlayState.PLAYING) LockScreenArt.clear(this) }

    /** Paused for 10 minutes: stop being a foreground service (the notification stays, dismissible). */
    private val leaveForeground = Runnable {
        if (_ui.value.state != PlayState.PLAYING && foreground) {
            stopForeground(STOP_FOREGROUND_DETACH)
            foreground = false
            updateForeground()
        }
    }

    companion object {
        /** A Spotify login redirect that arrived before the service was bound. */
        @Volatile var pendingSpotifyRedirect: android.net.Uri? = null
        /** The live service (for widget buttons), or null. */
        @Volatile var running: PlayerService? = null
        private const val CHANNEL = "playback"
        private const val USB_PERMISSION = "com.fidelis.player.DIRECT_USB_PERMISSION"
        private const val NOTIFICATION_ID = 1
    }
}
