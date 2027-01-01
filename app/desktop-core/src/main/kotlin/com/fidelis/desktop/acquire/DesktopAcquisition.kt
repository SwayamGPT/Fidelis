package com.fidelis.desktop.acquire

import com.fidelis.acquisition.Acquirer
import com.fidelis.acquisition.AlbumHit
import com.fidelis.acquisition.EngineConfig
import com.fidelis.acquisition.FileImportSink
import com.fidelis.acquisition.LiveSearch
import com.fidelis.acquisition.MusicBrainzClient
import com.fidelis.acquisition.States
import com.fidelis.hub.api.DownloadDto
import com.fidelis.library.FileEntries
import com.fidelis.library.Library
import com.fidelis.soulseek.ClientState
import com.fidelis.soulseek.FileInfo
import com.fidelis.soulseek.SoulseekClient
import com.fidelis.soulseek.SoulseekConfig
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.io.Closeable
import java.io.File
import java.util.Properties
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

data class SearchState(val query: String, val albums: List<AlbumHit> = emptyList(), val searching: Boolean = true,
    val responses: Int = 0, val files: Int = 0, val blocked: String? = null)

data class AcquireState(
    val username: String? = null,
    val status: String = "signed out",
    val connected: Boolean = false,
    val loginError: String? = null,
    val sharing: Boolean = false,
    val sharedFiles: Int = 0,
    val musicDir: String = "",
    val downloads: List<DownloadDto> = emptyList(),
    val search: SearchState? = null,
    val message: String? = null,
    val diagnostics: String = "",
    val settings: com.fidelis.acquisition.DownloadSettings = com.fidelis.acquisition.DownloadSettings(),
    val torrent: TorrentUi = TorrentUi(),
) {
    val active get() = downloads.count { it.state !in States.TERMINAL }
}

/** BitTorrent on this PC (experimental, off by default). */
data class TorrentUi(
    val settings: com.fidelis.torrent.TorrentSettings = com.fidelis.torrent.TorrentSettings(),
    val running: Boolean = false,
    val error: String? = null,
    val busy: String? = null,
    val sheet: com.fidelis.torrent.AddSheet? = null,
    val groups: List<TorrentRow> = emptyList(),
    val results: List<TorrentResult> = emptyList(),
    val searching: Boolean = false,
)

data class TorrentRow(val groupId: String, val title: String, val progress: Float, val downBps: Long?, val upBps: Long?, val peers: Int?,
                      val seeding: Boolean, val paused: Boolean, val queued: Boolean, val complete: Boolean, val files: Int)

data class TorrentResult(val title: String, val indexer: String, val size: Long?, val seeders: Int?, val audioCategory: Boolean, val result: com.fidelis.torrent.discovery.DiscoveryResult, val licence: String? = null)

/**
 * Soulseek on this PC through the built-in client (no slskd, no hub): search, album downloads
 * verified and imported into [musicDir], and the music folder shared back (2 upload slots).
 */
class DesktopAcquisition(private val configDir: File, private val musicDir: () -> File, private val onImported: () -> Unit) : Closeable {
    private val _state = MutableStateFlow(AcquireState())
    val state: StateFlow<AcquireState> = _state
    private val creds = CredentialStore(File(configDir, "soulseek.properties"))
    // FIDELIS_MUSICBRAINZ_BASE / FIDELIS_COVERART_BASE point at other servers (development and UI tests only).
    private fun coverArt() = com.fidelis.acquisition.CoverArt(
        mbBase = System.getenv("FIDELIS_MUSICBRAINZ_BASE") ?: "https://musicbrainz.org/ws/2",
        caaBase = System.getenv("FIDELIS_COVERART_BASE") ?: "https://coverartarchive.org")
    /** Album covers for search results and downloads, cached on disk. */
    val art = com.fidelis.acquisition.AlbumArtLookup(coverArt(), File(configDir, "album-art.tsv"))
    private val bg = Executors.newSingleThreadScheduledExecutor { Thread(it, "fidelis-acquire").apply { isDaemon = true } }
    private val library: Library by lazy { Library.open(openDb(File(configDir, "library.db"))) }
    @Volatile private var acquirer: Acquirer? = null
    private val prefs = java.util.prefs.Preferences.userRoot().node("fidelis/downloads")
    @Volatile private var torrent: com.fidelis.torrent.TorrentService? = null
    private val torrentSources = java.util.concurrent.ConcurrentHashMap<String, com.fidelis.torrent.discovery.DiscoverySource>()
    private val space = com.fidelis.acquisition.SpaceLedger(reserveOf = { _state.value.torrent.settings.reserveGb * 1024L * 1024 * 1024 })
    private val streamPrefs = java.util.prefs.Preferences.userRoot().node("fidelis/streaming")

