package com.fidelis.player.dj

import android.app.ActivityManager
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import com.fidelis.dj.Pick
import com.fidelis.djmodel.Catalog
import com.fidelis.djmodel.DjModel
import com.fidelis.djmodel.Idea
import com.fidelis.djmodel.IdeaChecker
import com.fidelis.djmodel.IntroPolicy
import com.fidelis.djmodel.ModelEntry
import com.fidelis.djmodel.ModelHost
import com.fidelis.djmodel.ModelStore
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.io.File
import java.util.concurrent.Executors

data class ModelUi(
    val runtimeIncluded: Boolean = false,
    val offered: List<ModelEntry> = emptyList(),
    val installed: Set<String> = emptySet(),
    val downloading: String? = null, val progress: Float = 0f,
    val loaded: String? = null,
    val offlineIdeas: Boolean = true, val onlineIdeas: Boolean = false, val spokenIntros: Boolean = false, val wifiOnly: Boolean = true,
    val ideas: List<Idea> = emptyList(),
    val intro: String? = null, val introNote: String? = null,
    val message: String? = null,
    /** A model the user tapped while on mobile data with "Wi-Fi only" on: the row asks before downloading. */
    val askMobile: String? = null,
    /** The last problem per model, shown under that model's row. */
    val errors: Map<String, String> = emptyMap(),
    /** While downloading: "Connection lost, trying again…" and the like. */
    val downloadNote: String? = null,
)

/**
 * The optional DJ model on the phone (spec §14, §15). Downloaded on first use; runs in its own process; every
 * answer validated (C13). Ideas: offline by default; online only with its own switch. Intros: text always;
 * spoken only between tracks, on shared outputs, with an offline voice.
 */
object DjModelController {
    private lateinit var app: Context
    private val prefs by lazy { app.getSharedPreferences("dj_model", Context.MODE_PRIVATE) }
    private val io = Executors.newSingleThreadExecutor { r -> Thread(r, "fidelis-dj-model").apply { isDaemon = true; priority = Thread.MIN_PRIORITY } }
    private val _ui = MutableStateFlow(ModelUi())
    val ui: StateFlow<ModelUi> = _ui.asStateFlow()
    private val catalog by lazy { Catalog.load() }
    private val store by lazy { ModelStore(File(app.filesDir, "dj-model")) }
    private val hostFile get() = File(app.applicationInfo.nativeLibraryDir, "libfidelis_model_host.so")
    val model by lazy {
        DjModel(catalog, store, { if (hostFile.canExecute()) ModelHost { ProcessBuilder(hostFile.path).redirectErrorStream(false).start() } else null },
            { ActivityManager.MemoryInfo().also { (app.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager).getMemoryInfo(it) }.availMem },
            windows = false, threads = minOf(4, Runtime.getRuntime().availableProcessors() / 2).coerceAtLeast(1))
    }
    private val ideas by lazy {
        IdeaChecker(listOf(
            com.fidelis.torrent.stream.IdeaSearches.soulseek({ com.fidelis.player.acquire.AcquireController.soulseekClient() }),
            com.fidelis.torrent.stream.IdeaSearches.archive({ runCatching { com.fidelis.torrent.discovery.ArchiveSource() }.getOrNull() })))
    }

    @Synchronized fun init(ctx: Context) {
        if (::app.isInitialized) return
        app = ctx.applicationContext
        store.cleanOrphans()
        _ui.update { it.copy(offlineIdeas = prefs.getBoolean("offline_ideas", true), onlineIdeas = prefs.getBoolean("online_ideas", false),
            spokenIntros = prefs.getBoolean("spoken_intros", false), wifiOnly = prefs.getBoolean("wifi_only", true)) }
        refresh()
    }

    private fun ramGb(): Double = ActivityManager.MemoryInfo().also { (app.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager).getMemoryInfo(it) }.totalMem / 1e9

    private fun refresh() = _ui.update { u ->
        u.copy(runtimeIncluded = hostFile.canExecute(), offered = catalog.offered(ramGb(), windows = false),
            installed = catalog.models.filter { store.state(it, catalog.runtimeCommit) == ModelStore.State.INSTALLED }.map { it.id }.toSet(), loaded = model.active?.id)
    }

