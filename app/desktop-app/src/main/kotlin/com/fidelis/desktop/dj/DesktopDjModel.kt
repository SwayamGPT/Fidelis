package com.fidelis.desktop.dj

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

data class DesktopModelUi(
    val runtimeIncluded: Boolean = false, val offered: List<ModelEntry> = emptyList(), val installed: Set<String> = emptySet(),
    val downloading: String? = null, val progress: Float = 0f,
    val offlineIdeas: Boolean = true, val onlineIdeas: Boolean = false, val spokenIntros: Boolean = false,
    val ideas: List<Idea> = emptyList(), val intro: String? = null, val introNote: String? = null, val message: String? = null,
)

/** The optional DJ model on Windows (spec §14, §15): a child process; the same rules as the phone. */
class DesktopDjModel(private val dj: DesktopDj, private val soulseek: () -> com.fidelis.soulseek.SoulseekClient?) {
    private val prefs = java.util.prefs.Preferences.userRoot().node("fidelis/dj_model")
    private val io = Executors.newSingleThreadExecutor { r -> Thread(r, "fidelis-dj-model").apply { isDaemon = true; priority = Thread.MIN_PRIORITY } }
    private val _ui = MutableStateFlow(DesktopModelUi(offlineIdeas = prefs.getBoolean("offline_ideas", true), onlineIdeas = prefs.getBoolean("online_ideas", false), spokenIntros = prefs.getBoolean("spoken_intros", false)))
    val ui: StateFlow<DesktopModelUi> = _ui.asStateFlow()
    private val catalog = Catalog.load()
    private val store = ModelStore(File(System.getenv("LOCALAPPDATA")?.let { File(it, "Fidelis") } ?: File(System.getProperty("user.home"), ".fidelis"), "dj-model"))
    private val hostFile: File? = (System.getProperty("compose.application.resources.dir")?.let { File(it, "fidelis-model-host.exe") })?.takeIf { it.isFile }
    private fun available(): Long = (java.lang.management.ManagementFactory.getOperatingSystemMXBean() as? com.sun.management.OperatingSystemMXBean)?.freeMemorySize ?: 0L
    private fun ramGb(): Double = ((java.lang.management.ManagementFactory.getOperatingSystemMXBean() as? com.sun.management.OperatingSystemMXBean)?.totalMemorySize ?: 0L) / 1e9
    val model = DjModel(catalog, store, { hostFile?.let { f -> ModelHost { ProcessBuilder(f.path).start() } } }, ::available, windows = true,
        threads = minOf(8, Runtime.getRuntime().availableProcessors() / 2).coerceAtLeast(1))
    private val checker = IdeaChecker(listOf(com.fidelis.torrent.stream.IdeaSearches.soulseek(soulseek),
        com.fidelis.torrent.stream.IdeaSearches.archive { runCatching { com.fidelis.torrent.discovery.ArchiveSource() }.getOrNull() }))

    init { store.cleanOrphans(); refresh() }

    private fun refresh() = _ui.update { it.copy(runtimeIncluded = hostFile != null, offered = catalog.offered(ramGb(), windows = true),
        installed = catalog.models.filter { m -> store.state(m, catalog.runtimeCommit) == ModelStore.State.INSTALLED }.map { m -> m.id }.toSet()) }

    fun setOfflineIdeas(on: Boolean) { prefs.putBoolean("offline_ideas", on); _ui.update { it.copy(offlineIdeas = on) } }
    fun setOnlineIdeas(on: Boolean) { prefs.putBoolean("online_ideas", on); _ui.update { it.copy(onlineIdeas = on) } }
    fun setSpokenIntros(on: Boolean) { prefs.putBoolean("spoken_intros", on); _ui.update { it.copy(spokenIntros = on) } }

    fun download(e: ModelEntry) {
        _ui.update { it.copy(downloading = e.id, progress = 0f) }
        io.execute {
            runCatching { store.download(e, catalog.runtimeCommit, progress = { b, t -> _ui.update { it.copy(progress = b.toFloat() / t) } }) }
                .onFailure { err -> _ui.update { it.copy(message = "Download stopped: ${err.message}") } }
            _ui.update { it.copy(downloading = null) }; refresh()
        }
    }
    fun remove(e: ModelEntry) = io.execute { if (model.active?.id == e.id) model.unload(); store.remove(e); refresh() }
    fun removeAll() = io.execute { model.unload(); store.removeAll(); refresh(); _ui.update { it.copy(ideas = emptyList(), intro = null) } }

