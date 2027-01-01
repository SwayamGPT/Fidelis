package com.fidelis.player.acquire

import android.content.Context
import android.os.ParcelFileDescriptor
import com.fidelis.acquisition.provider.TransferSource
import com.fidelis.torrent.AddSheet
import com.fidelis.torrent.JniTorrentEngine
import com.fidelis.torrent.TorrentJni
import com.fidelis.torrent.TorrentNetworkPolicy
import com.fidelis.torrent.TorrentService
import com.fidelis.torrent.TorrentSettings
import com.fidelis.torrent.discovery.DiscoveryResult
import com.fidelis.torrent.discovery.MusicQuery
import com.fidelis.torrent.discovery.Relevance
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.File
import java.io.FileInputStream

data class TorrentRowUi(val groupId: String, val title: String, val progress: Float, val peers: Int?, val seeding: Boolean, val complete: Boolean, val files: Int)
data class TorrentResultUi(val title: String, val indexer: String, val size: Long?, val seeders: Int?, val audioCategory: Boolean, val result: DiscoveryResult, val licence: String? = null)

data class TorrentUiState(
    val available: Boolean = false,
    val settings: TorrentSettings = TorrentSettings(),
    val running: Boolean = false,
    val busy: String? = null,
    val error: String? = null,
    val sheet: AddSheet? = null,
    val groups: List<TorrentRowUi> = emptyList(),
    val results: List<TorrentResultUi> = emptyList(),
    val searching: Boolean = false,
    /** The user stopped the transfer job from the system Task Manager: resumes only when they press Resume. */
    val stoppedByUser: Boolean = false,
    /** Android stopped the job (quota, conditions): it continues on its own. */
    val pausedByAndroid: Boolean = false,
)

/**
 * BitTorrent on the phone (experimental, off by default). Transfers run in a user-initiated data
 * transfer job ([TransferJobService]); seeding happens only while Fidelis is open or that job runs.
 */
object TorrentController {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _ui = MutableStateFlow(TorrentUiState())
    val ui: StateFlow<TorrentUiState> = _ui
    private lateinit var app: Context
    @Volatile var service: TorrentService? = null; private set
    private val sources = HashMap<String, com.fidelis.torrent.discovery.DiscoverySource>()
    @Volatile private var foreground = false
    @Volatile private var jobRunning = false

    private val prefs get() = app.getSharedPreferences("downloads", Context.MODE_PRIVATE)
    val payloadRoot get() = File(app.filesDir, "torrents")

    @Synchronized fun init(ctx: Context) {
        if (::app.isInitialized) return
        app = ctx.applicationContext
        val s = TorrentSettings.decode(prefs.getString("torrent", null))
        _ui.update { it.copy(available = TorrentJni.load(), settings = s) }
        if (s.enabled && _ui.value.available) start()
    }

    private fun key(ref: String) = SecretStore(app).get("torznab.$ref")

    /** A plain-HTTP address that is not on this network (loopback or a private range): its key would cross the internet. */
    fun remoteHttp(url: String) = com.fidelis.torrent.discovery.TorznabConfig.remotePlainHttp(url)

