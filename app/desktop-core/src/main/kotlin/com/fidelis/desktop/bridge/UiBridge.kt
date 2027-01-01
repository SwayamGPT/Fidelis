package com.fidelis.desktop.bridge

import com.fidelis.desktop.DesktopApp
import com.fidelis.desktop.library.DesktopTrack
import com.fidelis.playback.RepeatMode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.int
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.io.BufferedReader
import java.io.InputStream
import java.io.InputStreamReader
import java.io.OutputStream

/**
 * The link between the core and the WinUI front end: one JSON message per line, both ways (over the core's
 * standard input and output; the front end starts the core as its child process).
 *
 * - From the UI: `{"id":1,"method":"player.toggle","params":{...}}` → `{"id":1,"result":...}` or
 *   `{"id":1,"error":"..."}`; and `{"subscribe":"player"}` → events `{"topic":"player","state":{...}}`,
 *   sent at once and on every change.
 * - From the core, unasked: `{"topic":"openUrl","state":"https://..."}` (the UI opens the browser).
 *
 * Tracks, albums, search results and devices are referred to by their keys. The format of every state is
 * pinned by the fixtures [BridgeTest] writes; the C# side reads them strictly.
 */
/** What the bridge serves: topics to follow and a method table. [DesktopBridgeApi] is the real one. */
interface BridgeApi {
    val topics: Map<String, () -> Flow<Any?>>
    fun call(method: String, p: JsonObject): Any?
    /** Called once the bridge exists, for messages the core sends unasked. */
    fun attach(notify: (String, JsonElement) -> Unit) {}
}

class UiBridge(private val api: BridgeApi, input: InputStream, private val output: OutputStream) : AutoCloseable {
    init { api.attach(::notify) }
    private val reader = BufferedReader(InputStreamReader(input, Charsets.UTF_8))
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val subscriptions = HashMap<String, Job>()
    private val json = Json { ignoreUnknownKeys = false }

    /** Reads requests until the UI closes the stream (the core then shuts down). */
    fun run() {
        while (true) {
            val line = reader.readLine() ?: break
            if (line.isBlank()) continue
            val msg = runCatching { json.parseToJsonElement(line).jsonObject }.getOrNull()
            if (msg == null) { send(buildJsonObject { put("error", "not JSON") }); continue }
            val sub = msg["subscribe"]?.jsonPrimitive?.content
            val unsub = msg["unsubscribe"]?.jsonPrimitive?.content
            if (sub != null) { subscribe(sub); continue }
            if (unsub != null) { synchronized(subscriptions) { subscriptions.remove(unsub)?.cancel() }; continue }
            val id = msg["id"]
            val method = msg["method"]?.jsonPrimitive?.content
            val params = msg["params"] as? JsonObject ?: JsonObject(emptyMap())
            // Commands run in order, as sent. Lookups that may wait on disk or the network (covers) answer later, by id,
            // so they never hold up play or pause.
            if (method != null && slow(method)) scope.launch(Dispatchers.IO) { answer(id, method, params) }
            else answer(id, method, params)
        }
    }

    /** Calls that may wait on disk or a server: covers, and listing or checking a network source. */
    private fun slow(method: String) = method.startsWith("art.") ||
        method in setOf("network.browse", "network.check", "network.play", "torrent.testIndexer", "torrent.importProwlarr", "report.inspect", "report.certify",
            "player.lyrics", "cast.discover", "cast.to", "cast.play", "cast.pause", "cast.next", "cast.previous", "cast.stop", "cast.volume")

    private fun answer(id: JsonElement?, method: String?, params: JsonObject) {
        val r = runCatching { api.call(method ?: error("no method"), params) }
        send(buildJsonObject {
            put("id", id ?: JsonNull)
            r.fold({ put("result", JsonOut.encode(it)) }, { put("error", it.message ?: it.javaClass.simpleName) })
        })
    }

    // ---- events ------------------------------------------------------------------------------------------

    private fun subscribe(topic: String) {
        val source = api.topics[topic] ?: run { send(buildJsonObject { put("topic", topic); put("error", "no such topic") }); return }
        synchronized(subscriptions) {
            subscriptions.remove(topic)?.cancel()
            subscriptions[topic] = source().map { JsonOut.encode(it) }.distinctUntilChanged()
                .onEach { st -> send(buildJsonObject { put("topic", topic); put("state", st) }) }.launchIn(scope)
        }
    }

