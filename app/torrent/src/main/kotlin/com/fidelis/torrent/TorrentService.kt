package com.fidelis.torrent

import com.fidelis.library.db.LibraryDatabase
import com.fidelis.torrent.discovery.BuiltInIndexerCatalog
import com.fidelis.torrent.discovery.DiscoveryResult
import com.fidelis.torrent.discovery.ManualSource
import com.fidelis.torrent.discovery.MusicQuery
import com.fidelis.torrent.discovery.RelevanceFilter
import com.fidelis.torrent.discovery.TorznabConfig
import com.fidelis.torrent.discovery.TorznabSource
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flattenMerge
import kotlinx.coroutines.flow.asFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.catch
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.Closeable
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/** Search failures in words the user can act on (the raw message, redacted, when nothing better is known). */
object SearchErrors {
    private fun unreachable(chain: List<Throwable>, m: String) =
        chain.any { it is java.net.ConnectException || it is java.net.SocketTimeoutException || it is java.net.NoRouteToHostException } ||
            Regex("(?i)failed to connect|ETIMEDOUT|ECONNREFUSED|EHOSTUNREACH|ENETUNREACH").containsMatchIn(m)

    fun describe(e: Throwable): String {
        if (e is com.fidelis.torrent.discovery.TorznabException) return e.message ?: "search failed"
        val chain = generateSequence(e) { it.cause }.toList()
        val m = chain.mapNotNull { it.message }.joinToString(" · ")
        return when {
            chain.any { it is javax.net.ssl.SSLException } && Regex("(?i)parse TLS packet header|plaintext connection|not an SSL/TLS record|unrecognized SSL message").containsMatchIn(m) ->
                "this address uses https:// but the server only speaks plain HTTP: change it to http:// (fine on your own network)"
            chain.any { it is javax.net.ssl.SSLException } -> "a secure (HTTPS) connection could not be made: " + com.fidelis.torrent.discovery.SafeHttp.redact(chain.first().message ?: "TLS error")
            unreachable(chain, m) -> {
                val addr = Regex("""/((?:\d{1,3}\.){3}\d{1,3}) \(port (\d+)\)""").find(m)
                val ip = addr?.groupValues?.get(1); val port = addr?.groupValues?.get(2)
                val home = ip != null && Regex("""^(10\.|192\.168\.|172\.(1[6-9]|2\d|3[01])\.|127\.)""").containsMatchIn(ip)
                buildString {
                    append(if (ip != null) "could not reach $ip" + (port?.let { ":$it" } ?: "") else "could not connect")
                    if (home) append(". That is a home-network address: it works only while this device is on the same Wi-Fi (or a VPN such as Tailscale)")
                    else append(". Is it running and reachable from this device?")
                    if (port == "80" || port == "443") append(". No port was given: Prowlarr uses 9696 and Jackett 9117, e.g. http://$ip:9696")
                }
            }
            chain.any { it is java.net.UnknownHostException } -> "its address could not be found"
            else -> com.fidelis.torrent.discovery.SafeHttp.redact(e.message ?: e.javaClass.simpleName)
        }
    }
}

/** Settings → Downloads → Torrent (experimental). Off by default. API keys are stored by the app (DPAPI / Keystore), not here. */
@Serializable
data class TorrentSettings(
    val enabled: Boolean = false,
    val indexers: List<Indexer> = emptyList(),
    /** Seeding default for new torrents (each torrent has its own visible switch). */
    val seedByDefault: Boolean = true,
    val downloadLimitKBps: Int = 0,
    val uploadLimitKBps: Int = 0,
    /** 0 = a random port. */
    val port: Int = 0,
    val allowLan: Boolean = false,
    val mobileData: Boolean = false,
    /** Kept free on each volume, in GB. */
    val reserveGb: Int = 2,
    /** The one-time notice (IP address visible to peers; only download what you have the right to) was shown. */
    val noticeAccepted: Boolean = false,
    /** The built-in source: audio on the Internet Archive. */
    val archiveEnabled: Boolean = true,
    /** Null migrates pre-catalogue settings through the legacy archiveEnabled switch. */
    val builtInIndexerIds: Set<String>? = null,
) {
    val enabledBuiltInIndexerIds: Set<String>
        get() = builtInIndexerIds ?: if (archiveEnabled) setOf("archive.org") else emptySet()

    @Serializable
    data class Indexer(val name: String, val url: String, val keyRef: String? = null, val insecureHttpConfirmed: Boolean = false)

    fun encode(): String = json.encodeToString(serializer(), this)

    /**
     * Stored API keys that no indexer uses any more after a change from [old] to this: safe to delete. Imported
     * Prowlarr indexers share one key, so removing one of them keeps it.
     */
    fun unusedKeysSince(old: TorrentSettings): Set<String> =
        old.indexers.mapNotNull { it.keyRef }.toSet() - indexers.mapNotNull { it.keyRef }.toSet()

    companion object {
        private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
        fun decode(s: String?): TorrentSettings = s?.let { runCatching { json.decodeFromString(serializer(), it) }.getOrNull() } ?: TorrentSettings()
    }
}

