package com.fidelis.player.acquire

import android.content.Context
import android.content.Intent
import android.net.Uri
import com.fidelis.acquisition.Acquirer
import com.fidelis.acquisition.AlbumHit
import com.fidelis.acquisition.EngineConfig
import com.fidelis.acquisition.LiveSearch
import com.fidelis.acquisition.MusicBrainzClient
import com.fidelis.acquisition.States
import com.fidelis.hub.api.DownloadDto
import com.fidelis.player.library.LocalLibrary
import com.fidelis.soulseek.ClientState
import com.fidelis.soulseek.FileInfo
import com.fidelis.soulseek.SoulseekClient
import com.fidelis.soulseek.SoulseekConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.File

data class SearchUi(
    val query: String, val albums: List<AlbumHit> = emptyList(), val searching: Boolean = true,
    /** Users who answered and their file count (all formats); the banned phrase the query hit, if any. */
    val responses: Int = 0, val files: Int = 0, val blocked: String? = null,
)

/** A download that would use mobile data: shown as a question before anything is fetched. */
data class MobileDataQuestion(val hit: AlbumHit, val tracks: List<FileInfo>?, val bytes: Long)

data class AcquireUi(
    val username: String? = null,
    val status: String = "signed out",
    val connected: Boolean = false,
    val loginError: String? = null,
    val conditions: Conditions = Conditions(),
    val sharing: Boolean = false,
    val sharedFiles: Int = 0,
    val downloads: List<DownloadDto> = emptyList(),
    val search: SearchUi? = null,
    val question: MobileDataQuestion? = null,
    /** Mobile data allowed until the phone is back on Wi-Fi (the user said yes once). */
    val mobileDataAllowed: Boolean = false,
    val message: String? = null,
    /** Bumps whenever an import lands in the library. */
    val imports: Int = 0,
    /** Connection counters from the client (diagnostics). */
    val diagnostics: String = "",
    val settings: com.fidelis.acquisition.DownloadSettings = com.fidelis.acquisition.DownloadSettings(),
) {
    val activeDownloads get() = downloads.count { it.state !in States.TERMINAL }
}

/**
 * Soulseek on the phone, for the whole process: the built-in client, the acquisition engine
 * (imports into Music/Fidelis through MediaStore) and the Wi-Fi / mobile-data rules. The UI reads
 * [ui]; [AcquisitionService] keeps the process alive while downloads run.
 */
object AcquireController {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _ui = MutableStateFlow(AcquireUi())
    val ui: StateFlow<AcquireUi> = _ui

    private lateinit var app: Context
    private lateinit var secrets: SecretStore
    private lateinit var rules: NetworkRules
    @Volatile private var acquirer: Acquirer? = null
    @Volatile private var search: LiveSearch? = null
    private var started = false

    /** Album covers for search results and downloads (MusicBrainz → Cover Art Archive), cached on disk. */
    lateinit var art: com.fidelis.acquisition.AlbumArtLookup; private set

    @Synchronized fun init(ctx: Context) {
        if (started) return
        started = true
        app = ctx.applicationContext
        art = com.fidelis.acquisition.AlbumArtLookup(com.fidelis.acquisition.CoverArt(), File(app.cacheDir, "album-art.tsv"))
        secrets = SecretStore(app)
        rules = NetworkRules(app)
        _ui.update { it.copy(mobileDataAllowed = mobileAlways()) }
        scope.launch { rules.state.collect { c -> _ui.update { it.copy(conditions = c, mobileDataAllowed = mobileAlways() || (it.mobileDataAllowed && c.metered)) }; applyRules() } }
        _ui.update { it.copy(settings = com.fidelis.acquisition.DownloadSettings.decode(app.getSharedPreferences("downloads", Context.MODE_PRIVATE).getString("settings", null))) }
        TorrentController.init(app)
        StreamingController.init(app)
        val user = secrets.get("slsk.user"); val pass = secrets.get("slsk.pass")
        if (user != null && pass != null) scope.launch { connect(user, pass) }
        else if (TorrentController.service != null) scope.launch { ensureEngine() }
    }

    // ---- Settings → Downloads ------------------------------------------------------------------------

    fun setDownloadSettings(s: com.fidelis.acquisition.DownloadSettings) {
        app.getSharedPreferences("downloads", Context.MODE_PRIVATE).edit().putString("settings", s.encode()).apply()
        _ui.update { it.copy(settings = s) }
        acquirer?.setShareSettings(s.shareSettings)
        applyRules()
        reshareSoon()
    }

    // ---- who runs transfers: the dataSync service or the user-initiated job ---------------------------

