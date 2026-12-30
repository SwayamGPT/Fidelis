package com.fidelis.desktop.spotify

import com.fidelis.spotify.AuthException
import com.fidelis.spotify.ConnectProvider
import com.fidelis.spotify.Device
import com.fidelis.spotify.FileTokenStore
import com.fidelis.spotify.SpotifyAuth
import com.fidelis.spotify.SpotifyItem
import com.fidelis.spotify.SpotifyWebApi
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URI
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/** Where per-user Fidelis settings live: %APPDATA%\Fidelis on Windows, ~/.fidelis elsewhere. */
fun userConfigDir(): File = System.getenv("APPDATA")?.let { File(it, "Fidelis") } ?: File(System.getProperty("user.home"), ".fidelis")

data class SpotifyUi(
    val clientId: String? = null,
    /** The Client ID came with the build (CI variable SPOTIFY_CLIENT_ID): nothing to enter. */
    val builtIn: Boolean = false,
    val loggedIn: Boolean = false,
    val busy: Boolean = false,
    val results: List<SpotifyItem> = emptyList(),
    val message: String? = null,
)

/**
 * The desktop's Spotify surface: PKCE login through a loopback redirect, Connect control of the
 * Spotify desktop app, live search. Persists only the OAuth token and the Client ID setting.
 */
/** The Client ID baked into this build (`-PspotifyClientId`, from the CI variable SPOTIFY_CLIENT_ID). */
fun builtInSpotifyClientId(): String? = runCatching {
    DesktopSpotify::class.java.getResourceAsStream("/fidelis-build.properties")?.use { java.util.Properties().apply { load(it) } }?.getProperty("spotifyClientId")
}.getOrNull()?.trim()?.takeIf { it.isNotEmpty() }

class DesktopSpotify(clientId: String?, private val tokenFile: File = File(userConfigDir(), "spotify-token.json")) : AutoCloseable {
    private val _ui = MutableStateFlow(SpotifyUi(clientId = clientId?.takeIf { it.isNotBlank() }, builtIn = clientId != null && clientId == builtInSpotifyClientId()))
    val ui: StateFlow<SpotifyUi> = _ui.asStateFlow()
    @Volatile var provider: ConnectProvider? = null; private set
    private var auth: SpotifyAuth? = null

    init { clientId?.takeIf { it.isNotBlank() }?.let(::configure) }

    @Synchronized fun configure(clientId: String) {
        provider?.close()
        val a = SpotifyAuth(clientId.trim(), FileTokenStore(tokenFile))
        auth = a
        provider = ConnectProvider(SpotifyWebApi({ a.validToken()?.accessToken ?: throw AuthException("not logged in to Spotify") }), ::pickDevice)
        _ui.value = _ui.value.copy(clientId = clientId.trim(), loggedIn = a.loggedIn(), message = null)
        if (a.loggedIn()) provider?.startPolling()
    }

    /** Prefer the Spotify app on this computer. */
    private fun pickDevice(ds: List<Device>): Device? {
        val host = runCatching { InetAddress.getLocalHost().hostName }.getOrNull()
        return ds.firstOrNull { it.type == "Computer" && host != null && it.name.equals(host, ignoreCase = true) }
            ?: ds.firstOrNull { it.type == "Computer" } ?: ds.firstOrNull()
    }

    /**
     * Opens the browser to Spotify's consent page and waits for the redirect on
     * [SpotifySetup.DESKTOP_REDIRECT] (a fixed port, so it matches the dashboard exactly).
     */
    fun login(openBrowser: (String) -> Unit = { runCatching { java.awt.Desktop.getDesktop().browse(URI(it)) } }) {
        val a = auth ?: return
        _ui.value = _ui.value.copy(busy = true, message = "Waiting for Spotify login in your browser… If Spotify shows \"Invalid redirect URI\", add ${com.fidelis.spotify.SpotifySetup.DESKTOP_REDIRECT} in your Spotify dashboard.")
        val server = runCatching { HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), com.fidelis.spotify.SpotifySetup.DESKTOP_PORT), 0) }.getOrElse {
            _ui.value = _ui.value.copy(busy = false, message = "Port ${com.fidelis.spotify.SpotifySetup.DESKTOP_PORT} is in use by another program, so Spotify can't return to Fidelis. Close that program and try again.")
            return
        }
        try {
            val pending = a.begin("http://127.0.0.1:${server.address.port}/callback")
            val result = CompletableFuture<Map<String, String>>()
            server.createContext("/callback") { ex ->
                val q = SpotifyAuth.parseQuery(ex.requestURI.rawQuery)
                val body = (if (q.containsKey("code")) "Fidelis is connected to Spotify. You can close this tab." else "Spotify login failed: ${q["error"] ?: "unknown"}").toByteArray()
                ex.responseHeaders.add("Content-Type", "text/plain; charset=utf-8")
                ex.sendResponseHeaders(200, body.size.toLong()); ex.responseBody.use { it.write(body) }
                result.complete(q)
            }
            server.start()
            openBrowser(pending.url)
            val q = result.get(5, TimeUnit.MINUTES)
            q["error"]?.let { err -> throw AuthException(com.fidelis.spotify.SpotifySetup.explain(err, com.fidelis.spotify.SpotifySetup.DESKTOP_REDIRECT) ?: err) }
            a.complete(pending, q)
            provider?.startPolling()
            _ui.value = _ui.value.copy(loggedIn = true, busy = false, message = null)
        } catch (e: Exception) {
            val why = e.message ?: e.javaClass.simpleName
            _ui.value = _ui.value.copy(busy = false, message = com.fidelis.spotify.SpotifySetup.explain(why, com.fidelis.spotify.SpotifySetup.DESKTOP_REDIRECT) ?: "Spotify login failed: $why")
        } finally {
            server.stop(0)
        }
    }

    fun logout() {
        auth?.logout()
        // A fresh provider: no stale "playing" state from the old session.
        _ui.value.clientId?.let(::configure)
        _ui.value = _ui.value.copy(loggedIn = false, results = emptyList())
    }

    fun search(q: String) {
        val p = provider ?: return
        _ui.value = _ui.value.copy(busy = true)
        val r = runCatching { p.search(q) }
        _ui.value = _ui.value.copy(busy = false, results = r.getOrDefault(emptyList()),
            message = r.exceptionOrNull()?.let { "Search failed: ${it.message}" })
    }

    override fun close() { provider?.close() }
}
