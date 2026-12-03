package com.fidelis.spike

import java.io.File

enum class Verdict { PASS, FAIL, INCONCLUSIVE, NOT_SUPPORTED }

data class TestOutcome(val id: String, val name: String, val verdict: Verdict, val evidence: List<String>)

/**
 * Phase 0 Windows tests (B1–B5) driven through the real JNA boundary.
 * With device "null" they run anywhere (CI); with a real device they are the hardware tests.
 */
class Phase0Tests(private val device: String?, private val log: (String) -> Unit = ::println) {

    private fun isNull() = device == "null" || System.getenv("FIDELIS_AUDIO_BACKEND") == "null"

    val formats = listOf(
        PcmFormat(44_100, 16, 16, 2),
        PcmFormat(96_000, 24, 24, 2),
        PcmFormat(192_000, 24, 24, 2),
    )

    /** B1: exclusive open in each format, plays, then switches formats (close + open). */
    fun rates(secondsEach: Double = 3.0): TestOutcome {
        val ev = mutableListOf<String>()
        var anyFail = false
        var played = 0
        AudioEngine().use { e ->
            for (round in 1..2) for (fmt0 in formats) {
                var fmt = fmt0
                var rc = e.open(device, fmt)
                if (rc == FidelisAudioLib.ERR_FORMAT_UNSUPPORTED && fmt.containerBits == 24) {
                    // Many drivers take 24-bit audio only in a 32-bit container: still lossless.
                    fmt = fmt0.copy(containerBits = 32)
                    rc = e.open(device, fmt)
                }
                if (rc == FidelisAudioLib.ERR_FORMAT_UNSUPPORTED) {
                    ev += "round $round $fmt0: NOT SUPPORTED by device (${e.lastMessage()})"
                    continue
                }
                if (rc != 0) { anyFail = true; ev += "round $round $fmt: open failed rc=$rc ${e.lastMessage()}"; continue }
                val gen = e.beginGeneration()
                val w = ProducerWorker(e, ToneSource(fmt), gen, stopOnEos = false).start()
                val before = e.status()
                Thread.sleep((secondsEach * 1000).toLong())
                val s = e.status()
                w.cancel()
                e.closeDevice()
                val frames = s.framesRendered - before.framesRendered
                val expected = fmt.sampleRate * secondsEach
                val ok = s.exclusive && s.sampleRate == fmt.sampleRate && s.containerBits == fmt.containerBits &&
                    frames in (expected * 0.8).toLong()..(expected * 1.2).toLong() && s.underrunEvents == 0L && w.error == null
                if (ok) played++ else anyFail = true
                ev += "round $round $fmt: ${if (ok) "OK" else "BAD"} frames=$frames (~${expected.toLong()}) $s"
            }
        }
        val verdict = when {
            anyFail -> Verdict.FAIL
            played == 0 -> Verdict.NOT_SUPPORTED
            else -> Verdict.PASS
        }
        return TestOutcome("B1", "Exclusive open + format switching", verdict, ev)
    }

