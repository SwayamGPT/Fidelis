package com.fidelis.spotify

import java.io.File
import kotlin.io.path.createTempDirectory
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class ConnectTest {
    private val tmp = createTempDirectory("fidelis-spotify").toFile()
    private val fake = FakeSpotify()
    @AfterTest fun cleanup() { fake.close(); tmp.deleteRecursively() }

    private val tokenFile get() = File(tmp, "token.json")
    private fun auth() = SpotifyAuth("client-123", fake.url, tokenFile)

    /** Logs in through the fake: what the browser round trip would produce. */
    private fun login(a: SpotifyAuth = auth()): StoredToken {
        val pkce = Pkce(); val state = "s-1"
        val code = fake.approve(pkce.challenge)
        return a.completeLogin(mapOf("code" to code, "state" to state), state, "http://127.0.0.1:8888/callback", pkce)
    }

    private fun api(a: SpotifyAuth = auth()) = SpotifyWebApi({ a.validToken()!!.accessToken }, fake.url, sleeper = {})

    private val fast = D2Config("spotify:track:4uLU6hMCjMI75M1A2tKUQC", observeMs = 600, pollMs = 50, settleMs = 1500)

    @Test fun pkceMatchesRfc7636Example() {
        // RFC 7636 Appendix B.
        val p = Pkce("dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk")
        assertEquals("E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM", p.challenge)
        val r = Pkce()
        assertTrue(r.verifier.length in 43..128 && r.verifier.all { it.isLetterOrDigit() || it in "-_" })
    }

    @Test fun authorizeUrlCarriesPkceAndState() {
        val p = Pkce()
        val u = auth().authorizeUrl("http://127.0.0.1:8888/callback", p, "xyz")
        val q = SpotifyAuth.parseQuery(u.substringAfter('?'))
        assertEquals("S256", q["code_challenge_method"]); assertEquals(p.challenge, q["code_challenge"])
        assertEquals("xyz", q["state"]); assertEquals("http://127.0.0.1:8888/callback", q["redirect_uri"])
        assertFalse(u.contains(p.verifier), "the verifier must never leave the app")
    }

    @Test fun loginStoresTokenWithoutExposingIt() {
        val t = login()
        assertEquals(fake.accessToken, t.accessToken)
        assertTrue(tokenFile.isFile)
        assertFalse(t.toString().contains(t.accessToken))
        assertEquals(t.accessToken, auth().load()!!.accessToken)
    }

    @Test fun stateMismatchIsRejected() {
        val p = Pkce(); val code = fake.approve(p.challenge)
        assertFailsWith<AuthException> { auth().completeLogin(mapOf("code" to code, "state" to "evil"), "s-1", "r", p) }
        assertFalse(tokenFile.exists())
    }

    @Test fun wrongVerifierIsRejectedByServer() {
        val code = fake.approve(Pkce().challenge)
        assertFailsWith<AuthException> { auth().completeLogin(mapOf("code" to code, "state" to "s"), "s", "r", Pkce()) }
    }

    @Test fun expiredTokenRefreshesAndKeepsRefreshToken() {
        val t = login()
        val rt = t.refreshToken
        tokenFile.writeText(tokenFile.readText().replace(Regex("\"expiresAtEpochSec\":\\d+"), "\"expiresAtEpochSec\":0"))
        val r = auth().validToken()!!
        assertNotEquals(t.accessToken, r.accessToken)
        assertEquals(rt, r.refreshToken, "no rotated refresh token returned: keep the old one")
        assertEquals(fake.accessToken, r.accessToken)
    }

    @Test fun d2HappyPath() {
        login()
        val t = D2Test(api(), fast, log = {})
        assertEquals(Verdict.PASS, t.run(), t.checks.joinToString("\n"))
        assertEquals(listOf("web api", "desktop device", "play", "progress", "pause", "resume", "seek", "handoff to local"), t.checks.map { it.name })
    }

    @Test fun d2NoDesktopDeviceIsInconclusive() {
        fake.devices = listOf(Device("phone-1", false, false, "Pixel", "Smartphone"))
        login()
        assertEquals(Verdict.INCONCLUSIVE, D2Test(api(), fast, log = {}).run())
    }

    @Test fun d2WithoutPremiumFails() {
        fake.premium = false
        login()
        val t = D2Test(api(), fast, log = {})
        assertEquals(Verdict.FAIL, t.run())
        assertTrue(t.checks.last().evidence.contains("Premium"))
    }

    @Test fun d2InvalidTokenFails() {
        login()
        val t = D2Test(SpotifyWebApi({ "bogus" }, fake.url), fast, log = {})
        assertEquals(Verdict.FAIL, t.run())
        assertTrue(t.checks.single().evidence.contains("401"))
    }

    @Test fun rateLimitIsRetried() {
        login()
        fake.rateLimitFirst = 2
        val a = api()
        assertEquals(2, a.devices().size)
        assertEquals(2, a.rateLimitedRetries)
    }

    @Test fun handoffRefusesWhenSpotifyKeepsPlaying() {
        login()
        val a = api()
        a.transfer("desk-1"); a.play("desk-1", listOf("spotify:track:x"))
        fake.ignorePause = true
        val (ok, ev) = SessionArbiter(a, settleMs = 300, pollMs = 50).handoffToLocal()
        assertFalse(ok, ev)
        fake.ignorePause = false
        assertTrue(SessionArbiter(a, settleMs = 300, pollMs = 50).handoffToLocal().first)
    }
}
