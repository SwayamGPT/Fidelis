package com.fidelis.desktop

import com.fidelis.audio.api.FormatSpec
import com.fidelis.audio.api.PcmEncoding
import com.fidelis.codec.flac.Md5Status
import com.fidelis.desktop.audio.FidelisAudioLib
import com.fidelis.desktop.audio.NativeEngine
import com.fidelis.desktop.audio.WasapiSink
import com.fidelis.desktop.library.FolderLibrarySource
import com.fidelis.desktop.player.DesktopPlayer
import com.fidelis.playback.PlayState
import org.junit.Assume.assumeTrue
import org.junit.Before
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Real native engine, simulated device (FIDELIS_AUDIO_BACKEND=null): runs in CI on Linux and Windows. */
class NullDeviceTest {
    private lateinit var engine: NativeEngine

    @Before fun native() {
        assumeTrue("fidelis_audio native library not built", FidelisAudioLib.available())
        engine = NativeEngine(bufferCount = 8, bufferBytes = 8192)
    }

    @AfterTest fun close() { if (::engine.isInitialized) engine.close() }

    private fun waitFor(ms: Long, cond: () -> Boolean): Boolean {
        val end = System.currentTimeMillis() + ms
        while (System.currentTimeMillis() < end) { if (cond()) return true; Thread.sleep(10) }
        return cond()
    }

    @Test fun sinkPausesFlushesAndCountsExactly() {
        val sink = WasapiSink(engine, "null")
        val f = FormatSpec(48000, PcmEncoding.PCM_16, 2, 16)
        sink.open(f)
        val chunk = ByteArray(4800 * 4) // 100 ms
        var written = 0
        while (true) { val n = sink.write(chunk, 0, chunk.size); if (n == 0) break; written += n }
        assertTrue(written > 0)
        Thread.sleep(150)
        assertEquals(0, sink.playedFrames(), "opened paused: nothing plays before play()")
        sink.play()
        assertTrue(waitFor(2000) { sink.playedFrames() >= 2400 })
        sink.pause()
        Thread.sleep(30)
        val held = sink.playedFrames()
        Thread.sleep(200)
        assertEquals(held, sink.playedFrames(), "paused: position holds")
        assertEquals(written / 4L - held, sink.pendingFrames())
        assertEquals(0, sink.status().underrunEvents, "a pause is not an underrun")
        sink.flush()
        assertEquals(0, sink.playedFrames()); assertEquals(0, sink.pendingFrames())
        // Same format again: no reopen, clean generation.
        sink.open(f)
        assertEquals(f, sink.currentFormat())
        sink.close()
        assertEquals(null, sink.currentFormat())
    }

    @Test fun playsAnAlbumGaplesslyAndSwitchesRateOnTheDevice() {
        val root = Files.createTempDirectory("np").toFile()
        sineFlac(File(root, "1.flac"), 44100, 16, 300, mapOf("TITLE" to "A", "ALBUM" to "Al", "ARTIST" to "X", "TRACKNUMBER" to "1"))
        sineFlac(File(root, "2.flac"), 44100, 16, 300, mapOf("TITLE" to "B", "ALBUM" to "Al", "ARTIST" to "X", "TRACKNUMBER" to "2"))
        sineFlac(File(root, "3.flac"), 96000, 24, 300, mapOf("TITLE" to "C", "ALBUM" to "Al", "ARTIST" to "X", "TRACKNUMBER" to "3"))
        val album = FolderLibrarySource(root).load().single()
        val reports = java.util.concurrent.CopyOnWriteArrayList<String>()
        DesktopPlayer(engine, "null", "Null device", { _, mode, _, format -> reports += "$mode $format" }, pollMs = 50).use { p ->
            val rates = java.util.concurrent.CopyOnWriteArrayList<Int>()
            val watcher = Thread { while (!Thread.interrupted()) { p.sink.status().sampleRate.takeIf { it > 0 }?.let { if (rates.lastOrNull() != it) rates += it }; try { Thread.sleep(5) } catch (_: InterruptedException) { break } } }.apply { start() }
            p.playQueue(album.tracks, 0)
            assertTrue(waitFor(10_000) { p.ui.value.state == PlayState.ENDED }, "state ${p.ui.value}")
            watcher.interrupt()
            val ui = p.ui.value
            assertEquals(2, ui.index)
            assertEquals(null, ui.error)
            assertEquals(album.tracks.map { it.key }.toSet(), ui.md5.filterValues { it == Md5Status.VERIFIED }.keys, "every track decoded bit-exact")
            assertEquals(listOf(44100, 96000), rates, "one stream for the two 44.1k tracks, then a rate switch")
            assertTrue(ui.positionMs in 250..300, "position follows the device: ${ui.positionMs}")
            assertEquals(0, p.sink.status().underrunEvents)
            assertTrue(reports.any { it.startsWith("UNAVAILABLE") }, "simulated output is reported honestly: $reports")
        }
    }

