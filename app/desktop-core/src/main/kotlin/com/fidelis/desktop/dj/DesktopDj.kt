package com.fidelis.desktop.dj

import com.fidelis.desktop.library.DesktopCollections
import com.fidelis.desktop.library.DesktopTrack
import com.fidelis.dj.Controls
import com.fidelis.dj.DjStore
import com.fidelis.dj.ListenTracker
import com.fidelis.dj.PlaybackListens
import com.fidelis.dj.Pick
import com.fidelis.dj.Recommender
import com.fidelis.dj.Resolved
import com.fidelis.dj.SessionKind
import com.fidelis.library.LibraryAnalysis
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.util.concurrent.Executors

data class DjPickUi(val position: Int, val segment: Int, val title: String, val artist: String, val reasons: List<String>)
data class DjPastSession(val id: String, val kind: String, val startedAt: Long, val picked: Int, val played: Int, val skipped: Int)
data class DesktopDjUi(
    val enabled: Boolean = false, val historyOn: Boolean = true, val retentionDays: Int? = 730,
    val analysed: Long = 0, val queued: Long = 0, val failed: Long = 0,
    val sessionId: String? = null, val kind: SessionKind = SessionKind.MIX, val controls: Controls = Controls(),
    val picks: List<DjPickUi> = emptyList(), val past: List<DjPastSession> = emptyList(), val message: String? = null,
    /** A session waiting for the current song to end ("Play now" starts it at once). */
    val startsAfterCurrent: Boolean = false,
)

/** The DJ on Windows (spec §12, §13): the same store and recommender as the phone; analysis runs only while the DJ is on. */
class DesktopDj(private val collections: DesktopCollections, private val allowBackground: () -> Boolean) {
    private val prefs = java.util.prefs.Preferences.userRoot().node("fidelis/dj")
    private val io = Executors.newSingleThreadExecutor { r -> Thread(r, "fidelis-dj").apply { isDaemon = true; priority = Thread.MIN_PRIORITY } }
    private val _ui = MutableStateFlow(DesktopDjUi(prefs.getBoolean("enabled", false), prefs.getBoolean("history", true), prefs.getInt("retention_days", 730).takeIf { it > 0 }))
    val ui: StateFlow<DesktopDjUi> = _ui.asStateFlow()
    val store = DjStore(collections.lib)
    private val analysis = LibraryAnalysis(collections.lib)
    private var recommender: Recommender? = null
    @Volatile private var analysing = false

    val listens = PlaybackListens(ListenTracker(store, "windows", historyOn = { _ui.value.historyOn }), { key ->
        collections.trackOfKey(key)?.let { t -> Resolved(t.recording_id, t.file_id, if (t.sample_rate > 0) t.total_samples * 1000 / t.sample_rate else null) }
    }, io)

    /** Autoplay: keeps the music going from the library when a queue runs out. */
    val autoplay = com.fidelis.dj.AutoplayDriver<DesktopTrack>(store, io, listens, { key -> collections.trackOfKey(key)?.recording_id }, { it.key }, ::desktopTracks)

    init { io.execute { runCatching { store.applyRetention(_ui.value.retentionDays?.let { it * 86_400_000L }) }; refresh() }; maybeAnalyse() }

    fun setEnabled(on: Boolean) { prefs.putBoolean("enabled", on); _ui.update { it.copy(enabled = on) }; if (on) maybeAnalyse() }
    fun setHistoryOn(on: Boolean) { prefs.putBoolean("history", on); _ui.update { it.copy(historyOn = on) } }
    fun setRetention(days: Int?) {
        prefs.putInt("retention_days", days ?: 0); _ui.update { it.copy(retentionDays = days) }
        io.execute { runCatching { store.applyRetention(days?.let { it * 86_400_000L }); store.compact() }; refresh() }
    }
    fun forgetHistory() = io.execute { store.forgetHistory(); store.compact(); recommender = null; _ui.update { it.copy(sessionId = null, picks = emptyList(), message = "Listening history forgotten") }; refresh() }
    fun clearSessions() = io.execute { store.clearSessions(); store.compact(); refresh() }
    fun clearAnalysis() = io.execute { analysis.clearAll(); store.compact(); refresh(); maybeAnalyse() }

    fun start(kind: SessionKind, seedKey: String?, controls: Controls, play: (List<DesktopTrack>, String) -> Unit) = io.execute {
        val tracks = store.tracks()
        if (tracks.isEmpty()) { _ui.update { it.copy(message = "Your library is empty") }; return@execute }
        val seedTrack = seedKey?.let { collections.trackOfKey(it) }
        val seed = when (kind) { SessionKind.ARTIST -> tracks.firstOrNull { it.recordingId == seedTrack?.recording_id }?.artistId; SessionKind.ALBUM -> seedTrack?.release_id; else -> null }
        val id = java.util.UUID.randomUUID().toString()
        val r = Recommender(tracks, store.taste(tracks), System.currentTimeMillis(), java.util.Calendar.getInstance().get(java.util.Calendar.HOUR_OF_DAY), id, kind, seed, controls)
        recommender = r; store.saveSession(r)
        val picks = r.nextSegment() + r.nextSegment()
        store.savePicks(id, picks)
        runCatching { analysis.enqueueAll(); analysis.prioritise(picks.map { it.track.fileId } + r.shortlist().take(50).map { it.fileId }) }
        _ui.update { it.copy(sessionId = id, kind = kind, controls = controls, picks = picks.map(::ui)) }
        desktopTracks(picks).takeIf { it.isNotEmpty() }?.let { play(it, id) }
        refresh(); maybeAnalyse()
    }

