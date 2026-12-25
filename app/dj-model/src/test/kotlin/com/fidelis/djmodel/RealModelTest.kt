package com.fidelis.djmodel

import com.fidelis.dj.DjTrack
import com.fidelis.dj.Features
import com.fidelis.dj.Pick
import com.fidelis.dj.Reason
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Gate 9 with a real model (CI only: FIDELIS_REAL_MODEL=<model id>): the pinned download from the model host,
 * SHA-256 and GGUF checks, a load in the host process, and real requests through the grammars and the strict
 * parser. Prints the timings for the gate report (CI hardware, not a device measurement).
 */
class RealModelTest {
    private val id = System.getenv("FIDELIS_REAL_MODEL")
    private val hostPath = System.getProperty("fidelis.modelHost")

    @Test fun a_pinned_model_downloads_loads_and_answers_within_its_schemas() {
        if (id == null || hostPath == null) { println("real model test: not requested"); return }
        val catalog = Catalog.load()
        val e = catalog.byId(id)!!
        val dir = File(System.getenv("RUNNER_TEMP") ?: System.getProperty("java.io.tmpdir"), "fidelis-models").apply { mkdirs() }
        val store = ModelStore(dir)
        val t0 = System.nanoTime()
        store.download(e, catalog.runtimeCommit)
        println("real model: ${e.name}: downloaded and verified ${e.size} bytes in %.1f s".format((System.nanoTime() - t0) / 1e9))
        assertEquals(ModelStore.State.INSTALLED, store.state(e, catalog.runtimeCommit))
        val h = GgufHeader.read(store.path(e))
        println("real model: GGUF ${h.architecture}, ${h.layers} layers, KV width ${h.kvDim}")
        val dm = DjModel(catalog, store, { ModelHost { ProcessBuilder(hostPath).start() } }, { 64L shl 30 }, windows = false, threads = 2)
        val t1 = System.nanoTime()
        assertEquals(DjModel.Load.Ready, dm.load(e))
        println("real model: loaded in %.1f s".format((System.nanoTime() - t1) / 1e9))
        val tracks = (0 until 60).map { i -> DjTrack(i.toLong(), i.toLong(), "T$i", i.toLong(), "A$i", null, false, null, null, null, null, null,
            Features(70.0 + i * 2.0, i % 12, i % 2 == 0, (i * 7 % 100).toDouble(), null, null, 1000.0 + i * 40)) }
        var parsed = 0
        val requests = listOf("something upbeat around 128 bpm", "calm music for reading", "high energy workout", "a slow sad song in a minor key", "bright and happy")
        for (r in requests) {
            val t = System.nanoTime()
            val out = dm.request(r, tracks)
            val ms = (System.nanoTime() - t) / 1_000_000
            if (out is DjModel.Request.Pool) parsed++
            println("real model: \"$r\" → ${when (out) { is DjModel.Request.Pool -> "constraints ${out.constraints}, ${out.pool.size} tracks"; is DjModel.Request.Ordinary -> "ordinary session ${out.messages}" }} in $ms ms")
        }
        // Quality is reported, not assumed: every answer must be a valid pool or an ordinary session (checked above).
        println("real model: ${e.name}: $parsed of ${requests.size} requests became constraints")
        val pick = Pick(tracks[3], 0.8, listOf(Reason("tempo", "Smooth tempo (76 → 78 BPM)")), 0, 1)
        val intro = dm.intro(pick, null)
        println("real model: intro: ${intro?.text}")
        assertTrue(intro != null && intro.text.isNotBlank())
        val ideas = dm.ideas(listOf("Radiohead", "Portishead", "Massive Attack"))
        println("real model: ideas: ${ideas.joinToString { "${it.artist}${it.title?.let { t -> " – $t" } ?: ""}" }}")
        // The raw host timings for one generation (time to first token, total).
        val host = ModelHost { ProcessBuilder(hostPath).start() }
        host.use { hh ->
            hh.load(store.path(e).path, 2)
            val r = hh.call(mapOf("op" to "generate", "messages" to listOf(mapOf("role" to "user", "content" to "calm music /no_think")),
                "grammar" to Grammars.constraints, "max_tokens" to 64), 120_000)
            println("real model: first token ${r["first_token_ms"]} ms, ${r["tokens"]} tokens in ${r["ms"]} ms: ${r["text"]}")
        }
        dm.unload()
    }
}