    /** A message the core sends unasked (e.g. a page to open in the browser). */
    fun notify(topic: String, state: JsonElement) = send(buildJsonObject { put("topic", topic); put("state", state) })

    private fun send(o: JsonObject) = synchronized(output) {
        output.write((o.toString() + "\n").toByteArray(Charsets.UTF_8)); output.flush()
    }

    override fun close() { scope.cancel() }
}

/** The real method table and topics, over the Windows player's [DesktopApp]. */
class DesktopBridgeApi(private val app: DesktopApp) : BridgeApi {
    private var notify: (String, JsonElement) -> Unit = { _, _ -> }
    override fun attach(notify: (String, JsonElement) -> Unit) {
        this.notify = notify
        // Installing an update: the front end closes (and does not restart the core) so the installer can replace both.
        app.beforeQuit = { notify("quit", JsonPrimitive("update")); Thread.sleep(300) }
    }

    /** Every topic the UI can follow. */
    override val topics: Map<String, () -> Flow<Any?>> = mapOf(
        "app" to { app.state.map { it.copy(albums = emptyList()) } },
        "library" to { app.state.map { it.albums } },
        // Without the position: it changes many times a second and has its own, throttled topic.
        "player" to { playerFlow { it.copy(positionMs = 0) } },
        "position" to { flow { while (true) { app.player?.ui?.value?.let { emit(mapOf("positionMs" to it.positionMs, "durationMs" to it.durationMs, "index" to it.index)) }; kotlinx.coroutines.delay(250) } } },
        // The search has its own topic (results change many times a second while it runs).
        "acquire" to { app.acquire.state.map { it.copy(search = null) } },
        "search" to { app.acquire.state.map { SearchView.of(it.search) } },
        "torrent" to { app.acquire.state.map { TorrentViews.of(it) } },
        // Now Playing's readout; also every second (a stream's buffer and casting move on their own).
        "nowPlaying" to {
            val p = app.player
            if (p == null) flow { emit(null) }
            else kotlinx.coroutines.flow.combine(p.ui, p.castState, flow { while (true) { emit(Unit); kotlinx.coroutines.delay(1000) } }) { u, c, _ ->
                NowPlayingViews.of(u, app.acquire.streaming, c)
            }
        },
        "dj" to { app.dj.ui },
        "djModel" to { app.djModel.ui },
        "spotify" to { app.spotify.ui },
        // What the Spotify app is playing (the provider changes on login and logout, so it is read each time).
        "spotifyPlayback" to { flow { while (true) { emit(app.spotify.provider?.state?.value ?: com.fidelis.spotify.StreamingState()); kotlinx.coroutines.delay(500) } } },
        "updates" to { app.updates.state },
        // Sound for the device in use; also changes when a preset is saved or deleted.
        "sound" to {
            val p = app.player
            if (p == null) flow { emit(SoundBridge.view(com.fidelis.dsp.DspSettings(), null, false, app.dspStore.profiles().presets)) }
            else kotlinx.coroutines.flow.combine(p.ui, dspTick) { u, _ -> SoundBridge.view(u.dsp, u.deviceName, u.deviceId != null, app.dspStore.profiles().presets) }
        },
    )

    private val dspTick = kotlinx.coroutines.flow.MutableStateFlow(0).also { t -> app.dspStore.onChange { t.value++ } }
    private val sound by lazy { SoundBridge(app.dspStore, { app.player?.ui?.value?.dsp ?: com.fidelis.dsp.DspSettings() }, { player().setDsp(it) }) }

    private fun playerFlow(f: (com.fidelis.desktop.player.PlayerUi) -> Any): Flow<Any?> =
        app.player?.ui?.map(f) ?: flow { emit(null) }

    // ---- commands ----------------------------------------------------------------------------------------