    /** Streaming (spec §8): one stream cache for the app, fed by the Soulseek client and the BitTorrent engine. */
    val streaming = com.fidelis.torrent.stream.StreamingHub(
        File(System.getenv("LOCALAPPDATA")?.let { File(it, "Fidelis") } ?: configDir, "stream-cache"),
        { acquirer?.client }, { torrent?.streamEngine() }, streamPrefs.getLong("quota", com.fidelis.torrent.stream.StreamingHub.DEFAULT_QUOTA),
        fileOps = com.fidelis.stream.RealFileOps(NtfsAllocate), reservedShare = streamPrefs.getDouble("reserved", 0.25))

    fun streamQuota(): Long = streamPrefs.getLong("quota", com.fidelis.torrent.stream.StreamingHub.DEFAULT_QUOTA)
    fun setStreamQuota(bytes: Long) { streamPrefs.putLong("quota", bytes); streaming.setQuota(bytes) }
    fun streamReservedShare(): Double = streamPrefs.getDouble("reserved", 0.25)
    fun setStreamReservedShare(share: Double) { streamPrefs.putDouble("reserved", share); streaming.setReservedShare(share) }

    /** A Soulseek file as a queue item to play now. */
    fun streamSoulseek(hit: AlbumHit, f: FileInfo): com.fidelis.playback.QueueItem =
        streaming.soulseek(hit.user, f.path, f.size, f.bitRate, f.durationSec, f.basename.substringBeforeLast('.'), hit.artist, hit.album)

    /** A file of the torrent in the Add sheet, to play now. */
    fun streamTorrentFile(sheet: com.fidelis.torrent.AddSheet, f: com.fidelis.torrent.TorrentFile): com.fidelis.playback.QueueItem? {
        val (hash, bytes, magnet) = torrent?.streamInfo(sheet.groupId) ?: return null
        return streaming.torrent(hash, f.index, f.length, f.path.substringAfterLast('/').substringBeforeLast('.'), torrent = bytes, magnet = magnet, album = sheet.title ?: "")
    }

    /** An Internet Archive result's original lossless files, streamed in track order ([play] runs on the worker). */
    fun playArchive(r: TorrentResult, play: (List<com.fidelis.playback.QueueItem>) -> Unit) = bg.execute {
        val src = torrentSources[r.indexer] as? com.fidelis.torrent.discovery.ArchiveSource ?: return@execute
        val id = r.result.provenance.resultId ?: return@execute
        update { it.copy(torrent = it.torrent.copy(busy = "Getting ${r.title}", error = null)) }
        runCatching {
            val files = src.files(id)
            require(files.isNotEmpty()) { "this item has no lossless files to stream" }
            files.map { f -> streaming.archive(id, f.name, f.size, f.md5, f.title ?: f.name.substringAfterLast('/').substringBeforeLast('.'), album = r.title,
                bitrateBps = f.lengthSec?.let { (f.size * 8 / it).toLong() }) }
        }.onSuccess(play).onFailure { e -> update { it.copy(torrent = it.torrent.copy(error = com.fidelis.torrent.discovery.SafeHttp.redact(e.message ?: e.javaClass.simpleName))) } }
        update { it.copy(torrent = it.torrent.copy(busy = null)) }
    }

