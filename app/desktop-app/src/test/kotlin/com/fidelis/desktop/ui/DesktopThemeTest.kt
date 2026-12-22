package com.fidelis.desktop.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.background
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.fidelis.audio.api.FormatSpec
import com.fidelis.audio.api.MixerSelection
import com.fidelis.audio.api.OutputMode
import com.fidelis.audio.api.OutputPlan
import com.fidelis.codec.flac.ByteArraySource
import com.fidelis.design.AccentMode
import com.fidelis.design.FontRole
import com.fidelis.design.Platform
import com.fidelis.design.PreviewSample
import com.fidelis.design.ThemeInputs
import com.fidelis.design.ThemeMode
import com.fidelis.design.ThemePrefs
import com.fidelis.design.ThemeStyle
import com.fidelis.design.Tokens
import com.fidelis.playback.OutputNegotiator
import com.fidelis.playback.PcmSink
import com.fidelis.playback.PlayState
import com.fidelis.playback.PlaybackEngine
import com.fidelis.playback.PlaybackListener
import com.fidelis.playback.QueueItem
import org.jetbrains.skia.EncodedImageFormat
import org.junit.After
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Collections
import kotlin.math.PI
import kotlin.math.sin
import kotlin.random.Random
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A miniature app built from the real rail, page title and appearance settings, with sample content. */
@androidx.compose.runtime.Composable
private fun Showcase() {
    Box(Modifier.fillMaxSize().fxBackground()) {
        Row(Modifier.fillMaxSize()) {
            Rail(Page.NOW, 2) {}
            Column(Modifier.weight(1f).fillMaxHeight()) {
                PageTitle("Now Playing", "FLAC 24-bit / 96 kHz · Bit-perfect")
                Row(Modifier.padding(horizontal = 28.dp), horizontalArrangement = Arrangement.spacedBy(28.dp)) {
                    Box(Modifier.size(220.dp).background(Brush.linearGradient(PreviewSample.COVER.map { Color(it) }), Fx.shape(20)))
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(PreviewSample.TITLE, style = MaterialTheme.typography.displaySmall)
                        Text(PreviewSample.ARTIST, style = MaterialTheme.typography.headlineSmall, color = MaterialTheme.colorScheme.primary)
                        Text(PreviewSample.ALBUM, style = MaterialTheme.typography.titleMedium, color = Fx.c.textSecondary)
                        LinearProgressIndicator(progress = { PreviewSample.PROGRESS }, Modifier.fillMaxWidth().padding(vertical = 8.dp).fxGlow())
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Pill("Bit-perfect", Fx.c.success, filled = true); Pill("MD5 verified", Fx.c.success); Pill("DoP", Fx.c.warning); Pill("Resampled", Fx.c.error)
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) { Button({}, shape = Fx.pill) { Text("Play") }; OutlinedButton({}, shape = Fx.pill) { Text("Queue") } }
                        Column(Modifier.fillMaxWidth().fxCard(Fx.shape(14), high = true).padding(12.dp)) {
                            Text("Up next", style = MaterialTheme.typography.titleSmall)
                            Text("Second Light · The Quiet Hours", style = MaterialTheme.typography.bodyMedium, color = Fx.c.textSecondary)
                            Text("4:12 · 24/96", style = MaterialTheme.typography.bodySmall, color = Fx.c.textTertiary)
                        }
                    }
                }
                Spacer(Modifier.height(16.dp))
                Column(Modifier.padding(horizontal = 28.dp).fxCard(Fx.shape(14)).padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) { AppearanceSettings() }
            }
        }
    }
}

class DesktopThemeTest {
    private var saved = ThemePrefs()
    @Before fun remember() { saved = ThemeState.prefs }
    @After fun restore() { ThemeState.save(saved); ThemeState.albumAccent = null }

