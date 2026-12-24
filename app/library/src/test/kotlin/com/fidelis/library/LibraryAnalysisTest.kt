package com.fidelis.library

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.fidelis.analysis.TrackAnalyzer
import com.fidelis.codec.flac.ChannelSource
import com.fidelis.codec.flac.FlacWriter
import java.io.File
import kotlin.io.path.createTempDirectory
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Gate 7: the library's analysis job (queue, keys, no duplicate work, resume, versions, clear). */
class LibraryAnalysisTest {
    private val root = createTempDirectory("fidelis-analysis").toFile()
    private var now = 1_000L
    private val lib = Library.open(JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)) { now }
    private val open: (com.fidelis.library.db.Audio_files) -> com.fidelis.codec.flac.ByteSource = { ChannelSource.open(File(it.path)) }

    /** A 100 s drum loop at [bpm] (11 025 Hz stereo FLAC) with a C major pad. */
    private fun track(rel: String, bpm: Double, title: String = rel): File {
        val rate = 11025; val n = rate * 100
        val buf = DoubleArray(n)
        val beat = 60 / bpm; var t = 0.0
        while (t < 100) {
            val s = (t * rate).toInt()
            for (i in 0 until (0.2 * rate).toInt()) if (s + i < n) { val x = i.toDouble() / rate; buf[s + i] += 0.8 * exp(-x * 18) * sin(2 * PI * (50 + 90 * exp(-x * 30)) * x) }
            t += beat
        }
        for (i in 0 until n) { val x = i.toDouble() / rate; buf[i] += 0.05 * (sin(2 * PI * 261.63 * x) + sin(2 * PI * 329.63 * x) + sin(2 * PI * 392.0 * x)) }
        val ints = IntArray(n * 2) { (buf[it / 2] * 20000).toInt().coerceIn(-32768, 32767) }
        return File(root, rel).also { it.parentFile.mkdirs(); FlacWriter.write(it, ints, rate, 2, 16, mapOf("TITLE" to listOf(title), "ARTIST" to listOf("A"), "GENRE" to listOf("Electronic; House"))) }
    }

    private fun fileId(f: File) = lib.db.filesQueries.fileByPath(f.canonicalPath).executeAsOneOrNull()?.id ?: lib.db.filesQueries.fileByPath(f.path).executeAsOne().id

    @Test fun files_are_analysed_keyed_by_content_and_copies_are_analysed_once() {
        val a = track("a/one.flac", 120.0); val b = track("b/two.flac", 90.0)
        val copy = File(root, "c/copy.flac").also { it.parentFile.mkdirs(); a.copyTo(it) }
        lib.scan(FileEntries.walk(root))
        val job = LibraryAnalysis(lib, clock = { now })
        assertEquals(3, job.enqueueAll())
        assertEquals(3, job.runOnce(10, open = open), "two analysed, the copy linked")
        assertEquals(mapOf("DONE" to 3L), job.counts())
        val fa = assertNotNull(job.featuresFor(fileId(a))); val fb = assertNotNull(job.featuresFor(fileId(b)))
        assertTrue(Math.abs(fa.bpm!! - 120) < 1 && Math.abs(fb.bpm!! - 90) < 1, "${fa.bpm} ${fb.bpm}")
        assertEquals(0L, fa.musical_key); assertEquals("major", fa.mode)
        assertTrue(fa.analysis_key.startsWith("pcm:"))
        // The copy has the same PCM: the same analysis row (no second analysis).
        assertEquals(fa.analysis_key, assertNotNull(job.featuresFor(fileId(copy))).analysis_key)
        val keys = lib.driver.executeQuery(null, "SELECT count(*) FROM audio_features", { c -> c.next(); app.cash.sqldelight.db.QueryResult.Value(c.getLong(0)!!) }, 0).value
        assertEquals(2L, keys)
        assertEquals("Electronic", lib.db.djQueries.djTracks().executeAsList().first().genre, "the GENRE tag reaches the DJ")
    }

    @Test fun an_interrupted_job_resumes_at_the_next_window_and_versions_requeue() {
        val a = track("one.flac", 128.0)
        lib.scan(FileEntries.walk(root))
        val job = LibraryAnalysis(lib, clock = { now })
        job.enqueueAll()
        fun windows() = lib.driver.executeQuery(null, "SELECT count(*) FROM audio_feature_windows", { c -> c.next(); app.cash.sqldelight.db.QueryResult.Value(c.getLong(0)!!) }, 0).value
        // Allowed until the first window is checkpointed, then the phone stops being idle.
        job.runOnce(10, allowed = { windows() == 0L }, open = open)
        val saved = lib.db.djQueries.windowsByKey(lib.db.djQueries.featuresForFile(fileId(a)).executeAsOneOrNull()?.analysis_key
            ?: lib.driver.executeQuery(null, "SELECT analysis_key FROM track_analysis", { c -> c.next(); app.cash.sqldelight.db.QueryResult.Value(c.getString(0)!!) }, 0).value).executeAsList()
        assertTrue(saved.isNotEmpty() && saved.size < 3, "some windows were checkpointed: ${saved.size}")
        assertEquals("QUEUED", job.counts().keys.single())
        job.runOnce(10, open = open)
        assertEquals(mapOf("DONE" to 1L), job.counts())
        assertTrue(Math.abs(job.featuresFor(fileId(a))!!.bpm!! - 128) < 1)
        // A new analysis version: the old result is unknown for scoring until re-analysed.
        lib.driver.execute(null, "UPDATE audio_features SET analysis_version = 0", 0)
        assertNull(job.featuresFor(fileId(a)))
        job.enqueueAll()
        assertEquals("QUEUED", job.counts().keys.single())
    }

    @Test fun clearing_analysis_removes_every_result_and_checkpoint() {
        track("one.flac", 100.0)
        lib.scan(FileEntries.walk(root))
        val job = LibraryAnalysis(lib, clock = { now })
        job.enqueueAll(); job.runOnce(10, open = open)
        job.clearAll()
        fun count(t: String) = lib.driver.executeQuery(null, "SELECT count(*) FROM $t", { c -> c.next(); app.cash.sqldelight.db.QueryResult.Value(c.getLong(0)!!) }, 0).value
        assertEquals(0L, count("audio_features")); assertEquals(0L, count("audio_feature_windows")); assertEquals(0L, count("track_analysis"))
        assertEquals(1, job.enqueueAll(), "queued again")
    }

    /** Time per track for the gate report: a 4-minute 44.1 kHz stereo FLAC through the real decoder. */
    @Test fun a_four_minute_cd_quality_track_is_analysed_in_seconds() {
        val rate = 44100; val n = rate * 240
        val ints = IntArray(n * 2) { val i = it / 2; val x = i.toDouble() / rate
            ((0.3 * sin(2 * PI * 220 * x) + (if ((i % (rate / 2)) < 2000) 0.5 * exp(-(i % (rate / 2)) / 300.0) else 0.0)) * 20000).toInt() }
        val f = File(root, "long.flac").also { FlacWriter.write(it, ints, rate, 2, 16) }
        lib.scan(FileEntries.walk(root))
        val job = LibraryAnalysis(lib, clock = { now }); job.enqueueAll()
        val t0 = System.nanoTime()
        assertEquals(1, job.runOnce(1, open = open))
        val secs = (System.nanoTime() - t0) / 1e9
        println("analysis time: 4 min 44.1 kHz stereo FLAC (incl. PCM verification for its key): %.2f s".format(secs))
        assertTrue(secs < 60, "took $secs s")
        assertTrue(Math.abs(job.featuresFor(fileId(f))!!.bpm!! - 120) < 1)
    }
}
