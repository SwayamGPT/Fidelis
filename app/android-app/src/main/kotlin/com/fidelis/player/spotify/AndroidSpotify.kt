package com.fidelis.player.spotify

import android.content.Context
import android.content.Intent
import android.net.Uri
import com.fidelis.player.BuildConfig
import com.fidelis.spotify.AuthException
import com.fidelis.spotify.ConnectProvider
import com.fidelis.spotify.FileTokenStore
import com.fidelis.spotify.LocalSession
import com.fidelis.spotify.PendingLogin
import com.fidelis.spotify.Session
import com.fidelis.spotify.SessionArbiter
import com.fidelis.spotify.SpotifyAuth
import com.fidelis.spotify.SpotifyItem
import com.fidelis.spotify.SpotifyWebApi
import com.fidelis.spotify.StreamingProvider
import com.fidelis.spotify.StreamingState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.update
import java.io.File
import java.util.concurrent.Executors

const val SPOTIFY_REDIRECT_URI = com.fidelis.spotify.SpotifySetup.ANDROID_REDIRECT

data class SpotifyScreenState(
    val clientId: String? = null,
    /** The Client ID came with this build (CI variable SPOTIFY_CLIENT_ID), not entered by hand. */
    val builtIn: Boolean = false,
    val loggedIn: Boolean = false,
    val busy: Boolean = false,
    val results: List<SpotifyItem> = emptyList(),
    val message: String? = null,
    val backend: String = "",
    val session: Session = Session.NONE,
    /** Metadata for the Now Playing card (cover art from the Web API when App Remote gives none). */
    val nowPlaying: SpotifyItem? = null,
)

/**
 * Spotify on Android: PKCE login in the browser (redirect back to [SpotifyAuthActivity]), live
 * search over the Web API, playback control through App Remote when the SDK is built in, else
 * Spotify Connect. Persists only the token and the Client ID setting.
 */
class AndroidSpotify(private val ctx: Context, local: LocalSession) : AutoCloseable {
    private val prefs = ctx.getSharedPreferences("spotify", Context.MODE_PRIVATE)
    private val tokenFile = File(ctx.filesDir, "spotify-token.json")
    private val exec = Executors.newSingleThreadExecutor { r -> Thread(r, "fidelis-spotify-cmd").apply { isDaemon = true } }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val _ui = MutableStateFlow(SpotifyScreenState())
    val ui: StateFlow<SpotifyScreenState> = _ui.asStateFlow()

    private var auth: SpotifyAuth? = null
    @Volatile var connect: ConnectProvider? = null; private set
    @Volatile var control: StreamingProvider? = null; private set
    private val controlFlow = MutableStateFlow<StreamingProvider?>(null)

    val arbiter = SessionArbiter(local, { control })

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    val state: kotlinx.coroutines.flow.Flow<StreamingState?> = controlFlow.flatMapLatest { it?.state ?: flowOf(null) }

    init {
        (prefs.getString("clientId", null) ?: BuildConfig.SPOTIFY_CLIENT_ID.takeIf { it.isNotBlank() })?.let(::configure)
        // Spotify started from its own app while local audio plays: pause local, never overlap.
        state.onEach { st ->
            if (st?.playing == true && arbiter.active != Session.SPOTIFY) exec.execute { arbiter.onSpotifyObservedPlaying(); syncSession() }
            val uri = st?.item?.uri
            if (uri != null && _ui.value.nowPlaying?.uri != uri) exec.execute {
                val meta = st.item?.takeIf { it.coverUrl != null } ?: connect?.item(uri) ?: st.item
                _ui.update { it.copy(nowPlaying = meta) }
            }
        }.launchIn(scope)
    }

    private fun syncSession() = _ui.update { it.copy(session = arbiter.active) }

    @Synchronized fun configure(clientId: String) {
        val id = clientId.trim()
        if (id.isEmpty()) return
        // Only a hand-entered ID is saved: the built-in one must follow future releases.
        val builtIn = id == BuildConfig.SPOTIFY_CLIENT_ID
        if (builtIn) prefs.edit().remove("clientId").apply() else prefs.edit().putString("clientId", id).apply()
        control?.close(); connect?.close()
        val a = SpotifyAuth(id, FileTokenStore(tokenFile))
        auth = a
        val c = ConnectProvider(SpotifyWebApi({ a.validToken()?.accessToken ?: throw AuthException("not logged in to Spotify") }),
            { ds -> ds.firstOrNull { it.type == "Smartphone" } ?: ds.firstOrNull() }, pollMs = 2000)
        connect = c
        control = appRemote(id) ?: c
        controlFlow.value = control
        _ui.update { it.copy(clientId = id, builtIn = builtIn, loggedIn = a.loggedIn(), backend = control!!.capabilities.backend, message = null) }
    }

