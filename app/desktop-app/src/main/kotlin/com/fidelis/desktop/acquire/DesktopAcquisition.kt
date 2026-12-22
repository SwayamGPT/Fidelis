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
) {
    val active get() = downloads.count { it.state !in States.TERMINAL }
}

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
    @Volatile private var search: LiveSearch? = null

    private fun update(f: (AcquireState) -> AcquireState) = synchronized(_state) { _state.value = f(_state.value) }

    init {
        update { it.copy(musicDir = musicDir().absolutePath) }
        creds.load()?.let { (u, p) -> bg.execute { connect(u, p) } }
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
        val a = Acquirer(library, client, File(dir, ".fidelis-work"), FileImportSink(dir),
            MusicBrainzClient(userAgent = "Fidelis/1.0 ( https://github.com/SwayamGPT/Fidelis )"), "desktop",
            EngineConfig(musicDir = dir), coverArt = coverArt())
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
        a.setSharing(true)
        update { it.copy(username = user, musicDir = dir.absolutePath) }
        rescan()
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

    private fun refresh() { acquirer?.let { a -> update { it.copy(downloads = a.downloads(), diagnostics = a.client.stats.toString()) } } }

    fun search(query: String) {
        val a = acquirer ?: return
        val q = query.trim().takeIf { it.length >= 2 } ?: return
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
    fun connectionLog(): String = acquirer?.client?.let { "Fidelis Soulseek log · ${it.stats}\n" + it.logText() } ?: "Not signed in."

    override fun close() { search?.close(); acquirer?.close(); bg.shutdownNow() }

    companion object {
        fun openDb(file: File): app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver {
            file.parentFile.mkdirs()
            val props = Properties().apply { put("foreign_keys", "true"); put("journal_mode", "WAL"); put("busy_timeout", "10000") }
            return app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver("jdbc:sqlite:${file.absolutePath}", props)
        }
    }
}
