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
    val loggedIn: Boolean = false,
    val busy: Boolean = false,
    val results: List<SpotifyItem> = emptyList(),
    val message: String? = null,
)

/**
 * The desktop's Spotify surface: PKCE login through a loopback redirect, Connect control of the
 * Spotify desktop app, live search. Persists only the OAuth token and the Client ID setting.
 */
class DesktopSpotify(clientId: String?, private val tokenFile: File = File(userConfigDir(), "spotify-token.json")) : AutoCloseable {
    private val _ui = MutableStateFlow(SpotifyUi(clientId = clientId?.takeIf { it.isNotBlank() }))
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
     * Opens the browser to Spotify's consent page and waits for the redirect on 127.0.0.1.
     * Register `http://127.0.0.1/callback` in the Spotify dashboard (loopback: the port may vary).
     */
    fun login(openBrowser: (String) -> Unit = { runCatching { java.awt.Desktop.getDesktop().browse(URI(it)) } }) {
        val a = auth ?: return
        _ui.value = _ui.value.copy(busy = true, message = "Waiting for Spotify login in your browser…")
        val server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
        try {
            val pending = a.begin("http://127.0.0.1:${server.address.port}/callback")
            val result = CompletableFuture<Map<String, String>>()
            server.createContext("/callback") { ex ->
                val q = SpotifyAuth.parseQuery(ex.requestURI.rawQuery)
                val body = (if (q.containsKey("code")) "Fidelis is connected to Spotify. You can close this tab." else "Spotify login failed.").toByteArray()
                ex.responseHeaders.add("Content-Type", "text/plain; charset=utf-8")
                ex.sendResponseHeaders(200, body.size.toLong()); ex.responseBody.use { it.write(body) }
                result.complete(q)
            }
            server.start()
            openBrowser(pending.url)
            a.complete(pending, result.get(5, TimeUnit.MINUTES))
            provider?.startPolling()
            _ui.value = _ui.value.copy(loggedIn = true, busy = false, message = null)
        } catch (e: Exception) {
            _ui.value = _ui.value.copy(busy = false, message = "Spotify login failed: ${e.message ?: e.javaClass.simpleName}")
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
