package com.fidelis.spotify

import java.security.MessageDigest
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** In-process fake of accounts.spotify.com + api.spotify.com. */
class FakeSpotify : HttpTransport {
    val calls = mutableListOf<String>()
    var playing = false
    var ignorePause = false
    var activeDevice: String? = null
    var premium = true
    var rateLimitOnce = false
    var tokenIssued = 0
    val devices = mutableListOf(Device("pc", false, false, "MY-PC", "Computer"), Device("ph", false, false, "Phone", "Smartphone"))
    var uri = ""

    private fun ok(body: String = "") = HttpResult(if (body.isEmpty()) 204 else 200, body, emptyMap())

    override fun send(method: String, url: String, headers: Map<String, String>, body: String?): HttpResult {
        val path = url.substringAfter(".com").substringBefore('?')
        calls += "$method $path"
        if (path == "/api/token") {
            val f = SpotifyAuth.parseQuery(body)
            if (f["grant_type"] == "refresh_token" && f["refresh_token"] == "dead") return HttpResult(400, """{"error":"invalid_grant"}""", emptyMap())
            tokenIssued++
            return HttpResult(200, """{"access_token":"at$tokenIssued","expires_in":3600,"refresh_token":"rt$tokenIssued","scope":"$SPOTIFY_SCOPES"}""", emptyMap())
        }
        assertTrue(headers["Authorization"]!!.startsWith("Bearer at"), "authorized")
        if (rateLimitOnce) { rateLimitOnce = false; return HttpResult(429, "", mapOf("Retry-After" to listOf("2"))) }
        if (!premium && method != "GET") return HttpResult(403, """{"error":{"status":403,"message":"Player command failed: Premium required","reason":"PREMIUM_REQUIRED"}}""", emptyMap())
        val track = """{"uri":"$uri","name":"Song","duration_ms":200000,"type":"track","artists":[{"name":"A"},{"name":"B"}],
            "album":{"name":"Alb","images":[{"url":"https://i/s.jpg","width":64},{"url":"https://i/l.jpg","width":640}]},"external_urls":{"spotify":"https://open.spotify.com/track/x"}}"""
        return when {
            path == "/v1/me/player/devices" -> ok("""{"devices":[${devices.joinToString { """{"id":"${it.id}","is_active":${it.id == activeDevice},"name":"${it.name}","type":"${it.type}"}""" }}]}""")
            path == "/v1/me/player" && method == "GET" -> if (activeDevice == null) ok() else
                ok("""{"device":{"id":"$activeDevice","name":"dev","is_active":true},"is_playing":$playing,"progress_ms":1000,"item":$track}""")
            path == "/v1/me/player" && method == "PUT" -> { activeDevice = Regex("\"device_ids\":\\[\"(\\w+)\"").find(body!!)!!.groupValues[1]; ok() }
            path == "/v1/me/player/play" -> { uri = Regex("\"uris\":\\[\"([^\"]+)\"").find(body ?: "")?.groupValues?.get(1) ?: uri; playing = true; ok() }
            path == "/v1/me/player/pause" -> { if (!ignorePause) playing = false; ok() }
            path == "/v1/search" -> ok("""{"tracks":{"items":[$track]}}""")
            else -> HttpResult(404, "", emptyMap())
        }
    }
}

class SpotifyTest {
    private val fake = FakeSpotify()
    private val store = MemoryTokenStore()
    private var now = 1_000_000_000L
    private val auth = SpotifyAuth("cid", store, fake, clock = { now })

    private fun login(): StoredToken {
        val p = auth.begin("http://127.0.0.1:43123/callback")
        return auth.complete(p, mapOf("state" to p.state, "code" to "c"))
    }

    private fun api() = SpotifyWebApi({ auth.validToken()!!.accessToken }, fake, sleeper = {})

    @Test fun pkceChallengeIsS256OfTheVerifier() {
        val p = Pkce()
        assertTrue(p.verifier.length in 43..128)
        assertEquals(Base64.getUrlEncoder().withoutPadding().encodeToString(MessageDigest.getInstance("SHA-256").digest(p.verifier.toByteArray())), p.challenge)
        val pending = auth.begin("http://127.0.0.1:43123/callback")
        val q = SpotifyAuth.parseQuery(pending.url.substringAfter('?'))
        assertEquals("S256", q["code_challenge_method"]); assertEquals(SPOTIFY_SCOPES, q["scope"]); assertEquals(pending.state, q["state"])
        assertNull(q["client_secret"])
    }

    @Test fun stateMismatchAndDenialAreRejected() {
        val p = auth.begin("http://127.0.0.1:1/callback")
        assertFailsWith<AuthException> { auth.complete(p, mapOf("state" to "evil", "code" to "c")) }
        assertFailsWith<AuthException> { auth.complete(p, mapOf("state" to p.state, "error" to "access_denied")) }
        assertNull(store.load())
    }

