package com.fidelis.hub

import io.ktor.network.tls.certificates.buildKeyStore
import io.ktor.network.tls.certificates.saveToFile
import java.io.File
import java.net.InetAddress
import java.net.NetworkInterface
import java.security.KeyStore
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

/**
 * The hub's TLS identity: a self-signed certificate created on first start. Devices pin its
 * SHA-256 fingerprint at pairing time (shown with the pairing code), so no CA is involved and a
 * different certificate on the LAN is refused.
 */
class HubTls(val keyStore: KeyStore, val alias: String, val password: CharArray) {
    val certificateSha256: String
        get() = MessageDigest.getInstance("SHA-256").digest(keyStore.getCertificate(alias).encoded).joinToString(":") { "%02X".format(it) }

    companion object {
        const val ALIAS = "fidelis-hub"

        fun loadOrCreate(dataDir: File): HubTls {
            val ks = File(dataDir, "hub-tls.p12")
            val pw = File(dataDir, "hub-tls.secret")
            if (ks.isFile && pw.isFile) {
                val password = pw.readText().trim().toCharArray()
                val store = KeyStore.getInstance("PKCS12").apply { ks.inputStream().use { load(it, password) } }
                return HubTls(store, ALIAS, password)
            }
            val password = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(24).also(SecureRandom()::nextBytes))
            pw.writeText(password)
            restrictToOwner(pw)
            val store = buildKeyStore {
                certificate(ALIAS) {
                    this.password = password
                    domains = listOf("localhost", runCatching { InetAddress.getLocalHost().hostName }.getOrDefault("fidelis-hub"))
                    daysValid = 3650
                }
            }
            store.saveToFile(ks, password)
            restrictToOwner(ks)
            return HubTls(store, ALIAS, password.toCharArray())
        }

        /** Best effort: owner-only on POSIX; on Windows the data directory ACL (set by the installer) applies. */
        fun restrictToOwner(f: File) {
            f.setReadable(false, false); f.setReadable(true, true)
            f.setWritable(false, false); f.setWritable(true, true)
        }
    }
}

/** LAN and Tailscale addresses a phone could use to reach this hub. */
fun hubAddresses(): List<String> = runCatching {
    NetworkInterface.getNetworkInterfaces().toList()
        .filter { it.isUp && !it.isLoopback && !it.isVirtual }
        .flatMap { it.inetAddresses.toList() }
        .filter { it is java.net.Inet4Address || (it is java.net.Inet6Address && !it.isLinkLocalAddress) }
        .map { it.hostAddress.substringBefore('%') }
}.getOrDefault(emptyList())
