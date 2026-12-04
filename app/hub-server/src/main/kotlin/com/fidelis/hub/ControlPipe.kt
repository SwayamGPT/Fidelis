package com.fidelis.hub

import com.fidelis.hub.api.DesktopSession
import com.fidelis.hub.api.HubJson
import com.fidelis.hub.api.HubStatus
import com.fidelis.hub.api.PairingCode
import com.fidelis.hub.api.PipeRequest
import com.fidelis.hub.api.PipeResponse
import com.fidelis.hub.api.PlaybackDeviceStatus
import com.fidelis.hub.api.Scopes
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.platform.win32.Kernel32
import com.sun.jna.platform.win32.WinBase
import com.sun.jna.platform.win32.WinError
import com.sun.jna.platform.win32.WinNT
import com.sun.jna.ptr.IntByReference
import com.sun.jna.ptr.PointerByReference
import com.sun.jna.win32.StdCallLibrary
import com.sun.jna.win32.W32APIOptions
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import java.io.BufferedReader
import java.io.File
import java.io.InputStream
import java.io.InputStreamReader
import java.io.OutputStream
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.channels.Channels
import java.nio.channels.ServerSocketChannel
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import kotlin.concurrent.thread

/**
 * The desktop app's local control channel: one JSON request per line, one JSON response per line.
 * Windows: an ACL-restricted named pipe (SYSTEM, Administrators, the configured interactive user).
 * Elsewhere (development, CI): a Unix domain socket readable by the owner only.
 */
class ControlHandler(private val hub: Hub, private val port: () -> Int) {
    @Volatile private var desktop: DesktopSession? = null

    fun handle(line: String): String {
        val req = runCatching { HubJson.decodeFromString(PipeRequest.serializer(), line) }.getOrElse {
            return HubJson.encodeToString(PipeResponse.serializer(), PipeResponse(-1, error = "bad request"))
        }
        val res = runCatching { PipeResponse(req.id, result = dispatch(req)) }.getOrElse { PipeResponse(req.id, error = it.message ?: it.javaClass.simpleName) }
        return HubJson.encodeToString(PipeResponse.serializer(), res)
    }

    private fun str(req: PipeRequest, k: String) = req.params?.get(k)?.jsonPrimitive?.content

    private fun dispatch(req: PipeRequest): JsonElement = when (req.method) {
        "GetHubStatus" -> HubJson.encodeToJsonElement(HubStatus(
            hub.config.name, hub.version, port(), hub.certificateSha256, hubAddresses(), hub.stats(),
            hub.auth.activeDevices().toInt(), hub.acquisition.list().count { it.state !in com.fidelis.acquisition.States.TERMINAL }, hub.acquisition.status, hub.problems.toList(),
        ))
        "GetLibrarySnapshot" -> HubJson.encodeToJsonElement(hub.libraryDto())
        "GetDownloadQueue" -> HubJson.encodeToJsonElement(hub.acquisition.list())
        "GetPlaybackDeviceStatus" -> HubJson.encodeToJsonElement(hub.playback.get())
        "RegisterDesktopSession" -> {
            val s = DesktopSession(str(req, "sessionId") ?: error("sessionId required"), str(req, "user") ?: "", req.params?.get("pid")?.jsonPrimitive?.longOrNull ?: 0)
            desktop = s
            JsonPrimitive(true)
        }
        // The service never opens audio devices; the desktop player reports what it is doing.
        "UpdatePlaybackDeviceStatus" -> {
            hub.playback.set(PlaybackDeviceStatus(desktop?.sessionId, str(req, "device"), str(req, "mode"), str(req, "verification"), str(req, "format"), hub.clock()))
            JsonPrimitive(true)
        }
        "CreatePairingCode" -> {
            val scopes = if (str(req, "scopes") == "all") Scopes.ALL else Scopes.PHONE
            val (code, expires) = hub.auth.createPairingCode(scopes)
            HubJson.encodeToJsonElement(PairingCode(code, expires, hub.certificateSha256, hubAddresses(), port()))
        }
        "ListDevices" -> HubJson.encodeToJsonElement(hub.auth.devices())
        "RevokeDevice" -> JsonPrimitive(hub.auth.revoke(str(req, "deviceId") ?: error("deviceId required")))
        "RequestDownload" -> HubJson.encodeToJsonElement(hub.acquisition.request(
            com.fidelis.hub.api.DownloadRequest(str(req, "artist") ?: error("artist required"), str(req, "title") ?: error("title required"),
                str(req, "album"), str(req, "durationMs")?.toLongOrNull(), str(req, "mbRecordingId")), "desktop").also { hub.publish(com.fidelis.hub.api.HubEvent.Download(it)) })
        "SelectCandidate" -> hub.acquisition.select(str(req, "downloadId") ?: error("downloadId required"), str(req, "candidateId") ?: error("candidateId required"))
            ?.let { HubJson.encodeToJsonElement(it) } ?: error("download is not awaiting a selection")
        "CancelDownload" -> JsonPrimitive(hub.acquisition.cancel(str(req, "downloadId") ?: error("downloadId required")))
        "Rescan" -> { val r = hub.rescan(); JsonPrimitive("+${r.added} ~${r.updated} missing ${r.missing} unreadable ${r.unreadable}") }
        "Backup" -> JsonPrimitive(hub.backup().name)
        else -> error("unknown method ${req.method}")
    }

}

