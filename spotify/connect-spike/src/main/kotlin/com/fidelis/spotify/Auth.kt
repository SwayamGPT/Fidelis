package com.fidelis.spotify

import com.sun.net.httpserver.HttpServer
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.net.InetSocketAddress
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Duration
import java.util.Base64
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

const val SCOPES = "user-read-playback-state user-modify-playback-state user-read-currently-playing"

@Serializable
data class TokenResponse(
    val access_token: String,
    val token_type: String = "Bearer",
    val expires_in: Long = 3600,
    val refresh_token: String? = null,
    val scope: String? = null,
)

@Serializable
data class StoredToken(val accessToken: String, val refreshToken: String?, val expiresAtEpochSec: Long, val scope: String?) {
    fun expired(nowSec: Long = System.currentTimeMillis() / 1000) = nowSec >= expiresAtEpochSec - 60
    /** Never print tokens. */
    override fun toString() = "StoredToken(expiresAt=$expiresAtEpochSec, scope=$scope, refresh=${refreshToken != null})"
}

class AuthException(message: String) : RuntimeException(message)

/** RFC 7636 PKCE pair. */
class Pkce(val verifier: String = randomUrlSafe(64)) {
    val challenge: String = b64url(MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(Charsets.US_ASCII)))

    companion object {
        private val rng = SecureRandom()
        fun b64url(b: ByteArray): String = Base64.getUrlEncoder().withoutPadding().encodeToString(b)
        /** [n] random bytes, base64url; 64 bytes -> 86 chars (RFC 7636 allows 43..128). */
        fun randomUrlSafe(n: Int): String = b64url(ByteArray(n).also(rng::nextBytes))
    }
}

/**
 * Authorization Code + PKCE (no client secret, so nothing secret ships with the app).
 * Spotify requires loopback redirects to use an explicit IP (127.0.0.1), not "localhost".
 */
class SpotifyAuth(
    private val clientId: String,
    private val accountsBase: String = "https://accounts.spotify.com",
    private val tokenFile: File = File(System.getProperty("user.home"), ".fidelis/spotify-token.json"),
) {
    private val http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build()
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    fun authorizeUrl(redirectUri: String, pkce: Pkce, state: String): String =
        "$accountsBase/authorize?" + form(
            "client_id" to clientId, "response_type" to "code", "redirect_uri" to redirectUri,
            "code_challenge_method" to "S256", "code_challenge" to pkce.challenge, "state" to state, "scope" to SCOPES,
        )

    /**
     * Interactive login: starts the loopback listener, prints/opens the authorize URL, waits for
     * the redirect, checks `state`, exchanges the code.
     */
    fun login(port: Int = 8888, openBrowser: (String) -> Unit = ::defaultOpen, timeoutSec: Long = 300): StoredToken {
        val pkce = Pkce()
        val state = Pkce.randomUrlSafe(16)
        val redirect = "http://127.0.0.1:$port/callback"
        val result = CompletableFuture<Map<String, String>>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", port), 0)
        server.createContext("/callback") { ex ->
            val q = parseQuery(ex.requestURI.rawQuery)
            val body = if (q.containsKey("code")) "Fidelis is connected to Spotify. You can close this tab." else "Spotify login failed: ${q["error"] ?: "unknown"}"
            val bytes = body.toByteArray()
            ex.responseHeaders.add("Content-Type", "text/plain; charset=utf-8")
            ex.sendResponseHeaders(200, bytes.size.toLong()); ex.responseBody.use { it.write(bytes) }
            result.complete(q)
        }
        server.start()
        try {
            openBrowser(authorizeUrl(redirect, pkce, state))
            val q = result.get(timeoutSec, TimeUnit.SECONDS)
            return completeLogin(q, state, redirect, pkce)
        } finally {
            server.stop(0)
        }
    }

    /** Validates the redirect parameters and exchanges the code. Split out for tests. */
    fun completeLogin(query: Map<String, String>, expectedState: String, redirectUri: String, pkce: Pkce): StoredToken {
        if (query["state"] != expectedState) throw AuthException("state mismatch: possible CSRF, login rejected")
        query["error"]?.let { throw AuthException("authorization denied: $it") }
        val code = query["code"] ?: throw AuthException("no authorization code in redirect")
        return save(tokenRequest("grant_type" to "authorization_code", "code" to code, "redirect_uri" to redirectUri,
            "client_id" to clientId, "code_verifier" to pkce.verifier), previousRefresh = null)
    }

    fun refresh(t: StoredToken): StoredToken {
        val rt = t.refreshToken ?: throw AuthException("no refresh token; run login again")
        return save(tokenRequest("grant_type" to "refresh_token", "refresh_token" to rt, "client_id" to clientId), previousRefresh = rt)
    }

    /** A valid access token, refreshing if needed; null when the user has never logged in. */
    fun validToken(): StoredToken? {
        val t = load() ?: return null
        return if (t.expired()) refresh(t) else t
    }

    fun load(): StoredToken? = if (tokenFile.isFile) runCatching { json.decodeFromString<StoredToken>(tokenFile.readText()) }.getOrNull() else null

    private fun tokenRequest(vararg p: Pair<String, String>): TokenResponse {
        val req = HttpRequest.newBuilder(URI.create("$accountsBase/api/token")).timeout(Duration.ofSeconds(20))
            .header("Content-Type", "application/x-www-form-urlencoded")
            .POST(HttpRequest.BodyPublishers.ofString(form(*p))).build()
        val resp = http.send(req, HttpResponse.BodyHandlers.ofString())
        // The body of an error response carries no secrets (error + description).
        if (resp.statusCode() != 200) throw AuthException("token endpoint HTTP ${resp.statusCode()}: ${resp.body().take(200)}")
        return json.decodeFromString(resp.body())
    }

    private fun save(r: TokenResponse, previousRefresh: String?): StoredToken {
        // Spotify may or may not rotate the refresh token; keep the old one if none is returned.
        val t = StoredToken(r.access_token, r.refresh_token ?: previousRefresh, System.currentTimeMillis() / 1000 + r.expires_in, r.scope)
        tokenFile.parentFile?.mkdirs()
        val tmp = File(tokenFile.parentFile, tokenFile.name + ".tmp")
        tmp.writeText(json.encodeToString(t))
        runCatching { Files.setPosixFilePermissions(tmp.toPath(), PosixFilePermissions.fromString("rw-------")) }
            .onFailure { tmp.setReadable(false, false); tmp.setReadable(true, true); tmp.setWritable(false, false); tmp.setWritable(true, true) }
        Files.move(tmp.toPath(), tokenFile.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING, java.nio.file.StandardCopyOption.ATOMIC_MOVE)
        return t
    }

    companion object {
        fun form(vararg p: Pair<String, String>) =
            p.joinToString("&") { (k, v) -> URLEncoder.encode(k, Charsets.UTF_8) + "=" + URLEncoder.encode(v, Charsets.UTF_8) }

        fun parseQuery(raw: String?): Map<String, String> =
            raw.orEmpty().split('&').filter { it.isNotEmpty() }.associate {
                val i = it.indexOf('=')
                if (i < 0) URLDecoder.decode(it, Charsets.UTF_8) to ""
                else URLDecoder.decode(it.substring(0, i), Charsets.UTF_8) to URLDecoder.decode(it.substring(i + 1), Charsets.UTF_8)
            }

        fun defaultOpen(url: String) {
            println("Open this URL to log in to Spotify:\n  $url")
            runCatching {
                if (java.awt.Desktop.isDesktopSupported()) java.awt.Desktop.getDesktop().browse(URI(url))
            }
        }
    }
}