    @Test fun seekAndPauseFollowTheDevice() {
        val root = Files.createTempDirectory("seek").toFile()
        sineFlac(File(root, "long.flac"), 48000, 24, 3000, mapOf("TITLE" to "Long"))
        val album = FolderLibrarySource(root).load().single()
        DesktopPlayer(engine, "null", "Null device", pollMs = 50).use { p ->
            p.playQueue(album.tracks, 0)
            assertTrue(waitFor(3000) { p.ui.value.state == PlayState.PLAYING && p.ui.value.positionMs > 100 })
            p.seek(2000)
            assertTrue(waitFor(3000) { p.ui.value.positionMs in 2000..2600 }, "after seek: ${p.ui.value.positionMs}")
            p.toggle()
            assertTrue(waitFor(2000) { p.ui.value.state == PlayState.PAUSED })
            Thread.sleep(300)
            val held = p.ui.value.positionMs
            Thread.sleep(400)
            assertTrue(kotlin.math.abs(p.ui.value.positionMs - held) <= 20, "paused position moved: $held -> ${p.ui.value.positionMs}")
            p.toggle()
            assertTrue(waitFor(3000) { p.ui.value.state == PlayState.ENDED })
            assertEquals(Md5Status.INCOMPLETE, p.ui.value.md5.values.single())
        }
    }

    @Test fun sharedModeIsGrantedAsSharedAndReportedAsProcessing() {
        val sink = WasapiSink(engine, "null")
        assertTrue(sink.probe(FormatSpec(96000, PcmEncoding.PCM_32, 2, 24)) == true)
        val f = FormatSpec(44100, PcmEncoding.PCM_16, 2, 16)
        assertTrue(sink.tryOpenShared(f))
        val g = sink.grant()!!
        assertEquals(com.fidelis.audio.api.pipeline.OutputBackend.WASAPI_SHARED, g.backend)
        assertTrue(sink.transformations().any { !it.lossless && "shared" in it.description })
        sink.bufferMs = 20
        sink.open(FormatSpec(48000, PcmEncoding.PCM_16, 2, 16))
        assertEquals(960, sink.status().periodFrames, "the device buffer setting applies")
        assertEquals(com.fidelis.audio.api.pipeline.OutputBackend.WASAPI_EXCLUSIVE, sink.grant()!!.backend)
        sink.play()
        assertTrue(waitFor(2000) { sink.status().clockFrames > 0 }, "device clock position advances")
        assertTrue("device clock" in sink.transportStats())
        sink.close()
    }

    @Test fun defaultDeviceChangePausesPlaybackWhenFollowingTheDefault() {
        val dir = Files.createTempDirectory("fidelis-hotplug").toFile()
        sineFlac(File(dir, "1.flac"), 44100, 16, 3000, mapOf("TITLE" to "A", "ALBUM" to "Al", "ARTIST" to "X", "TRACKNUMBER" to "1"))
        val album = FolderLibrarySource(dir).load().single()
        DesktopPlayer(engine, null, "Default", pollMs = 20).use { p ->
            p.playQueue(album.tracks, 0)
            assertTrue(waitFor(5000) { p.ui.value.state == PlayState.PLAYING })
            engine.simulateDeviceEvent()
            assertTrue(waitFor(3000) { p.ui.value.state == PlayState.PAUSED }, "paused on a device change")
            assertTrue(p.ui.value.error!!.contains("output device changed"))
        }
    }

    @Test fun singleInstanceLock() {
        val dir = Files.createTempDirectory("fidelis-lock").toFile()
        val a = SingleInstance.tryAcquire(dir)
        assertTrue(a != null)
        assertEquals(null, SingleInstance.tryAcquire(dir), "a second instance is refused")
        a!!.close()
        SingleInstance.tryAcquire(dir)!!.close()
    }
}