    @Test fun tokensRefreshAndDeadRefreshLogsOut() {
        login()
        assertEquals("at1", auth.validToken()!!.accessToken)
        now += 3_600_000
        assertEquals("at2", auth.validToken()!!.accessToken)
        assertEquals("rt2", store.load()!!.refreshToken)
        assertFalse(store.load().toString().contains("at2"), "toString never prints tokens")
        store.save(store.load()!!.copy(refreshToken = "dead", expiresAtEpochSec = 0))
        assertFailsWith<AuthException> { auth.validToken() }
        assertFalse(auth.loggedIn())
    }

    @Test fun playTransfersToTheChosenDeviceAndShowsAttribution() {
        login()
        val p = ConnectProvider(api(), { ds -> ds.firstOrNull { it.type == "Computer" } })
        p.play("spotify:track:abc")
        assertEquals("pc", fake.activeDevice)
        val s = p.state.value
        assertTrue(s.playing); assertNull(s.error)
        val item = s.item!!
        assertEquals("https://i/l.jpg", item.coverUrl, "largest cover art")
        assertEquals(listOf("A", "B"), item.artists)
        assertEquals("https://open.spotify.com/track/x", item.link)
        assertTrue("Spotify" in item.attribution)
        p.close()
    }

    @Test fun premiumAndDeviceErrorsAreExplained() {
        login()
        fake.premium = false
        val p = ConnectProvider(api(), { it.firstOrNull() })
        p.play("spotify:track:abc")
        assertEquals("Spotify Premium is required to control playback", p.state.value.error)
        fake.devices.clear(); fake.premium = true
        p.play("spotify:track:abc")
        assertTrue(p.state.value.error!!.startsWith("No Spotify device"))
        p.close()
    }

    @Test fun rateLimitIsRetriedAfterRetryAfter() {
        login()
        val sleeps = mutableListOf<Long>()
        val a = SpotifyWebApi({ auth.validToken()!!.accessToken }, fake, sleeper = { sleeps += it })
        fake.rateLimitOnce = true
        a.devices()
        assertEquals(listOf(2000L), sleeps)
        assertEquals(1, a.rateLimitedRetries)
    }

    @Test fun searchIsLimitedAndCachedInMemory() {
        login()
        val p = ConnectProvider(api(), { null })
        assertEquals("Song", p.search("song")[0].title)
        p.search(" SONG ")
        assertEquals(1, fake.calls.count { it == "GET /v1/search" }, "second search served from the in-memory cache")
        p.close()
    }

    @Test fun ttlCacheExpires() {
        var t = 0L
        val c = TtlCache<String, Int>(ttlMs = 100, max = 2, clock = { t })
        c.put("a", 1); assertEquals(1, c.get("a"))
        t = 101; assertNull(c.get("a"))
        c.put("a", 1); c.put("b", 2); c.put("c", 3)
        assertEquals(2, c.size())
    }

    // ---- session arbiter -----------------------------------------------------------------------

    private class FakeLocal(var playing: Boolean = false, val stops: Boolean = true) : LocalSession {
        var pauses = 0
        override fun pauseLocal() { pauses++; if (stops) playing = false }
        override fun localAudible() = playing
    }

    @Test fun localStartsOnlyAfterSpotifyConfirmsItStopped() {
        login()
        val p = ConnectProvider(api(), { it.firstOrNull() }, confirmPollMs = 10)
        p.play("spotify:track:abc")
        val local = FakeLocal()
        val arb = SessionArbiter(local, { p }, settleMs = 300)
        assertTrue(arb.beginLocal().ok)
        assertFalse(fake.playing)
        assertEquals(Session.LOCAL, arb.active)

        p.play("spotify:track:abc")
        fake.ignorePause = true
        val h = arb.beginLocal()
        assertFalse(h.ok, "Spotify kept playing: local must not start")
        assertTrue("did not confirm" in h.reason)
        p.close()
    }

    @Test fun spotifyStartsOnlyAfterLocalStopped() {
        val local = FakeLocal(playing = true)
        assertTrue(SessionArbiter(local, { null }).beginSpotify().ok)
        assertEquals(1, local.pauses)
        val stuck = FakeLocal(playing = true, stops = false)
        assertFalse(SessionArbiter(stuck, { null }, settleMs = 100).beginSpotify().ok)
        val bg = FakeLocal(playing = true)
        SessionArbiter(bg, { null }).onSpotifyObservedPlaying()
        assertFalse(bg.playing, "Spotify started elsewhere: local pauses, never overlaps")
    }

    @Test fun openUrlFallback() {
        assertEquals("https://open.spotify.com/track/123", SpotifyItem.openUrl("spotify:track:123"))
        assertNotNull(SpotifyItem.from(TrackObject(uri = "spotify:track:9")).link)
    }
}
