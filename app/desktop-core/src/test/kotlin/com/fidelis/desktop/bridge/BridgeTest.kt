package com.fidelis.desktop.bridge

import com.fidelis.desktop.AppState
import com.fidelis.desktop.OutputDevice
import com.fidelis.desktop.DesktopUpdate
import com.fidelis.desktop.acquire.AcquireState
import com.fidelis.desktop.dj.DesktopDjUi
import com.fidelis.desktop.dj.DesktopModelUi
import com.fidelis.desktop.dj.DjPickUi
import com.fidelis.desktop.library.DesktopAlbum
import com.fidelis.desktop.library.DesktopTrack
import com.fidelis.desktop.player.PlayerUi
import com.fidelis.desktop.spotify.SpotifyUi
import com.fidelis.playback.PlayState
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail

class BridgeTest {
    private val spotifyItem = com.fidelis.spotify.SpotifyItem("spotify:track:1", "Song 1", listOf("Band", "Guest"), "Album", "https://i.scdn.co/image/x", 200_000, "https://open.spotify.com/track/1")

    /** A bridge over [api] with a pipe each way; lines from the core land in [out]. */
    private class Rig(api: BridgeApi) {
        val toCore = PipedOutputStream(); private val coreIn = PipedInputStream(toCore, 1 shl 16)
        private val coreOut = PipedOutputStream(); private val fromCore = PipedInputStream(coreOut, 1 shl 16)
        val bridge = UiBridge(api, coreIn, coreOut)
        val runner = Thread { bridge.run() }.apply { isDaemon = true; start() }
        val out = LinkedBlockingQueue<JsonObject>()
        init { Thread { BufferedReader(InputStreamReader(fromCore, Charsets.UTF_8)).forEachLine { out += Json.parseToJsonElement(it).jsonObject } }.apply { isDaemon = true; start() } }
        fun send(line: String) { toCore.write((line + "\n").toByteArray()); toCore.flush() }
        fun next(what: String): JsonObject = out.poll(5, TimeUnit.SECONDS) ?: fail("no message: $what")
    }

    private class FakeApi : BridgeApi {
        val counter = MutableStateFlow(0)
        override val topics: Map<String, () -> Flow<Any?>> = mapOf("counter" to { counter })
        override fun call(method: String, p: JsonObject): Any? = when (method) {
            "echo" -> p["text"]?.jsonPrimitive?.content
            "boom" -> error("it broke")
            "art.slow" -> { Thread.sleep(1500); "cover" }
            else -> error("unknown method $method")
        }
    }

    @Test fun calls_answer_with_their_id_and_errors_are_messages() {
        val r = Rig(FakeApi())
        r.send("""{"id":7,"method":"echo","params":{"text":"感電"}}""")
        val a = r.next("echo")
        assertEquals(JsonPrimitive(7), a["id"]); assertEquals(JsonPrimitive("感電"), a["result"])
        r.send("""{"id":8,"method":"boom"}""")
        assertEquals("it broke", r.next("boom")["error"]!!.jsonPrimitive.content)
        r.send("""{"id":9,"method":"nope"}""")
        assertEquals("unknown method nope", r.next("nope")["error"]!!.jsonPrimitive.content)
        r.send("not json")
        assertTrue(r.next("bad line").containsKey("error"))
    }

    @Test fun settings_sent_back_as_the_bridge_encoded_them_decode_to_the_same() {
        val t = com.fidelis.torrent.TorrentSettings(enabled = true, port = 6881, indexers = listOf(com.fidelis.torrent.TorrentSettings.Indexer("J", "https://x/api", "r")))
        assertEquals(t, SettingsBridge.torrentSettings(JsonOut.encode(t)))
    }

    @Test fun a_slow_cover_lookup_does_not_hold_up_the_commands_after_it() {
        val r = Rig(FakeApi())
        r.send("""{"id":1,"method":"art.slow"}""")
        r.send("""{"id":2,"method":"echo","params":{"text":"play"}}""")
        assertEquals(JsonPrimitive(2), r.next("echo first")["id"])
        val late = r.next("the cover, later")
        assertEquals(JsonPrimitive(1), late["id"]); assertEquals(JsonPrimitive("cover"), late["result"])
    }

