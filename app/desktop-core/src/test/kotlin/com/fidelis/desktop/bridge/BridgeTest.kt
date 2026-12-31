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
            "library" to listOf(DesktopAlbum("album:band|album", "Album", "Band", 2024, q)),
            "player" to PlayerUi(state = PlayState.PLAYING, queue = q, index = 1, durationMs = 200_002, deviceId = "{0.0.0}.{dac}", deviceName = "USB DAC", badge = "BIT-PERFECT · WASAPI exclusive"),
            "position" to mapOf("positionMs" to 61_000L, "durationMs" to 200_002L, "index" to 1),
            "acquire" to AcquireState(username = "listener", status = "signed in", connected = true),
            "dj" to DesktopDjUi(enabled = true, sessionId = "s1", picks = listOf(DjPickUi(0, 0, "Song 1", "Band", listOf("New to you", "Smooth tempo (96 → 98 BPM)"))),
                past = listOf(com.fidelis.desktop.dj.DjPastSession("s0", "MIX", 1_798_000_000_000L, 10, 8, 2)), startsAfterCurrent = true),
            "djModel" to DesktopModelUi(offered = com.fidelis.djmodel.Catalog.load().models.filter { it.id == "qwen3-1.7b" }, downloading = "qwen3-1.7b", progress = 0.42f,
                ideas = listOf(com.fidelis.djmodel.Idea(com.fidelis.djmodel.Suggestion("Northern Static", "Glass Avenue", "Similar mood"), com.fidelis.djmodel.IdeaStage.FOUND_IN_SEARCH, canPlay = true, where = "Soulseek")),
                intro = "Next, Song 2 by Band.", introNote = null),
            "spotify" to SpotifyUi(clientId = "abc", builtIn = true),
            "updates-idle" to DesktopUpdate.Idle,
            "updates-uptodate" to DesktopUpdate.UpToDate("0.0.13"),
            "updates-failed" to DesktopUpdate.Failed("offline"),
            "theme-colors" to com.fidelis.design.Tokens.of(com.fidelis.design.ThemeStyle.FIDELIS, com.fidelis.design.Platform.WINDOWS, true).colors,
            "theme-styles" to com.fidelis.design.ThemeStyle.forPlatform(com.fidelis.design.Platform.WINDOWS).map { mapOf("name" to it.name, "label" to it.label, "blurb" to it.blurb) },
            // Every enum the C# models mirror, so a new value on either side fails a test.
            "enums" to mapOf("PlayState" to PlayState.entries, "RepeatMode" to com.fidelis.playback.RepeatMode.entries,
                "Session" to com.fidelis.spotify.Session.entries, "SessionKind" to com.fidelis.dj.SessionKind.entries,
                "IdeaStage" to com.fidelis.djmodel.IdeaStage.entries),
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