interface ControlServer : AutoCloseable { fun start() }

/** Serves each connection on its own thread: read a line, answer a line, until EOF. */
internal fun serveConnection(input: InputStream, output: OutputStream, handler: ControlHandler) {
    val r = BufferedReader(InputStreamReader(input, Charsets.UTF_8))
    while (true) {
        val line = r.readLine() ?: break
        if (line.length > 1 shl 20) break
        output.write((handler.handle(line) + "\n").toByteArray(Charsets.UTF_8))
        output.flush()
    }
}

class UnixControlServer(private val socket: File, private val handler: ControlHandler) : ControlServer {
    private var server: ServerSocketChannel? = null
    override fun start() {
        socket.delete()
        val s = ServerSocketChannel.open(StandardProtocolFamily.UNIX)
        s.bind(UnixDomainSocketAddress.of(socket.toPath()))
        runCatching { Files.setPosixFilePermissions(socket.toPath(), PosixFilePermissions.fromString("rw-------")) }
        server = s
        thread(name = "control-accept", isDaemon = true) {
            while (s.isOpen) {
                val ch = runCatching { s.accept() }.getOrNull() ?: break
                thread(name = "control-conn", isDaemon = true) {
                    ch.use { runCatching { serveConnection(Channels.newInputStream(it), Channels.newOutputStream(it), handler) } }
                }
            }
        }
    }
    override fun close() { server?.close(); socket.delete() }
}

/** SDDL → security descriptor (not in jna-platform's Advapi32 mapping). */
private interface SddlApi : StdCallLibrary {
    fun ConvertStringSecurityDescriptorToSecurityDescriptorW(sddl: String, revision: Int, sd: PointerByReference, size: IntByReference?): Boolean
    companion object { val I: SddlApi = Native.load("advapi32", SddlApi::class.java, W32APIOptions.UNICODE_OPTIONS) }
}

/**
 * Windows named pipe `\\.\pipe\<name>` with an explicit DACL: full access for SYSTEM and
 * Administrators, read/write for the configured user SID (the person who runs the desktop app),
 * nobody else. Remote clients are rejected (PIPE_REJECT_REMOTE_CLIENTS).
 */
class WindowsControlServer(private val name: String, private val userSid: String?, private val handler: ControlHandler) : ControlServer {
    @Volatile private var running = true
    private val k32 by lazy { Kernel32.INSTANCE }

    fun sddl(): String = "D:P(A;;GA;;;SY)(A;;GA;;;BA)" + (userSid?.let { "(A;;GRGW;;;$it)" } ?: "(A;;GRGW;;;OW)")