    fun startWith(pool: List<com.fidelis.dj.DjTrack>, play: (List<DesktopTrack>, String) -> Unit) = io.execute {
        if (pool.isEmpty()) return@execute
        val id = java.util.UUID.randomUUID().toString()
        val r = Recommender(pool, store.taste(store.tracks()), System.currentTimeMillis(), java.util.Calendar.getInstance().get(java.util.Calendar.HOUR_OF_DAY), id)
        recommender = r; store.saveSession(r)
        val picks = r.nextSegment() + r.nextSegment()
        store.savePicks(id, picks)
        _ui.update { it.copy(sessionId = id, picks = picks.map(::ui)) }
        desktopTracks(picks).takeIf { it.isNotEmpty() }?.let { play(it, id) }
        refresh()
    }

    /** The session's pick that follows the track with [key] ("path:…"), for intros. */
    fun pickAfter(key: String): Pair<Pick, Pick?>? {
        val r = recommender ?: return null
        val file = collections.trackOfKey(key)?.file_id ?: return null
        val i = r.picks.indexOfFirst { it.track.fileId == file }
        return if (i < 0 || i + 1 >= r.picks.size) null else r.picks[i + 1] to r.picks[i]
    }

    @Volatile private var waiting: Pair<List<DesktopTrack>, String>? = null
    /** A session started: queued after the current song ([queued]) or playing now. */
    fun started(tracks: List<DesktopTrack>, id: String, queued: Boolean) { waiting = if (queued) tracks to id else null; _ui.update { it.copy(startsAfterCurrent = queued) } }
    /** "Play now": the waiting session starts at once. */
    fun playWaitingNow(play: (List<DesktopTrack>, String) -> Unit) { waiting?.let { (t, id) -> waiting = null; _ui.update { it.copy(startsAfterCurrent = false) }; play(t, id) } }
    /** The song changed: a waiting session has begun. */
    fun trackChanged() { if (waiting != null) { waiting = null; _ui.update { it.copy(startsAfterCurrent = false) } } }

    fun skipSegment(replace: (List<DesktopTrack>) -> Unit) = io.execute {
        val r = recommender ?: return@execute
        val next = r.nextSegment()
        if (next.isEmpty()) { _ui.update { it.copy(message = "No more tracks for this session") }; return@execute }
        store.savePicks(r.sessionId, next); _ui.update { it.copy(picks = r.picks.map(::ui)) }
        replace(desktopTracks(next))
    }

    fun maybeExtend(index: Int, size: Int, session: String?, append: (List<DesktopTrack>) -> Unit) {
        val r = recommender ?: return
        if (session != r.sessionId || size - index > 3) return
        io.execute {
            val next = r.nextSegment(); if (next.isEmpty()) return@execute
            store.savePicks(r.sessionId, next); _ui.update { it.copy(picks = r.picks.map(::ui)) }
            append(desktopTracks(next))
        }
    }

    private fun ui(p: Pick) = DjPickUi(p.position, p.segment, p.track.title, p.track.artist, p.reasons.map { it.text })

    private fun desktopTracks(picks: List<Pick>): List<DesktopTrack> {
        val byFile = collections.lib.db.catalogQueries.allTracks().executeAsList().associateBy { it.file_id }
        return picks.mapNotNull { byFile[it.track.fileId]?.let(collections::desktopTrack) }
    }

    private fun refresh() {
        val c = runCatching { analysis.counts() }.getOrDefault(emptyMap())
        val past = runCatching {
            store.lib.db.djQueries.recentSessions(10).executeAsList().map { s ->
                val t = store.lib.db.djQueries.sessionTracks(s.id).executeAsList()
                DjPastSession(s.id, s.kind, s.started_at, t.size, t.count { it.feedback != null }, t.count { it.feedback == "SKIPPED" })
            }
        }.getOrDefault(emptyList())
        _ui.update { it.copy(analysed = c["DONE"] ?: 0, queued = c["QUEUED"] ?: 0, failed = c["FAILED"] ?: 0, past = past) }
    }

    private fun allowed() = _ui.value.enabled && allowBackground()

    fun maybeAnalyse() {
        if (analysing || !allowed()) return
        analysing = true
        Thread({
            try {
                runCatching { analysis.enqueueAll() }
                while (allowed()) {
                    val n = runCatching { analysis.runOnce(2, ::allowed) { f -> com.fidelis.codec.flac.ChannelSource.open(java.io.File(f.path)) } }.getOrDefault(0)
                    refresh(); if (n == 0) break
                }
            } finally { analysing = false }
        }, "fidelis-analysis").apply { isDaemon = true; priority = Thread.MIN_PRIORITY; start() }
    }
}