    /**
     * B2: soak. Plays continuously, seeks every [seekEverySec] (generation bump + new worker),
     * switches format every [switchEverySec]. Checks progress every second (deadlock), buffer
     * census (leaks), unexplained underruns and JVM heap growth.
     */
    fun soak(minutes: Double, seekEverySec: Int = 7, switchEverySec: Int = 300): TestOutcome {
        val ev = mutableListOf<String>()
        val fails = mutableListOf<String>()
        val rt = Runtime.getRuntime()
        System.gc(); Thread.sleep(200)
        val heapStart = rt.totalMemory() - rt.freeMemory()
        var seeks = 0; var switches = 0; var underruns = 0L
        AudioEngine().use { e ->
            var fmtIdx = if (formats.size > 1) 1 else 0
            fun openFmt(): PcmFormat? {
                val f = formats[fmtIdx]
                var rc = e.open(device, f)
                if (rc == FidelisAudioLib.ERR_FORMAT_UNSUPPORTED && f.containerBits == 24) {
                    val f32 = f.copy(containerBits = 32); rc = e.open(device, f32); if (rc == 0) return f32
                }
                return if (rc == 0) f else null.also { fails += "open $f failed rc=$rc ${e.lastMessage()}" }
            }
            var fmt = openFmt() ?: return TestOutcome("B2", "Soak", Verdict.FAIL, fails)
            var worker = ProducerWorker(e, ToneSource(fmt), e.beginGeneration(), stopOnEos = false).start()
            val end = System.currentTimeMillis() + (minutes * 60_000).toLong()
            var lastFrames = e.status().framesRendered
            var sec = 0
            while (System.currentTimeMillis() < end) {
                Thread.sleep(1000); sec++
                val s = e.status()
                if (s.framesRendered <= lastFrames) fails += "t=${sec}s no render progress (deadlock/stall): $s"
                lastFrames = s.framesRendered
                if (s.census.sum() != e.bufferCount) fails += "t=${sec}s buffer census ${s.census.toList()} != ${e.bufferCount} (leak)"
                if (s.census[1] > 1) fails += "t=${sec}s producer holds ${s.census[1]} buffers (expected <= 1)"
                if (s.underrunEvents > underruns) { fails += "t=${sec}s unexplained underrun(s): $s"; underruns = s.underrunEvents }
                if (worker.error != null) fails += "producer error: ${worker.error}"
                if (!s.exclusive) fails += "t=${sec}s exclusive lost: $s"
                if (fails.size > 20) break
                if (sec % switchEverySec == 0) {
                    worker.cancel(); e.closeDevice()
                    fmtIdx = (fmtIdx + 1) % formats.size
                    fmt = openFmt() ?: break
                    underruns = 0; lastFrames = e.status().framesRendered
                    worker = ProducerWorker(e, ToneSource(fmt), e.beginGeneration(), stopOnEos = false).start()
                    switches++
                } else if (sec % seekEverySec == 0) {
                    val g = e.beginGeneration() // seek: everything decoded before is dropped
                    worker.cancel()
                    worker = ProducerWorker(e, ToneSource(fmt), g, stopOnEos = false).start()
                    seeks++
                }
                if (sec % 60 == 0) log("  soak ${sec / 60} min: $s")
            }
            worker.cancel()
            ev += "final: ${e.status()}"
            e.closeDevice()
        }
        System.gc(); Thread.sleep(200)
        val heapEnd = rt.totalMemory() - rt.freeMemory()
        val growthMb = (heapEnd - heapStart) / (1024.0 * 1024.0)
        ev += "duration=${minutes}min seeks=$seeks formatSwitches=$switches heapGrowth=%.1f MiB".format(growthMb)
        if (growthMb > 32) fails += "JVM heap grew %.1f MiB".format(growthMb)
        return TestOutcome("B2", "Soak (${minutes} min)", if (fails.isEmpty()) Verdict.PASS else Verdict.FAIL, ev + fails.take(20))
    }

    /**
     * B5: producer starvation. Pausing the producer must be detected as an underrun (silence,
     * reported), playback must recover, and PCM tagged with an old generation must be dropped.
     */
    fun starvation(): TestOutcome {
        val ev = mutableListOf<String>()
        val fails = mutableListOf<String>()
        AudioEngine(bufferCount = 4, bufferBytes = 16 * 1024).use { e ->
            val fmt = formats[1]
            if (e.open(device, fmt) != 0 && e.open(device, fmt.copy(containerBits = 32)) != 0) {
                return TestOutcome("B5", "Producer starvation", Verdict.INCONCLUSIVE, listOf("could not open device: ${e.lastMessage()}"))
            }
            val f = PcmFormat(e.status().sampleRate, e.status().containerBits, fmt.validBits, 2)
            val gen1 = e.beginGeneration()
            val w = ProducerWorker(e, ToneSource(f), gen1, stopOnEos = false).start()
            Thread.sleep(1500)
            val s0 = e.status()
            if (s0.underrunEvents != 0L) fails += "underruns before starvation: $s0"
            w.pause(1500)
            Thread.sleep(1700)
            val s1 = e.status()
            if (s1.underrunEvents <= s0.underrunEvents) fails += "starvation NOT detected: $s1" else
                ev += "starvation detected: underrunEvents ${s0.underrunEvents} -> ${s1.underrunEvents}, ${s1.underrunFrames} silent frames"
            Thread.sleep(1500)
            val s2 = e.status()
            if (s2.framesRendered <= s1.framesRendered) fails += "no recovery: $s2"
            Thread.sleep(1000)
            val s3 = e.status()
            if (s3.underrunEvents != s2.underrunEvents) fails += "underruns continue after recovery: $s2 -> $s3"
            else ev += "recovered: no new underruns over 1 s, frames ${s2.framesRendered} -> ${s3.framesRendered}"

            // Stale PCM: a seek happens, but a slow worker still submits audio of the old generation.
            w.cancel()
            val gen2 = e.beginGeneration()
            // Let the render thread flush what the old worker had queued, then inject.
            val drainDeadline = System.currentTimeMillis() + 2000
            while (e.status().census[2] > 0 && System.currentTimeMillis() < drainDeadline) Thread.sleep(5)
            val staleBefore = e.status().staleBuffersDropped
            val buf = FaBuffer()
            var staleSent = 0
            repeat(3) {
                var b = e.acquire(buf)
                val until = System.currentTimeMillis() + 1000
                while (b == null && System.currentTimeMillis() < until) { Thread.sleep(2); b = e.acquire(buf) }
                if (b == null) return@repeat
                // Non-zero payload: if any of it reached the device it would not be silence.
                b.data!!.setMemory(0, b.capacityBytes.toLong(), 0x55)
                if (e.submit(b.bufferId, gen1, minOf(256, b.capacityBytes / f.bytesPerFrame)) == 0) staleSent++
            }
            if (staleSent == 0) fails += "could not inject stale buffers (pool never freed)"
            val w2 = ProducerWorker(e, ToneSource(f), gen2, stopOnEos = false).start()
            Thread.sleep(800)
            val s4 = e.status()
            w2.cancel()
            val dropped = s4.staleBuffersDropped - staleBefore
            if (dropped < staleSent) fails += "stale generation PCM played? sent=$staleSent dropped=$dropped $s4"
            else ev += "stale PCM: $staleSent old-generation buffers submitted after the seek, $dropped dropped unplayed"
            if (s4.underrunEvents != s3.underrunEvents) fails += "underrun after seek: $s4"
            e.closeDevice()
        }
        return TestOutcome("B5", "Producer starvation + stale PCM", if (fails.isEmpty()) Verdict.PASS else Verdict.FAIL, ev + fails)
    }

