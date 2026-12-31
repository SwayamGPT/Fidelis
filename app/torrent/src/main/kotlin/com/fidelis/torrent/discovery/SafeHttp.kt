package com.fidelis.torrent.discovery

import okhttp3.Dns
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.net.InetAddress
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit

/**
 * HTTP for untrusted indexers.
 * - Every lookup is validated address by address ([AddressPolicy]) and OkHttp connects only to the
 *   addresses this [Dns] returned (pinned): a second lookup cannot change the destination (DNS
 *   rebinding), because it is validated again.
 * - Private and loopback addresses are allowed only for the host the user configured as local.
 * - Redirects are followed by hand: at most 5, http(s) only, the new URL validated each time, and the
 *   API key and auth headers are never sent to a different origin.
 * - Strict TLS (the platform trust store); bodies capped.
 */
class SafeHttp(
    private val configuredHost: String,
    private val configuredLocal: Boolean,
    private val resolver: (String) -> List<InetAddress> = { InetAddress.getAllByName(it).toList() },
    timeoutSeconds: Long = 20,
    private val userAgent: String = "Fidelis",
) {
    class Refused(message: String) : IOException(message)

    /**
     * The server redirected to a `magnet:` link (Prowlarr does this for indexers that only have magnets). Not followed:
     * the caller decides; the URI is checked by [com.fidelis.torrent.discovery.Magnet.parse] before use.
     */
    class MagnetRedirect(val uri: String) : IOException("redirected to a magnet link")

    val dns = object : Dns {
        override fun lookup(hostname: String): List<InetAddress> {
            val all = resolver(hostname)
            if (all.isEmpty()) throw UnknownHostException(hostname)
            val local = configuredLocal && hostname.equals(configuredHost, ignoreCase = true)
            // Every address must pass: one disallowed answer refuses the host.
            val bad = all.firstOrNull { !AddressPolicy.allowed(it, local) }
            if (bad != null) throw UnknownHostException("$hostname resolves to a disallowed address (${AddressPolicy.classify(bad)})")
            return all
        }
    }

    private val client = OkHttpClient.Builder()
        .dns(dns)
        // Direct connections only: through a proxy, the pinned lookup would apply to the proxy, not the indexer.
        .proxy(java.net.Proxy.NO_PROXY)
        .followRedirects(false).followSslRedirects(false)
        .connectTimeout(timeoutSeconds, TimeUnit.SECONDS).readTimeout(timeoutSeconds, TimeUnit.SECONDS).callTimeout(timeoutSeconds * 3, TimeUnit.SECONDS)
        .build()

    data class Response(val code: Int, val finalUrl: HttpUrl, val body: ByteArray, val contentType: String?)

    /** GET with manual redirects; [secretParams] and [headers] go only to the original origin. */
    fun get(url: HttpUrl, maxBytes: Int, secretParams: Set<String> = setOf("apikey"), headers: Map<String, String> = emptyMap()): Response {
        var u = url
        val origin = origin(url)
        repeat(6) { hop ->
            if (u.scheme != "http" && u.scheme != "https") throw Refused("redirect to a non-HTTP scheme")
            // OkHttp does not consult Dns for IP literals: check them here.
            literal(u.host)?.let { ip ->
                val local = configuredLocal && u.host.equals(configuredHost, ignoreCase = true)
                if (!AddressPolicy.allowed(ip, local)) throw Refused("${u.host} is a disallowed address (${AddressPolicy.classify(ip)})")
            }
            val sameOrigin = origin(u) == origin
            val target = if (sameOrigin) u else u.newBuilder().apply { secretParams.forEach { removeAllQueryParameters(it) } }.build()
            val rb = Request.Builder().url(target).header("User-Agent", userAgent)
            if (sameOrigin) headers.forEach { (k, v) -> rb.header(k, v) }
            client.newCall(rb.build()).execute().use { r ->
                if (r.isRedirect) {
                    if (hop == 5) throw Refused("more than 5 redirects")
                    val loc = r.header("Location") ?: throw Refused("redirect without a location")
                    if (loc.trim().startsWith("magnet:?", ignoreCase = true)) throw MagnetRedirect(loc.trim())
                    u = target.resolve(loc) ?: loc.toHttpUrlOrNull() ?: throw Refused("redirect to a non-HTTP scheme")
                    return@repeat
                }
                val body = r.body ?: return Response(r.code, target, ByteArray(0), null)
                val len = body.contentLength()
                if (len > maxBytes) throw Refused("response larger than $maxBytes bytes")
                val src = body.byteStream()
                val out = java.io.ByteArrayOutputStream()
                val buf = ByteArray(16 * 1024)
                while (true) {
                    val n = src.read(buf); if (n < 0) break
                    if (out.size() + n > maxBytes) throw Refused("response larger than $maxBytes bytes")
                    out.write(buf, 0, n)
                }
                return Response(r.code, target, out.toByteArray(), r.header("Content-Type"))
            }
        }
        throw Refused("more than 5 redirects")
    }

    /** A response whose body the caller reads progressively (and must close). */
    class Streamed(val code: Int, val finalUrl: HttpUrl, val headers: Map<String, String>, val body: java.io.InputStream, private val r: okhttp3.Response) : java.io.Closeable {
        fun header(name: String): String? = headers[name.lowercase()]
        override fun close() { runCatching { r.close() } }
    }

    /** GET with the same policy as [get] (pinned DNS, manual redirects, no proxy), body left open. */
    fun open(url: HttpUrl, headers: Map<String, String> = emptyMap()): Streamed {
        var u = url
        val origin = origin(url)
        repeat(6) { hop ->
            if (u.scheme != "http" && u.scheme != "https") throw Refused("redirect to a non-HTTP scheme")
            literal(u.host)?.let { ip ->
                val local = configuredLocal && u.host.equals(configuredHost, ignoreCase = true)
                if (!AddressPolicy.allowed(ip, local)) throw Refused("${u.host} is a disallowed address (${AddressPolicy.classify(ip)})")
            }
            val rb = Request.Builder().url(u).header("User-Agent", userAgent)
            // Range and encoding headers go to every hop: a redirect keeps the request the same.
            headers.forEach { (k, v) -> rb.header(k, v) }
            val r = client.newCall(rb.build()).execute()
            if (r.isRedirect) {
                r.close()
                if (hop == 5) throw Refused("more than 5 redirects")
                val loc = r.header("Location") ?: throw Refused("redirect without a location")
                u = u.resolve(loc) ?: loc.toHttpUrlOrNull() ?: throw Refused("redirect to a non-HTTP scheme")
                return@repeat
            }
            val body = r.body ?: run { r.close(); throw java.io.IOException("no body") }
            val hs = r.headers.names().associate { it.lowercase() to (r.header(it) ?: "") }
            return Streamed(r.code, u, hs, body.byteStream(), r)
        }
        throw Refused("more than 5 redirects")
    }

    private fun literal(host: String): InetAddress? {
        val h = host.removePrefix("[").removeSuffix("]")
        val looksIp = h.contains(':') || IPV4.matches(h)
        return if (looksIp) runCatching { InetAddress.getByName(h) }.getOrNull() else null
    }

    private fun origin(u: HttpUrl) = "${u.scheme}://${u.host.lowercase()}:${u.port}"

    companion object {
        private val IPV4 = Regex("[0-9]{1,3}(\\.[0-9]{1,3}){3}")

        /** API keys never appear in logs, errors or reports. */
        fun redact(s: String): String = s.replace(Regex("(?i)(apikey|api_key|passkey|token)=[^&\\s\"]*"), "$1=REDACTED")
    }
}