/** What the Add sheet shows: the group and its files, with only audio and artwork selectable. */
data class AddSheet(val groupId: String, val title: String?, val files: List<TorrentFile>) {
    val selectable get() = files.filter { RelevanceFilter.selectable(it.path) }
    val audio get() = files.filter { RelevanceFilter.ext(it.path) in RelevanceFilter.AUDIO }

    /**
     * What is ticked when the sheet opens: the audio files of the best format present, by the user's
     * format order (an Internet Archive torrent holds every format of an item: FLAC and MP3 copies).
     * Lossy files only when no lossless format is present and lossy is allowed.
     */
    fun preselected(order: List<String>, allowLossy: Boolean): Set<Int> {
        val byCodec = audio.groupBy { com.fidelis.codec.flac.AudioFormats.byExtension(RelevanceFilter.ext(it.path))?.codec }
        val best = order.firstOrNull { byCodec.containsKey(it) } ?: byCodec.keys.filterNotNull().firstOrNull()
        return when {
            best != null -> byCodec.getValue(best).map { it.index }.toSet()
            allowLossy -> audio.map { it.index }.toSet()
            else -> emptySet()
        }
    }
}

/**
 * The torrent feature for one app process: the engine session, the provider, polling, discovery.
 * Created only when the user turns torrents on; [close] blocks until the engine has stopped (call it
 * off the UI thread).
 */