    enum class Owner { SERVICE, JOB }
    private val lease = java.util.concurrent.atomic.AtomicReference<Owner?>(null)

    /** Takes the transfer lease (compare-and-set); the job may take it from a handing-over service. */
    fun takeLease(o: Owner): Boolean {
        val ok = lease.compareAndSet(null, o) || lease.get() == o || (o == Owner.JOB && lease.compareAndSet(Owner.SERVICE, o))
        if (ok) { handedOver = false; applyRules() }
        return ok
    }

    /** Releases the lease; with [pauseReason], running transfers pause (partial data kept) until a new holder resumes them. */
    fun releaseLease(o: Owner, pauseReason: String?) {
        if (!lease.compareAndSet(o, null)) return
        if (pauseReason != null) { handedOver = true; acquirer?.engine?.pause(pauseReason) }
    }
    @Volatile private var handedOver = false

    // ---- torrents --------------------------------------------------------------------------------

    private val space = com.fidelis.acquisition.SpaceLedger(reserveOf = { TorrentController.ui.value.settings.reserveGb * 1024L * 1024 * 1024 })

    private fun newAcquirer(client: SoulseekClient) = Acquirer(LocalLibrary.get(app), client, File(app.filesDir, "acquire"), MediaStoreImportSink(app),
        MusicBrainzClient(userAgent = "Fidelis/1.0 ( https://github.com/SwayamGPT/Fidelis )"), "phone",
        EngineConfig(musicDir = File(app.filesDir, "acquire"), inspectPolicyOf = { inspectPolicy() }, formatPolicyOf = { _ui.value.settings.formatPolicy },
            space = space, payloadDirOf = { p -> if (p == "torrent") TorrentController.payloadRoot else File(app.filesDir, "acquire/downloads") }),
        extraProviders = listOfNotNull(TorrentController.service?.provider))

    /** Torrents without a Soulseek account: an engine whose Soulseek side never connects. */
    @Synchronized private fun ensureEngine() {
        if (acquirer != null) return
        val a = newAcquirer(SoulseekClient(SoulseekConfig("-", "-")))
        a.onDownload { d -> refreshDownloads(); if (d.state == States.AVAILABLE) _ui.update { it.copy(imports = it.imports + 1) } }
        a.start(soulseek = false)
        acquirer = a
    }

    /** BitTorrent was turned on or off: the engine is rebuilt with (or without) the provider. */
    fun providersChanged() = scope.launch {
        acquirer?.close(); acquirer = null
        val user = secrets.get("slsk.user"); val pass = secrets.get("slsk.pass")
        if (user != null && pass != null) connect(user, pass) else if (TorrentController.service != null) ensureEngine()
    }

    internal fun requestTorrentFiles(picks: List<com.fidelis.acquisition.AcquisitionEngine.TorrentPick>, coverPending: Boolean): List<String> {
        ensureEngine()
        val a = acquirer ?: error("the download engine is not running")
        return a.engine.requestTorrentFiles(picks, "phone", coverPending).map { it.id }.also { refreshDownloads() }
    }

    internal fun setCover(ids: List<String>, f: File?) { acquirer?.let { a -> ids.forEach { a.engine.setCover(it, f) } } }

    /** The signed-in Soulseek client, for streaming (null when signed out). */
    fun soulseekClient(): SoulseekClient? = acquirer?.client

    internal fun hasActive(provider: String): Boolean = _ui.value.downloads.any { it.state !in States.TERMINAL && it.provider == provider }

    private val settings get() = app.getSharedPreferences("acquire", Context.MODE_PRIVATE)
    private fun mobileAlways() = settings.getBoolean("mobile_always", false)

    /** Settings: always allow downloads on mobile data (sharing still waits for Wi-Fi). */
    fun setMobileDataAllowed(on: Boolean) {
        settings.edit().putBoolean("mobile_always", on).apply()
        _ui.update { it.copy(mobileDataAllowed = on) }
        applyRules()
    }

    /** What the authenticity inspection may reject (default: only damaged files). */
    fun inspectPolicy(): com.fidelis.library.inspect.InspectPolicy =
        runCatching { com.fidelis.library.inspect.InspectPolicy.valueOf(settings.getString("inspect_policy", null) ?: "DEFAULT") }.getOrDefault(com.fidelis.library.inspect.InspectPolicy.DEFAULT)
    fun setInspectPolicy(p: com.fidelis.library.inspect.InspectPolicy) { settings.edit().putString("inspect_policy", p.name).apply() }

    fun signIn(user: String, pass: String) = scope.launch {
        _ui.update { it.copy(loginError = null, status = "connecting") }
        acquirer?.close(); acquirer = null
        connect(user.trim(), pass)
    }

