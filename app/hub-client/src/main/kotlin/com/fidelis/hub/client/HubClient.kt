package com.fidelis.hub.client

import com.fidelis.hub.api.ApiError
import com.fidelis.hub.api.ChangesDto
import com.fidelis.hub.api.DownloadDto
import com.fidelis.hub.api.DownloadRequest
import com.fidelis.hub.api.SelectCandidate
import com.fidelis.hub.api.Health
import com.fidelis.hub.api.HubJson
import com.fidelis.hub.api.LibraryDto
import com.fidelis.hub.api.PairRequest
import com.fidelis.hub.api.PairResponse
import com.fidelis.hub.api.PairingLink
import com.fidelis.hub.api.SnapshotDto
import kotlinx.serialization.KSerializer
import java.io.IOException
import java.io.InputStream
import java.net.URL
import java.security.MessageDigest
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.X509TrustManager

fun sha256Fingerprint(der: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(der).joinToString(":") { "%02X".format(it) }

/**
 * Trusts exactly one certificate: the hub's self-signed one, pinned at pairing. The pin is the
 * hub's identity, so the host name (a LAN or Tailscale address) is not checked against it.
 */
class PinnedTrust(val certificateSha256: String) : X509TrustManager {
    override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = throw CertificateException("client side only")
    override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
        val leaf = chain?.firstOrNull() ?: throw CertificateException("no certificate")
        val fp = sha256Fingerprint(leaf.encoded)
        if (!fp.equals(certificateSha256, ignoreCase = true)) throw CertificateException("hub certificate changed: $fp is not the paired certificate")
    }
    override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()

    val socketFactory: SSLSocketFactory by lazy { SSLContext.getInstance("TLS").apply { init(null, arrayOf(this@PinnedTrust), null) }.socketFactory }
}

class HubHttpException(val status: Int, message: String) : IOException(message)

/** What a paired phone keeps: no secrets beyond the device token. */
@kotlinx.serialization.Serializable
data class HubPairing(val hubName: String, val deviceId: String, val token: String, val certificateSha256: String, val addresses: List<String>, val scopes: List<String>) {
    override fun toString() = "HubPairing($hubName, device=$deviceId, addresses=$addresses)" // never the token
}

/**
 * HTTPS client of one hub. Tries each address (LAN first, then e.g. Tailscale) and remembers the
 * one that answered. Every connection pins the paired certificate.
 */
class HubClient(private val pairing: HubPairing, private val connectTimeoutMs: Int = 4000, private val readTimeoutMs: Int = 20_000) {
    private val trust = PinnedTrust(pairing.certificateSha256)
    @Volatile private var preferred = 0

    val addresses get() = pairing.addresses

    internal fun open(path: String, method: String = "GET", headers: Map<String, String> = emptyMap(), body: ByteArray? = null): HttpsURLConnection {
        var last: Exception? = null
        val order = pairing.addresses.indices.sortedBy { if (it == preferred) -1 else it }
        for (i in order) {
            try {
                val c = connect(pairing.addresses[i], path, method, headers + ("Authorization" to "Bearer ${pairing.token}"), body)
                preferred = i
                return c
            } catch (e: javax.net.ssl.SSLException) {
                throw e // a certificate mismatch is not a reason to try another address
            } catch (e: IOException) { last = e }
        }
        throw last ?: IOException("no hub address")
    }

    private fun connect(address: String, path: String, method: String, headers: Map<String, String>, body: ByteArray?): HttpsURLConnection =
        connect(trust, address, path, method, headers, body, connectTimeoutMs, readTimeoutMs)

    private fun <T> get(path: String, s: KSerializer<T>): T {
        val c = open(path)
        try {
            val code = c.responseCode
            if (code !in 200..299) throw HubHttpException(code, "GET $path -> HTTP $code")
            return HubJson.decodeFromString(s, c.inputStream.use { it.readBytes().toString(Charsets.UTF_8) })
        } finally { c.disconnect() }
    }

    private fun <B, T> send(path: String, method: String, body: B?, bs: KSerializer<B>?, s: KSerializer<T>?): T? {
        val bytes = if (body != null && bs != null) HubJson.encodeToString(bs, body).toByteArray() else null
        val c = open(path, method, body = bytes)
        try {
            val code = c.responseCode
            if (code !in 200..299) {
                val detail = runCatching { c.errorStream?.use { it.readBytes().toString(Charsets.UTF_8) }?.let { HubJson.decodeFromString(ApiError.serializer(), it) } }.getOrNull()
                throw HubHttpException(code, "$method $path -> HTTP $code" + (detail?.let { ": ${it.detail ?: it.error}" } ?: ""))
            }
            return if (s == null || code == 204) null else HubJson.decodeFromString(s, c.inputStream.use { it.readBytes().toString(Charsets.UTF_8) })
        } finally { c.disconnect() }
    }

