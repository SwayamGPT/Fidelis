package com.fidelis.netsource

import java.io.IOException
import java.security.MessageDigest
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.X509TrustManager

fun sha256Fingerprint(der: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(der).joinToString(":") { "%02X".format(it) }

/**
 * Certificate pinning for self-hosted servers: trusts exactly the certificate whose SHA-256
 * fingerprint the user accepted (trust on first use, shown for confirmation). A changed
 * certificate is refused.
 */
class CertificatePin(val sha256: String) : X509TrustManager {
    override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = throw CertificateException("client side only")
    override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
        val leaf = chain?.firstOrNull() ?: throw CertificateException("no certificate")
        val fp = sha256Fingerprint(leaf.encoded)
        if (!fp.equals(sha256, ignoreCase = true)) throw CertificateException("server certificate changed: $fp is not the pinned certificate")
    }
    override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
    val socketFactory: SSLSocketFactory by lazy { SSLContext.getInstance("TLS").apply { init(null, arrayOf(this@CertificatePin), null) }.socketFactory }
}

class HttpStatusException(val status: Int, message: String) : IOException(message)

/** A small HTTP client (OkHttp): Basic auth, an optional certificate pin, timeouts, any method. */
class HttpTransport(
    private val credentials: () -> Credentials? = { null },
    private val pin: CertificatePin? = null,
    connectTimeoutMs: Long = 8000,
    readTimeoutMs: Long = 20_000,
) {
    private val client: okhttp3.OkHttpClient = okhttp3.OkHttpClient.Builder()
        .connectTimeout(connectTimeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS)
        .readTimeout(readTimeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS)
        .retryOnConnectionFailure(false)
        .apply { if (pin != null) { sslSocketFactory(pin.socketFactory, pin); hostnameVerifier { _, _ -> true } } }
        .build()

    class Response(val code: Int, val headers: Map<String, String>, val body: ByteArray)

    fun request(url: String, method: String = "GET", headers: Map<String, String> = emptyMap(), body: ByteArray? = null, contentType: String = "application/xml"): Response {
        val b = okhttp3.Request.Builder().url(url).header("User-Agent", "Fidelis")
        credentials()?.let { b.header("Authorization", okhttp3.Credentials.basic(it.user, it.password)) }
        headers.forEach { (k, v) -> b.header(k, v) }
        b.method(method, body?.let { okhttp3.RequestBody.Companion.run { it.toRequestBody(contentType.toMediaTypeOrNullCompat()) } })
        client.newCall(b.build()).execute().use { r ->
            val bytes = r.body?.bytes() ?: ByteArray(0)
            return Response(r.code, r.headers.toMultimap().mapValues { it.value.firstOrNull().orEmpty() }.mapKeys { it.key.lowercase() }, bytes)
        }
    }

    /** Reads [len] bytes at [from] (HTTP Range). Returns the bytes and the total length from Content-Range. */
    fun range(url: String, from: Long, len: Int): Pair<ByteArray, Long?> {
        val req = okhttp3.Request.Builder().url(url).header("User-Agent", "Fidelis").header("Range", "bytes=$from-${from + len - 1}")
        credentials()?.let { req.header("Authorization", okhttp3.Credentials.basic(it.user, it.password)) }
        client.newCall(req.build()).execute().use { r ->
            val code = r.code
            if (code == 401 || code == 403) throw AuthException("$url: HTTP $code")
            if (code != 206 && code != 200) throw HttpStatusException(code, "$url: HTTP $code")
            val total = r.header("Content-Range")?.substringAfter('/')?.toLongOrNull() ?: if (code == 200) r.body?.contentLength()?.takeIf { it >= 0 } else null
            val out = ByteArray(len)
            var n = 0
            r.body!!.byteStream().use { ins ->
                if (code == 200 && from > 0) ins.skipNBytes(from) // the server ignored Range
                while (n < len) { val k = ins.read(out, n, len - n); if (k < 0) break; n += k }
            }
            return out.copyOf(n) to total
        }
    }
}

private fun String.toMediaTypeOrNullCompat(): okhttp3.MediaType? = okhttp3.MediaType.Companion.run { this@toMediaTypeOrNullCompat.toMediaTypeOrNull() }