    /** Save to library for a streamed Soulseek track: its cached bytes become the download's start (spec §3). */
    fun saveStreamed(item: com.fidelis.playback.QueueItem) = bg.execute {
        val (user, path, size) = streaming.soulseekSource(item) ?: return@execute
        val a = acquirer ?: run { update { it.copy(message = "Sign in to Soulseek to save it") }; return@execute }
        streaming.cachedPrefix(item)?.let { (src, len) -> runCatching { a.preseedFromStream(user, path, src, len) } }
        val f = FileInfo(path, size)
        val folder = path.substringBeforeLast('\\', path.substringBeforeLast('/'))
        download(AlbumHit(user, folder, item.artist, item.album, null, listOf(f), null, true, 0, 0, f.extension == "flac", 100), listOf(f))
    }

    private val payloadRoot get() = File(System.getenv("LOCALAPPDATA")?.let { File(it, "Fidelis") } ?: configDir, "torrents")
    @Volatile private var search: LiveSearch? = null

    private fun update(f: (AcquireState) -> AcquireState) = synchronized(_state) { _state.value = f(_state.value) }

    init {
        val ds = com.fidelis.acquisition.DownloadSettings.decode(prefs.get("settings", null))
        val ts = com.fidelis.torrent.TorrentSettings.decode(prefs.get("torrent", null))
        update { it.copy(musicDir = musicDir().absolutePath, settings = ds, torrent = it.torrent.copy(settings = ts)) }
        val saved = creds.load()
        if (saved != null) bg.execute { connect(saved.first, saved.second) }
        else if (ts.enabled) bg.execute { startTorrents(); ensureEngine() }
        bg.scheduleWithFixedDelay({ refresh() }, 2, 2, TimeUnit.SECONDS)
    }

    fun signIn(user: String, password: String) = bg.execute {
        update { it.copy(loginError = null, status = "connecting") }
        acquirer?.close(); acquirer = null
        connect(user.trim(), password)
    }

    fun signOut() = bg.execute {
        creds.clear(); acquirer?.close(); acquirer = null
        update { AcquireState(musicDir = it.musicDir) }
    }

    private fun connect(user: String, password: String) {
        val dir = musicDir().apply { mkdirs() }
        // FIDELIS_SLSK_SERVER=host:port points at another server (development and UI tests only).
        val server = System.getenv("FIDELIS_SLSK_SERVER")?.split(':')?.takeIf { it.size == 2 }
        val client = SoulseekClient(if (server == null) SoulseekConfig(user, password)
            else SoulseekConfig(user, password, host = server[0], port = server[1].toInt(), listenPort = 0))
        if (_state.value.torrent.settings.enabled) startTorrents()
        val a = newAcquirer(client, dir)
        acquirer?.close()
        acquirer = a
        client.onState { s ->
            when (s) {
                is ClientState.LoggedIn -> runCatching { creds.save(user, password) }
                is ClientState.Rejected -> update { it.copy(loginError = if (s.reason.startsWith("INVALIDPASS")) "Wrong password for $user." else "Soulseek refused the login: ${s.reason}") }
                else -> {}
            }
            update { it.copy(username = user, status = s.toString(), connected = s is ClientState.LoggedIn) }
        }
        a.onDownload { d -> refresh(); if (d.state == States.AVAILABLE) { onImported(); rescanSoon() } }
        a.start()
        a.setShareSettings(_state.value.settings.shareSettings)
        update { it.copy(username = user, musicDir = dir.absolutePath) }
        rescan()
    }

    private fun newAcquirer(client: SoulseekClient, dir: File) = Acquirer(library, client, File(dir, ".fidelis-work"), FileImportSink(dir),
        MusicBrainzClient(userAgent = "Fidelis/1.0 ( https://github.com/SwayamGPT/Fidelis )"), "desktop",
        EngineConfig(musicDir = dir, formatPolicyOf = { _state.value.settings.formatPolicy }, space = space,
            payloadDirOf = { p -> if (p == "torrent") payloadRoot else File(dir, ".fidelis-work/downloads") }),
        coverArt = coverArt(), extraProviders = listOfNotNull(torrent?.provider))

