package com.fidelis.desktop

import com.fidelis.desktop.audio.FidelisAudioLib
import com.fidelis.desktop.audio.NativeEngine
import com.fidelis.desktop.library.DesktopAlbum
import com.fidelis.desktop.library.FolderLibrarySource
import com.fidelis.desktop.library.HubLibrarySource
import com.fidelis.desktop.library.LibrarySource
import com.fidelis.desktop.player.DesktopPlayer
import com.fidelis.desktop.player.PlaybackReporter
import com.fidelis.desktop.library.DesktopTrack
import com.fidelis.desktop.spotify.DesktopSpotify
import com.fidelis.hub.control.ControlClient
import com.fidelis.spotify.LocalSession
import com.fidelis.spotify.Session
import com.fidelis.spotify.SessionArbiter
import com.fidelis.spotify.SpotifyItem
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.util.UUID
import java.util.concurrent.Executors
import java.util.prefs.Preferences

data class OutputDevice(val id: String, val name: String, val isDefault: Boolean, val backend: String)

/**
 * Finds the saved output device. Windows gives a DAC a new endpoint id when it moves to another
 * USB port (or its driver is reinstalled), so a missing id is matched by name before falling
 * back to the Windows default.
 */
object DeviceResolver {
    fun pick(devices: List<OutputDevice>, id: String?, name: String?): OutputDevice? =
        devices.firstOrNull { it.id == id }
            ?: name?.let { n -> devices.firstOrNull { it.name == n && it.backend != "null" } }
            ?: devices.firstOrNull { it.isDefault } ?: devices.firstOrNull { it.backend != "null" } ?: devices.firstOrNull()

    /** An open failed because the endpoint object is no longer valid (unplugged, moved, driver reset). */
    fun isStale(message: String): Boolean = message.contains("0x88890004", true) || message.contains("0x80070490", true) ||
        message.contains("DEVICE_INVALIDATED", true) || message.contains("get device", true)
}

data class AppState(
    val albums: List<DesktopAlbum> = emptyList(),
    val source: String = "No library",
    val hub: String = "Hub: not connected",
    val loading: Boolean = false,
    val devices: List<OutputDevice> = emptyList(),
    val engineError: String? = null,
    val message: String? = null,
    /** Which session owns the output: local and Spotify never overlap. */
    val session: Session = Session.NONE,
    /** The hub's acquisition queue (null = hub not connected, so acquisition is unavailable). */
    val downloads: List<com.fidelis.hub.api.DownloadDto>? = null,
    val downloadError: String? = null,
)

data class Options(val folder: File? = null, val device: String? = null, val noHub: Boolean = false, val play: Boolean = false)

fun parseOptions(args: Array<String>): Options {
    var o = Options()
    var i = 0
    while (i < args.size) {
        when (args[i]) {
            "--folder" -> o = o.copy(folder = File(args.getOrNull(++i) ?: error("--folder needs a path")))
            "--device" -> o = o.copy(device = args.getOrNull(++i) ?: error("--device needs an id"))
            "--no-hub" -> o = o.copy(noHub = true)
            "--play" -> o = o.copy(play = true)
        }
        i++
    }
    return o
}

fun parseDevices(json: String): List<OutputDevice> = runCatching {
    Json.parseToJsonElement(json).jsonArray.map { e ->
        val o = e.jsonObject
        OutputDevice(o["id"]!!.jsonPrimitive.content, o["name"]?.jsonPrimitive?.content ?: "?",
            o["default"]?.jsonPrimitive?.boolean ?: false, o["backend"]?.jsonPrimitive?.content ?: "")
    }
}.getOrDefault(emptyList())

