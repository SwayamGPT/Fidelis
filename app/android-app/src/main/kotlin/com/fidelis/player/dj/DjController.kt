package com.fidelis.player.dj

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import com.fidelis.dj.Controls
import com.fidelis.dj.DjStore
import com.fidelis.dj.ListenTracker
import com.fidelis.dj.PlaybackListens
import com.fidelis.dj.Pick
import com.fidelis.dj.Recommender
import com.fidelis.dj.Resolved
import com.fidelis.dj.SessionKind
import com.fidelis.library.LibraryAnalysis
import com.fidelis.player.library.LocalLibrary
import com.fidelis.player.library.toQueueItem
import com.fidelis.playback.QueueItem
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.util.concurrent.Executors

/** One pick as the DJ screen shows it. */
data class PickUi(val position: Int, val segment: Int, val title: String, val artist: String, val reasons: List<String>)
data class PastSession(val id: String, val kind: String, val startedAt: Long, val tracks: List<Pair<String, String?>>)

data class DjUi(
    val enabled: Boolean = false,
    val historyOn: Boolean = true,
    /** Raw history kept this many days; null = forever. */
    val retentionDays: Int? = 730,
    val onlyWhenCharging: Boolean = true,
    val analysed: Long = 0, val queued: Long = 0, val failed: Long = 0,
    val sessionId: String? = null, val kind: SessionKind = SessionKind.MIX, val controls: Controls = Controls(),
    val picks: List<PickUi> = emptyList(),
    val past: List<PastSession> = emptyList(),
    val message: String? = null,
    /** A session waiting for the current song to end ("Play now" starts it at once). */
    val startsAfterCurrent: Boolean = false,
)

/**
 * The DJ on the phone (spec §12, §13): off by default; works with no model. Sessions feed the player's queue;
 * analysis runs in the background only while the DJ is on, and (by default) only while charging, and only when
 * the resource manager says playback is stable.
 */
object DjController {
    private lateinit var app: Context
    private val prefs by lazy { app.getSharedPreferences("dj", Context.MODE_PRIVATE) }
    private val io = Executors.newSingleThreadExecutor { r -> Thread(r, "fidelis-dj").apply { isDaemon = true; priority = Thread.MIN_PRIORITY } }
    private val _ui = MutableStateFlow(DjUi())
    val ui: StateFlow<DjUi> = _ui.asStateFlow()
    val store by lazy { DjStore(LocalLibrary.get(app)) }
    private val analysis by lazy { LibraryAnalysis(LocalLibrary.get(app)) }
    private var recommender: Recommender? = null
    @Volatile private var analysing = false

    /** Listening history from the player (spec §9): recorded only while history is on. */
    val listens: PlaybackListens by lazy {
        PlaybackListens(ListenTracker(store, "phone", historyOn = { _ui.value.historyOn }), ::resolve, io)
    }

    /** Library path → recording, cached (a long queue must not cost a library scan per song); rebuilt on a miss. */
    @Volatile private var recordings: Map<String, Long> = emptyMap()
    @Volatile private var recordingsAt = 0L
    private fun recordingOf(path: String): Long? {
        recordings[path]?.let { return it }
        if (System.currentTimeMillis() - recordingsAt < 5_000) return null
        recordings = runCatching { LocalLibrary.get(app).db.catalogQueries.allTracks().executeAsList().associate { it.path to it.recording_id } }.getOrDefault(recordings)
        recordingsAt = System.currentTimeMillis()
        return recordings[path]
    }

    /** Autoplay: keeps the music going from the library when a queue runs out (Settings → Playback). */
    val autoplay: com.fidelis.dj.AutoplayDriver<QueueItem> by lazy {
        com.fidelis.dj.AutoplayDriver(store, io, listens, ::recordingOf, { it.id }, ::queueItems)
    }

    @Synchronized fun init(ctx: Context) {
        if (::app.isInitialized) return
        app = ctx.applicationContext
        _ui.update { it.copy(enabled = prefs.getBoolean("enabled", false), historyOn = prefs.getBoolean("history", true),
            retentionDays = prefs.getInt("retention_days", 730).takeIf { d -> d > 0 }, onlyWhenCharging = prefs.getBoolean("only_charging", true)) }
        io.execute { runCatching { store.applyRetention(_ui.value.retentionDays?.let { it * 86_400_000L }) }; refresh() }
        maybeAnalyse()
    }