    @Test fun a_subscription_gets_the_state_now_and_every_change_in_order() {
        val api = FakeApi(); val r = Rig(api)
        r.send("""{"subscribe":"counter"}""")
        assertEquals(JsonPrimitive(0), r.next("initial")["state"])
        for (i in 1..20) api.counter.value = i
        // StateFlow may skip values written faster than they are read, but never reorders them; the last arrives.
        var last = 0
        while (last < 20) { val v = r.next("change")["state"]!!.jsonPrimitive.content.toInt(); assertTrue(v > last, "in order: $v after $last"); last = v }
        r.send("""{"subscribe":"nowhere"}""")
        assertEquals("no such topic", r.next("unknown topic")["error"]!!.jsonPrimitive.content)
    }

    @Test fun the_bridge_ends_when_the_front_end_closes_its_end() {
        val r = Rig(FakeApi())
        r.toCore.close()
        r.runner.join(5_000)
        assertTrue(!r.runner.isAlive, "run() returned, so the core shuts down instead of running on alone")
    }

    // ---- the message formats, pinned for the C# side -------------------------------------------------------

    private fun track(n: Int) = DesktopTrack("path:C:\\Music\\Band\\Album\\0$n Song $n.flac", "Song $n", "Band", "Album", 1, n, 200_000L + n, "24/96", "FLAC") { error("not opened in tests") }