/** App-level state: library source, hub connection, devices, and the player. */
class DesktopApp(private val options: Options) : AutoCloseable {
    /** Network sources: configs in user preferences, each password sealed with DPAPI. */
    val sources: com.fidelis.netsource.SourceManager by lazy {
        val prefs = java.util.prefs.Preferences.userRoot().node("fidelis/netsources")
        val dir = java.io.File(System.getProperty("user.home"), ".fidelis/netsource")
        com.fidelis.netsource.SourceManager({ prefs.get("list", null) }, { prefs.put("list", it) },
            object : com.fidelis.netsource.SecretVault {
                private fun store(id: String) = com.fidelis.desktop.acquire.CredentialStore(java.io.File(dir, id.replace(':', '_') + ".properties"))
                override fun get(id: String) = store(id).load()?.second
                override fun put(id: String, value: String?) { if (value == null) store(id).clear() else store(id).save("source", value) }
            }, java.io.File(dir, "cache"))
    }

    private val prefs = Preferences.userRoot().node("com/fidelis/desktop")
    // Declared before anything that can load a library: the first load indexes the folder into it on another
    // thread, which found it still null when it was declared further down (headless start, faster load).
    val collections = com.fidelis.desktop.library.DesktopCollections(File(com.fidelis.desktop.spotify.userConfigDir(), "collections.db"))
    private val io = Executors.newSingleThreadExecutor { r -> Thread(r, "fidelis-desktop-io").apply { isDaemon = true } }
    private val _state = MutableStateFlow(AppState())
    val state: StateFlow<AppState> = _state.asStateFlow()

    private var hub: ControlClient? = null
    private val native: NativeEngine? = if (FidelisAudioLib.available()) runCatching { NativeEngine() }.getOrNull() else null
    /** Per-device EQ/resampler settings and imported AutoEQ presets. */
    val dspStore = com.fidelis.dsp.DspStore(File(com.fidelis.desktop.spotify.userConfigDir(), "dsp.json"))
    val player: DesktopPlayer?

    init {
        if (native == null) _state.value = _state.value.copy(engineError = "Audio engine (fidelis_audio) not found or wrong version: playback is disabled.")
        val devices = if (native != null) parseDevices(NativeEngine.listDevicesJson()) else emptyList()
        val wanted = options.device ?: prefs.get("device", null)
        val device = DeviceResolver.pick(devices, wanted, if (options.device == null) prefs.get("device_name", null) else null)
        _state.value = _state.value.copy(devices = devices)
        player = native?.let { DesktopPlayer(it, device?.id, device?.name, PlaybackReporter { d, m, v, f -> io.execute { hubCall { c -> c.reportPlayback(d, m, v, f) } } },
            dspStore = dspStore) }
        // The open endpoint went stale (DAC replugged or moved to another port): find it again by name.
        player?.sink?.resolveStale = {
            val now = runCatching { parseDevices(NativeEngine.listDevicesJson()) }.getOrDefault(emptyList())
            _state.value = _state.value.copy(devices = now)
            val cur = player?.ui?.value
            val found = now.firstOrNull { it.id != cur?.deviceId && it.name == cur?.deviceName && it.backend != "null" }
            if (found != null) { selectDevice(found); update { it.copy(message = "${found.name} reappeared as a new Windows audio endpoint (another USB port?). Switched to it.") }; found.id } else null
        }
        player?.findDevice = { name ->
            runCatching { parseDevices(NativeEngine.listDevicesJson()) }.getOrNull()?.firstOrNull { it.name == name && it.backend != "null" }?.let { d ->
                if (d.id != prefs.get("device", null)) prefs.put("device", d.id)
                d.id to d.name
            }
        }
        player?.message = { m -> update { it.copy(message = m) } }

    }

    // ---- sessions: local bit-perfect playback vs Spotify (never both) --------------------------------

    // Environment override, then an ID entered by hand, then the one built into this release.
    val spotify = DesktopSpotify(System.getenv("FIDELIS_SPOTIFY_CLIENT_ID") ?: prefs.get("spotifyClientId", null)?.takeIf { it.isNotBlank() }
        ?: com.fidelis.desktop.spotify.builtInSpotifyClientId())
    private val sessions = Executors.newSingleThreadExecutor { r -> Thread(r, "fidelis-desktop-session").apply { isDaemon = true } }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val arbiter = SessionArbiter(object : LocalSession {
        override fun pauseLocal() { player?.pause() }
        override fun localAudible() = player?.audible() == true
    }, { spotify.provider })