    private fun resolve(id: String): Resolved? = runCatching {
        LocalLibrary.get(app).db.catalogQueries.allTracks().executeAsList().firstOrNull { it.path == id }?.let { t ->
            Resolved(t.recording_id, t.file_id, if (t.sample_rate > 0) t.total_samples * 1000 / t.sample_rate else null)
        }
    }.getOrNull()

    fun setEnabled(on: Boolean) { prefs.edit().putBoolean("enabled", on).apply(); _ui.update { it.copy(enabled = on) }; if (on) maybeAnalyse() }
    fun setHistoryOn(on: Boolean) { prefs.edit().putBoolean("history", on).apply(); _ui.update { it.copy(historyOn = on) } }
    fun setOnlyWhenCharging(on: Boolean) { prefs.edit().putBoolean("only_charging", on).apply(); _ui.update { it.copy(onlyWhenCharging = on) }; maybeAnalyse() }

    /** Changing the retention prunes at once (older events are rolled up, then deleted). */
    fun setRetention(days: Int?) {
        prefs.edit().putInt("retention_days", days ?: 0).apply(); _ui.update { it.copy(retentionDays = days) }
        io.execute { runCatching { store.applyRetention(days?.let { it * 86_400_000L }); store.compact() }; refresh() }
    }

    fun forgetHistory() = io.execute { store.forgetHistory(); store.compact(); recommender = null; _ui.update { it.copy(sessionId = null, picks = emptyList(), message = "Listening history forgotten") }; refresh() }
    fun clearSessions() = io.execute { store.clearSessions(); store.compact(); refresh() }
    fun clearAnalysis() = io.execute { analysis.clearAll(); store.compact(); refresh(); maybeAnalyse() }
    fun dismissMessage() = _ui.update { it.copy(message = null) }

    // ---- sessions ---------------------------------------------------------------------------------

    @Volatile private var waiting: Pair<List<QueueItem>, String>? = null
    /** The session was queued after the current song ([queued] true) or started now. */
    fun started(items: List<QueueItem>, id: String, queued: Boolean) {
        waiting = if (queued) items to id else null
        _ui.update { it.copy(startsAfterCurrent = queued) }
    }
    /** "Play now": the waiting session starts at once. */
    fun playWaitingNow(play: (List<QueueItem>, String) -> Unit) { waiting?.let { (items, id) -> waiting = null; _ui.update { it.copy(startsAfterCurrent = false) }; play(items, id) } }
    fun sessionReachedPlayback() { if (waiting != null) { waiting = null; _ui.update { it.copy(startsAfterCurrent = false) } } }

    /** Starts a session and plays its first two segments. [play] receives the queue and the session id. */
    fun start(kind: SessionKind, seed: Long?, controls: Controls, play: (List<QueueItem>, String) -> Unit) = io.execute {
        val tracks = store.tracks()
        if (tracks.isEmpty()) { _ui.update { it.copy(message = "Your library is empty") }; return@execute }
        val id = java.util.UUID.randomUUID().toString()
        val r = Recommender(tracks, store.taste(tracks), System.currentTimeMillis(), java.util.Calendar.getInstance().get(java.util.Calendar.HOUR_OF_DAY), id, kind, seed, controls)
        recommender = r
        store.saveSession(r)
        val picks = r.nextSegment() + r.nextSegment()
        store.savePicks(id, picks)
        // Cold start: the candidates' analysis goes first (spec §12).
        runCatching { analysis.enqueueAll(); analysis.prioritise(picks.map { it.track.fileId } + r.shortlist().take(50).map { it.fileId }) }
        _ui.update { it.copy(sessionId = id, kind = kind, controls = controls, picks = picks.map(::ui)) }
        val items = queueItems(picks)
        if (items.isNotEmpty()) play(items, id)
        refresh(); maybeAnalyse()
    }

    /** A session over a given pool (a model request's matching tracks, spec §15). */
    fun startWith(pool: List<com.fidelis.dj.DjTrack>, play: (List<QueueItem>, String) -> Unit) = io.execute {
        if (pool.isEmpty()) return@execute
        val all = store.tracks()
        val id = java.util.UUID.randomUUID().toString()
        val r = Recommender(pool, store.taste(all), System.currentTimeMillis(), java.util.Calendar.getInstance().get(java.util.Calendar.HOUR_OF_DAY), id)
        recommender = r; store.saveSession(r)
        val picks = r.nextSegment() + r.nextSegment()
        store.savePicks(id, picks)
        _ui.update { it.copy(sessionId = id, kind = SessionKind.MIX, picks = picks.map(::ui)) }
        queueItems(picks).takeIf { it.isNotEmpty() }?.let { play(it, id) }
        refresh()
    }

