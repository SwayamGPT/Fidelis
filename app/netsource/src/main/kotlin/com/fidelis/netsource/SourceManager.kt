package com.fidelis.netsource

import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import java.io.File
import java.net.InetSocketAddress
import java.security.cert.X509Certificate
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509TrustManager

/** Where the platform keeps passwords (Android Keystore, Windows DPAPI). */
interface SecretVault {
    fun get(id: String): String?
    fun put(id: String, value: String?)
}

/**
 * Saved network sources and their open connections. Configs are plain JSON (no secrets);
 * passwords go to the [SecretVault]. Shared by the Android and Windows apps.
 */
class SourceManager(
    private val load: () -> String?,
    private val store: (String) -> Unit,
    private val vault: SecretVault,
    private val cacheDir: File?,
) {
    private val json = Json { ignoreUnknownKeys = true }
    private val open = ConcurrentHashMap<String, RemoteLibrary>()

    fun sources(): List<SourceConfig> = load()?.let { runCatching { json.decodeFromString(ListSerializer(SourceConfig.serializer()), it) }.getOrNull() } ?: emptyList()

    fun add(kind: String, name: String, url: String, user: String?, password: String?, share: String? = null, domain: String? = null, certificateSha256: String? = null): SourceConfig {
        val c = SourceConfig(UUID.randomUUID().toString(), kind, name.ifBlank { url }, url.trim(), user?.ifBlank { null }, share?.ifBlank { null }, domain?.ifBlank { null }, certificateSha256?.ifBlank { null })
        vault.put("netsource:${c.id}", password)
        store(json.encodeToString(ListSerializer(SourceConfig.serializer()), sources() + c))
        return c
    }

    fun remove(id: String) {
        open.remove(id)?.close()
        vault.put("netsource:$id", null)
        store(json.encodeToString(ListSerializer(SourceConfig.serializer()), sources().filter { it.id != id }))
    }

    fun library(id: String): RemoteLibrary = open.getOrPut(id) {
        val c = sources().first { it.id == id }
        c.open(vault.get("netsource:$id"), cacheDir)
    }

    /** Checks a new source before saving: lists its root. */
    fun test(kind: String, url: String, user: String?, password: String?, share: String?, domain: String?, pin: String?): Result<Int> = runCatching {
        SourceConfig("test", kind, "test", url, user, share, domain, pin).open(password, null).use { it.list("").size }
    }

    companion object {
        /**
         * The server's certificate fingerprint, for the user to confirm before it is pinned
         * (trust on first use). Read with a trust-all handshake that sends nothing else.
         */
        fun certificateFingerprint(url: String): String? = runCatching {
            val u = java.net.URI(url)
            if (u.scheme != "https") return null
            var leaf: X509Certificate? = null
            val tm = object : X509TrustManager {
                override fun checkClientTrusted(c: Array<out X509Certificate>?, a: String?) {}
                override fun checkServerTrusted(c: Array<out X509Certificate>?, a: String?) { leaf = c?.firstOrNull() }
                override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
            }
            val ctx = SSLContext.getInstance("TLS").apply { init(null, arrayOf(tm), null) }
            (ctx.socketFactory.createSocket() as SSLSocket).use { s ->
                s.connect(InetSocketAddress(u.host, if (u.port > 0) u.port else 443), 5000)
                s.startHandshake()
            }
            leaf?.let { sha256Fingerprint(it.encoded) }
        }.getOrNull()
    }
}