    /** The music folder: the one the user opened, else ~/Music/Fidelis. Soulseek imports land here. */
    fun musicFolder(): File = prefs.get("folder", null)?.let(::File)?.takeIf { it.isDirectory }
        ?: options.folder ?: File(System.getProperty("user.home"), "Music${File.separator}Fidelis")

    /** Soulseek on this PC (built-in client): search, verified imports into [musicFolder], sharing. */
    val acquire = com.fidelis.desktop.acquire.DesktopAcquisition(com.fidelis.desktop.spotify.userConfigDir(), ::musicFolder) {
        // A verified import landed: reload the folder library when that is what we show.
        if (currentFolder?.absoluteFile == musicFolder().absoluteFile) io.execute { load(FolderLibrarySource(musicFolder())) }
    }
    @Volatile private var currentFolder: File? = null

    // Connect only once everything above exists: loading may start playback through the arbiter.
    init { watchSpotify(); io.execute { connect() } }

    private fun setSession() = update { it.copy(session = arbiter.active) }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private fun watchSpotify() {
        // Spotify started from its own app while local audio plays: pause local, never overlap.
        spotify.ui.flatMapLatest { spotify.provider?.state ?: flowOf(null) }.onEach { st ->
            if (st?.playing == true && arbiter.active != Session.SPOTIFY) sessions.execute { arbiter.onSpotifyObservedPlaying(); setSession() }
        }.launchIn(scope)
    }

    private fun startLocal(block: () -> Unit) = sessions.execute {
        val h = arbiter.beginLocal()
        setSession()
        if (h.ok) block() else update { it.copy(message = h.reason) }
    }

    fun playLocal(tracks: List<DesktopTrack>, start: Int) = startLocal { player?.playQueue(tracks, start) }
    /** Shuffle-plays [tracks], taking over from Spotify like any local playback. */
    fun shuffleLocal(tracks: List<DesktopTrack>) = startLocal { player?.shufflePlay(tracks) }

    /**
     * Deletes [tracks] from disk (to the Recycle Bin where the system has one), takes them out of
     * the queue and reloads the folder. Only local files; hub tracks are left alone.
     */
    fun deleteTracks(tracks: List<DesktopTrack>): String {
        val files = tracks.mapNotNull { t -> t.key.removePrefix("path:").takeIf { t.key.startsWith("path:") }?.let { File(it) } }
        if (files.isEmpty()) return "Only files in your folder library can be deleted here."
        // The shell's undoable delete works without a window (the WinUI front end runs this core headless).
        val bin = com.fidelis.desktop.library.RecycleBin.available
        var done = 0
        for (f in files) if (runCatching { if (bin) com.fidelis.desktop.library.RecycleBin.move(f) else f.delete() }.getOrDefault(false)) done++
        // Remove a folder left empty (apart from cover art) by deleting a whole album.
        files.mapNotNull { it.parentFile }.distinct().forEach { d -> if (d.listFiles()?.none { it.extension.lowercase() in com.fidelis.codec.flac.AudioFormats.playableExtensions } == true && !bin) Unit }
        player?.removeTracks(tracks.map { it.key }.toSet())
        currentFolder?.let { dir -> io.execute { load(FolderLibrarySource(dir)) } }
        return if (done == files.size) "Moved ${done} file${if (done == 1) "" else "s"} to the ${if (bin) "Recycle Bin" else "bin (deleted)"}." else "Deleted $done of ${files.size} files."
    }

    fun toggleLocal() {
        val p = player ?: return
        if (p.audible()) p.pause() else startLocal { p.toggle() }
    }

    fun playSpotify(item: SpotifyItem) = sessions.execute {
        val h = arbiter.beginSpotify()
        setSession()
        if (h.ok) spotify.provider?.play(item.uri) else update { it.copy(message = h.reason) }
    }

    fun toggleSpotify() = sessions.execute {
        val p = spotify.provider ?: return@execute
        if (p.state.value.playing) p.pause()
        else { val h = arbiter.beginSpotify(); setSession(); if (h.ok) p.resume() else update { it.copy(message = h.reason) } }
    }

