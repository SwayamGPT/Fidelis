package com.fidelis.spotify

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.net.InetSocketAddress
import java.security.MessageDigest
import java.util.Base64

/**
 * In-process stand-in for accounts.spotify.com (token endpoint with real PKCE verification) and
 * the Web API player endpoints. Playback progress follows wall-clock time while playing.
 */
class FakeSpotify(
    var devices: List<Device> = listOf(Device("desk-1", false, false, "MY-PC", "Computer"), Device("phone-1", false, false, "Pixel", "Smartphone")),
    /** Respond 429 to this many player requests first. */
    var rateLimitFirst: Int = 0,
    var premium: Boolean = true,
    /** If true, pause is accepted but ignored (a stuck device). */
    var ignorePause: Boolean = false,
) : AutoCloseable {
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    val url get() = "http://127.0.0.1:${server.address.port}"

    // OAuth
    val issuedCodes = mutableMapOf<String, String>() // code -> code_challenge
    var accessToken = "at-1"; private set
    var refreshToken = "rt-1"; private set
    var tokenCalls = 0; private set

    // Player
    private var activeDevice: String? = null
    private var uri: String? = null
    private var playing = false
    private var progressAt = 0L
    private var since = System.currentTimeMillis()
    private fun progress() = if (playing) progressAt + (System.currentTimeMillis() - since) else progressAt

    init {
        server.createContext("/") { ex -> synchronized(this) { handle(ex) } }
        server.start()
    }

    /** What the authorize page would hand back after the user approves. */
    fun approve(codeChallenge: String): String = "code-${issuedCodes.size + 1}".also { issuedCodes[it] = codeChallenge }

    private fun reply(ex: HttpExchange, code: Int, body: String = "", headers: Map<String, String> = emptyMap()) {
        headers.forEach { (k, v) -> ex.responseHeaders.add(k, v) }
        val b = body.toByteArray()
        if (b.isNotEmpty()) ex.responseHeaders.add("Content-Type", "application/json")
        ex.sendResponseHeaders(code, if (b.isEmpty()) -1 else b.size.toLong())
        if (b.isNotEmpty()) ex.responseBody.use { it.write(b) }
        ex.close()
    }

    private fun handle(ex: HttpExchange) {
        val path = ex.requestURI.path
        val body = ex.requestBody.readBytes().decodeToString()
        if (path == "/api/token") return token(ex, SpotifyAuth.parseQuery(body))
        if (ex.requestHeaders.getFirst("Authorization") != "Bearer $accessToken") return reply(ex, 401, """{"error":{"status":401,"message":"The access token expired"}}""")
        if (rateLimitFirst > 0) { rateLimitFirst--; return reply(ex, 429, "", mapOf("Retry-After" to "0")) }
        val q = SpotifyAuth.parseQuery(ex.requestURI.rawQuery)
        val m = ex.requestMethod
        if (m == "PUT" && !premium) return reply(ex, 403, """{"error":{"status":403,"message":"Player command failed: Premium required","reason":"PREMIUM_REQUIRED"}}""")
        when {
            m == "GET" && path == "/v1/me/player/devices" ->
                reply(ex, 200, """{"devices":[${devices.joinToString(",") { d -> """{"id":"${d.id}","is_active":${d.id == activeDevice},"is_restricted":${d.is_restricted},"name":"${d.name}","type":"${d.type}","volume_percent":50}""" }}]}""")
            m == "GET" && path == "/v1/me/player" -> {
                val dev = devices.firstOrNull { it.id == activeDevice } ?: return reply(ex, 204)
                reply(ex, 200, """{"device":{"id":"${dev.id}","name":"${dev.name}","type":"${dev.type}","is_active":true},"is_playing":$playing,"progress_ms":${progress()},""" +
                    """"item":${uri?.let { """{"uri":"$it","name":"Test Track","duration_ms":240000,"artists":[{"name":"Test Artist"}]}""" } ?: "null"}}""")
            }
            m == "PUT" && path == "/v1/me/player" -> {
                val o = Json.parseToJsonElement(body).jsonObject
                val id = o["device_ids"]!!.jsonArray.single().jsonPrimitive.content
                if (devices.none { it.id == id }) return reply(ex, 404, """{"error":{"status":404,"message":"Device not found"}}""")
                activeDevice = id
                if (o["play"]?.jsonPrimitive?.content == "true") setPlaying(true)
                reply(ex, 204)
            }
            m == "PUT" && path == "/v1/me/player/play" -> {
                q["device_id"]?.let { activeDevice = it }
                if (activeDevice == null) return reply(ex, 404, """{"error":{"status":404,"message":"No active device found"}}""")
                val uris = runCatching { Json.parseToJsonElement(body).jsonObject["uris"]?.jsonArray?.map { it.jsonPrimitive.content } }.getOrNull()
                if (uris != null) { uri = uris.first(); progressAt = 0; since = System.currentTimeMillis() }
                setPlaying(true); reply(ex, 204)
            }
            m == "PUT" && path == "/v1/me/player/pause" -> { if (!ignorePause) setPlaying(false); reply(ex, 204) }
            m == "PUT" && path == "/v1/me/player/seek" -> {
                progressAt = q["position_ms"]!!.toLong(); since = System.currentTimeMillis(); reply(ex, 204)
            }
            else -> reply(ex, 404, """{"error":{"status":404,"message":"no route"}}""")
        }
    }

    private fun setPlaying(p: Boolean) {
        progressAt = progress(); since = System.currentTimeMillis(); playing = p
    }

    private fun token(ex: HttpExchange, f: Map<String, String>) {
        tokenCalls++
        when (f["grant_type"]) {
            "authorization_code" -> {
                val challenge = issuedCodes.remove(f["code"]) ?: return reply(ex, 400, """{"error":"invalid_grant"}""")
                val got = Base64.getUrlEncoder().withoutPadding().encodeToString(
                    MessageDigest.getInstance("SHA-256").digest(f["code_verifier"].orEmpty().toByteArray()))
                if (got != challenge) return reply(ex, 400, """{"error":"invalid_grant","error_description":"code_verifier mismatch"}""")
            }
            "refresh_token" -> if (f["refresh_token"] != refreshToken) return reply(ex, 400, """{"error":"invalid_grant"}""")
            else -> return reply(ex, 400, """{"error":"unsupported_grant_type"}""")
        }
        accessToken = "at-${tokenCalls + 1}"
        val rotate = f["grant_type"] == "authorization_code"
        if (rotate) refreshToken = "rt-${tokenCalls + 1}"
        reply(ex, 200, """{"access_token":"$accessToken","token_type":"Bearer","expires_in":3600,""" +
            (if (rotate) """"refresh_token":"$refreshToken",""" else "") + """"scope":"$SCOPES"}""")
    }

    override fun close() = server.stop(0)
}