    /** Torrents without a Soulseek account: an engine whose Soulseek side never connects. */
    private fun ensureEngine() {
        if (acquirer != null || torrent == null) return
        val dir = musicDir().apply { mkdirs() }
        val a = newAcquirer(SoulseekClient(SoulseekConfig("-", "-")), dir)
        a.onDownload { d -> refresh(); if (d.state == States.AVAILABLE) { onImported(); rescanSoon() } }
        a.start(soulseek = false)
        acquirer = a
    }

    // ---- settings ----------------------------------------------------------------------------------

    fun setDownloadSettings(s: com.fidelis.acquisition.DownloadSettings) = bg.execute {
        prefs.put("settings", s.encode())
        update { it.copy(settings = s) }
        acquirer?.let { a -> if (a.client.isLoggedIn) a.setShareSettings(s.shareSettings.copy(enabled = s.sharing)) }
        rescan()
    }

    /** Turning torrents on or changing the port restarts the engine (and the acquisition engine, to add the provider). */
    fun setTorrentSettings(s: com.fidelis.torrent.TorrentSettings) = bg.execute {
        val old = _state.value.torrent.settings
        prefs.put("torrent", s.encode())
        s.unusedKeysSince(old).forEach { ref -> runCatching { CredentialStore(File(configDir, "torznab-$ref.properties")).clear() } }
        update { it.copy(torrent = it.torrent.copy(settings = s)) }
        val restart = s.enabled != old.enabled || s.port != old.port
        if (!restart) { torrent?.apply(s); return@execute }
        val saved = creds.load()
        acquirer?.close(); acquirer = null
        stopTorrents()
        if (s.enabled) startTorrents()
        if (saved != null) connect(saved.first, saved.second) else if (s.enabled) ensureEngine()
    }

    /** API keys are kept with DPAPI, one sealed file per indexer. */
    fun saveIndexerKey(ref: String, key: String) = CredentialStore(File(configDir, "torznab-$ref.properties")).save(ref, key)
    private fun indexerKey(ref: String) = CredentialStore(File(configDir, "torznab-$ref.properties")).load()?.second

    /**
     * Import from Prowlarr: adds the enabled torrent indexers with music of the user's own Prowlarr as Torznab
     * indexers (one stored key for all). Blocking; returns what happened in words.
     */
    fun importProwlarr(url: String, key: String, insecureHttpConfirmed: Boolean): String {
        val cur = _state.value.torrent.settings
        val ref = java.util.UUID.randomUUID().toString()
        val r = try { com.fidelis.torrent.discovery.ProwlarrImport(url, key.trim(), insecureHttpConfirmed).read(ref, cur.indexers) }
            catch (e: com.fidelis.torrent.discovery.TorznabException) { return "Could not import: ${e.message}" }
        if (r.indexers.isNotEmpty()) {
            saveIndexerKey(ref, key.trim())
            setTorrentSettings(cur.copy(indexers = cur.indexers + r.indexers))
        }
        return r.summary(r.indexers.size)
    }

    fun testIndexer(i: com.fidelis.torrent.TorrentSettings.Indexer, done: (String) -> Unit) = bg.execute {
        val r = runCatching {
            val src = com.fidelis.torrent.discovery.TorznabSource(com.fidelis.torrent.discovery.TorznabConfig(i.name, i.url, i.keyRef?.let(::indexerKey), i.insecureHttpConfirmed))
            kotlinx.coroutines.runBlocking { src.test() }.getOrThrow()
        }
        done(r.fold({ c -> "Connected · ${if (c.musicSearch) "music search" else "plain search"} · ${c.audioCategories.size} audio categories" },
            { e -> com.fidelis.torrent.discovery.SafeHttp.redact(e.message ?: "failed") }))
    }

    // ---- torrents ----------------------------------------------------------------------------------