    fun signOut() = scope.launch {
        secrets.put("slsk.user", null); secrets.put("slsk.pass", null)
        acquirer?.close(); acquirer = null
        _ui.update { AcquireUi(conditions = it.conditions) }
    }

    private fun connect(user: String, pass: String) {
        val client = SoulseekClient(SoulseekConfig(user, pass, minorVersion = 1))
        val a = newAcquirer(client)
        acquirer?.close()
        acquirer = a
        client.onState { s ->
            when (s) {
                is ClientState.LoggedIn -> { secrets.put("slsk.user", user); secrets.put("slsk.pass", pass) }
                is ClientState.Rejected -> _ui.update { it.copy(loginError = if (s.reason.startsWith("INVALIDPASS")) "Wrong password for $user." else "Soulseek refused the login: ${s.reason}") }
                else -> {}
            }
            _ui.update { it.copy(username = user, status = s.toString(), connected = s is ClientState.LoggedIn) }
            if (s is ClientState.LoggedIn) applyRules()
        }
        a.onDownload { d ->
            refreshDownloads()
            if (d.state == States.AVAILABLE) { _ui.update { it.copy(imports = it.imports + 1) }; reshareSoon() }
            if (d.state !in States.TERMINAL) AcquisitionService.ensureRunning(app)
        }
        a.start()
        a.refreshShares { app.contentResolver.openInputStream(Uri.parse(it)) ?: error("cannot open $it") }
        _ui.update { it.copy(username = user) }
        refreshDownloads()
        if (_ui.value.activeDownloads > 0) AcquisitionService.ensureRunning(app)
    }

    @Volatile private var reshareQueued = false
    /** New imports are shared too: one rebuild a few seconds after the last import. */
    private fun reshareSoon() {
        if (reshareQueued) return
        reshareQueued = true
        scope.launch {
            kotlinx.coroutines.delay(5000); reshareQueued = false
            acquirer?.refreshShares { app.contentResolver.openInputStream(Uri.parse(it)) ?: error("cannot open $it") }
            kotlinx.coroutines.delay(2000); acquirer?.let { a -> _ui.update { it.copy(sharedFiles = a.client.sharedFileCount) } }
        }
    }

    /** Sharing follows Wi-Fi and battery; downloads pause on mobile data unless the user allowed it. */
    private fun applyRules() {
        val a = acquirer ?: return
        val u = _ui.value
        val share = u.conditions.sharingAllowed && u.settings.sharing
        a.setShareSettings(u.settings.shareSettings.copy(enabled = share))
        _ui.update { it.copy(sharing = share, sharedFiles = a.client.sharedFileCount) }
        if (handedOver) return // waiting for the transfer job to take over
        if (u.conditions.metered && !u.mobileDataAllowed) a.engine.pause("waiting for Wi-Fi") else a.engine.resume()
    }

    fun refreshDownloads() {
        acquirer?.let { a ->
            val list = a.downloads()
            _ui.update { it.copy(downloads = list, diagnostics = a.client.stats.toString()) }
            // Streamed songs the user saved, liked or added to a playlist join it once imported.
            if (saves.pending().isNotEmpty()) scope.launch { runCatching { saves.reconcile(list) }.getOrNull()?.lastOrNull()?.let(::showMessage) }
        }
    }

    /** Wishes for streamed songs that are still downloading (Save, Like, Add to playlist). */
    val saves by lazy { com.fidelis.acquisition.SaveIntents(com.fidelis.player.library.LocalLibrary.get(app), File(app.filesDir, "save-intents.json")) }

    /**
     * Save a streamed song to the library, optionally liking it ([favourite]) or adding it to [playlist]: Soulseek
     * songs through Soulseek (the streamed bytes are reused), Internet Archive and BitTorrent songs through the
     * torrent engine. Playlists take it once it has been verified and imported.
     */
    fun saveStream(item: com.fidelis.playback.QueueItem, favourite: Boolean = false, playlist: Long? = null) = scope.launch {
        val hub = StreamingController.hub ?: return@launch
        val src = hub.saveSource(item) ?: run { showMessage("This song can't be saved"); return@launch }
        fun wish(path: String, size: Long) = saves.add(com.fidelis.acquisition.SaveIntents.Intent(path, size, item.title, item.artist, favourite, setOfNotNull(playlist)))
        val what = when { favourite -> "liked"; playlist != null -> "added to the playlist"; else -> "in your library" }
        when (src) {
            is com.fidelis.torrent.stream.StreamingHub.SaveSource.Soulseek -> {
                if (acquirer == null) { showMessage("Sign in to Soulseek to save it"); return@launch }
                wish(src.path, src.size); saveStreamed(item)
                showMessage("Saving ${item.title}: it will be $what once downloaded")
            }
            else -> TorrentController.saveStream(src) { path, size -> wish(path, size); showMessage("Saving ${item.title}: it will be $what once downloaded") }
        }
    }