    private fun samples(): Map<String, Any?> {
        val q = listOf(track(1), track(2), track(3))
        return mapOf(
            "app" to AppState(source = "Folder: C:\\Music", hub = "Hub: not connected", devices = listOf(OutputDevice("{0.0.0}.{dac}", "USB DAC", true, "wasapi"))),
            "app-hub" to AppState(source = "Hub", hub = "Hub: connected", devices = emptyList(),
                downloads = listOf(com.fidelis.hub.api.DownloadDto("h1", "AwaitingSelection", "Band", "Song", null, null, 1,
                    listOf(com.fidelis.hub.api.CandidateDto("c1", "peer", "Music\\Song.flac", 30_000_000, 0.71, "FLAC", 200_000)), 1, 2))),
            "library" to listOf(DesktopAlbum("album:band|album", "Album", "Band", 2024, q)),
            "player" to PlayerUi(state = PlayState.PLAYING, queue = q, index = 1, durationMs = 200_002, deviceId = "{0.0.0}.{dac}", deviceName = "USB DAC", badge = "BIT-PERFECT · WASAPI exclusive", autoplay = mapOf(q.last().key to "Because you played Song")),
            "position" to mapOf("positionMs" to 61_000L, "durationMs" to 200_002L, "index" to 1),
            "acquire" to AcquireState(username = "listener", status = "signed in", connected = true, sharedFiles = 120, musicDir = "C:\\Music",
                settings = com.fidelis.acquisition.DownloadSettings(minBits = 24, shareFormats = setOf("FLAC", "WAV")),
                diagnostics = "port 2234 reachable",
                downloads = listOf(com.fidelis.hub.api.DownloadDto("d1", "Downloading", "Band", "Song 1", "Album", null, 1,
                    listOf(com.fidelis.hub.api.CandidateDto("c1", "peer", "01 Song 1.flac", 30_000_000, 82.0, "FLAC", 240_000, listOf("free slot"))),
                    1_798_000_000_000, 1_798_000_001_000, 12_000_000, 30_000_000, "peer · 01 Song 1.flac", "Verified 24-bit / 96 kHz", "soulseek", "FLAC"))),
            "search" to SearchView.of(com.fidelis.desktop.acquire.SearchState("band album", listOf(com.fidelis.acquisition.AlbumHit("peer", "Music\\Band\\Album", "Band", "Album", "2020",
                listOf(com.fidelis.soulseek.FileInfo("Music\\Band\\Album\\01 Song 1.flac", 30_000_000, mapOf(com.fidelis.soulseek.Attr.BIT_DEPTH to 24, com.fidelis.soulseek.Attr.SAMPLE_RATE to 96000, com.fidelis.soulseek.Attr.DURATION to 240))),
                null, true, 0, 2_000_000, true, 82)), searching = false, responses = 3, files = 14))!!,
            "dj" to DesktopDjUi(enabled = true, sessionId = "s1", picks = listOf(DjPickUi(0, 0, "Song 1", "Band", listOf("New to you", "Smooth tempo (96 → 98 BPM)"))),
                past = listOf(com.fidelis.desktop.dj.DjPastSession("s0", "MIX", 1_798_000_000_000L, 10, 8, 2)), startsAfterCurrent = true),
            "djModel" to DesktopModelUi(offered = com.fidelis.djmodel.Catalog.load().models.filter { it.id == "qwen3-1.7b" }, downloading = "qwen3-1.7b", progress = 0.42f,
                ideas = listOf(com.fidelis.djmodel.Idea(com.fidelis.djmodel.Suggestion("Northern Static", "Glass Avenue", "Similar mood"), com.fidelis.djmodel.IdeaStage.FOUND_IN_SEARCH, canPlay = true, where = "Soulseek")),
                intro = "Next, Song 2 by Band.", introNote = null),
            "spotify" to SpotifyUi(clientId = "abc", builtIn = true, loggedIn = true, results = listOf(spotifyItem)),
            "spotifyPlayback" to com.fidelis.spotify.StreamingState(connected = true, playing = true, item = spotifyItem, positionMs = 61_000, device = "DESKTOP"),
            "playlists" to listOf(com.fidelis.library.PlaylistInfo(1, "Favourites", 3, true), com.fidelis.library.PlaylistInfo(2, "Mix", 12, false)),
            "playlist" to PlaylistView(2, "Mix", false, listOf(PlaylistTrack(10, "Song 1", "Band", "path:C:\\Music\\1.flac"), PlaylistTrack(11, "Elsewhere", "Band", null))),
            "sound" to SoundBridge.view(com.fidelis.dsp.DspSettings(enabled = true, preset = com.fidelis.dsp.EqPreset("My Phones", -6.5,
                listOf(com.fidelis.dsp.EqFilter(com.fidelis.dsp.FilterType.PEAKING, 105.0, 5.5, 0.7), com.fidelis.dsp.EqFilter(com.fidelis.dsp.FilterType.HIGH_SHELF, 10000.0, -3.0, 0.7, enabled = false))),
                outputRate = 96000), "USB DAC", true, listOf(com.fidelis.dsp.EqPreset("My Phones"))),
            "sound-options" to SoundBridge.options,
            "network-sources" to listOf(SourceView("s1", "webdav", "NAS", "https://nas.local/dav", "me", null, true)),
            "network-entries" to listOf(EntryView("Album", "/Album/", true, null, null, null, false), EntryView("01 Song.flac", "/01 Song.flac", false, 30_000_000, "Band", "Album", true)),
            "network-check" to CheckResult(false, "Not connected: confirm the certificate fingerprint shown, then check again", "AB:CD"),
            "torrent" to TorrentView(true, com.fidelis.torrent.TorrentSettings(enabled = true, noticeAccepted = true,
                indexers = listOf(com.fidelis.torrent.TorrentSettings.Indexer("Jackett", "http://127.0.0.1:9117/api", "ref-1"))), true, false, true, null, "Fetching the file list from peers", false,
                SheetView("g1", "Album", listOf(SheetFile(0, "Album/01.flac", 30_000_000, true), SheetFile(1, "Album/cover.jpg", 200_000, false)), 2, listOf(0), true),
                listOf(com.fidelis.desktop.acquire.TorrentRow("g0", "Other album", 0.5f, 120_000, null, 4, false, false, false, false, 10)),
                listOf(ResultView(0, "Band - Album [FLAC]", "Internet Archive", "CC BY", 300_000_000, null, true, true))),
            "settings" to SettingsView(PlaybackSettingsView(2000, "BALANCED", 0, false, true, true),
                com.fidelis.audio.api.pipeline.BufferProfile.entries.map { Choice(it.name, it.label) }, true, false, "0.0.13", 5L shl 30, 0.25, 123_456_789),
            "settings-no-engine" to SettingsView(null, emptyList(), true, false, "0.0.13", 5L shl 30, 0.25, 0),
            "nowPlaying" to NowPlayingView("FLAC 24/96", "USB DAC", "24-bit in 32 · 96 kHz", "BIT-PERFECT · WASAPI exclusive", "verified",
                "Bit-perfect to the device", true, false, 0, listOf("Exclusive mode granted"), false, "Bit-perfect to the device",
                listOf(CheckView("✓", "Decode · verified: MD5 matches", "verified")), listOf("What the DAC does after USB"),
                listOf(StageView("Source", "FLAC 24/96", true), StageView("Output", "WASAPI exclusive", null)),
                StreamView("Streaming from Soulseek · verified", "ok", "12 s buffered ahead", null, listOf("Cache: 40 MB"), false, true),
                CastView("Living room", "Cast · Original FLAC delivered", true, "playing · 1:02", "Delivery is verified.", null, true, false, 40)),
            "lyrics" to com.fidelis.library.lyrics.Lyrics(listOf(com.fidelis.library.lyrics.LyricLine(1000, "Hello", listOf(com.fidelis.library.lyrics.LyricWord(1000, "Hello"))),
                com.fidelis.library.lyrics.LyricLine(null, "Unsynced")), "LRCLIB"),
            "cast-renderers" to listOf(mapOf("name" to "Living room", "model" to null)),
            "updates-available" to DesktopUpdate.Available(com.fidelis.update.Release(com.fidelis.update.Version.parse("0.0.14")!!, "v0.0.14", false, "Notes", "https://github.com/x/releases/tag/v0.0.14",
                listOf(com.fidelis.update.Asset("fidelis-player-windows-0.0.14.msi", "https://example.invalid/a.msi", 150_000_000, "ab12"))),
                com.fidelis.update.Asset("fidelis-player-windows-0.0.14.msi", "https://example.invalid/a.msi", 150_000_000, "ab12")),
            "art" to ArtFiles.Art("C:\\Users\\me\\AppData\\Roaming\\Fidelis\\art\\ab.png", 0xFF336699.toInt()),
            "updates-idle" to DesktopUpdate.Idle,
            "updates-uptodate" to DesktopUpdate.UpToDate("0.0.13"),
            "updates-failed" to DesktopUpdate.Failed("offline"),
            "theme-colors" to com.fidelis.design.Tokens.of(com.fidelis.design.ThemeStyle.FIDELIS, com.fidelis.design.Platform.WINDOWS, true).colors,
            "theme-styles" to com.fidelis.design.ThemeStyle.forPlatform(com.fidelis.design.Platform.WINDOWS).map { mapOf("name" to it.name, "label" to it.label, "blurb" to it.blurb) },
            // Every enum the C# models mirror, so a new value on either side fails a test.
            "enums" to mapOf("PlayState" to PlayState.entries, "RepeatMode" to com.fidelis.playback.RepeatMode.entries,
                "Session" to com.fidelis.spotify.Session.entries, "SessionKind" to com.fidelis.dj.SessionKind.entries,
                "IdeaStage" to com.fidelis.djmodel.IdeaStage.entries, "FilterType" to com.fidelis.dsp.FilterType.entries),
        )
    }