    override fun start() {
        // The first instance exists before start() returns, so a client can connect immediately.
        var first: WinNT.HANDLE? = createInstance()
        thread(name = "control-pipe", isDaemon = true) {
            while (running) {
                val h = first ?: createInstance()
                first = null
                if (h == WinBase.INVALID_HANDLE_VALUE) { Log.warn("CreateNamedPipe failed", "error" to k32.GetLastError()); Thread.sleep(1000); continue }
                val connected = k32.ConnectNamedPipe(h, null) || k32.GetLastError() == WinError.ERROR_PIPE_CONNECTED
                if (!connected) { k32.CloseHandle(h); continue }
                thread(name = "control-pipe-conn", isDaemon = true) {
                    try { serveConnection(PipeIn(h), PipeOut(h), handler) } catch (_: Exception) {} finally {
                        k32.FlushFileBuffers(h); k32.DisconnectNamedPipe(h); k32.CloseHandle(h)
                    }
                }
            }
        }
    }

    private fun createInstance(): WinNT.HANDLE {
        val sd = PointerByReference()
        check(SddlApi.I.ConvertStringSecurityDescriptorToSecurityDescriptorW(sddl(), 1, sd, null)) { "bad SDDL" }
        val sa = WinBase.SECURITY_ATTRIBUTES().apply { lpSecurityDescriptor = sd.value; bInheritHandle = false; write() }
        val PIPE_REJECT_REMOTE_CLIENTS = 0x00000008
        return k32.CreateNamedPipe("\\\\.\\pipe\\$name", WinBase.PIPE_ACCESS_DUPLEX,
            WinBase.PIPE_TYPE_BYTE or WinBase.PIPE_READMODE_BYTE or WinBase.PIPE_WAIT or PIPE_REJECT_REMOTE_CLIENTS,
            WinBase.PIPE_UNLIMITED_INSTANCES, 65536, 65536, 0, sa).also { Kernel32.INSTANCE.LocalFree(sd.value) }
    }

    private inner class PipeIn(val h: WinNT.HANDLE) : InputStream() {
        override fun read(): Int { val b = ByteArray(1); return if (read(b, 0, 1) <= 0) -1 else b[0].toInt() and 0xFF }
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            val buf = ByteArray(len); val n = IntByReference()
            if (!k32.ReadFile(h, buf, len, n, null) || n.value == 0) return -1
            System.arraycopy(buf, 0, b, off, n.value); return n.value
        }
    }

    private inner class PipeOut(val h: WinNT.HANDLE) : OutputStream() {
        override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)
        override fun write(b: ByteArray, off: Int, len: Int) {
            val chunk = b.copyOfRange(off, off + len); val n = IntByReference()
            check(k32.WriteFile(h, chunk, len, n, null) && n.value == len) { "pipe write failed" }
        }
    }

    override fun close() { running = false }

    @Suppress("unused") private val keep: Pointer? = null
}

fun isWindows() = System.getProperty("os.name").startsWith("Windows", ignoreCase = true)

fun controlServer(hub: Hub, handler: ControlHandler): ControlServer =
    if (isWindows()) WindowsControlServer(hub.config.pipeName, hub.config.pipeUserSid, handler)
    else UnixControlServer(File(hub.config.dataDir, "control.sock"), handler)

/** Client side, used by the desktop app and `fidelis-hub pair`. */
class ControlClient(private val input: InputStream, private val output: OutputStream, private val closer: AutoCloseable) : AutoCloseable {
    private val reader = BufferedReader(InputStreamReader(input, Charsets.UTF_8))
    private var nextId = 1
    fun call(method: String, params: Map<String, String> = emptyMap()): PipeResponse {
        val req = PipeRequest(nextId++, method, kotlinx.serialization.json.JsonObject(params.mapValues { JsonPrimitive(it.value) }))
        output.write((HubJson.encodeToString(PipeRequest.serializer(), req) + "\n").toByteArray(Charsets.UTF_8)); output.flush()
        return HubJson.decodeFromString(PipeResponse.serializer(), reader.readLine() ?: error("hub closed the control channel"))
    }
    override fun close() = closer.close()

    companion object {
        fun connect(dataDir: File, pipeName: String = "fidelis-hub"): ControlClient =
            if (isWindows()) {
                // The pipe can be momentarily absent (service starting) or busy (between instances): retry briefly.
                val deadline = System.currentTimeMillis() + 5_000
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
