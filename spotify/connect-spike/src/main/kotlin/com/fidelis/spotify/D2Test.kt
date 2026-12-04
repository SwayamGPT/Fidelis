package com.fidelis.spotify

enum class Verdict { PASS, FAIL, INCONCLUSIVE, NOT_SUPPORTED }

data class Check(val name: String, val verdict: Verdict, val evidence: String)

data class D2Config(
    val trackUri: String,
    /** Device name substring; default: the first "Computer" device (the Spotify desktop app). */
    val deviceName: String? = null,
    val observeMs: Long = 4000,
    val pollMs: Long = 500,
    val settleMs: Long = 8000,
)

/**
 * Frozen decision 8: Spotify and local playback never overlap. Before Fidelis starts local
 * playback it must pause Spotify and *observe* that it stopped; if it cannot confirm, local
 * playback must not start.
 */
class SessionArbiter(private val api: SpotifyWebApi, private val settleMs: Long = 8000, private val pollMs: Long = 500) {
    fun handoffToLocal(): Pair<Boolean, String> {
        val before = api.playback()
        if (before == null || !before.is_playing) return true to "Spotify was not playing"
        api.pause()
        val end = System.currentTimeMillis() + settleMs
        while (System.currentTimeMillis() < end) {
            val s = api.playback()
            if (s == null || !s.is_playing) return true to "Spotify paused on '${before.device?.name}' before local playback"
            Thread.sleep(pollMs)
        }
        return false to "Spotify still reports playing after ${settleMs} ms: local playback must not start"
    }
}

/** D2: control the Spotify desktop app through Connect (Web API). */
class D2Test(private val api: SpotifyWebApi, private val cfg: D2Config, private val log: (String) -> Unit = ::println) {
    val checks = mutableListOf<Check>()
    private fun check(name: String, v: Verdict, ev: String) { checks += Check(name, v, ev); log("  [$v] $name: $ev") }

    fun overall(): Verdict = when {
        checks.any { it.verdict == Verdict.FAIL } -> Verdict.FAIL
        checks.isEmpty() || checks.any { it.verdict == Verdict.INCONCLUSIVE } -> Verdict.INCONCLUSIVE
        else -> Verdict.PASS
    }

    private fun waitState(timeoutMs: Long, cond: (PlaybackState?) -> Boolean): PlaybackState? {
        val end = System.currentTimeMillis() + timeoutMs
        var s = api.playback()
        while (!cond(s) && System.currentTimeMillis() < end) { Thread.sleep(cfg.pollMs); s = api.playback() }
        return s
    }

    fun run(): Verdict {
        val devices = try { api.devices() } catch (e: WebApiException) {
            check("web api", Verdict.FAIL, e.message ?: "HTTP ${e.status}"); return overall()
        }
        check("web api", Verdict.PASS, "devices: " + devices.joinToString { "${it.name} (${it.type}${if (it.is_active) ", active" else ""}${if (it.is_restricted) ", restricted" else ""})" })
        val dev = devices.firstOrNull { d -> cfg.deviceName?.let { d.name.contains(it, ignoreCase = true) } ?: d.type.equals("Computer", true) }
        if (dev?.id == null) {
            check("desktop device", Verdict.INCONCLUSIVE, "no ${cfg.deviceName ?: "Computer"} device: open the Spotify desktop app and sign in with the same account")
            return overall()
        }
        if (dev.is_restricted) { check("desktop device", Verdict.FAIL, "'${dev.name}' is restricted: it rejects Web API commands"); return overall() }
        check("desktop device", Verdict.PASS, "'${dev.name}' id=${dev.id.take(8)}…")

        try {
            api.transfer(dev.id, play = false)
            api.play(dev.id, listOf(cfg.trackUri))
            val s1 = waitState(cfg.settleMs) { it?.is_playing == true && it.item?.uri == cfg.trackUri }
            if (s1?.is_playing != true || s1.item?.uri != cfg.trackUri) {
                check("play", Verdict.FAIL, "expected ${cfg.trackUri} playing, got ${describe(s1)}"); return overall()
            }
            check("play", Verdict.PASS, describe(s1))
            val p0 = s1.progress_ms ?: 0
            Thread.sleep(cfg.observeMs)
            val s2 = api.playback()
            val advanced = (s2?.progress_ms ?: 0) - p0
            check("progress", if (advanced > cfg.observeMs / 2) Verdict.PASS else Verdict.FAIL, "advanced ${advanced} ms in ${cfg.observeMs} ms")

            api.pause(dev.id)
            val s3 = waitState(cfg.settleMs) { it?.is_playing == false }
            check("pause", if (s3?.is_playing == false) Verdict.PASS else Verdict.FAIL, describe(s3))

            api.play(dev.id)
            val s4 = waitState(cfg.settleMs) { it?.is_playing == true }
            check("resume", if (s4?.is_playing == true && s4.item?.uri == cfg.trackUri) Verdict.PASS else Verdict.FAIL, describe(s4))

            val target = 30_000L
            api.seek(target, dev.id)
            val s5 = waitState(cfg.settleMs) { (it?.progress_ms ?: 0) in target..target + cfg.settleMs + 2000 }
            check("seek", if ((s5?.progress_ms ?: 0) in target..target + cfg.settleMs + 2000) Verdict.PASS else Verdict.FAIL,
                "asked ${target} ms, now ${s5?.progress_ms} ms")

            val (ok, ev) = SessionArbiter(api, cfg.settleMs, cfg.pollMs).handoffToLocal()
            check("handoff to local", if (ok) Verdict.PASS else Verdict.FAIL, ev)
        } catch (e: WebApiException) {
            val hint = if (e.status == 403) " (Premium is required for playback control)" else ""
            check("control", Verdict.FAIL, (e.message ?: "HTTP ${e.status}") + hint)
        }
        if (api.rateLimitedRetries > 0) log("  note: ${api.rateLimitedRetries} rate-limited retries")
        return overall()
    }

    private fun describe(s: PlaybackState?) = if (s == null) "nothing playing" else
        "playing=${s.is_playing} ${s.item?.artists?.joinToString { it.name }} - ${s.item?.name} @${s.progress_ms}ms on ${s.device?.name}"
}
