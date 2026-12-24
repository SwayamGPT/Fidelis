package com.fidelis.djmodel

/** How far an idea got (spec §15): only stages actually reached are shown. */
enum class IdeaStage { SUGGESTED_NOT_CHECKED, SEARCHED_NOT_FOUND, FOUND_IN_SEARCH, SOURCE_AVAILABLE }

data class Idea(val suggestion: Suggestion, val stage: IdeaStage, val canPlay: Boolean = false, val canDownload: Boolean = false, val where: String? = null)

/** A search the app provides (Soulseek or the Internet Archive). The query is passed only as a quoted parameter. */
interface IdeaSearch {
    val name: String
    /** Minimum spacing between two searches of this service (ms): Soulseek 5 s, the Archive its polite rate. */
    val spacingMs: Long
    /** Searches for "artist title"; returns what was found and whether a stream/download can really start. */
    fun search(query: String): Found?
    data class Found(val canStream: Boolean, val canDownload: Boolean, val where: String)
}

/**
 * Online checking of the model's ideas (spec §15): only with its own switch on; at most [budget] searches per
 * request, one at a time, spaced per service, de-duplicated against recent searches. Ideas beyond the budget
 * stay "not checked". Play appears only when a stream can really open; Download only when a download can.
 */
class IdeaChecker(
    private val searches: List<IdeaSearch>,
    private val clock: () -> Long = System::currentTimeMillis,
    private val sleep: (Long) -> Unit = { Thread.sleep(it) },
    val budget: Int = 5,
    private val recentTtlMs: Long = 24 * 3_600_000L,
) {
    private val recent = LinkedHashMap<String, Pair<Long, IdeaSearch.Found?>>()
    private val lastAt = HashMap<String, Long>()
    var searchesMade = 0; private set

    fun check(items: List<Suggestion>, online: Boolean): List<Idea> {
        if (!online) return items.map { Idea(it, IdeaStage.SUGGESTED_NOT_CHECKED) }
        var used = 0
        return items.map { s ->
            val q = (s.artist + " " + (s.title ?: "")).trim().replace(Regex("\\s+"), " ").take(200)
            val key = q.lowercase()
            val cached = recent[key]?.takeIf { clock() - it.first < recentTtlMs }
            val searched: Boolean
            val found = when {
                cached != null -> { searched = true; cached.second }
                used >= budget -> return@map Idea(s, IdeaStage.SUGGESTED_NOT_CHECKED)
                else -> {
                    used++; searched = true
                    var hit: IdeaSearch.Found? = null
                    for (svc in searches) {
                        val wait = (lastAt[svc.name] ?: Long.MIN_VALUE / 2) + svc.spacingMs - clock()
                        if (wait > 0) sleep(wait)
                        lastAt[svc.name] = clock(); searchesMade++
                        hit = runCatching { svc.search(q) }.getOrNull()
                        if (hit != null) break
                    }
                    recent[key] = clock() to hit
                    while (recent.size > 500) recent.remove(recent.keys.first())
                    hit
                }
            }
            when {
                found == null -> Idea(s, if (searched) IdeaStage.SEARCHED_NOT_FOUND else IdeaStage.SUGGESTED_NOT_CHECKED)
                found.canStream || found.canDownload -> Idea(s, IdeaStage.SOURCE_AVAILABLE, found.canStream, found.canDownload, found.where)
                else -> Idea(s, IdeaStage.FOUND_IN_SEARCH, where = found.where)
            }
        }
    }
}

/** Spoken intros (spec §15, C12): only between tracks, only on shared or mixed outputs, offline voices only. */
object IntroPolicy {
    /** Output modes where Fidelis has exclusive use of the DAC (bit-perfect, exclusive, direct USB). */
    private val EXCLUSIVE = setOf("BIT_PERFECT", "EXCLUSIVE", "DIRECT_USB", "AAUDIO_EXCLUSIVE", "WASAPI_EXCLUSIVE")
    const val EXCLUSIVE_REASON = "Spoken intros are off while Fidelis has exclusive use of your DAC"
    const val NO_OFFLINE_VOICE = "Spoken intros are unavailable: no offline voice is installed"

    sealed interface Decision { data object Speak : Decision; data class TextOnly(val why: String) : Decision }

    fun decide(outputMode: String?, offlineVoice: Boolean): Decision = when {
        outputMode != null && outputMode.uppercase() in EXCLUSIVE -> Decision.TextOnly(EXCLUSIVE_REASON)
        !offlineVoice -> Decision.TextOnly(NO_OFFLINE_VOICE)
        else -> Decision.Speak
    }
}

/**
 * The intro is synthesised to a buffer during the previous track; at the transition it plays only if ready.
 * Never waits: the next track is never delayed and gapless playback never broken.
 */
class IntroSlot<T> {
    @Volatile private var ready: Pair<String, T>? = null
    fun prepared(forTrack: String, audio: T) { ready = forTrack to audio }
    /** At the transition to [track]: the intro if it is ready for it, else null (skipped). Clears the slot. */
    fun take(track: String): T? { val r = ready; ready = null; return r?.takeIf { it.first == track }?.second }
}
