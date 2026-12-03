package com.fidelis.acq

import java.io.File
import java.time.OffsetDateTime
import kotlin.system.exitProcess

private const val USAGE = """fidelis-slskd-spike: Phase 0 acquisition spike (slskd REST API)

Usage: fidelis-slskd-spike <command> [options]

  status                                   slskd version and Soulseek login state
  search --artist A --title T [--duration S]   search and show ranked FLAC candidates
  c1 --artist A --title T --downloads DIR [--library DIR] [--duration S]
                                           C1: search, download, cancel, resume, flac -t, import

Common options:
  --url http://127.0.0.1:5030    slskd address (keep slskd on localhost)
  --api-key-env SLSKD_API_KEY    name of the environment variable holding the API key
  --flac flac                    path to flac(.exe) for 'flac -t'
  --report c1-report.json        where 'c1' writes its JSON report

Only acquire music you have the right to.
"""

fun main(args: Array<String>) {
    if (args.isEmpty() || args[0] in setOf("-h", "--help", "help")) { println(USAGE); return }
    val o = parseOpts(args.drop(1))
    val key = System.getenv(o["api-key-env"] ?: "SLSKD_API_KEY")
    val api = SlskdClient(o["url"] ?: "http://127.0.0.1:5030", key)
    fun query() = TrackQuery(o["artist"] ?: usage("--artist"), o["title"] ?: usage("--title"), o["duration"]?.toInt(), o["live"] == "true")
    when (args[0]) {
        "status" -> {
            val a = api.application()
            println("slskd ${a.version?.full ?: a.version?.current ?: "?"}: server=${a.server.state} connected=${a.server.isConnected} loggedIn=${a.server.isLoggedIn}")
        }
        "search" -> {
            val q = query()
            val s = api.startSearch(q.searchText)
            var cur = s
            while (!cur.isComplete) { Thread.sleep(500); cur = api.search(s.id) }
            val r = Ranking.rank(api.searchResponses(s.id), q)
            runCatching { api.deleteSearch(s.id) }
            println("${r.candidates.size} candidates, ${r.rejected.size} rejected")
            r.candidates.take(20).forEach { c ->
                println("%5.1f  %-20s %s  [%s/%s, %d MB, slot=%s]%s".format(c.score, c.username.take(20), c.file.filename,
                    c.file.bitDepth ?: "?", c.file.sampleRate ?: "?", c.file.size / 1_000_000, c.hasFreeUploadSlot,
                    if (c.manualReview.isEmpty()) "" else "  REVIEW: ${c.manualReview.joinToString()}"))
            }
            r.rejected.groupBy { it.reason.substringBefore(" (") }.forEach { (k, v) -> println("  rejected ${v.size}: $k") }
        }
        "c1" -> {
            val cfg = C1Config(
                query = query(),
                downloadsDir = File(o["downloads"] ?: usage("--downloads")),
                library = o["library"]?.let(::File),
                journalFile = File(o["journal"] ?: "fidelis-import-journal.jsonl"),
                flacExe = o["flac"] ?: "flac",
            )
            val t = C1Test(api, cfg)
            val v = t.run()
            val out = File(o["report"] ?: "c1-report.json")
            out.writeText(reportJson(cfg, t, v))
            println("C1 $v. Report: ${out.absolutePath}")
            if (v == Verdict.FAIL) exitProcess(1)
        }
        else -> { println(USAGE); exitProcess(2) }
    }
}

private fun usage(missing: String): Nothing { System.err.println("missing $missing\n\n$USAGE"); exitProcess(2) }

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

fun reportJson(cfg: C1Config, t: C1Test, v: Verdict): String = buildString {
    append("{\n  \"schema\": \"fidelis/phase0-slskd/1\",\n")
    append("  \"generatedAt\": \"${OffsetDateTime.now()}\",\n")
    append("  \"query\": \"${esc(cfg.query.searchText)}\",\n")
    append("  \"finalState\": \"${t.state}\",\n")
    append("  \"verdict\": \"$v\",\n  \"checks\": [\n")
    append(t.checks.joinToString(",\n") { "    {\"name\": \"${esc(it.name)}\", \"verdict\": \"${it.verdict}\", \"evidence\": \"${esc(it.evidence)}\"}" })
    append("\n  ]\n}\n")
}
