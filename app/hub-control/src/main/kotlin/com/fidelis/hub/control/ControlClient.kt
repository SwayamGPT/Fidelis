package com.fidelis.hub.control

import com.fidelis.hub.api.HubJson
import com.fidelis.hub.api.HubStatus
import com.fidelis.hub.api.LibraryDto
import com.fidelis.hub.api.PipeRequest
import com.fidelis.hub.api.PipeResponse
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonPrimitive
import java.io.BufferedReader
import java.io.File
import java.io.InputStream
import java.io.InputStreamReader
import java.io.OutputStream
import java.net.UnixDomainSocketAddress
import java.nio.channels.Channels

fun isWindows() = System.getProperty("os.name").startsWith("Windows", ignoreCase = true)

/** The hub's default data directory (where the control socket lives off Windows). */
fun defaultHubDataDir(): File = File(
    System.getenv("FIDELIS_HUB_DATA")
        ?: if (isWindows()) (System.getenv("ProgramData") ?: "C:\\ProgramData") + "\\Fidelis\\hub"
        else System.getProperty("user.home") + "/.fidelis/hub",
)

class HubCallException(message: String) : RuntimeException(message)

/**
 * Client of the hub's local control channel (one JSON request per line, one response per line).
 * Used by the desktop app and `fidelis-hub` CLI commands. Not thread-safe: one caller at a time.
 */
class ControlClient(input: InputStream, private val output: OutputStream, private val closer: AutoCloseable) : AutoCloseable {
    private val reader = BufferedReader(InputStreamReader(input, Charsets.UTF_8))
    private var nextId = 1

    @Synchronized
    fun call(method: String, params: Map<String, String> = emptyMap()): PipeResponse {
        val req = PipeRequest(nextId++, method, JsonObject(params.mapValues { JsonPrimitive(it.value) }))
        output.write((HubJson.encodeToString(PipeRequest.serializer(), req) + "\n").toByteArray(Charsets.UTF_8)); output.flush()
        return HubJson.decodeFromString(PipeResponse.serializer(), reader.readLine() ?: error("hub closed the control channel"))
    }

    /** Calls [method] and decodes its result; throws [HubCallException] with the hub's message on error. */
    fun <T> call(method: String, serializer: KSerializer<T>, params: Map<String, String> = emptyMap()): T {
        val r = call(method, params)
        r.error?.let { throw HubCallException(it) }
        return HubJson.decodeFromJsonElement(serializer, r.result ?: throw HubCallException("$method returned nothing"))
    }

    fun status(): HubStatus = call("GetHubStatus", HubStatus.serializer())
    fun library(): LibraryDto = call("GetLibrarySnapshot", LibraryDto.serializer())
    /** Absolute path of a verified file inside the music root, for local playback by the desktop app. */
    fun resolveFile(fileId: Long): String = call("ResolveFile", mapOf("fileId" to fileId.toString())).let { r ->
        r.error?.let { throw HubCallException(it) }
        r.result?.jsonPrimitive?.content ?: throw HubCallException("ResolveFile returned nothing")
    }
    fun registerSession(sessionId: String, user: String, pid: Long) {
        call("RegisterDesktopSession", mapOf("sessionId" to sessionId, "user" to user, "pid" to pid.toString())).error?.let { throw HubCallException(it) }
    }
    fun reportPlayback(device: String?, mode: String?, verification: String?, format: String?) {
        val p = buildMap { device?.let { put("device", it) }; mode?.let { put("mode", it) }; verification?.let { put("verification", it) }; format?.let { put("format", it) } }
        call("UpdatePlaybackDeviceStatus", p).error?.let { throw HubCallException(it) }
    }

    // ---- acquisition (the hub runs it; the desktop only asks and chooses) ------------------------
    fun downloads(): List<com.fidelis.hub.api.DownloadDto> =
        call("GetDownloadQueue", kotlinx.serialization.builtins.ListSerializer(com.fidelis.hub.api.DownloadDto.serializer()))
    fun requestDownload(r: com.fidelis.hub.api.DownloadRequest): com.fidelis.hub.api.DownloadDto =
        call("RequestDownload", com.fidelis.hub.api.DownloadDto.serializer(), buildMap {
            put("artist", r.artist); put("title", r.title)
            r.album?.let { put("album", it) }; r.durationMs?.let { put("durationMs", it.toString()) }; r.mbRecordingId?.let { put("mbRecordingId", it) }
        })
    fun selectCandidate(downloadId: String, candidateId: String): com.fidelis.hub.api.DownloadDto =
        call("SelectCandidate", com.fidelis.hub.api.DownloadDto.serializer(), mapOf("downloadId" to downloadId, "candidateId" to candidateId))
    fun cancelDownload(downloadId: String): Boolean =
        call("CancelDownload", kotlinx.serialization.json.JsonPrimitive.serializer(), mapOf("downloadId" to downloadId)).content == "true"

    override fun close() = closer.close()

    companion object {
        fun connect(dataDir: File = defaultHubDataDir(), pipeName: String = "fidelis-hub", timeoutMs: Long = 5_000): ControlClient =
            if (isWindows()) {
                // The pipe can be momentarily absent (service starting) or busy (between instances): retry briefly.
                val deadline = System.currentTimeMillis() + timeoutMs
                var raf: java.io.RandomAccessFile? = null
                while (raf == null) {
                    try { raf = java.io.RandomAccessFile("\\\\.\\pipe\\$pipeName", "rw") }
                    catch (e: java.io.FileNotFoundException) { if (System.currentTimeMillis() > deadline) throw e; Thread.sleep(50) }
                }
                ControlClient(Channels.newInputStream(raf.channel), Channels.newOutputStream(raf.channel), raf)
            } else {
                val ch = java.nio.channels.SocketChannel.open(UnixDomainSocketAddress.of(File(dataDir, "control.sock").toPath()))
                ControlClient(Channels.newInputStream(ch), Channels.newOutputStream(ch), ch)
            }
    }
}