    fun setOfflineIdeas(on: Boolean) { prefs.edit().putBoolean("offline_ideas", on).apply(); _ui.update { it.copy(offlineIdeas = on) } }
    fun setOnlineIdeas(on: Boolean) { prefs.edit().putBoolean("online_ideas", on).apply(); _ui.update { it.copy(onlineIdeas = on) } }
    fun setSpokenIntros(on: Boolean) { prefs.edit().putBoolean("spoken_intros", on).apply(); _ui.update { it.copy(spokenIntros = on) } }
    fun setWifiOnly(on: Boolean) { prefs.edit().putBoolean("wifi_only", on).apply(); _ui.update { it.copy(wifiOnly = on) } }
    fun dismiss() = _ui.update { it.copy(message = null) }

    private fun onWifi(): Boolean {
        val cm = app.getSystemService(ConnectivityManager::class.java)
        val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return false
        return caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) || caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
    }

    @Volatile private var cancelRequested = false

    /**
     * Starts (or resumes) a download. On mobile data with "Wi-Fi only" on it does not start: the model's row asks
     * first ([mobileOk] = the user said yes for this download). Problems are shown under the model's row.
     */
    fun download(e: ModelEntry, mobileOk: Boolean = false) {
        if (_ui.value.downloading != null) return
        if (_ui.value.wifiOnly && !mobileOk && !onWifi()) { _ui.update { it.copy(askMobile = e.id) }; return }
        cancelRequested = false
        _ui.update { it.copy(downloading = e.id, progress = 0f, askMobile = null, errors = it.errors - e.id, downloadNote = null) }
        ModelDownloadService.start(app) // keeps the connection alive when Fidelis is not on screen
        io.execute {
            var shown = -1
            var attempt = 0
            while (true) {
                val r = runCatching {
                    store.download(e, catalog.runtimeCommit, cancelled = { cancelRequested }, progress = { b, t ->
                        val pct = (b * 100 / t).toInt()
                        if (pct != shown) { shown = pct; _ui.update { it.copy(progress = b.toFloat() / t, downloadNote = null) } }
                    })
                }
                val err = r.exceptionOrNull() ?: break
                if (cancelRequested) { _ui.update { it.copy(errors = it.errors + (e.id to "Paused. Download again to continue where it stopped.")) }; break }
                // A dropped connection resumes from the bytes already saved; a bad file or no space does not.
                if (!retryable(err) || ++attempt > MAX_ATTEMPTS) {
                    _ui.update { it.copy(errors = it.errors + (e.id to "Download stopped: ${err.message ?: err.javaClass.simpleName}. Download again to continue where it stopped.")) }
                    break
                }
                val waitS = minOf(30L, 3L shl (attempt - 1))
                _ui.update { it.copy(downloadNote = "Connection lost; trying again in $waitS s (attempt $attempt of $MAX_ATTEMPTS)") }
                var waited = 0L
                while (waited < waitS * 1000 && !cancelRequested) { Thread.sleep(250); waited += 250 }
                if (cancelRequested) { _ui.update { it.copy(errors = it.errors + (e.id to "Paused. Download again to continue where it stopped.")) }; break }
            }
            _ui.update { it.copy(downloading = null, downloadNote = null) }; refresh()
        }
    }

    private const val MAX_ATTEMPTS = 8
    private fun retryable(e: Throwable): Boolean {
        if (e is com.fidelis.djmodel.ModelStore.NotEnoughSpace) return false
        val m = e.message.orEmpty()
        if (listOf("SHA-256", "GGUF", "architecture", "not pinned", "more than the pinned size").any { it in m }) return false
        if (Regex("HTTP 4\\d\\d").containsMatchIn(m)) return false
        return e is java.io.IOException
    }

    fun cancelDownload() { cancelRequested = true }
    fun dismissMobile() = _ui.update { it.copy(askMobile = null) }

    fun remove(e: ModelEntry) = io.execute { if (model.active?.id == e.id) model.unload(); store.remove(e); refresh() }
    /** Settings → remove model data: every model, temp and partial file, cache and remembered failure. */
    fun removeAll() = io.execute { model.unload(); store.removeAll(); refresh(); _ui.update { it.copy(ideas = emptyList(), intro = null) } }

    /** Loads the installed model (admission and a real load test); the result is shown. */
    fun ensureLoaded(): Boolean {
        model.active?.let { return true }
        val e = catalog.models.firstOrNull { store.state(it, catalog.runtimeCommit) == ModelStore.State.INSTALLED } ?: return false
        return when (val r = model.load(e)) { DjModel.Load.Ready -> { refresh(); true }; is DjModel.Load.No -> { _ui.update { it.copy(message = r.why) }; false } }
    }

    /** A plain-language request (spec §15): constraints, then the deterministic DJ over the matching pool. */
    fun request(text: String, play: (List<com.fidelis.playback.QueueItem>, String) -> Unit) = io.execute {
        val tracks = DjController.store.tracks()
        // A request that cannot be honoured changes nothing: the music keeps playing (it used to start an
        // ordinary session by itself, which cut the song the user was listening to).
        if (!ensureLoaded()) { _ui.update { it.copy(message = (it.message ?: "The DJ model is not available") + ". Nothing was changed.") }; return@execute }
        when (val r = model.request(text, tracks)) {
            is DjModel.Request.Pool -> { _ui.update { it.copy(message = r.messages.joinToString(" · ").ifEmpty { null }) }; DjController.startWith(r.pool, play) }
            is DjModel.Request.Ordinary -> {
                _ui.update { it.copy(message = (r.messages + if (r.hardPool == null) listOf("Nothing was changed") else emptyList()).joinToString(" · ")) }
                r.hardPool?.let { DjController.startWith(it, play) }
            }
        }
    }

    /** New-song ideas: offline (not checked), or checked online within the search budget (only with that switch). */
    fun findIdeas() = io.execute {
        if (!_ui.value.offlineIdeas && !_ui.value.onlineIdeas) return@execute
        if (!ensureLoaded()) return@execute
        val taste = DjController.store.taste()
        val liked = DjController.store.tracks().filter { taste.artist(it.artistId) > 0.6 }.map { it.artist }.distinct()
        val s = model.ideas(liked)
        _ui.update { it.copy(ideas = ideas.check(s, online = it.onlineIdeas)) }
    }

    // ---- intros ------------------------------------------------------------------------------------------

    private var tts: TextToSpeech? = null
    @Volatile private var ttsReady = false

    private fun offlineVoice(): android.speech.tts.Voice? = tts?.voices?.filter { v ->
        !v.isNetworkConnectionRequired && TextToSpeech.Engine.KEY_FEATURE_NETWORK_SYNTHESIS !in (v.features ?: emptySet())
    }?.minByOrNull { if (it.locale.language == java.util.Locale.getDefault().language) 0 else 1 }

    /**
     * The next DJ pick is about to follow [current]: write its intro (model text, or the DJ's own reasons), and
     * if spoken intros are on and allowed for [outputMode], synthesise it now; [insert] queues the audio between
     * the tracks only if it is ready while [current] is still playing (otherwise it is skipped, never waited for).
     */
    fun prepareIntro(next: Pick, previous: Pick?, outputMode: String?, currentId: () -> String?, current: String, insert: (File) -> Unit) = io.execute {
        val text = (if (model.active != null) model.intro(next, previous)?.text else null) ?: "Next, ${next.track.title} by ${next.track.artist}: ${next.reasons.joinToString(", ") { it.text.lowercase() }}."
        _ui.update { it.copy(intro = text, introNote = null) }
        if (!_ui.value.spokenIntros) return@execute
        if (tts == null) { tts = TextToSpeech(app) { st -> ttsReady = st == TextToSpeech.SUCCESS }; Thread.sleep(1500) }
        val voice = if (ttsReady) offlineVoice() else null
        when (val d = IntroPolicy.decide(outputMode, voice != null)) {
            is IntroPolicy.Decision.TextOnly -> { _ui.update { it.copy(introNote = d.why) }; return@execute }
            IntroPolicy.Decision.Speak -> {}
        }
        val t = tts ?: return@execute
        t.voice = voice
        val out = File(app.cacheDir, "dj-intro.wav")
        val params = android.os.Bundle().apply { putString(TextToSpeech.Engine.KEY_FEATURE_EMBEDDED_SYNTHESIS, "true") }
        val done = java.util.concurrent.CountDownLatch(1)
        t.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(id: String?) {}
            override fun onDone(id: String?) { done.countDown() }
            @Deprecated("") override fun onError(id: String?) { done.countDown() }
        })
        t.synthesizeToFile(text, params, out, "intro")
        if (done.await(30, java.util.concurrent.TimeUnit.SECONDS) && out.length() > 44 && currentId() == current) insert(out)
    }
}