    fun spotifyAction(block: (com.fidelis.spotify.ConnectProvider) -> Unit) = sessions.execute { spotify.provider?.let(block) }

    fun setSpotifyClientId(id: String) {
        prefs.put("spotifyClientId", id.trim())
        spotify.configure(id)
    }

    /** [openBrowser]: how to show the login page (the WinUI front end opens it; the Compose UI uses the default). */
    fun spotifyLogin(openBrowser: ((String) -> Unit)? = null) = sessions.execute { if (openBrowser != null) spotify.login(openBrowser) else spotify.login() }
    fun spotifySearch(q: String) = sessions.execute { spotify.search(q) }

    private fun <T> hubCall(block: (ControlClient) -> T): T? = synchronized(this) {
        val c = hub ?: return null
        runCatching { block(c) }.onFailure {
            if (it !is com.fidelis.hub.control.HubCallException) { runCatching { c.close() }; hub = null; update { s -> s.copy(hub = "Hub: disconnected") } }
        }.getOrNull()
    }

    private fun update(f: (AppState) -> AppState) { synchronized(_state) { _state.value = f(_state.value) } }

    private fun connect() {
        if (!options.noHub) {
            val c = runCatching { ControlClient.connect(timeoutMs = 1500) }.getOrNull()
            if (c != null) {
                synchronized(this) { hub = c }
                hubCall { it.registerSession(UUID.randomUUID().toString(), System.getProperty("user.name") ?: "", ProcessHandle.current().pid()) }
                val st = hubCall { it.status() }
                update { it.copy(hub = st?.let { s -> "Hub: ${s.name} · ${s.library.files} files" } ?: "Hub: connected") }
            }
        }
        val folder = options.folder ?: prefs.get("folder", null)?.let(::File)
        when {
            options.folder != null -> load(FolderLibrarySource(options.folder))
            hub != null -> load(HubLibrarySource({ id -> hubCall { it.resolveFile(id) } ?: error("hub unavailable") }, { hubCall { it.library() } ?: error("hub unavailable") }))
            folder != null && folder.isDirectory -> load(FolderLibrarySource(folder))
            // No hub and no folder yet: the default music folder (where Soulseek imports land).
            else -> load(FolderLibrarySource(musicFolder().apply { mkdirs() }))
        }
    }

    /** Updates from GitHub Releases (verified MSI, installed by Windows Installer). */
    /** Told before Fidelis quits for an update (the Windows front end closes too, so the installer can replace it). */
    @Volatile var beforeQuit: (() -> Unit)? = null
    val updates = DesktopUpdater(onQuit = { runCatching { beforeQuit?.invoke() }; close(); kotlin.system.exitProcess(0) }).also { it.checkOnStart() }

    /** Playlists, Favourites and listening history (Windows). */
    /** The DJ (off by default); background analysis only while playback is stable. */
    val dj by lazy { com.fidelis.desktop.dj.DesktopDj(collections) { acquire.streaming.resources.allow(com.fidelis.stream.ResourceManager.Work.ANALYSIS) } }
    /** The optional DJ model (downloaded on first use; a child process). */
    val djModel by lazy { com.fidelis.desktop.dj.DesktopDjModel(dj) { acquire.soulseekClient() } }
    init {
        // Listening history is recorded when each listen ends, with its signals (spec §9).
        player?.listens = dj.listens
        player?.onNewQueue = { dj.autoplay.reset(); player?.markAutoplay(emptyMap()) }
        dj.autoplay.upcoming = { player?.ui?.value?.let { u -> u.queue.drop(u.index + 1).map { it.key } }.orEmpty() }
        dj.autoplay.replaceUpcoming = { remove, add -> player?.swapUpcoming(remove, add); player?.markAutoplay(dj.autoplay.reasons) }
        player?.onDjTrack = { index, size, session ->
            dj.trackChanged()
            dj.maybeExtend(index, size, session) { more -> player?.appendTracks(more) }
            player?.let { p ->
                val u = p.ui.value
                dj.autoplay.trackChanged(index, u.queue.map { it.key }, p.autoplay, u.repeat == com.fidelis.playback.RepeatMode.OFF, session) { more ->
                    p.appendTracks(more); p.markAutoplay(dj.autoplay.reasons)
                }
            }
            val p = player; val cur = p?.ui?.value?.queue?.getOrNull(index)
            if (session != null && cur != null && !cur.key.startsWith("intro:")) dj.pickAfter(cur.key)?.let { (next, prev) ->
                djModel.prepareIntro(next, prev, p.ui.value.plan?.mode?.name, { p.ui.value.queue.getOrNull(p.ui.value.index)?.key == cur.key }) { wav ->
                    p.insertNextTrack(com.fidelis.desktop.library.DesktopTrack("intro:${wav.name}", "DJ", "", "", 0, 0, 0, "intro", "WAV") { com.fidelis.codec.flac.ChannelSource.open(wav) })
                }
            }
        }
    }