    @Test fun everyWindowsStyleRendersInLightAndDark() {
        val out = File("build/theme-shots").apply { mkdirs() }
        for (style in ThemeStyle.forPlatform(Platform.WINDOWS)) for (dark in listOf(true, false)) {
            ThemeState.save(ThemePrefs(style = style, mode = if (dark) ThemeMode.DARK else ThemeMode.LIGHT, reduceMotion = true))
            val scene = ImageComposeScene(1400, 1000, Density(1f)) { FidelisTheme(ThemeState.tokens) { Showcase() } }
            val img = scene.render()
            val png = img.encodeToData(EncodedImageFormat.PNG)!!.bytes
            scene.close()
            val f = File(out, "${style.name.lowercase()}-${if (dark) "dark" else "light"}.png").apply { writeBytes(png) }
            val bi: BufferedImage = javax.imageio.ImageIO.read(f)
            // Not blank: many distinct colours, and the background matches the theme.
            val colours = HashSet<Int>(); for (y in 0 until bi.height step 7) for (x in 0 until bi.width step 7) colours += bi.getRGB(x, y)
            assertTrue(colours.size > 40, "$style ${if (dark) "dark" else "light"} looks empty")
            // Default text must be drawn in the theme's text colour (catches text that inherits black on a dark theme).
            val ink = ThemeState.tokens.colors.onSurface
            fun near(p: Int) = listOf(16, 8, 0).all { sh -> kotlin.math.abs(((p shr sh) and 0xFF) - ((ink shr sh) and 0xFF)) < 40 }
            var inked = 0; for (y in 0 until bi.height step 2) for (x in 0 until bi.width step 2) if (near(bi.getRGB(x, y))) inked++
            assertTrue(inked > 1500, "$style ${if (dark) "dark" else "light"}: little text in the theme's text colour ($inked)")
        }
    }

    @Test fun fontFallbackNeverFails() {
        assertNull(Fonts.pick(listOf("No Such Font 4f2a")))
        Fonts.family(FontRole.SEGOE_VARIABLE) // resolves to Segoe UI Variable, Segoe UI, or the default; never throws
        Fonts.family(FontRole.MONO)
    }

    @Test fun backdropCacheStaysWithinItsBudget() {
        repeat(2000) { i -> BackdropCache.put("k$i", BufferedImage(96, 96, BufferedImage.TYPE_INT_ARGB)) }
        assertTrue(BackdropCache.bytesUsed() <= 8L * 1024 * 1024)
        assertNull(BackdropCache.get("k0")); assertTrue(BackdropCache.get("k1999") != null)
    }

    // ---- Audio non-interference ----------------------------------------------------------------

    /** Plays at 3x real time into a recording; counts opens and flushes. */
    private class RecordingSink : PcmSink {
        val opens = Collections.synchronizedList(mutableListOf<FormatSpec>())
        val out = ByteArrayOutputStream(); var flushes = 0; var pauses = 0
        private var bpf = 1; private var rate = 1; private var played = 0L; private var pending = 0L; private var last = System.nanoTime(); private var playing = false
        @Synchronized private fun tick() { val now = System.nanoTime(); if (playing) { val n = minOf(pending, ((now - last) / 1e9 * rate * 3).toLong()); played += n; pending -= n }; last = now }
        @Synchronized override fun open(format: FormatSpec) { opens += format; bpf = format.channels * format.encoding.containerBits / 8; rate = format.sampleRate; played = 0; pending = 0 }
        @Synchronized override fun write(data: ByteArray, off: Int, len: Int): Int { tick(); val room = ((16384 - pending) * bpf).toInt().coerceAtLeast(0); val n = minOf(room, len) / bpf * bpf; out.write(data, off, n); pending += n / bpf; return n }
        @Synchronized override fun play() { tick(); playing = true }
        @Synchronized override fun pause() { tick(); playing = false; pauses++ }
        @Synchronized override fun flush() { flushes++; pending = 0 }
        override fun playedFrames(): Long { tick(); return synchronized(this) { played } }
        override fun pendingFrames(): Long { tick(); return synchronized(this) { pending } }
        override fun close() {}
    }

    private fun flac(seconds: Double, seed: Int, dir: File): Pair<ByteArray, ByteArray> {
        val rate = 96_000; val frames = (rate * seconds).toInt(); val raw = ByteArray(frames * 2 * 3); var p = 0; val rnd = Random(seed)
        for (i in 0 until frames) { val v = (sin(2 * PI * (220 + seed * 40) * i / rate) * 4_000_000).toInt() + rnd.nextInt(-20, 20); repeat(2) { for (b in 0 until 3) raw[p++] = (v shr (8 * b)).toByte() } }
        val rf = File(dir, "t$seed.raw").apply { writeBytes(raw) }; val ff = File(dir, "t$seed.flac")
        check(ProcessBuilder("flac", "-s", "-f", "--force-raw-format", "--endian=little", "--sign=signed", "--channels=2", "--bps=24", "--sample-rate=$rate", "-o", ff.path, rf.path).start().waitFor() == 0)
        return raw to ff.readBytes()
    }