    /** The session's pick that follows [recordingId], if any (for intros). */
    fun pickAfter(fileId: Long?): Pair<Pick, Pick?>? {
        val r = recommender ?: return null
        val i = r.picks.indexOfFirst { it.track.fileId == fileId }
        if (i < 0 || i + 1 >= r.picks.size) return null
        return r.picks[i + 1] to r.picks[i]
    }

    /** Skip segment: the next segment replaces what is left of the current one. */
    fun skipSegment(replace: (List<QueueItem>) -> Unit) = io.execute {
        val r = recommender ?: return@execute
        val next = r.nextSegment()
        if (next.isEmpty()) { _ui.update { it.copy(message = "No more tracks for this session") }; return@execute }
        store.savePicks(r.sessionId, next)
        _ui.update { it.copy(picks = r.picks.map(::ui)) }
        replace(queueItems(next))
    }

    /** Called on each track change: keeps two segments ahead of the listener. */
    fun maybeExtend(index: Int, queueSize: Int, sessionId: String?, append: (List<QueueItem>) -> Unit) {
        val r = recommender ?: return
        if (sessionId != r.sessionId || queueSize - index > 3) return
        io.execute {
            val next = r.nextSegment()
            if (next.isEmpty()) return@execute
            store.savePicks(r.sessionId, next)
            _ui.update { it.copy(picks = r.picks.map(::ui)) }
            append(queueItems(next))
        }
    }

    /** A track of the session could not be played: it is replaced (spec §12). */
    fun replaceMissing(recordingId: Long) = io.execute { recommender?.replace(recordingId)?.let { _ui.update { u -> u.copy(picks = recommender!!.picks.map(::ui)) } } }

    private fun ui(p: Pick) = PickUi(p.position, p.segment, p.track.title, p.track.artist, p.reasons.map { it.text })

    private fun queueItems(picks: List<Pick>): List<QueueItem> {
        val byFile = LocalLibrary.get(app).db.catalogQueries.allTracks().executeAsList().associateBy { it.file_id }
        return picks.mapNotNull { byFile[it.track.fileId]?.toQueueItem(app) }
    }

    private fun refresh() {
        val c = runCatching { analysis.counts() }.getOrDefault(emptyMap())
        val past = runCatching {
            store.lib.db.djQueries.recentSessions(10).executeAsList().map { s ->
                PastSession(s.id, s.kind, s.started_at, store.lib.db.djQueries.sessionTracks(s.id).executeAsList().map { "${it.artist_name} · ${it.title}" to it.feedback })
            }
        }.getOrDefault(emptyList())
        _ui.update { it.copy(analysed = c["DONE"] ?: 0, queued = c["QUEUED"] ?: 0, failed = c["FAILED"] ?: 0, past = past) }
    }

    // ---- analysis -------------------------------------------------------------------------------------

    private fun charging(): Boolean {
        val i: Intent? = app.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val s = i?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        return s == BatteryManager.BATTERY_STATUS_CHARGING || s == BatteryManager.BATTERY_STATUS_FULL
    }

    /** Analysis may run now: DJ on; charging (if asked); the resource manager says playback is stable. */
    fun analysisAllowed(): Boolean = _ui.value.enabled && (!_ui.value.onlyWhenCharging || charging()) &&
        (com.fidelis.player.acquire.StreamingController.hub?.resources?.allow(com.fidelis.stream.ResourceManager.Work.ANALYSIS) ?: true)

    /** Settings → DJ → Analyse now: runs even when not charging (the user asked). */
    fun analyseNow() { _ui.update { it.copy(onlyWhenCharging = false) }; prefs.edit().putBoolean("only_charging", false).apply(); maybeAnalyse() }

    fun maybeAnalyse() {
        if (analysing || !analysisAllowed()) return
        analysing = true
        Thread({
            try {
                runCatching { analysis.enqueueAll() }
                val lib = LocalLibrary.get(app)
                while (analysisAllowed()) {
                    val n = runCatching { analysis.runOnce(2, ::analysisAllowed) { f -> com.fidelis.player.library.openSource(app, android.net.Uri.parse(f.path)) } }.getOrDefault(0)
                    refresh()
                    if (n == 0) break
                }
            } finally { analysing = false }
        }, "fidelis-analysis").apply { isDaemon = true; priority = Thread.MIN_PRIORITY; start() }
    }
}