    private fun startTorrents() {
        if (torrent != null) return
        torrent = runCatching {
            com.fidelis.torrent.TorrentService(library.db, File(configDir, "torrent-state"), payloadRoot, _state.value.torrent.settings, apiKey = ::indexerKey, allowLossy = { _state.value.settings.allowLossy })
        }.onFailure { e -> update { it.copy(torrent = it.torrent.copy(running = false, error = "BitTorrent could not start: ${e.message}")) } }.getOrNull()
        update { it.copy(torrent = it.torrent.copy(running = torrent != null, error = if (torrent != null) null else it.torrent.error)) }
    }

    private fun stopTorrents() {
        torrent?.close(); torrent = null
        update { it.copy(torrent = it.torrent.copy(running = false, groups = emptyList(), sheet = null)) }
    }

    private fun torrentWork(label: String, f: (com.fidelis.torrent.TorrentService) -> Unit) = bg.execute {
        val t = torrent ?: run { update { it.copy(torrent = it.torrent.copy(error = "Turn on BitTorrent in Settings first.")) }; return@execute }
        update { it.copy(torrent = it.torrent.copy(busy = label, error = null)) }
        runCatching { f(t) }.onFailure { e -> update { it.copy(torrent = it.torrent.copy(error = com.fidelis.torrent.discovery.SafeHttp.redact(e.message ?: e.javaClass.simpleName))) } }
        update { it.copy(torrent = it.torrent.copy(busy = null)) }
        refreshTorrents()
    }

    fun openTorrentFile(f: File) = torrentWork("Reading ${f.name}") { t ->
        require(f.length() <= 2 * 1024 * 1024) { "a .torrent file larger than 2 MB is refused" }
        val sheet = t.addTorrentFile(f.readBytes(), f.nameWithoutExtension)
        update { it.copy(torrent = it.torrent.copy(sheet = sheet)) }
    }

    fun addMagnet(text: String) = torrentWork("Fetching the file list from peers") { t ->
        val sheet = t.addMagnet(text.trim())
        update { it.copy(torrent = it.torrent.copy(sheet = sheet)) }
    }

    fun addResult(r: TorrentResult) = torrentWork("Getting ${r.title}") { t ->
        val src = torrentSources[r.indexer]
        val sheet = t.addResult(r.result, src)
        update { it.copy(torrent = it.torrent.copy(sheet = sheet)) }
    }

    /** The Add sheet's choice: one download per picked audio file (artwork goes with the album as its cover). */
    fun pickTorrentFiles(sheet: com.fidelis.torrent.AddSheet, picked: Set<Int>, seeding: Boolean) = torrentWork("Starting") { t ->
        ensureEngine()
        val a = acquirer ?: error("the download engine is not running")
        val audio = sheet.audio.filter { it.index in picked }
        require(audio.isNotEmpty()) { "pick at least one audio file" }
        require(audio.size <= 200) { "a torrent may select at most 200 files" }
        t.provider.setSeeding(sheet.groupId, seeding)
        // The album folder's artwork (cover/folder/front first), fetched alongside as the cover.
        val folder = audio.first().path.substringBeforeLast('/', "")
        val art = sheet.selectable.filter { it.path.substringBeforeLast('/', "") == folder && com.fidelis.torrent.discovery.RelevanceFilter.ext(it.path) in com.fidelis.torrent.discovery.RelevanceFilter.ARTWORK }
            .minByOrNull { f -> val n = f.path.substringAfterLast('/').lowercase(); listOf("cover", "folder", "front").indexOfFirst { n.startsWith(it) }.let { if (it < 0) 9 else it } }
        val ds = a.engine.requestTorrentFiles(audio.map { f -> com.fidelis.acquisition.AcquisitionEngine.TorrentPick(sheet.groupId, f.index, f.path, f.length, null, null, null) }, "desktop", coverPending = art != null)
        if (art != null) t.fetchCover(sheet.groupId, art.index, File(musicDir(), ".fidelis-work/covers/${sheet.groupId}.img")) { f -> ds.forEach { d -> a.engine.setCover(d.id, f) } }
        update { it.copy(torrent = it.torrent.copy(sheet = null)) }
    }

    fun cancelSheet() = torrentWork("Cancelling") { t ->
        _state.value.torrent.sheet?.let { runCatching { t.provider.removeGroupNow(it.groupId) } }
        update { it.copy(torrent = it.torrent.copy(sheet = null)) }
    }

