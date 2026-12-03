package com.fidelis.spike

import java.io.File
import java.time.OffsetDateTime

private const val USAGE = """fidelis-spike: Phase 0 Windows audio spike (Rust WASAPI engine via JNA)

Usage: fidelis-spike <command> [--device <id>|null] [options]

  devices                      list output devices (JSON)
  play <file.flac>             play a FLAC file bit-perfect (exclusive), Ctrl+C to stop
  tone [--rate 96000 --bits 24 --seconds 10]
  rates                        B1  exclusive open at 16/44.1, 24/96, 24/192 + format switching
  soak [--minutes 60]          B2  long run with seeks and format switches
  isolation-probe [--out f]    B3  run as a Session 0 task; see windows/README.md
  device-loss [--wait 60]      B4  unplug the DAC when told
  starve                       B5  producer starvation + stale PCM
  all [--minutes 60]           B1, B5, B2, B4 in that order, writes phase0-windows-report.json

--device null uses the simulated device (no audio hardware needed).
"""

fun main(args: Array<String>) {
    if (args.isEmpty() || args[0] in setOf("-h", "--help", "help")) { println(USAGE); return }
    val opts = parseOpts(args.drop(1))
    val device = opts["device"]
    val tests = Phase0Tests(device)
    val results = mutableListOf<TestOutcome>()
    when (args[0]) {
        "devices" -> println(AudioEngine.listDevicesJson())
        "play" -> play(File(opts["_0"] ?: error("play needs a file")), device)
        "tone" -> tone(device, opts["rate"]?.toInt() ?: 96_000, opts["bits"]?.toInt() ?: 24, opts["seconds"]?.toDouble() ?: 10.0)
        "rates" -> results += tests.rates()
        "soak" -> results += tests.soak(opts["minutes"]?.toDouble() ?: 60.0)
        "isolation-probe" -> results += tests.isolationProbe(File(opts["out"] ?: "fidelis-isolation-probe.txt"))
        "device-loss" -> results += tests.deviceLoss(opts["wait"]?.toInt() ?: 60)
        "starve" -> results += tests.starvation()
        "all" -> {
            results += tests.rates()
            results += tests.starvation()
            results += tests.soak(opts["minutes"]?.toDouble() ?: 60.0)
            results += tests.deviceLoss(opts["wait"]?.toInt() ?: 60)
        }
        else -> { println(USAGE); kotlin.system.exitProcess(2) }
    }
    if (results.isNotEmpty()) {
        results.forEach { r ->
            println("${r.id} ${r.verdict} ${r.name}")
            r.evidence.forEach { println("   - $it") }
        }
        val out = File(opts["report"] ?: "phase0-windows-report.json")
        out.writeText(reportJson(device, results))
        println("Report: ${out.absolutePath}")
        if (results.any { it.verdict == Verdict.FAIL }) kotlin.system.exitProcess(1)
    }
}

private fun play(file: File, device: String?) {
    FlacSource(file).use { src ->
        AudioEngine().use { e ->
            val rc = e.open(device, src.format)
            check(rc == 0) { "exclusive open in ${src.format} refused (rc=$rc): ${e.lastMessage()}" }
            println("Playing ${file.name} as ${src.format}: ${e.lastMessage()}")
            val w = ProducerWorker(e, src, e.beginGeneration()).start()
            while (!w.finished || e.status().census[2] > 0 || e.status().census[3] > 0) {
                Thread.sleep(1000); println("  ${e.status()}")
            }
            Thread.sleep(300)
            e.closeDevice()
        }
    }
}

private fun tone(device: String?, rate: Int, bits: Int, seconds: Double) {
    val fmt = PcmFormat(rate, if (bits == 16) 16 else 24, bits, 2)
    AudioEngine().use { e ->
        check(e.open(device, fmt) == 0) { "open $fmt refused: ${e.lastMessage()}" }
        val w = ProducerWorker(e, ToneSource(fmt, (rate * seconds).toLong()), e.beginGeneration()).start()
        while (!w.finished) { Thread.sleep(1000); println("  ${e.status()}") }
        Thread.sleep(500); e.closeDevice()
    }
}

private fun parseOpts(rest: List<String>): Map<String, String> {
    val m = mutableMapOf<String, String>()
    var i = 0; var pos = 0
    while (i < rest.size) {
        val a = rest[i]
        if (a.startsWith("--")) { m[a.removePrefix("--")] = rest.getOrElse(i + 1) { "true" }; i += 2 }
        else { m["_${pos++}"] = a; i++ }
    }
    return m
}

private fun esc(s: String) = buildString {
    for (c in s) when {
        c == '"' -> append("\\\""); c == '\\' -> append("\\\\"); c == '\n' -> append("\\n")
        c < ' ' -> append("\\u%04x".format(c.code)); else -> append(c)
    }
}

fun reportJson(device: String?, results: List<TestOutcome>): String = buildString {
    append("{\n  \"schema\": \"fidelis/phase0-windows/1\",\n")
    append("  \"generatedAt\": \"${OffsetDateTime.now()}\",\n")
    append("  \"os\": \"${esc(System.getProperty("os.name") + " " + System.getProperty("os.version"))}\",\n")
    append("  \"java\": \"${esc(System.getProperty("java.version"))}\",\n")
    append("  \"device\": \"${esc(device ?: "default")}\",\n")
    append("  \"devices\": ${runCatching { AudioEngine.listDevicesJson() }.getOrDefault("[]")},\n")
    append("  \"results\": [\n")
    append(results.joinToString(",\n") { r ->
        "    {\"id\": \"${r.id}\", \"name\": \"${esc(r.name)}\", \"verdict\": \"${r.verdict}\", \"evidence\": [" +
            r.evidence.joinToString(", ") { "\"${esc(it)}\"" } + "]}"
    })
    append("\n  ]\n}\n")
}