    private fun JsonObject.str(k: String) = this[k]?.jsonPrimitive?.content ?: error("missing \"$k\"")
    private fun JsonObject.strOrNull(k: String) = (this[k] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.content
    private fun JsonObject.int(k: String) = this[k]?.jsonPrimitive?.intOrNull ?: error("missing \"$k\"")
    private fun JsonObject.long(k: String) = this[k]?.jsonPrimitive?.longOrNull ?: error("missing \"$k\"")
    private fun JsonObject.bool(k: String) = this[k]?.jsonPrimitive?.booleanOrNull ?: error("missing \"$k\"")
    private fun JsonObject.keys(k: String) = this[k]?.jsonArray?.map { it.jsonPrimitive.content } ?: error("missing \"$k\"")

    private fun player() = app.player ?: error("the audio engine is not available")

    private val network by lazy { NetworkBridge(app.sources, app::playLocal) }
    private val settings by lazy { SettingsBridge(app) }
    @Volatile private var renderers: List<com.fidelis.cast.Renderer> = emptyList()
    private val playlists = PlaylistsBridge(app.collections, { app.state.value.albums }, app::playLocal, app::shuffleLocal,
        streamed = { key -> app.player?.ui?.value?.queue?.firstOrNull { it.key == key }?.streamed },
        saveStream = { item, fav, pl -> app.acquire.saveStream(item, fav, pl) })
    private val art = ArtFiles(java.io.File(com.fidelis.desktop.spotify.userConfigDir(), "art"), app.acquire.art)

    /** Library and queue tracks by key, in the order asked. */
    private fun tracks(keys: List<String>): List<DesktopTrack> {
        val all = HashMap<String, DesktopTrack>()
        app.state.value.albums.forEach { a -> a.tracks.forEach { all[it.key] = it } }
        app.player?.ui?.value?.queue?.forEach { all.putIfAbsent(it.key, it) }
        return keys.map { all[it] ?: error("no track $it") }
    }
    private fun album(key: String) = app.state.value.albums.firstOrNull { it.key == key } ?: error("no album $key")
    private fun torrentResult(i: Int) = app.acquire.state.value.torrent.results.getOrNull(i) ?: error("that result is gone")
    private fun sheet() = app.acquire.state.value.torrent.sheet ?: error("no torrent is being added")
    private fun hit(key: String) = app.acquire.state.value.search?.albums?.firstOrNull { it.key == key } ?: error("that search result is gone")

    /** The method table. Each returns what the UI needs back (often nothing: the change arrives as an event). */
    override fun call(method: String, p: JsonObject): Any? = when (method) {
        // player
        "player.toggle" -> app.toggleLocal()
        "player.pause" -> player().pause()
        "player.next" -> player().next()
        "player.previous" -> player().previous()
        "player.stop" -> player().stop()
        "player.seek" -> player().seek(p.long("ms"))
        "player.jumpTo" -> player().jumpTo(p.int("index"))
        "player.setRepeat" -> player().setRepeat(RepeatMode.valueOf(p.str("mode")))
        "player.toggleShuffle" -> player().toggleShuffle()
        "player.sleep" -> player().setSleepTimer(p["minutes"]?.jsonPrimitive?.intOrNull, p["endOfTrack"]?.jsonPrimitive?.booleanOrNull ?: false)
        "player.retryStream" -> player().retryStream()
        "player.removeFromQueue" -> player().removeFromQueue(p.int("index"))
        "player.moveInQueue" -> player().moveInQueue(p.int("from"), p.int("to"))
        "player.lyrics" -> app.player?.let { pl -> tracks(listOf(p.str("key"))).firstOrNull()?.let { pl.loadLyrics(it) } }
        "player.report" -> app.player?.playbackReport(p["json"]?.jsonPrimitive?.booleanOrNull ?: false)
        // library and queue building
        "library.play" -> app.playLocal(tracks(p.keys("keys")), p["start"]?.jsonPrimitive?.intOrNull ?: 0)
        "library.playAlbum" -> app.playLocal(album(p.str("album")).tracks, p["start"]?.jsonPrimitive?.intOrNull ?: 0)
        "library.shuffle" -> app.shuffleLocal(p.strOrNull("album")?.let { album(it).tracks } ?: app.state.value.albums.flatMap { it.tracks })
        "library.playNext" -> player().playNext(tracks(p.keys("keys")))
        "library.addToQueue" -> player().addToQueue(tracks(p.keys("keys")))
        "library.delete" -> app.deleteTracks(tracks(p.keys("keys")))
        "library.openFolder" -> app.openFolder(java.io.File(p.str("path")))
        "library.useHub" -> app.useHub()
        // output devices
        "devices.select" -> app.state.value.devices.firstOrNull { it.id == p.str("id") }?.let { app.selectDevice(it) } ?: error("no device ${p.str("id")}")
        "app.dismissMessage" -> null
        // Soulseek
        "acquire.signIn" -> app.acquire.signIn(p.str("user"), p.str("password"))
        "acquire.signOut" -> app.acquire.signOut()
        "acquire.search" -> app.acquire.search(p.str("query"))
        "acquire.clearSearch" -> app.acquire.clearSearch()
        "acquire.download" -> hit(p.str("hit")).let { h -> app.acquire.download(h, p["paths"]?.jsonArray?.map { it.jsonPrimitive.content }?.let { ps -> h.tracks.filter { it.path in ps } }) }
        "acquire.stream" -> hit(p.str("hit")).let { h -> val f = h.tracks.firstOrNull { it.path == p.str("path") } ?: error("no such file"); player().playStreams(listOf(app.acquire.streamSoulseek(h, f))) }
        "acquire.streamAlbum" -> hit(p.str("hit")).let { h ->
            val files = h.tracks.filter { it.extension in FileView.STREAMABLE }.ifEmpty { error("nothing in this album can be streamed") }
            player().playStreams(files.map { app.acquire.streamSoulseek(h, it) })
        }
        "acquire.cancel" -> app.acquire.cancel(p.str("id"))
        "acquire.select" -> app.acquire.select(p.str("id"), p.str("candidate"))
        "acquire.dismissMessage" -> app.acquire.dismissMessage()
        "acquire.rescan" -> app.acquire.rescan()
        "acquire.connectionLog" -> app.acquire.connectionLog()
        "acquire.setStreamQuota" -> app.acquire.setStreamQuota(p.long("bytes"))
        "acquire.setStreamReservedShare" -> app.acquire.setStreamReservedShare(p["share"]?.jsonPrimitive?.doubleOrNull ?: error("missing \"share\""))
        "acquire.streamSettings" -> mapOf("quota" to app.acquire.streamQuota(), "reservedShare" to app.acquire.streamReservedShare())
        // DJ
        "dj.setEnabled" -> app.dj.setEnabled(p.bool("on"))
        "dj.setHistoryOn" -> app.dj.setHistoryOn(p.bool("on"))
        "dj.setRetention" -> app.dj.setRetention(p["days"]?.jsonPrimitive?.intOrNull)
        "dj.forgetHistory" -> app.dj.forgetHistory()
        "dj.clearSessions" -> app.dj.clearSessions()
        "dj.clearAnalysis" -> app.dj.clearAnalysis()
        "dj.start" -> app.dj.start(com.fidelis.dj.SessionKind.valueOf(p.str("kind")), p.strOrNull("seedKey"),
            com.fidelis.dj.Controls(p.dbl("exploratory"), p.dbl("energetic"), p.dbl("varied"))) { t, id -> djPlay(t, id) }
        "dj.skipSegment" -> app.dj.skipSegment { app.player?.replaceUpcoming(it) }
        "dj.playNow" -> app.dj.playWaitingNow { t, id -> app.player?.playDj(t, id, now = true) }
        // DJ model
        "djModel.request" -> app.djModel.request(p.str("text")) { t, id -> djPlay(t, id) }
        "djModel.findIdeas" -> app.djModel.findIdeas()
        "djModel.setOfflineIdeas" -> app.djModel.setOfflineIdeas(p.bool("on"))
        "djModel.setOnlineIdeas" -> app.djModel.setOnlineIdeas(p.bool("on"))
        "djModel.setSpokenIntros" -> app.djModel.setSpokenIntros(p.bool("on"))
        "djModel.download" -> app.djModel.download(app.djModel.ui.value.offered.firstOrNull { it.id == p.str("model") } ?: error("no model ${p.str("model")}"))
        "djModel.remove" -> app.djModel.remove(app.djModel.ui.value.offered.firstOrNull { it.id == p.str("model") } ?: error("no model ${p.str("model")}"))
        "djModel.removeAll" -> app.djModel.removeAll()
        // Spotify
        "spotify.login" -> app.spotifyLogin { url -> notify("openUrl", JsonPrimitive(url)) }
        "spotify.logout" -> app.spotify.logout()
        "spotify.search" -> app.spotifySearch(p.str("query"))
        "spotify.toggle" -> app.toggleSpotify()
        "spotify.play" -> app.playSpotify(app.spotify.ui.value.results.firstOrNull { it.uri == p.str("uri") } ?: error("that result is gone"))
        "spotify.setup" -> com.fidelis.spotify.SpotifySetup.let { mapOf("desktopRedirect" to it.DESKTOP_REDIRECT, "androidRedirect" to it.ANDROID_REDIRECT,
            "androidPackage" to it.ANDROID_PACKAGE, "dashboardUrl" to it.DASHBOARD_URL) }
        "spotify.previous" -> app.spotifyAction { it.previous() }
        "spotify.next" -> app.spotifyAction { it.next() }
        "spotify.seek" -> p.long("ms").let { ms -> app.spotifyAction { it.seek(ms) } }
        "spotify.setClientId" -> app.setSpotifyClientId(p.str("id"))
        // updates
        "updates.check" -> app.updates.check()
        "updates.install" -> app.updates.install()
        "updates.dismiss" -> app.updates.dismiss()
        // the Fidelis look (Settings → Appearance): the shared design system's styles and colours for Windows
        "theme.styles" -> com.fidelis.design.ThemeStyle.forPlatform(com.fidelis.design.Platform.WINDOWS).map { mapOf("name" to it.name, "label" to it.label, "blurb" to it.blurb) }
        "theme.colors" -> com.fidelis.design.Tokens.of(com.fidelis.design.ThemeStyle.valueOf(p.str("style")), com.fidelis.design.Platform.WINDOWS, p.bool("dark")).colors
        // the bridge itself
        // sound (processing; off is the bit-perfect path)
        "sound.options" -> SoundBridge.options
        "sound.set" -> sound.set(p)
        "sound.graphic" -> sound.graphic(sound.gains(p), p.bool("on"))
        "sound.importAutoEq" -> sound.importAutoEq(p.str("path"))
        "sound.deletePreset" -> sound.deletePreset(p.str("name"))
        // playlists, favourites and history
        "playlists.list" -> playlists.list()
        "playlists.open" -> playlists.open(p["id"]?.jsonPrimitive?.longOrNull, p.strOrNull("kind"))
        "playlists.play" -> playlists.play(p["id"]?.jsonPrimitive?.longOrNull, p.strOrNull("kind"), p["index"]?.jsonPrimitive?.intOrNull ?: 0, p["shuffle"]?.jsonPrimitive?.booleanOrNull ?: false)
        "playlists.create" -> playlists.create(p.str("name"))
        "playlists.delete" -> playlists.delete(p.long("id"))
        "playlists.remove" -> playlists.remove(p.long("id"), p.long("recording"))
        "playlists.add" -> playlists.add(p.long("id"), p.keys("keys"))
        "playlists.export" -> playlists.export(p["id"]?.jsonPrimitive?.longOrNull, p.strOrNull("kind"), p.str("path"))
        "favourite.get" -> playlists.isFavourite(p.str("key"))
        "favourite.toggle" -> playlists.toggleFavourite(p.str("key"))
        // the hub's requests (optional: only with a hub connected)
        "hub.request" -> app.requestDownload(p.str("artist"), p.str("title"), p.strOrNull("album"), p.strOrNull("mbid"))
        "hub.select" -> app.selectCandidate(p.str("id"), p.str("candidate"))
        "hub.cancel" -> app.cancelDownload(p.str("id"))
        // lyrics, casting, streams
        "lyrics.online" -> player().lyricsOnline
        "lyrics.setOnline" -> { player().lyricsOnline = p.bool("on") }
        "cast.discover" -> player().cast.discover().also { renderers = it }.map { mapOf("name" to it.name, "model" to it.model) }
        "cast.to" -> { val r = renderers.getOrNull(p.int("index")) ?: error("look for streamers again")
            val t = player().ui.value.current ?: error("nothing is playing")
            (player().castTo(r, t, player().ui.value.positionMs) as? com.fidelis.cast.CastFormat.Refused)?.let { "Refused: ${it.why}" } }
        "cast.play" -> player().cast.play()
        "cast.pause" -> player().cast.pause()
        "cast.next" -> player().cast.next()
        "cast.previous" -> player().cast.previous()
        "cast.stop" -> player().cast.stop()
        "cast.volume" -> player().cast.setVolume(p.int("volume"))
        "stream.save" -> app.acquire.saveStream(player().ui.value.current?.streamed ?: error("nothing streamed is playing"),
            p["favourite"]?.jsonPrimitive?.booleanOrNull ?: false, p["playlist"]?.jsonPrimitive?.longOrNull)
        // settings
        "settings.get" -> settings.get()
        "settings.playback" -> settings.playback(p)
        "updates.setAutoCheck" -> { app.updates.autoCheck = p.bool("on") }
        "updates.setTestBuilds" -> { app.updates.testBuilds = p.bool("on") }
        "downloads.setSettings" -> settings.setDownloads(p["settings"] ?: error("missing \"settings\""))
        "torrent.setSettings" -> settings.setTorrent(p["settings"] ?: error("missing \"settings\""))
        "torrent.importProwlarr" -> app.acquire.importProwlarr(p.str("url"), p.str("key"), p["insecureHttpConfirmed"]?.jsonPrimitive?.booleanOrNull ?: false)
        "torrent.saveIndexerKey" -> settings.saveIndexerKey(p.str("key"))
        "torrent.testIndexer" -> settings.testIndexer(p.int("index"))
        "acquire.clearStreamCache" -> settings.clearStreamCache()
        "report.inspect" -> settings.inspect()
        "report.certify" -> settings.certify()
        // BitTorrent (experimental)
        "torrent.addMagnet" -> p.str("magnet").also { require(it.trim().startsWith("magnet:?")) { "not a magnet link" } }.let { app.acquire.addMagnet(it) }
        "torrent.openFile" -> app.acquire.openTorrentFile(java.io.File(p.str("path")))
        "torrent.search" -> app.acquire.searchTorrents(p.str("query"))
        "torrent.addResult" -> app.acquire.addResult(torrentResult(p.int("index")))
        "torrent.playArchive" -> app.acquire.playArchive(torrentResult(p.int("index"))) { items -> player().playStreams(items) }
        "torrent.pick" -> app.acquire.pickTorrentFiles(sheet(), p["indices"]?.jsonArray?.map { it.jsonPrimitive.int }?.toSet() ?: error("missing \"indices\""), p.bool("seed"))
        "torrent.cancelSheet" -> app.acquire.cancelSheet()
        "torrent.playFile" -> sheet().let { s -> val f = s.files.firstOrNull { it.index == p.int("index") } ?: error("no such file")
            player().playStreams(listOf(app.acquire.streamTorrentFile(s, f) ?: error("this torrent cannot be streamed yet"))) }
        "torrent.setSeeding" -> app.acquire.setSeeding(p.str("groupId"), p.bool("on"))
        "torrent.remove" -> app.acquire.removeTorrent(p.str("groupId"), p.bool("delete"))
        // network sources (Subsonic, WebDAV, SMB)
        "network.list" -> network.list()
        "network.browse" -> network.browse(p.str("id"), p.strOrNull("path") ?: "")
        "network.play" -> network.play(p.str("id"), p.strOrNull("path") ?: "", p.str("file"))
        "network.check" -> network.check(p.str("kind"), p.str("url"), p.strOrNull("user"), p.strOrNull("password"), p.strOrNull("share"), p.strOrNull("domain"), p.strOrNull("pin"))
        "network.add" -> network.add(p.str("kind"), p.str("name"), p.str("url"), p.strOrNull("user"), p.strOrNull("password"), p.strOrNull("share"), p.strOrNull("domain"), p.strOrNull("pin"))
        "network.remove" -> network.remove(p.str("id"))
        // covers, as files (run in the background: see UiBridge)
        "art.track" -> art.track(tracks(listOf(p.str("key"))).single())
        "art.album" -> art.album(p.str("artist"), p.str("album"))
        "bridge.topics" -> topics.keys.toList()
        "bridge.ping" -> "pong"
        else -> error("unknown method $method")
    }

    private fun JsonObject.dbl(k: String) = this[k]?.jsonPrimitive?.doubleOrNull ?: 0.0

    /** A DJ session starts after the song playing now (as on the phone); the page offers "Play now". */
    private fun djPlay(t: List<DesktopTrack>, id: String) { val queued = app.player?.playDj(t, id) ?: false; app.dj.started(t, id, queued) }

}