    fun searchTorrents(q: String) {
        val t = torrent ?: return
        update { it.copy(torrent = it.torrent.copy(results = emptyList(), searching = true, error = null)) }
        bg.execute {
            val found = java.util.concurrent.CopyOnWriteArrayList<TorrentResult>()
            val failed = java.util.concurrent.ConcurrentHashMap<String, String>()
            runCatching {
                kotlinx.coroutines.runBlocking {
                    t.search(com.fidelis.torrent.discovery.MusicQuery(null, null, q.trim())) { src, why ->
                        failed[src.displayName] = why
                        update { it.copy(torrent = it.torrent.copy(error = failed.entries.joinToString("\n") { (n, w) -> "$n: $w" })) }
                    }.collect { (src, r) ->
                        torrentSources[src.displayName] = src
                        found += TorrentResult(r.title, src.displayName, r.size, r.seeders, r.relevance == com.fidelis.torrent.discovery.Relevance.AUDIO, r, r.licence)
                        update { it.copy(torrent = it.torrent.copy(results = found.sortedByDescending { x -> x.seeders ?: 0 })) }
                    }
                }
            }.onFailure { e -> update { it.copy(torrent = it.torrent.copy(error = com.fidelis.torrent.discovery.SafeHttp.redact(e.message ?: "search failed"))) } }
            update { it.copy(torrent = it.torrent.copy(searching = false)) }
        }
    }

    fun setSeeding(groupId: String, on: Boolean) = torrentWork("Updating") { it.provider.setSeeding(groupId, on) }
    fun removeTorrent(groupId: String, deletePayload: Boolean) = torrentWork("Removing") { it.provider.removeGroup(groupId, deletePayload) }

    private fun refreshTorrents() {
        val t = torrent ?: return
        val rows = t.provider.groups().map { g ->
            val st = t.provider.status(g.group_id)
            val sel = g.selection.trim('[', ']').split(',').mapNotNull { it.trim().toIntOrNull() }
            val total = sel.sumOf { st?.fileLengths?.getOrNull(it) ?: 0L }
            val have = sel.sumOf { st?.fileProgress?.getOrNull(it) ?: 0L }
            TorrentRow(g.group_id, g.title ?: "Torrent", if (total > 0) have.toFloat() / total else 0f, st?.downBps, st?.upBps, st?.peers,
                g.seeding == 1L, st?.paused == true, false, total > 0 && have == total, sel.size)
        }
        update { it.copy(torrent = it.torrent.copy(groups = rows)) }
    }

    @Volatile private var rescanQueued = false
    /** After imports: one rescan a few seconds after the last one, not one per track. */
    private fun rescanSoon() { if (rescanQueued) return; rescanQueued = true; bg.schedule({ rescanQueued = false; rescan() }, 5, TimeUnit.SECONDS) }

    /** Indexes the music folder (new or changed files only) and shares it. */
    fun rescan() = bg.execute {
        val a = acquirer ?: return@execute
        val dir = musicDir()
        runCatching { library.scan(FileEntries.walk(dir), removeMissing = true) }
        a.refreshShares { path -> FileEntries.resolveInside(dir, path)?.inputStream() ?: error("not shared") }
        bg.schedule({ update { it.copy(sharing = a.client.sharingEnabled, sharedFiles = a.client.sharedFileCount) } }, 3, TimeUnit.SECONDS)
    }

    /** Wishes for streamed songs that are still downloading (Save, Like, Add to playlist). */
    val saves by lazy { com.fidelis.acquisition.SaveIntents(library, File(configDir, "save-intents.json")) }

