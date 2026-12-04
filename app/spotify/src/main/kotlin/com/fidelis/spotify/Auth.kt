package com.fidelis.spotify

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

/** Control and read playback only. No library, playlist or user-profile scopes. */
const val SPOTIFY_SCOPES = "user-read-playback-state user-modify-playback-state user-read-currently-playing"

@Serializable
internal data class TokenResponse(
    val access_token: String,
    val token_type: String = "Bearer",
    val expires_in: Long = 3600,
    val refresh_token: String? = null,
    val scope: String? = null,
)

/** The only Spotify data Fidelis persists (Terms IV.3): the OAuth token. */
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

interface TokenStore {
    fun load(): StoredToken?
    fun save(t: StoredToken)
    fun clear()
}

/** A JSON file readable by the owner only, replaced atomically. */
class FileTokenStore(private val file: File) : TokenStore {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    override fun load(): StoredToken? = if (file.isFile) runCatching { json.decodeFromString(StoredToken.serializer(), file.readText()) }.getOrNull() else null
    override fun save(t: StoredToken) {
        file.parentFile?.mkdirs()
        val tmp = File(file.parentFile, file.name + ".tmp")
        tmp.writeText(json.encodeToString(StoredToken.serializer(), t))
        runCatching { Files.setPosixFilePermissions(tmp.toPath(), PosixFilePermissions.fromString("rw-------")) }
            .onFailure { tmp.setReadable(false, false); tmp.setReadable(true, true); tmp.setWritable(false, false); tmp.setWritable(true, true) }
        Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
    }
    override fun clear() { file.delete() }
}

class MemoryTokenStore(private var t: StoredToken? = null) : TokenStore {
    override fun load() = t
    override fun save(t: StoredToken) { this.t = t }
    override fun clear() { t = null }
}

/** A login in progress: what the redirect must carry back. Persist it if the process may die meanwhile. */
data class PendingLogin(val verifier: String, val state: String, val redirectUri: String, val url: String)

/**
 * Authorization Code + PKCE: no client secret, so nothing secret ships with the app.
 * Loopback redirects must use an explicit IP (http://127.0.0.1:PORT/...), not "localhost".
 */
class SpotifyAuth(
    val clientId: String,
    private val store: TokenStore,
    private val http: HttpTransport = UrlConnectionTransport,
    private val accountsBase: String = "https://accounts.spotify.com",
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val json = Json { ignoreUnknownKeys = true }

    fun begin(redirectUri: String): PendingLogin {
        val pkce = Pkce()
        val state = Pkce.randomUrlSafe(16)
        val url = "$accountsBase/authorize?" + form(
            "client_id" to clientId, "response_type" to "code", "redirect_uri" to redirectUri,
            "code_challenge_method" to "S256", "code_challenge" to pkce.challenge, "state" to state, "scope" to SPOTIFY_SCOPES,
        )
        return PendingLogin(pkce.verifier, state, redirectUri, url)
    }

    /** Checks the redirect's `state`, then exchanges the code. */
    fun complete(pending: PendingLogin, query: Map<String, String>): StoredToken {
        if (query["state"] != pending.state) throw AuthException("state mismatch: possible CSRF, login rejected")
        query["error"]?.let { throw AuthException("authorization denied: $it") }
        val code = query["code"] ?: throw AuthException("no authorization code in redirect")
        return save(tokenRequest("grant_type" to "authorization_code", "code" to code, "redirect_uri" to pending.redirectUri,
            "client_id" to clientId, "code_verifier" to pending.verifier), previousRefresh = null)
    }

    @Synchronized
    fun refresh(t: StoredToken): StoredToken {
        val rt = t.refreshToken ?: throw AuthException("no refresh token: log in again")
        return save(tokenRequest("grant_type" to "refresh_token", "refresh_token" to rt, "client_id" to clientId), previousRefresh = rt)
    }

    /** A valid access token, refreshing if needed; null when not logged in. */
    @Synchronized
    fun validToken(): StoredToken? {
        val t = store.load() ?: return null
        return if (t.expired(clock() / 1000)) refresh(t) else t
    }

    fun loggedIn() = store.load() != null
    fun logout() = store.clear()

    private fun tokenRequest(vararg p: Pair<String, String>): TokenResponse {
        val r = http.send("POST", "$accountsBase/api/token", mapOf("Content-Type" to "application/x-www-form-urlencoded"), form(*p))
        // An error body carries no secrets (error + description).
        if (r.status != 200) {
            if (r.status == 400 && "invalid_grant" in r.body) store.clear()
            throw AuthException("token endpoint HTTP ${r.status}: ${r.body.take(200)}")
        }
        return json.decodeFromString(TokenResponse.serializer(), r.body)
    }

    private fun save(r: TokenResponse, previousRefresh: String?): StoredToken {
        // Spotify may or may not rotate the refresh token; keep the old one if none is returned.
        val t = StoredToken(r.access_token, r.refresh_token ?: previousRefresh, clock() / 1000 + r.expires_in, r.scope)
        store.save(t)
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
    }
}
