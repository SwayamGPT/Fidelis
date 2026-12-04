package com.fidelis.hub

import com.fidelis.hub.api.HubJson
import com.fidelis.hub.api.PairingCode
import com.fidelis.hub.control.ControlClient
import com.fidelis.hub.control.defaultHubDataDir
import io.ktor.server.engine.applicationEnvironment
import io.ktor.server.engine.embeddedServer
import io.ktor.server.engine.sslConnector
import io.ktor.server.netty.Netty
import java.io.File
import kotlin.system.exitProcess

private fun defaultDataDir(): File = defaultHubDataDir()

private const val USAGE = """fidelis-hub — Fidelis library hub service

  fidelis-hub run              start the service (HTTPS API + control pipe + scanner)
  fidelis-hub pair [--all]     ask the running service for a pairing code (5 minutes, single use)
  fidelis-hub status           print the running service's status
  fidelis-hub devices          list paired devices
  fidelis-hub revoke <id>      revoke a device token
  fidelis-hub scan             rescan the library now
  fidelis-hub backup           back up library.db now (verified with integrity_check)

Config: <data>/hub.properties (music.dir=..., port=8443, name=..., pipe.user.sid=...)
        or env FIDELIS_HUB_MUSIC_DIR, FIDELIS_HUB_PORT, ...; data dir: FIDELIS_HUB_DATA"""

fun main(args: Array<String>) {
    val dataDir = defaultDataDir()
    when (args.firstOrNull()) {
        "run" -> run(dataDir)
        "pair" -> control(dataDir, "CreatePairingCode", if ("--all" in args) mapOf("scopes" to "all") else emptyMap()) { json ->
            val p = HubJson.decodeFromJsonElement(PairingCode.serializer(), json)
            println("Pairing code: ${p.code}   (valid 5 minutes, single use)")
            println("Hub addresses: ${p.addresses.joinToString { "${it}:${p.port}" }}")
            println("Certificate SHA-256 (check it matches on the phone): ${p.certificateSha256}")
            println("Pairing link (paste into Fidelis on the phone):")
            println("  " + com.fidelis.hub.api.PairingLink(p.code, p.certificateSha256, p.addresses.map { "$it:${p.port}" }).format())
        }
        "status" -> control(dataDir, "GetHubStatus") { println(it) }
        "devices" -> control(dataDir, "ListDevices") { println(it) }
        "revoke" -> control(dataDir, "RevokeDevice", mapOf("deviceId" to (args.getOrNull(1) ?: usage()))) { println(if (it.toString() == "true") "revoked" else "no such active device") }
        "scan" -> control(dataDir, "Rescan") { println(it) }
        "backup" -> control(dataDir, "Backup") { println("backup: $it") }
        else -> usage()
    }
}

private fun usage(): Nothing { println(USAGE); exitProcess(2) }

private fun control(dataDir: File, method: String, params: Map<String, String> = emptyMap(), out: (kotlinx.serialization.json.JsonElement) -> Unit) {
    val r = runCatching { ControlClient.connect(dataDir).use { it.call(method, params) } }.getOrElse {
        System.err.println("Cannot reach the hub service (${it.message}). Is it running?"); exitProcess(1)
    }
    if (r.error != null) { System.err.println("error: ${r.error}"); exitProcess(1) }
    out(r.result!!)
}

private fun run(dataDir: File) {
    val config = HubConfig.load(dataDir)
    val hub = Hub.open(config)
    val tls = HubTls.loadOrCreate(dataDir)
    hub.certificateSha256 = tls.certificateSha256
    val server = embeddedServer(Netty, applicationEnvironment { }, configure = {
        sslConnector(tls.keyStore, tls.alias, { tls.password }, { tls.password }) {
            host = config.host
            port = config.port
        }
        shutdownGracePeriod = 2_000
        shutdownTimeout = 10_000
    }) { hubModule(hub) }
    val handler = ControlHandler(hub) { config.port }
    val control = controlServer(hub, handler)
    Runtime.getRuntime().addShutdownHook(Thread {
        Log.info("shutting down")
        server.stop(2_000, 10_000)
        control.close()
        hub.close()
    })
    hub.startBackground()
    control.start()
    Log.info("hub started", "port" to config.port, "music" to config.musicDir, "certificate" to tls.certificateSha256)
    server.start(wait = true)
}