    /**
     * Save a streamed song to the library, optionally liking it ([favourite]) or adding it to [playlist]: Soulseek
     * songs through Soulseek (the streamed bytes are reused), Internet Archive and BitTorrent songs through the
     * torrent engine (only that one file). Playlists take it once it has been verified and imported.
     */
    fun saveStream(item: com.fidelis.playback.QueueItem, favourite: Boolean = false, playlist: Long? = null): String {
        val src = streaming.saveSource(item) ?: error("this song can't be saved")
        fun wish(path: String, size: Long) = saves.add(com.fidelis.acquisition.SaveIntents.Intent(path, size, item.title, item.artist, favourite, setOfNotNull(playlist)))
        val what = when { favourite -> "liked"; playlist != null -> "added to the playlist"; else -> "in your library" }
        when (src) {
            is com.fidelis.torrent.stream.StreamingHub.SaveSource.Soulseek -> {
                if (acquirer == null) error("sign in to Soulseek to save it")
                wish(src.path, src.size); saveStreamed(item)
            }
            else -> torrentWork("Saving") { t ->
                val (sheet, f) = t.sheetForStream(src)
                wish(f.path, f.length)
                pickTorrentFiles(sheet, setOf(f.index), _state.value.torrent.settings.seedByDefault)
            }
        }
        return "Saving ${item.title}: it will be $what once downloaded"
    }

    private fun refresh() {
        acquirer?.let { a -> update { it.copy(downloads = a.downloads(), diagnostics = a.client.stats.toString()) } }
        // Streamed songs the user saved, liked or added to a playlist join it once imported.
        acquirer?.let { a -> if (saves.pending().isNotEmpty()) runCatching { saves.reconcile(a.downloads()) }.getOrNull()?.lastOrNull()?.let { m -> update { it.copy(message = m) } } }
        runCatching { refreshTorrents() }
    }

    fun search(query: String) {
        val a = acquirer ?: return
        val q = query.trim().takeIf { com.fidelis.acquisition.SearchText.searchable(it) } ?: return
        search?.close()
        update { it.copy(search = SearchState(q)) }
        bg.execute {
            val s = runCatching { a.search(q) }.getOrElse { e -> update { it.copy(search = SearchState(q, searching = false), message = e.message) }; return@execute }
            search = s
            update { it.copy(search = it.search?.copy(blocked = s.blocked)) }
            s.onChange { albums -> if (search === s) update { it.copy(search = it.search?.copy(albums = albums, responses = s.responses, files = s.files)) } }
            bg.schedule({ if (search === s) update { it.copy(search = it.search?.copy(searching = false)) } }, 45, TimeUnit.SECONDS)
        }
    }

    fun clearSearch() { search?.close(); search = null; update { it.copy(search = null) } }

    fun download(hit: AlbumHit, tracks: List<FileInfo>? = null) {
        val a = acquirer ?: return
        a.downloadAlbumGuarded(hit, tracks) { n, skipped ->
            val skip = skipped.entries.joinToString("; ") { (why, k) -> "$k $why" }
            update { it.copy(message = (if (n == 0 && skipped.isNotEmpty()) "Nothing new to download" else "Queued $n ${if (n == 1) "track" else "tracks"} from ${hit.album}") + (if (skip.isNotEmpty()) " · skipped: $skip" else "")) }
            refresh()
        }
    }

    fun cancel(id: String) = bg.execute { acquirer?.cancel(id); refresh() }
    fun select(id: String, candidate: String) = bg.execute { acquirer?.select(id, candidate); refresh() }
    fun dismissMessage() = update { it.copy(message = null) }
    /** The signed-in Soulseek client (for the DJ model's online ideas), or null. */
    fun soulseekClient(): com.fidelis.soulseek.SoulseekClient? = acquirer?.client

    fun connectionLog(): String = acquirer?.client?.let { "Fidelis Soulseek log · ${it.stats}\n" + it.logText() } ?: "Not signed in."

    override fun close() { search?.close(); runCatching { streaming.close() }; acquirer?.close(); torrent?.close(); bg.shutdownNow() }

    companion object {
        fun openDb(file: File): app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver {
            file.parentFile.mkdirs()
            val props = Properties().apply { put("foreign_keys", "true"); put("journal_mode", "WAL"); put("busy_timeout", "10000") }
            return app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver("jdbc:sqlite:${file.absolutePath}", props)
        }
    }
}