    /**
     * Import from Prowlarr: adds the enabled torrent indexers with music of the user's own Prowlarr (one key, kept in
     * the Keystore). [done] gets what happened in words, on the main thread.
     */
    fun importProwlarr(url: String, apiKey: String, insecureHttpConfirmed: Boolean, done: (String) -> Unit) = scope.launch {
        val cur = _ui.value.settings
        val ref = java.util.UUID.randomUUID().toString()
        val msg = try {
            val r = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                com.fidelis.torrent.discovery.ProwlarrImport(url, apiKey.trim(), insecureHttpConfirmed).read(ref, cur.indexers)
            }
            if (r.indexers.isNotEmpty()) { saveIndexerKey(ref, apiKey.trim()); setSettings(cur.copy(indexers = cur.indexers + r.indexers)) }
            r.summary(r.indexers.size)
        } catch (e: com.fidelis.torrent.discovery.TorznabException) { "Could not import: ${e.message}" }
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) { done(msg) }
    }
    fun saveIndexerKey(ref: String, k: String) = SecretStore(app).put("torznab.$ref", k)

    @Synchronized private fun start() {
        if (service != null) return
        service = runCatching {
            val st = _ui.value.settings
            TorrentService(com.fidelis.player.library.LocalLibrary.get(app).db, File(app.filesDir, "torrent-state"), payloadRoot, st, apiKey = ::key, allowLossy = { AcquireController.ui.value.settings.allowLossy },
                openEngine = { s -> JniTorrentEngine.open(File(app.filesDir, "torrent-state"), payloadRoot, s.port, TorrentNetworkPolicy(allowLan = s.allowLan), ::adopt) })
        }.onFailure { e -> _ui.update { it.copy(error = "BitTorrent could not start: ${e.message}") } }.getOrNull()
        _ui.update { it.copy(running = service != null) }
        applySeeding()
    }

    @Synchronized private fun stop() { service?.close(); service = null; _ui.update { it.copy(running = false, groups = emptyList(), sheet = null) } }

    /** An owned descriptor from the engine: adopted, read through its channel, closed exactly once. */
    private fun adopt(fd: Int): TransferSource {
        val pfd = ParcelFileDescriptor.adoptFd(fd)
        val input = FileInputStream(pfd.fileDescriptor)
        val ch = input.channel
        return object : TransferSource {
            override val size = ch.size()
            override val channel = ch
            override fun close() { runCatching { input.close() }; runCatching { pfd.close() } }
        }
    }

    fun setSettings(s: TorrentSettings) = scope.launch {
        val old = _ui.value.settings
        prefs.edit().putString("torrent", s.encode()).apply()
        s.unusedKeysSince(old).forEach { ref -> runCatching { SecretStore(app).put("torznab.$ref", null) } }
        _ui.update { it.copy(settings = s) }
        if (!_ui.value.available) return@launch
        if (s.enabled != old.enabled || s.port != old.port) {
            stop()
            if (s.enabled) start()
            AcquireController.providersChanged()
        } else service?.apply(s)
    }

    /** The app came to the foreground or left it. */
    fun setForeground(on: Boolean) { foreground = on; applySeeding() }
    internal fun setJobRunning(on: Boolean) { jobRunning = on; applySeeding() }
    private fun applySeeding() { service?.provider?.setSeedingAllowed(foreground || jobRunning) }

    internal fun setStopped(byUser: Boolean, byAndroid: Boolean) = _ui.update { it.copy(stoppedByUser = byUser, pausedByAndroid = byAndroid) }

    private fun work(label: String, f: (TorrentService) -> Unit) = scope.launch {
        val t = service ?: run { _ui.update { it.copy(error = "Turn on BitTorrent in Settings first.") }; return@launch }
        _ui.update { it.copy(busy = label, error = null) }
        runCatching { f(t) }.onFailure { e -> _ui.update { it.copy(error = com.fidelis.torrent.discovery.SafeHttp.redact(e.message ?: e.javaClass.simpleName)) } }
        _ui.update { it.copy(busy = null) }
        refresh()
    }

    fun addMagnet(text: String) = work("Fetching the file list from peers") { t -> val s = t.addMagnet(text.trim()); _ui.update { it.copy(sheet = s) } }
    fun addTorrentBytes(bytes: ByteArray, name: String?) = work("Reading the torrent") { t ->
        require(bytes.size <= 2 * 1024 * 1024) { "a .torrent file larger than 2 MB is refused" }
        val s = t.addTorrentFile(bytes, name); _ui.update { it.copy(sheet = s) }
    }
    /**
     * Play an Internet Archive result now (spec §8): its original lossless files are streamed over HTTP Range,
     * in track order, without the torrent and without adding them to the library.
     */
    fun playArchive(r: TorrentResultUi, play: (List<com.fidelis.playback.QueueItem>) -> Unit) = scope.launch {
        val src = synchronized(sources) { sources[r.indexer] } as? com.fidelis.torrent.discovery.ArchiveSource ?: return@launch
        val id = r.result.provenance.resultId ?: return@launch
        val hub = StreamingController.hub ?: return@launch
        _ui.update { it.copy(busy = "Getting ${r.title}", error = null) }
        runCatching {
            val files = src.files(id)
            require(files.isNotEmpty()) { "this item has no lossless files to stream" }
            files.map { f -> hub.archive(id, f.name, f.size, f.md5, f.title ?: f.name.substringAfterLast('/').substringBeforeLast('.'), album = r.title,
                bitrateBps = f.lengthSec?.let { (f.size * 8 / it).toLong() }) }
        }.onSuccess { items -> launch(kotlinx.coroutines.Dispatchers.Main) { play(items) } }
            .onFailure { e -> _ui.update { it.copy(error = com.fidelis.torrent.discovery.SafeHttp.redact(e.message ?: e.javaClass.simpleName)) } }
        _ui.update { it.copy(busy = null) }
    }

    fun addResult(r: TorrentResultUi) = work("Getting ${r.title}") { t -> val s = t.addResult(r.result, sources[r.indexer]); _ui.update { it.copy(sheet = s) } }
    fun cancelSheet() = work("Cancelling") { t -> _ui.value.sheet?.let { runCatching { t.provider.removeGroupNow(it.groupId) } }; _ui.update { it.copy(sheet = null) } }

    /** Picked in the Add sheet while Fidelis is visible: starts the user-initiated transfer job. */
    fun pick(sheet: AddSheet, picked: Set<Int>, seeding: Boolean) = work("Starting") { t ->
        val audio = sheet.audio.filter { it.index in picked }
        require(audio.isNotEmpty()) { "pick at least one audio file" }
        t.provider.setSeeding(sheet.groupId, seeding)
        val folder = audio.first().path.substringBeforeLast('/', "")
        val art = sheet.selectable.filter { it.path.substringBeforeLast('/', "") == folder && com.fidelis.torrent.discovery.RelevanceFilter.ext(it.path) in com.fidelis.torrent.discovery.RelevanceFilter.ARTWORK }
            .minByOrNull { f -> val n = f.path.substringAfterLast('/').lowercase(); listOf("cover", "folder", "front").indexOfFirst { n.startsWith(it) }.let { if (it < 0) 9 else it } }
        val ids = AcquireController.requestTorrentFiles(audio.map { com.fidelis.acquisition.AcquisitionEngine.TorrentPick(sheet.groupId, it.index, it.path, it.length, null, null, null) }, art != null)
        if (art != null) t.fetchCover(sheet.groupId, art.index, File(app.cacheDir, "covers/${sheet.groupId}.img")) { f -> AcquireController.setCover(ids, f) }
        _ui.update { it.copy(sheet = null, stoppedByUser = false) }
        TransferJobService.schedule(app, _ui.value.settings.mobileData, audio.sumOf { it.length })
    }

    /**
     * Save to library for an Internet Archive or BitTorrent stream: only the streamed song's file is downloaded
     * (the Archive item's official torrent, or the stream's own). [picked] gets its path and size first.
     */
    fun saveStream(src: com.fidelis.torrent.stream.StreamingHub.SaveSource, picked: (String, Long) -> Unit) = work("Saving") { t ->
        val (sheet, f) = t.sheetForStream(src)
        picked(f.path, f.length)
        pick(sheet, setOf(f.index), _ui.value.settings.seedByDefault)
    }

    /** After a Task Manager stop: the user's Resume. */
    fun resumeAfterUserStop() { setStopped(false, false); TransferJobService.schedule(app, _ui.value.settings.mobileData, 0) }

    fun search(q: String) {
        val t = service ?: return
        _ui.update { it.copy(results = emptyList(), searching = true, error = null) }
        scope.launch {
            val found = ArrayList<TorrentResultUi>()
            val failed = java.util.concurrent.ConcurrentHashMap<String, String>()
            runCatching {
                t.search(MusicQuery(null, null, q.trim())) { src, why ->
                    failed[src.displayName] = why
                    _ui.update { it.copy(error = failed.entries.joinToString("\n") { (n, w) -> "$n: $w" }) }
                }.collect { (src, r) ->
                    synchronized(sources) { sources[src.displayName] = src }
                    found += TorrentResultUi(r.title, src.displayName, r.size, r.seeders, r.relevance == Relevance.AUDIO, r, r.licence)
                    _ui.update { it.copy(results = found.sortedByDescending { x -> x.seeders ?: 0 }) }
                }
            }.onFailure { e -> _ui.update { it.copy(error = com.fidelis.torrent.discovery.SafeHttp.redact(e.message ?: "search failed")) } }
            _ui.update { it.copy(searching = false) }
        }
    }

    fun setSeeding(groupId: String, on: Boolean) = work("Updating") { it.provider.setSeeding(groupId, on) }
    fun remove(groupId: String, deletePayload: Boolean) = work("Removing") { it.provider.removeGroup(groupId, deletePayload) }

    fun refresh() {
        val t = service ?: return
        val rows = t.provider.groups().map { g ->
            val st = t.provider.status(g.group_id)
            val sel = g.selection.trim('[', ']').split(',').mapNotNull { it.trim().toIntOrNull() }
            val total = sel.sumOf { st?.fileLengths?.getOrNull(it) ?: 0L }
            val have = sel.sumOf { st?.fileProgress?.getOrNull(it) ?: 0L }
            TorrentRowUi(g.group_id, g.title ?: "Torrent", if (total > 0) have.toFloat() / total else 0f, st?.peers, g.seeding == 1L, total > 0 && have == total, sel.size)
        }
        _ui.update { it.copy(groups = rows) }
    }

    /** True while any torrent file still has transfer work (the job keeps running). */
    fun hasTransferWork(): Boolean = AcquireController.hasActive("torrent")
}
