package com.fidelis.spotifyremote

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import com.spotify.android.appremote.api.ConnectionParams
import com.spotify.android.appremote.api.Connector
import com.spotify.android.appremote.api.SpotifyAppRemote
import com.spotify.protocol.client.Subscription
import com.spotify.protocol.types.PlayerState
import java.io.File
import java.time.OffsetDateTime
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

enum class Verdict { PASS, FAIL, INCONCLUSIVE, NOT_SUPPORTED }

data class Check(val name: String, val verdict: Verdict, val evidence: String)

/**
 * D1: App Remote connects, controls playback, observes state, and survives Spotify being killed.
 * Runs on a worker thread; App Remote callbacks arrive on the main thread.
 */
class D1Runner(
    private val ctx: Context,
    private val clientId: String,
    private val redirectUri: String,
    private val trackUri: String,
    private val log: (String) -> Unit,
) {
    val checks = mutableListOf<Check>()
    private val main = Handler(Looper.getMainLooper())
    private val latest = AtomicReference<PlayerState?>(null)
    @Volatile private var disconnectedWith: Throwable? = null
    private var remote: SpotifyAppRemote? = null
    private var sub: Subscription<PlayerState>? = null

    private fun check(name: String, v: Verdict, ev: String) { checks += Check(name, v, ev); log("[$v] $name: $ev") }

    fun overall(): Verdict = when {
        checks.any { it.verdict == Verdict.FAIL } -> Verdict.FAIL
        checks.isEmpty() || checks.any { it.verdict == Verdict.INCONCLUSIVE || it.verdict == Verdict.NOT_SUPPORTED } -> Verdict.INCONCLUSIVE
        else -> Verdict.PASS
    }

    /** Connects (with the Spotify app's own auth screen on first use). Null + reason on failure. */
    private fun connect(timeoutSec: Long = 60): Pair<SpotifyAppRemote?, String> {
        val latch = CountDownLatch(1)
        val result = AtomicReference<Pair<SpotifyAppRemote?, String>>(null to "timed out after ${timeoutSec}s")
        val params = ConnectionParams.Builder(clientId).setRedirectUri(redirectUri).showAuthView(true).build()
        main.post {
            SpotifyAppRemote.connect(ctx, params, object : Connector.ConnectionListener {
                override fun onConnected(r: SpotifyAppRemote) {
                    if (latch.count > 0) { result.set(r to "connected"); latch.countDown() }
                }
                override fun onFailure(t: Throwable) {
                    // Called on initial failure AND later when an established connection drops.
                    if (latch.count > 0) { result.set(null to "${t.javaClass.simpleName}: ${t.message}"); latch.countDown() }
                    else disconnectedWith = t
                }
            })
        }
        latch.await(timeoutSec, TimeUnit.SECONDS)
        return result.get()
    }

    private fun subscribe(r: SpotifyAppRemote) {
        sub?.cancel()
        sub = r.playerApi.subscribeToPlayerState().setEventCallback { latest.set(it) } as Subscription<PlayerState>
    }

    private fun waitState(timeoutMs: Long, cond: (PlayerState) -> Boolean): PlayerState? {
        val end = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < end) {
            latest.get()?.let { if (cond(it)) return it }
            Thread.sleep(100)
        }
        return latest.get()
    }

    private fun describe(s: PlayerState?) =
        if (s == null) "no state" else "${s.track?.artist?.name} - ${s.track?.name} (${s.track?.uri}) paused=${s.isPaused} pos=${s.playbackPosition}ms"

    private fun <T> call(name: String, r: com.spotify.protocol.client.CallResult<T>): Boolean {
        val res = r.await(10, TimeUnit.SECONDS)
        if (!res.isSuccessful) check(name, Verdict.FAIL, "call failed: ${res.errorMessage ?: res.error?.javaClass?.simpleName}")
        return res.isSuccessful
    }

    fun run(): Verdict {
        if (clientId.isBlank()) { check("config", Verdict.INCONCLUSIVE, "built without -PspotifyClientId"); return overall() }
        if (!SpotifyAppRemote.isSpotifyInstalled(ctx)) { check("spotify installed", Verdict.INCONCLUSIVE, "the Spotify app is not installed"); return overall() }
        check("spotify installed", Verdict.PASS, "Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")

        val (r, why) = connect()
        if (r == null) {
            val v = if (why.startsWith("UserNotAuthorized") || why.startsWith("NotLoggedIn") || why.startsWith("AuthenticationFailed")) Verdict.INCONCLUSIVE else Verdict.FAIL
            check("connect", v, why + " (check client id, redirect URI, package name and SHA-1 in the Spotify dashboard)")
            return overall()
        }
        remote = r
        check("connect", Verdict.PASS, why)
        subscribe(r)

        if (!call("play", r.playerApi.play(trackUri))) return finish()
        val s1 = waitState(10_000) { it.track?.uri == trackUri && !it.isPaused }
        check("play + observe", if (s1?.track?.uri == trackUri && !s1.isPaused) Verdict.PASS else Verdict.FAIL, describe(s1))

        val p0 = latest.get()?.playbackPosition ?: 0
        Thread.sleep(3000)
        // Spotify sends state on changes, not every tick: ask for the current state.
        val now = r.playerApi.playerState.await(5, TimeUnit.SECONDS).data
        val adv = (now?.playbackPosition ?: 0) - p0
        check("progress", if (adv > 1500) Verdict.PASS else Verdict.FAIL, "advanced ${adv} ms in 3000 ms")

        if (call("pause", r.playerApi.pause())) {
            val s = waitState(5000) { it.isPaused }
            check("pause", if (s?.isPaused == true) Verdict.PASS else Verdict.FAIL, describe(s))
        }
        if (call("resume", r.playerApi.resume())) {
            val s = waitState(5000) { !it.isPaused }
            check("resume", if (s?.isPaused == false) Verdict.PASS else Verdict.FAIL, describe(s))
        }
        call("pause before kill", r.playerApi.pause())

        // Survive Spotify being killed: end its (background) process, expect a disconnect callback,
        // then reconnect and control playback again.
        disconnectedWith = null
        val am = ctx.getSystemService(ActivityManager::class.java)
        for (pkg in listOf("com.spotify.music")) am.killBackgroundProcesses(pkg)
        val end = System.currentTimeMillis() + 15_000
        while (disconnectedWith == null && r.isConnected && System.currentTimeMillis() < end) Thread.sleep(100)
        if (disconnectedWith == null && r.isConnected) {
            check("kill detected", Verdict.INCONCLUSIVE, "Spotify was not killed (it may run a foreground service); force-stop it in Settings and run again")
        } else {
            check("kill detected", Verdict.PASS, "connection dropped: ${disconnectedWith?.javaClass?.simpleName ?: "isConnected=false"}")
            SpotifyAppRemote.disconnect(r)
            latest.set(null)
            val t0 = System.currentTimeMillis()
            val (r2, why2) = connect()
            if (r2 == null) { check("reconnect", Verdict.FAIL, why2); return finish() }
            remote = r2
            subscribe(r2)
            check("reconnect", Verdict.PASS, "reconnected in ${System.currentTimeMillis() - t0} ms (Spotify relaunched)")
            if (call("play after reconnect", r2.playerApi.play(trackUri))) {
                val s = waitState(10_000) { it.track?.uri == trackUri && !it.isPaused }
                check("control after reconnect", if (s?.isPaused == false) Verdict.PASS else Verdict.FAIL, describe(s))
            }
            call("final pause", r2.playerApi.pause())
        }
        return finish()
    }

    private fun finish(): Verdict {
        sub?.cancel()
        remote?.let { r -> main.post { SpotifyAppRemote.disconnect(r) } }
        return overall()
    }

    fun writeReport(dir: File): File {
        fun esc(s: String) = s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n")
        val f = File(dir, "d1-report.json")
        f.writeText(buildString {
            append("{\n  \"schema\": \"fidelis/phase0-spotify-appremote/1\",\n")
            append("  \"generatedAt\": \"${OffsetDateTime.now()}\",\n")
            append("  \"device\": \"${esc(Build.MANUFACTURER + " " + Build.MODEL)}\",\n")
            append("  \"track\": \"${esc(trackUri)}\",\n  \"verdict\": \"${overall()}\",\n  \"checks\": [\n")
            append(checks.joinToString(",\n") { "    {\"name\": \"${esc(it.name)}\", \"verdict\": \"${it.verdict}\", \"evidence\": \"${esc(it.evidence)}\"}" })
            append("\n  ]\n}\n")
        })
        return f
    }
}