    // ---- acquisition (user-initiated; the hub runs it) -------------------------------------------
    fun downloads(): List<DownloadDto> = get("/downloads", kotlinx.serialization.builtins.ListSerializer(DownloadDto.serializer()))
    fun requestDownload(req: DownloadRequest): DownloadDto = send("/downloads", "POST", req, DownloadRequest.serializer(), DownloadDto.serializer())!!
    fun selectCandidate(downloadId: String, candidateId: String): DownloadDto =
        send("/downloads/${enc(downloadId)}/select", "POST", SelectCandidate(candidateId), SelectCandidate.serializer(), DownloadDto.serializer())!!
    fun cancelDownload(downloadId: String) { send<Unit, Unit>("/downloads/${enc(downloadId)}", "DELETE", null, null, null) }
    private fun enc(s: String) = java.net.URLEncoder.encode(s, Charsets.UTF_8).replace("+", "%20")

    fun health(): Health = get("/health", Health.serializer())
    fun library(): LibraryDto = get("/library", LibraryDto.serializer())
    fun snapshot(): SnapshotDto = get("/sync/snapshot", SnapshotDto.serializer())

    sealed interface Changes { data class Page(val dto: ChangesDto) : Changes; data object Expired : Changes }

    fun changes(cursor: Long, limit: Int = 1000): Changes = try {
        Changes.Page(get("/sync/changes?cursor=$cursor&limit=$limit", ChangesDto.serializer()))
    } catch (e: HubHttpException) {
        if (e.status == 410) Changes.Expired else throw e
    }

    /** Bytes [from, from+length) of an audio file (HTTP Range). The caller closes the stream. */
    fun audio(fileId: Long, from: Long, length: Long? = null): InputStream {
        val range = "bytes=$from-" + (length?.let { from + it - 1 } ?: "")
        val c = open("/audio/$fileId", headers = mapOf("Range" to range))
        val code = c.responseCode
        if (code == 200 && from > 0) { c.disconnect(); throw HubHttpException(code, "hub ignored the Range request") }
        if (code != 206 && code != 200) { c.disconnect(); throw HubHttpException(code, "GET /audio/$fileId -> HTTP $code") }
        return object : java.io.FilterInputStream(c.inputStream) { override fun close() { super.close(); c.disconnect() } }
    }

    companion object {
        internal fun connect(trust: PinnedTrust, address: String, path: String, method: String, headers: Map<String, String>, body: ByteArray?,
                             connectTimeoutMs: Int = 4000, readTimeoutMs: Int = 20_000): HttpsURLConnection {
            val c = URL("https://$address$path").openConnection() as HttpsURLConnection
            c.sslSocketFactory = trust.socketFactory
            c.hostnameVerifier = javax.net.ssl.HostnameVerifier { _, _ -> true } // identity = pinned certificate
            c.connectTimeout = connectTimeoutMs; c.readTimeout = readTimeoutMs
            c.requestMethod = method
            headers.forEach { (k, v) -> c.setRequestProperty(k, v) }
            if (body != null) {
                c.doOutput = true
                c.setRequestProperty("Content-Type", "application/json")
                c.setFixedLengthStreamingMode(body.size)
                c.outputStream.use { it.write(body) }
            }
            c.responseCode // connect now so address fallback sees network errors here
            return c
        }

        /** Pairs with a hub from a `fidelis-pair:` link: the link's certificate is pinned from the first byte. */
        fun pair(link: PairingLink, deviceName: String): HubPairing {
            val trust = PinnedTrust(link.certificateSha256)
            val body = HubJson.encodeToString(PairRequest.serializer(), PairRequest(link.code, deviceName)).toByteArray()
            var last: Exception? = null
            for (a in link.addresses) {
                val c = try { connect(trust, a, "/pair", "POST", emptyMap(), body) } catch (e: javax.net.ssl.SSLException) { throw e } catch (e: IOException) { last = e; continue }
                try {
                    val code = c.responseCode
                    if (code != 200) throw HubHttpException(code, when (code) { 401 -> "pairing code invalid or expired"; 429 -> "too many attempts: wait and try again"; else -> "pairing failed: HTTP $code" })
                    val r = HubJson.decodeFromString(PairResponse.serializer(), c.inputStream.use { it.readBytes().toString(Charsets.UTF_8) })
                    return HubPairing(r.hubName, r.deviceId, r.token, link.certificateSha256, listOf(a) + (link.addresses - a), r.scopes)
                } finally { c.disconnect() }
            }
            throw last ?: IOException("hub not reachable")
        }
    }
}