    /** App Remote backend, present only when the SDK was available at build time. */
    private fun appRemote(clientId: String): StreamingProvider? = runCatching {
        Class.forName("com.fidelis.player.spotify.AppRemoteProvider")
            .getConstructor(Context::class.java, String::class.java, String::class.java)
            .newInstance(ctx.applicationContext, clientId, SPOTIFY_REDIRECT_URI) as StreamingProvider
    }.getOrNull()

    /** While the app is visible (or Spotify owns the output), keep the state fresh. */
    fun setVisible(visible: Boolean) {
        val c = connect ?: return
        if ((visible || arbiter.active == Session.SPOTIFY) && auth?.loggedIn() == true) c.startPolling() else c.stopPolling()
    }

    // ---- login ---------------------------------------------------------------------------------
    fun login() {
        val a = auth ?: return
        val p = a.begin(SPOTIFY_REDIRECT_URI)
        // The process may die while the browser is open: keep what the redirect must match.
        prefs.edit().putString("pendingVerifier", p.verifier).putString("pendingState", p.state).apply()
        _ui.update { it.copy(busy = true, message = "Log in to Spotify in your browser… If Spotify shows \"Invalid redirect URI\", add $SPOTIFY_REDIRECT_URI in your Spotify dashboard (see below).") }
        ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(p.url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    fun completeLogin(redirect: Uri) = exec.execute {
        val a = auth ?: return@execute
        val verifier = prefs.getString("pendingVerifier", null)
        val st = prefs.getString("pendingState", null)
        prefs.edit().remove("pendingVerifier").remove("pendingState").apply()
        val result = runCatching {
            if (verifier == null || st == null) throw AuthException("no login in progress")
            a.complete(PendingLogin(verifier, st, SPOTIFY_REDIRECT_URI, ""), SpotifyAuth.parseQuery(redirect.encodedQuery))
        }
        val err = SpotifyAuth.parseQuery(redirect.encodedQuery)["error"] ?: result.exceptionOrNull()?.message
        _ui.update { it.copy(busy = false, loggedIn = a.loggedIn(), message = if (result.isSuccess) null else
            com.fidelis.spotify.SpotifySetup.explain(err, SPOTIFY_REDIRECT_URI) ?: "Spotify login failed: $err") }
        if (result.isSuccess) setVisible(true)
    }

    fun logout() {
        auth?.logout()
        _ui.value.clientId?.let(::configure)
        _ui.update { it.copy(loggedIn = false, results = emptyList(), nowPlaying = null) }
    }

    // ---- commands (off the main thread: they block on the network) ------------------------------
    fun search(q: String) = exec.execute {
        val c = connect ?: return@execute
        _ui.update { it.copy(busy = true) }
        val r = runCatching { c.search(q) }
        _ui.update { it.copy(busy = false, results = r.getOrDefault(emptyList()), message = r.exceptionOrNull()?.let { e -> "Search failed: ${e.message}" }) }
    }

    fun play(item: SpotifyItem) = exec.execute {
        val h = arbiter.beginSpotify(); syncSession()
        if (h.ok) { control?.play(item.uri); _ui.update { it.copy(nowPlaying = item) }; setVisible(true) }
        else _ui.update { it.copy(message = h.reason) }
    }

    fun toggle() = exec.execute {
        val p = control ?: return@execute
        if (p.state.value.playing) p.pause()
        else { val h = arbiter.beginSpotify(); syncSession(); if (h.ok) p.resume() else _ui.update { it.copy(message = h.reason) } }
    }

    fun command(block: (StreamingProvider) -> Unit) = exec.execute { control?.let(block) }

    /** Runs [block] only once Spotify confirmed it stopped (decision 8). Calls back on the command thread. */
    fun beforeLocal(onRefused: (String) -> Unit, block: () -> Unit) = exec.execute {
        val h = arbiter.beginLocal(); syncSession()
        if (h.ok) block() else onRefused(h.reason)
    }

    override fun close() {
        scope.cancel()
        control?.close(); connect?.close()
        exec.shutdownNow()
    }
}