class TorrentService(
    private val db: LibraryDatabase,
    private val stateDir: File,
    val payloadRoot: File,
    settings: TorrentSettings,
    /** Reads an indexer's API key from the platform store (DPAPI / Android Keystore). */
    private val apiKey: (String) -> String? = { null },
    /** Lossy as a last resort (Settings → Downloads): lets lossy-only Archive items through. */
    private val allowLossy: () -> Boolean = { false },
    /** The built-in Internet Archive source (tests point it at a fixture server). */
    private val archiveSource: () -> com.fidelis.torrent.discovery.ArchiveSource = { com.fidelis.torrent.discovery.ArchiveSource(allowLossy = allowLossy) },
    private val openEngine: (TorrentSettings) -> TorrentEngine = { s ->
        JnaTorrentEngine.open(stateDir, payloadRoot, s.port, TorrentNetworkPolicy(allowLan = s.allowLan))
    },
) : Closeable {
    @Volatile var settings: TorrentSettings = settings; private set
    private val engine: TorrentEngine = openEngine(settings)

    /** The engine, for streaming (stream groups live in the same session as `s-` groups, C8). */
    fun streamEngine(): TorrentEngine = engine
    val provider = TorrentProvider(db, engine, payloadRoot)
    private val poller: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { Thread(it, "fidelis-torrent-poll").apply { isDaemon = true } }
    @Volatile var lastReconcile: TorrentProvider.ReconcileReport? = null; private set

    init {
        applyLimits()
        lastReconcile = provider.reconcile()
        poller.scheduleWithFixedDelay({ runCatching { provider.poll() } }, 1, 1, TimeUnit.SECONDS)
    }

    fun apply(s: TorrentSettings) {
        val lanChanged = s.allowLan != settings.allowLan
        settings = s
        applyLimits()
        if (lanChanged) runCatching { engine.setLan(s.allowLan) } // drops connections the new policy refuses
    }

    private fun applyLimits() = runCatching { engine.setLimits(settings.downloadLimitKBps * 1024, settings.uploadLimitKBps * 1024) }

    /** What streaming needs for a group in the Add sheet: (info hash, .torrent bytes or null, magnet or null). */
    fun streamInfo(groupId: String): Triple<String, ByteArray?, String?>? {
        val g = provider.group(groupId) ?: return null
        val hash = g.info_hash ?: return null
        return Triple(hash, g.torrent, g.magnet)
    }

    /** A `.torrent` file opened by the user (refused unless it holds audio). */
    fun addTorrentFile(bytes: ByteArray, title: String? = null): AddSheet {
        ManualSource.torrent(bytes)
        val gid = provider.addGroup(bytes, null, title, settings.seedByDefault)
        return AddSheet(gid, provider.group(gid)?.title, provider.files(gid))
    }

    /** A pasted magnet: blocks until the metadata arrives (bounded); call it off the UI thread. */
    fun addMagnet(uri: String): AddSheet {
        ManualSource.magnet(uri)
        val gid = provider.addGroup(null, uri, null, settings.seedByDefault)
        val files = provider.files(gid)
        if (!RelevanceFilter.hasAudio(files.map { it.path })) { runCatching { provider.removeGroupNow(gid) }; throw IllegalArgumentException("this torrent has no audio files") }
        return AddSheet(gid, provider.group(gid)?.title, files)
    }

    /**
     * Save to library for an Internet Archive or BitTorrent stream: the Add sheet of its torrent (an Archive
     * item's official `.torrent`) and the one file that is the streamed song. Blocking; call it off the UI thread.
     */
    fun sheetForStream(src: com.fidelis.torrent.stream.StreamingHub.SaveSource): Pair<AddSheet, TorrentFile> = when (src) {
        is com.fidelis.torrent.stream.StreamingHub.SaveSource.Archive -> {
            val a = archive()
            val sheet = addTorrentFile(a.fetchTorrent(a.torrentUrl(src.identifier).toString()), src.identifier)
            val f = sheet.files.firstOrNull { (it.path == src.file || it.path.endsWith("/" + src.file)) && it.length == src.size }
                ?: sheet.files.firstOrNull { it.path.substringAfterLast('/') == src.file.substringAfterLast('/') && it.length == src.size }
                ?: error("the Archive's torrent does not list this file")
            sheet to f
        }
        is com.fidelis.torrent.stream.StreamingHub.SaveSource.Torrent -> {
            val sheet = src.torrent?.let { addTorrentFile(it) } ?: addMagnet(src.magnet ?: error("no .torrent or magnet for this stream"))
            sheet to (sheet.files.firstOrNull { it.index == src.file } ?: error("the torrent does not list this file"))
        }
        is com.fidelis.torrent.stream.StreamingHub.SaveSource.Soulseek -> error("Soulseek songs are saved through Soulseek")
    }

    /** A discovery result chosen by the user: its `.torrent` is fetched safely, or its magnet used. */
    fun addResult(r: DiscoveryResult, source: com.fidelis.torrent.discovery.DiscoverySource?): AddSheet = when {
        r.torrentUrl != null && source is com.fidelis.torrent.discovery.TorrentFetcher -> when (val f = source.fetch(r.torrentUrl)) {
            is com.fidelis.torrent.discovery.Fetched.Torrent -> addTorrentFile(f.bytes, r.title)
            is com.fidelis.torrent.discovery.Fetched.Magnet -> addMagnet(f.uri)
        }
        r.magnet != null -> addMagnet(r.magnet)
        else -> throw IllegalArgumentException("this result has no link")
    }

    /**
     * The album's artwork file from the torrent: selected, then (once complete) copied through an owned
     * handle to [dest], at most 10 MB. [done] gets the file, or null when it does not arrive in time.
     */
    fun fetchCover(groupId: String, index: Int, dest: File, timeoutMs: Long = 30 * 60_000L, done: (File?) -> Unit) {
        runCatching { provider.selectExtra(groupId, index) }.onFailure { done(null); return }
        val end = System.currentTimeMillis() + timeoutMs
        poller.execute(object : Runnable {
            override fun run() {
                if (provider.fileComplete(groupId, index)) {
                    val f = runCatching {
                        provider.openFile(groupId, index).use { src ->
                            require(src.size in 1..(10L shl 20)) { "artwork too large" }
                            dest.parentFile?.mkdirs()
                            java.io.FileOutputStream(dest).channel.use { out -> var pos = 0L; while (pos < src.size) { val n = out.transferFrom(src.channel, pos, src.size - pos); if (n <= 0) break; pos += n } }
                            dest
                        }
                    }.getOrNull()
                    done(f); return
                }
                if (System.currentTimeMillis() > end) { done(null); return }
                poller.schedule(this, 2, TimeUnit.SECONDS)
            }
        })
    }

    /** Every enabled first-party provider plus the user's optional Torznab endpoints. */
    fun sources(): List<com.fidelis.torrent.discovery.DiscoverySource> =
        settings.enabledBuiltInIndexerIds.mapNotNull { id -> BuiltInIndexerCatalog.create(id, ::archive) } + torznab()

    private val archiveOnce by lazy { archiveSource() }
    private fun archive() = archiveOnce

    private fun torznab(): List<TorznabSource> = settings.indexers.mapNotNull { i ->
        runCatching { TorznabSource(TorznabConfig(i.name, i.url, i.keyRef?.let(apiKey), i.insecureHttpConfirmed)) }.getOrNull()
    }

    /** Every configured indexer at once; each result keeps its provenance. */
    @OptIn(kotlinx.coroutines.FlowPreview::class)
    /**
     * Every source at once. A source that fails does not stop the others: [onError] is told which one and why
     * (in words the user can act on, see [SearchErrors]), and the rest keep delivering results.
     */
    fun search(q: MusicQuery, onError: (com.fidelis.torrent.discovery.DiscoverySource, String) -> Unit = { _, _ -> }):
        Flow<Pair<com.fidelis.torrent.discovery.DiscoverySource, DiscoveryResult>> {
        val s = sources()
        if (s.isEmpty()) return emptyFlow()
        return s.asFlow().map { src ->
            src.search(q).map { src to it }.catch { e -> if (e is kotlinx.coroutines.CancellationException) throw e; onError(src, SearchErrors.describe(e)) }
        }.flattenMerge()
    }

    override fun close() {
        poller.shutdownNow()
        engine.close()
    }
}