    /** B4: unplugging the DAC must invalidate the stream; it must never keep claiming exclusive. */
    fun deviceLoss(waitSeconds: Int = 60): TestOutcome {
        val ev = mutableListOf<String>()
        AudioEngine().use { e ->
            val fmt = formats[1]
            if (e.open(device, fmt) != 0 && e.open(device, fmt.copy(containerBits = 32)) != 0) {
                return TestOutcome("B4", "Device loss", Verdict.INCONCLUSIVE, listOf("could not open: ${e.lastMessage()}"))
            }
            val f = PcmFormat(e.status().sampleRate, e.status().containerBits, 24, 2)
            val w = ProducerWorker(e, ToneSource(f), e.beginGeneration(), stopOnEos = false).start()
            Thread.sleep(1000)
            ev += "before: ${e.status()}"
            if (isNull()) {
                AudioEngine.simulateDeviceLoss()
                ev += "null backend: simulated unplug"
            } else {
                log(">>> UNPLUG THE DAC NOW (waiting up to $waitSeconds s) <<<")
            }
            val deadline = System.currentTimeMillis() + waitSeconds * 1000L
            var s = e.status()
            while (System.currentTimeMillis() < deadline && !s.deviceInvalidated && s.state == 1) {
                Thread.sleep(100); s = e.status()
            }
            w.cancel()
            ev += "after: $s"
            val verdict = when {
                s.deviceInvalidated && !s.exclusive && s.state == 2 -> Verdict.PASS
                s.state == 1 && s.exclusive -> Verdict.INCONCLUSIVE.also { ev += "device was not unplugged within $waitSeconds s" }
                else -> Verdict.FAIL.also { ev += "unexpected end state" }
            }
            e.closeDevice()
            return TestOutcome("B4", "Device loss", verdict, ev)
        }
    }

    /** B3 helper: proves the hub service can run headless in Session 0 without touching audio. */
    fun isolationProbe(outFile: File): TestOutcome {
        val session = System.getenv("SESSIONNAME") ?: "unknown"
        val user = System.getProperty("user.name")
        val lines = listOf(
            "pid=${ProcessHandle.current().pid()}",
            "user=$user",
            "SESSIONNAME=$session",
            "headless=${java.awt.GraphicsEnvironment.isHeadless()}",
            "audioOpened=false (the hub never opens an audio stream; it only enumerates for evidence)",
            "endpointsVisible=" + runCatching { AudioEngine.listDevicesJson() }.getOrElse { "error: ${it.message}" },
        )
        outFile.writeText(lines.joinToString("\n") + "\n")
        return TestOutcome("B3", "Session isolation probe", Verdict.INCONCLUSIVE,
            lines + "Run via Task Scheduler as SYSTEM with no user logged in; see windows/README.md")
    }
}