    private fun ensureLoaded(): Boolean {
        model.active?.let { return true }
        val e = catalog.models.firstOrNull { store.state(it, catalog.runtimeCommit) == ModelStore.State.INSTALLED } ?: return false
        return when (val r = model.load(e)) { DjModel.Load.Ready -> true; is DjModel.Load.No -> { _ui.update { it.copy(message = r.why) }; false } }
    }

    fun request(text: String, play: (List<com.fidelis.desktop.library.DesktopTrack>, String) -> Unit) = io.execute {
        // A request that cannot be honoured changes nothing: the music keeps playing.
        if (!ensureLoaded()) { _ui.update { it.copy(message = (it.message ?: "The DJ model is not available") + ". Nothing was changed.") }; return@execute }
        when (val r = model.request(text, dj.store.tracks())) {
            is DjModel.Request.Pool -> { _ui.update { it.copy(message = r.messages.joinToString(" · ").ifEmpty { null }) }; dj.startWith(r.pool, play) }
            is DjModel.Request.Ordinary -> {
                _ui.update { it.copy(message = (r.messages + if (r.hardPool == null) listOf("Nothing was changed") else emptyList()).joinToString(" · ")) }
                r.hardPool?.let { dj.startWith(it, play) }
            }
        }
    }

    fun findIdeas() = io.execute {
        if ((!_ui.value.offlineIdeas && !_ui.value.onlineIdeas) || !ensureLoaded()) return@execute
        val taste = dj.store.taste()
        val liked = dj.store.tracks().filter { taste.artist(it.artistId) > 0.6 }.map { it.artist }.distinct()
        _ui.update { it.copy(ideas = checker.check(model.ideas(liked), online = it.onlineIdeas)) }
    }

    /** As on the phone: text always; speech (local SAPI voices) only on shared outputs, inserted only if ready in time. */
    fun prepareIntro(next: Pick, previous: Pick?, outputMode: String?, stillCurrent: () -> Boolean, insert: (File) -> Unit) = io.execute {
        val text = (if (model.active != null) model.intro(next, previous)?.text else null) ?: "Next, ${next.track.title} by ${next.track.artist}: ${next.reasons.joinToString(", ") { it.text.lowercase() }}."
        _ui.update { it.copy(intro = text, introNote = null) }
        if (!_ui.value.spokenIntros) return@execute
        val voices = runCatching { sapi("\$s.GetInstalledVoices() | Where-Object { \$_.Enabled } | Measure-Object | ForEach-Object { \$_.Count }", "").trim().toIntOrNull() ?: 0 }.getOrDefault(0)
        when (val d = IntroPolicy.decide(outputMode, voices > 0)) { is IntroPolicy.Decision.TextOnly -> { _ui.update { it.copy(introNote = d.why) }; return@execute }; else -> {} }
        val out = File.createTempFile("fidelis-intro", ".wav").apply { deleteOnExit() }
        runCatching { sapi("\$s.SetOutputToWaveFile('${out.path.replace("'", "''")}'); \$s.Speak([Console]::In.ReadToEnd())", text) }
        if (out.length() > 44 && stillCurrent()) insert(out)
    }

    /** System.Speech (SAPI) uses installed, local voices only. The spoken text goes through stdin, never the command line. */
    private fun sapi(script: String, stdin: String): String {
        val p = ProcessBuilder("powershell", "-NoProfile", "-NonInteractive", "-Command", "Add-Type -AssemblyName System.Speech; \$s = New-Object System.Speech.Synthesis.SpeechSynthesizer; $script").start()
        p.outputStream.use { it.write(stdin.toByteArray(Charsets.UTF_8)) }
        val o = p.inputStream.bufferedReader().readText(); p.waitFor(60, java.util.concurrent.TimeUnit.SECONDS)
        return o
    }
}