    @Test fun rapidThemeSwitchingNeverTouchesPlayback() {
        assumeTrue(runCatching { ProcessBuilder("flac", "--version").start().waitFor() == 0 }.getOrDefault(false))
        val dir = kotlin.io.path.createTempDirectory("fidelis-theme").toFile()
        try {
            val (rawA, a) = flac(2.0, 1, dir); val (rawB, b) = flac(1.5, 2, dir)
            val exactPlan = OutputNegotiator { src -> OutputPlan(OutputMode.BIT_PERFECT, src, src, MixerSelection.None("test"), "test") }
            // Baseline: the same queue with no theme activity.
            val control = RecordingSink(); val ended = Collections.synchronizedList(mutableListOf<PlayState>())
            PlaybackEngine(control, exactPlan, object : PlaybackListener { override fun onState(state: PlayState) { ended += state } }, positionIntervalMs = 20).use { e ->
                e.setQueue(listOf(QueueItem("a", "A") { ByteArraySource(a) }, QueueItem("b", "B") { ByteArraySource(b) }))
                val end = System.currentTimeMillis() + 20_000
                while (PlayState.ENDED !in ended) { check(System.currentTimeMillis() < end) { "timed out" }; Thread.sleep(10) }
            }
            val sink = RecordingSink()
            val states = Collections.synchronizedList(mutableListOf<PlayState>()); val changes = Collections.synchronizedList(mutableListOf<Int>()); val errors = Collections.synchronizedList(mutableListOf<Throwable>())
            val listener = object : PlaybackListener {
                override fun onState(state: PlayState) { states += state }
                override fun onTrackChanged(index: Int, item: QueueItem, plan: OutputPlan) { changes += index }
                override fun onError(index: Int, item: QueueItem?, error: Throwable) { errors += error }
            }
            val exact = OutputNegotiator { src -> OutputPlan(OutputMode.BIT_PERFECT, src, src, MixerSelection.None("test"), "test") }
            val styles = ThemeStyle.forPlatform(Platform.WINDOWS); val rnd = Random(7)
            var lastAlbum: Int? = null
            PlaybackEngine(sink, exact, listener, positionIntervalMs = 20).use { e ->
                e.setQueue(listOf(QueueItem("a", "A") { ByteArraySource(a) }, QueueItem("b", "B") { ByteArraySource(b) }))
                // 500 random theme, mode and accent switches interleaved with artwork (track accent) changes, while it plays.
                repeat(500) {
                    ThemeState.save(ThemePrefs(style = styles[rnd.nextInt(styles.size)], mode = ThemeMode.entries[rnd.nextInt(3)],
                        accentMode = AccentMode.entries[rnd.nextInt(3)], customAccent = rnd.nextInt() or (0xFF shl 24), reduceTransparency = rnd.nextBoolean()))
                    lastAlbum = if (rnd.nextBoolean()) rnd.nextInt() or (0xFF shl 24) else null
                    ThemeState.albumAccent = lastAlbum
                    ThemeState.tokens // recompute, as the UI would
                    Thread.sleep(1)
                }
                val end = System.currentTimeMillis() + 20_000
                while (PlayState.ENDED !in states) { check(System.currentTimeMillis() < end) { "timed out" }; Thread.sleep(10) }
            }
            assertEquals(1, sink.opens.size, "one open: same format, never reopened by a theme change")
            assertEquals(control.flushes, sink.flushes, "no extra flushes"); assertEquals(control.pauses, sink.pauses, "no extra pauses")
            assertContentEquals(rawA + rawB, sink.out.toByteArray(), "continuous, bit-exact, gapless across the track boundary")
            assertEquals(listOf(0, 1), changes); assertTrue(errors.isEmpty(), errors.toString())
            // No stale accent: the final tokens are exactly those of the final choice and track.
            val p = ThemeState.prefs
            val expect = Tokens.of(p.style, Platform.WINDOWS, p.mode.dark(ThemeState.systemDark),
                ThemeInputs(p.accentMode, lastAlbum, p.customAccent, ThemeState.systemAccent, reduceTransparency = p.reduceTransparency))
            assertEquals(expect.colors.primary, ThemeState.tokens.colors.primary)
        } finally { dir.deleteRecursively() }
    }
}