    private fun load(src: LibrarySource) {
        currentFolder = (src as? FolderLibrarySource)?.root
        currentFolder?.let { dir -> Thread({ collections.index(dir) }, "fidelis-collections").apply { isDaemon = true; start() } }
        update { it.copy(loading = true, source = src.label) }
        val albums = runCatching { src.load() }
        if (options.play) albums.getOrNull()?.firstOrNull()?.let { playLocal(it.tracks, 0) }
        update { it.copy(loading = false, albums = albums.getOrDefault(emptyList()),
            message = albums.exceptionOrNull()?.let { e -> "Could not load ${src.label}: ${e.message}" } ?: if (albums.getOrNull().isNullOrEmpty() && (src as? FolderLibrarySource)?.root?.absoluteFile != musicFolder().absoluteFile) "No FLAC files found in ${src.label}" else null) }
    }

    fun openFolder(dir: File) {
        prefs.put("folder", dir.absolutePath)
        io.execute { load(FolderLibrarySource(dir)) }
        acquire.rescan()
    }

    fun useHub() = io.execute {
        if (hub == null) connect() else load(HubLibrarySource({ id -> hubCall { it.resolveFile(id) } ?: error("hub unavailable") }, { hubCall { it.library() } ?: error("hub unavailable") }))
    }

    // ---- acquisition: requested here, run by the hub (slskd + MusicBrainz), never from Spotify data ----

    private val poller = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "fidelis-desktop-downloads").apply { isDaemon = true } }
    init { poller.scheduleWithFixedDelay({ refreshDownloads() }, 1, 3, java.util.concurrent.TimeUnit.SECONDS) }

    fun refreshDownloads() {
        val list = if (synchronized(this) { hub } != null) hubCall { it.downloads() } else null
        update { it.copy(downloads = list) }
    }

    private fun downloadAction(block: (ControlClient) -> Unit) = io.execute {
        val err = synchronized(this) {
            val c = hub ?: return@synchronized "Hub not connected"
            runCatching { block(c) }.exceptionOrNull()?.let { it.message ?: it.javaClass.simpleName }
        }
        update { it.copy(downloadError = err) }
        refreshDownloads()
    }

    fun requestDownload(artist: String, title: String, album: String?, mbid: String?) = downloadAction {
        it.requestDownload(com.fidelis.hub.api.DownloadRequest(artist.trim(), title.trim(), album?.trim()?.ifBlank { null }, null, mbid?.trim()?.ifBlank { null }))
    }
    fun selectCandidate(downloadId: String, candidateId: String) = downloadAction { it.selectCandidate(downloadId, candidateId) }
    fun cancelDownload(downloadId: String) = downloadAction { it.cancelDownload(downloadId) }

    fun selectDevice(d: OutputDevice) {
        prefs.put("device", d.id); prefs.put("device_name", d.name)
        player?.setDevice(d.id, d.name)
    }

    override fun close() {
        scope.cancel()
        acquire.close()
        poller.shutdownNow()
        sessions.shutdownNow()
        spotify.close()
        player?.close()
        native?.close()
        synchronized(this) { runCatching { hub?.close() } }
        io.shutdownNow()
    }
}
