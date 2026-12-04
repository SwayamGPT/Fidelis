package com.fidelis.spotify

import java.io.File
import java.time.OffsetDateTime
import kotlin.system.exitProcess

private const val USAGE = """fidelis-connect-spike: Phase 0 Spotify Connect spike (Web API, OAuth PKCE)

Usage: fidelis-connect-spike <command> [options]

  login [--port 8888]          log in (opens the browser; redirect http://127.0.0.1:8888/callback)
  devices                      list Spotify Connect devices
  status                       what is playing
  d2 --track spotify:track:ID [--device NAME]
                               D2: transfer, play, progress, pause, resume, seek, handoff

Options:
  --client-id ID               or env FIDELIS_SPOTIFY_CLIENT_ID (from your Spotify developer app)
  --report d2-report.json      where 'd2' writes its report

Fidelis only controls Spotify; audio stays in the Spotify app. Playback control needs Premium.
"""

fun main(args: Array<String>) {
    if (args.isEmpty() || args[0] in setOf("-h", "--help", "help")) { println(USAGE); return }
    val o = parseOpts(args.drop(1))
    val clientId = o["client-id"] ?: System.getenv("FIDELIS_SPOTIFY_CLIENT_ID") ?: fail("missing --client-id (or FIDELIS_SPOTIFY_CLIENT_ID)")
    val auth = SpotifyAuth(clientId)
    if (args[0] == "login") {
        val t = auth.login(o["port"]?.toInt() ?: 8888)
        println("Logged in. Scopes: ${t.scope}. Token saved (not shown).")
        return
    }
    val api = SpotifyWebApi({ (auth.validToken() ?: fail("not logged in: run 'login' first")).accessToken })
    when (args[0]) {
        "devices" -> api.devices().forEach { println("${if (it.is_active) "*" else " "} ${it.name} [${it.type}] ${it.id}") }
        "status" -> println(api.playback()?.let { "${if (it.is_playing) "playing" else "paused"}: ${it.item?.artists?.joinToString { a -> a.name }} - ${it.item?.name} @${it.progress_ms}ms on ${it.device?.name}" } ?: "nothing playing")
        "d2" -> {
            val cfg = D2Config(o["track"] ?: fail("missing --track spotify:track:ID"), o["device"])
            val t = D2Test(api, cfg)
            val v = t.run()
            val out = File(o["report"] ?: "d2-report.json")
            out.writeText(reportJson(cfg, t, v))
            println("D2 $v. Report: ${out.absolutePath}")
            if (v == Verdict.FAIL) exitProcess(1)
        }
        else -> { println(USAGE); exitProcess(2) }
    }
}

private fun fail(msg: String): Nothing { System.err.println(msg); exitProcess(2) }

private fun parseOpts(rest: List<String>): Map<String, String> {
    val m = mutableMapOf<String, String>()
    var i = 0
    while (i < rest.size) {
        val a = rest[i]
        if (a.startsWith("--")) {
            val next = rest.getOrNull(i + 1)
            if (next == null || next.startsWith("--")) { m[a.removePrefix("--")] = "true"; i++ } else { m[a.removePrefix("--")] = next; i += 2 }
        } else i++
    }
    return m
}

private fun esc(s: String) = buildString {
    for (c in s) when {
        c == '"' -> append("\\\""); c == '\\' -> append("\\\\"); c == '\n' -> append("\\n")
        c < ' ' -> append("\\u%04x".format(c.code)); else -> append(c)
    }
}

fun reportJson(cfg: D2Config, t: D2Test, v: Verdict): String = buildString {
    append("{\n  \"schema\": \"fidelis/phase0-spotify-connect/1\",\n")
    append("  \"generatedAt\": \"${OffsetDateTime.now()}\",\n")
    append("  \"track\": \"${esc(cfg.trackUri)}\",\n")
    append("  \"verdict\": \"$v\",\n  \"checks\": [\n")
    append(t.checks.joinToString(",\n") { "    {\"name\": \"${esc(it.name)}\", \"verdict\": \"${it.verdict}\", \"evidence\": \"${esc(it.evidence)}\"}" })
    append("\n  ]\n}\n")
}
