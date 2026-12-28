package com.fidelis.djmodel

import com.fidelis.dj.DjTrack
import com.fidelis.dj.Pick

/**
 * The optional model (spec §14, §15). It has no access to files, the network, playback, the library or SQL:
 * it receives text and returns text, and every answer is validated against its schema (C13). The deterministic
 * recommender has the only say over songs. Any failure falls back to the DJ without a model.
 */
class DjModel(
    val catalog: Catalog,
    val store: ModelStore,
    private val hostFor: () -> ModelHost?,
    private val availableMemory: () -> Long,
    private val windows: Boolean,
    private val threads: Int = 2,
) {
    private var host: ModelHost? = null
    var active: ModelEntry? = null; private set

    sealed interface Load { data object Ready : Load; data class No(val why: String) : Load }

    /** Admission (C12): pinned and installed for this runtime; the memory formula; a real load; failures remembered. */
    @Synchronized fun load(e: ModelEntry): Load {
        if (active?.id == e.id && host != null) return Load.Ready
        if (!e.offerable) return Load.No("${e.name} is not available in this build")
        when (store.state(e, catalog.runtimeCommit)) {
            ModelStore.State.INSTALLED -> {}
            ModelStore.State.NEEDS_UPDATE -> return Load.No("${e.name} needs to be downloaded again for this version of Fidelis")
            else -> return Load.No("${e.name} is not downloaded")
        }
        if (store.failedBefore(e, catalog.runtimeCommit)) return Load.No("${e.name} did not load on this device before")
        val h = runCatching { GgufHeader.read(store.path(e)) }.getOrElse { return Load.No("the model file is not usable") }
        val need = Admission.required(store.path(e).length(), h.layers ?: e.layers.toLong(), h.kvDim ?: e.kvDim.toLong(), windows)
        if (availableMemory() < need) return Load.No("not enough free memory for ${e.name} (${need shr 20} MB needed)")
        val host = hostFor() ?: return Load.No("the model runtime is not included in this build")
        val r = runCatching { host.load(store.path(e).path, threads) }.getOrElse { mapOf("ok" to false, "error" to it.message) }
        if (r["ok"] != true) { host.close(); store.rememberFailure(e, catalog.runtimeCommit); return Load.No("${e.name} could not be loaded: ${r["error"]}") }
        this.host?.close(); this.host = host; active = e
        return Load.Ready
    }

    /** Unloading ends the model process (spec C12). */
    @Synchronized fun unload() { host?.close(); host = null; active = null }

    private fun gen(system: String, user: String, grammar: String, timeoutMs: Long): String? {
        val h = host ?: return null
        // Qwen3's thinking mode is off: requests need short, constrained answers.
        val u = if (active?.family == "qwen3") "$user /no_think" else user
        return runCatching { h.generate(system, u, grammar, 256, timeoutMs) }.getOrNull()
    }

    // ---- requests ---------------------------------------------------------------------------------------

    sealed interface Request {
        /** Constraints applied: play [pool] (≥ 1), with [messages] shown. */
        data class Pool(val pool: List<DjTrack>, val constraints: RequestConstraints, val messages: List<String>) : Request
        /** Nothing usable: an ordinary session (limited to [hardPool] when key or mode were honoured). */
        data class Ordinary(val messages: List<String>, val hardPool: List<DjTrack>? = null) : Request
    }

    fun request(userText: String, tracks: List<DjTrack>, timeoutMs: Long = 15_000): Request {
        val msgs = ArrayList<String>()
        if (ConstraintSolver.vocalsRequested(userText)) msgs += ConstraintSolver.VOCALS_MESSAGE
        val text = StrictParser.text(userText.take(500), "request", 500) ?: return Request.Ordinary(msgs + "Say what you would like to hear")
        val out = gen(REQUEST_SYSTEM, text, Grammars.constraints, timeoutMs) ?: return Request.Ordinary(msgs + "The DJ model did not answer in time")
        val parsed = try { StrictParser.constraints(out) } catch (e: Rejected) { return Request.Ordinary(msgs + UNDERSTOOD_NOTHING) }
        val c = ConstraintSolver.keepRelevant(ConstraintSolver.keepNamedKeyAndMode(parsed, text), text)
        if (c == RequestConstraints()) return Request.Ordinary(msgs + UNDERSTOOD_NOTHING)
        val r = ConstraintSolver.apply(tracks, c)
        msgs += r.messages
        return if (r.stop) Request.Ordinary(msgs, r.hardPool.takeIf { it.isNotEmpty() }) else Request.Pool(r.pool, c, msgs)
    }

    /** An intro written only from the recommender's facts; null (text omitted) on any failure. */
    fun intro(pick: Pick, previous: Pick?, timeoutMs: Long = 10_000): DisplayText? {
        val facts = buildString {
            append("Next: ${pick.track.title} by ${pick.track.artist}.")
            if (previous != null) append(" After: ${previous.track.title} by ${previous.track.artist}.")
            append(" Why: ${pick.reasons.joinToString("; ") { it.text }}.")
        }
        val out = gen(INTRO_SYSTEM, facts, Grammars.displayText, timeoutMs) ?: return null
        return runCatching { StrictParser.displayText(out) }.getOrNull()
    }

    /** New-song ideas from the user's taste (offline): never claims a song exists. */
    fun ideas(likedArtists: List<String>, timeoutMs: Long = 20_000): List<Suggestion> {
        if (likedArtists.isEmpty()) return emptyList()
        val out = gen(IDEAS_SYSTEM, "I like: ${likedArtists.take(12).joinToString(", ")}", Grammars.suggestions, timeoutMs) ?: return emptyList()
        return runCatching { StrictParser.suggestions(out).items }.getOrDefault(emptyList())
    }

    companion object {
        const val UNDERSTOOD_NOTHING = "Couldn't turn that into tempo, energy or mood. Try words like calm, upbeat, dark, bright or a BPM"
        const val REQUEST_SYSTEM = "You turn a music request into JSON. Fields, all optional: bpm_min, bpm_max (tempo in beats per minute), " +
            "energy_min, energy_max (0 = very calm, 100 = very intense), brightness (0 = dark, 1 = bright), key (C to B) and mode (major or minor). " +
            "Include a field only when the request clearly asks for it. Never include key or mode unless the request names them. " +
            "Examples: 'upbeat around 128 bpm' -> {\"bpm_min\": 122, \"bpm_max\": 134, \"energy_min\": 60}; " +
            "'calm music for reading' -> {\"energy_max\": 35}; 'something in A minor' -> {\"key\": \"A\", \"mode\": \"minor\"}; " +
            "'dark and slow' -> {\"bpm_max\": 95, \"brightness\": 0.2}. Answer with the JSON only."
        const val INTRO_SYSTEM = "You introduce the next song in one or two short, friendly sentences, using only the facts given. Do not invent anything. Answer with JSON {\"text\": ...}."
        const val IDEAS_SYSTEM = "Suggest up to 10 artists, and optionally songs, the listener might like, with a short reason each. Answer with JSON {\"items\": [...]}."
    }
}