    @Test fun states_encode_without_functions_or_handles_and_match_the_committed_fixtures() {
        val pretty = Json { prettyPrint = true }
        val dir = File(System.getProperty("fidelis.bridgeFixtures") ?: error("fidelis.bridgeFixtures is not set"))
        val write = System.getProperty("fidelis.bridge.writeFixtures") == "true"
        val player = JsonOut.encode(samples()["player"]).jsonObject
        val t = player["queue"]!!.let { it as kotlinx.serialization.json.JsonArray }[0].jsonObject
        assertNull(t["open"], "no function crosses the bridge"); assertEquals(JsonPrimitive(false), t["streamed"])
        assertEquals("Idle", JsonOut.encode(DesktopUpdate.Idle).jsonObject["type"]!!.jsonPrimitive.content, "a sealed case names itself")
        val stale = ArrayList<String>()
        for ((name, v) in samples()) {
            val text = pretty.encodeToString(JsonElement.serializer(), JsonOut.encode(v)) + "\n"
            val f = File(dir, "$name.json")
            // Line endings never count (a Windows checkout may turn LF into CRLF).
            if (write) { dir.mkdirs(); f.writeText(text) } else if (!f.isFile || f.readText().replace("\r\n", "\n") != text) stale += name
        }
        assertTrue(stale.isEmpty(), "bridge formats changed for $stale: update the C# models, then regenerate with -Dfidelis.bridge.writeFixtures=true")
    }
}