    fun search(query: String) {
        val a = acquirer ?: return
        val q = query.trim().takeIf { com.fidelis.acquisition.SearchText.searchable(it) } ?: return
        search?.close()
        _ui.update { it.copy(search = SearchUi(q)) }
        scope.launch {
            val s = runCatching { a.search(q) }.getOrElse { e -> _ui.update { it.copy(search = SearchUi(q, searching = false), message = e.message) }; return@launch }
            search = s
            _ui.update { it.copy(search = it.search?.copy(blocked = s.blocked)) }
            s.onChange { albums -> if (search === s) _ui.update { it.copy(search = it.search?.copy(albums = albums, responses = s.responses, files = s.files)) } }
            kotlinx.coroutines.delay(45_000) // peers keep answering for a while; late answers still appear after this
            if (search === s) _ui.update { it.copy(search = it.search?.copy(searching = false)) }
        }
    }

    fun clearSearch() { search?.close(); search = null; _ui.update { it.copy(search = null) } }

    /** Downloads an album (or some of its tracks). On mobile data this asks first. */
    fun download(hit: AlbumHit, tracks: List<FileInfo>? = null) {
        val u = _ui.value
        if (u.conditions.metered && !u.mobileDataAllowed) {
            _ui.update { it.copy(question = MobileDataQuestion(hit, tracks, (tracks ?: hit.tracks).sumOf { t -> t.size })) }
            return
        }
        start(hit, tracks)
    }

    fun answer(useMobileData: Boolean) {
        val q = _ui.value.question ?: return
        _ui.update { it.copy(question = null, mobileDataAllowed = it.mobileDataAllowed || useMobileData) }
        if (useMobileData) applyRules()
        // "Wait for Wi-Fi": queued now, the engine holds it until Wi-Fi.
        start(q.hit, q.tracks)
    }

    private fun start(hit: AlbumHit, tracks: List<FileInfo>?) {
        val a = acquirer ?: return
        a.downloadAlbumGuarded(hit, tracks) { n, skipped ->
            val skip = skipped.entries.joinToString("; ") { (why, k) -> "$k $why" }
            _ui.update { it.copy(message = (if (n == 0 && skipped.isNotEmpty()) "Nothing new to download" else "Queued $n ${if (n == 1) "track" else "tracks"} from ${hit.album}") + (if (skip.isNotEmpty()) " · skipped: $skip" else "")) }
            refreshDownloads()
        }
        AcquisitionService.ensureRunning(app)
    }

    /**
     * Save to library for a streamed Soulseek track: the cached bytes become the download's `.part` (no byte
     * fetched twice), then the normal download and import run.
     */
    fun saveStreamed(item: com.fidelis.playback.QueueItem) = scope.launch {
        val hub = StreamingController.hub ?: return@launch
        val (user, path, size) = hub.soulseekSource(item) ?: run { showMessage("Save this one from its download page"); return@launch }
        val a = acquirer ?: run { showMessage("Sign in to Soulseek to save it"); return@launch }
        hub.cachedPrefix(item)?.let { (src, len) -> runCatching { a.preseedFromStream(user, path, src, len) } }
        val f = com.fidelis.soulseek.FileInfo(path, size)
        val folder = path.substringBeforeLast('\\', path.substringBeforeLast('/'))
        val hit = AlbumHit(user, folder, item.artist, item.album, null, listOf(f), null, true, 0, 0, f.extension == "flac", 100)
        start(hit, listOf(f))
    }

    fun cancel(id: String) = scope.launch { acquirer?.cancel(id); refreshDownloads() }
    fun select(id: String, candidate: String) = scope.launch { acquirer?.select(id, candidate); refreshDownloads() }
    fun dismissMessage() = _ui.update { it.copy(message = null) }
    fun showMessage(text: String) = _ui.update { it.copy(message = text) }
    /** The client's connection log (no password), for sending when searches get no answers. */
    fun connectionLog(): String = acquirer?.client?.let { "Fidelis Soulseek log · ${it.stats}\n" + it.logText() } ?: "Not signed in."

    /** For the service notification. */
    internal fun progress(): Pair<Int, Pair<Long, Long>> {
        val active = _ui.value.downloads.filter { it.state !in States.TERMINAL }
        return active.size to (active.sumOf { it.bytes } to active.sumOf { it.sizeBytes ?: 0 })
    }

    internal fun startIntent(ctx: Context) = Intent(ctx, AcquisitionService::class.java)
}
