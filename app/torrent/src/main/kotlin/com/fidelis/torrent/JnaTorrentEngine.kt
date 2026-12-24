package com.fidelis.torrent

import com.fidelis.acquisition.provider.TransferSource
import com.sun.jna.Library
import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.Platform
import com.sun.jna.Pointer
import com.sun.jna.Structure
import com.sun.jna.ptr.LongByReference
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.io.File
import java.util.Base64

/** `FtBuf` by value. Field order is the ABI. */
@Structure.FieldOrder("ptr", "len")
open class FtBuf : Structure() {
    @JvmField var ptr: Pointer? = null
    @JvmField var len: Long = 0
    class ByValue : FtBuf(), Structure.ByValue
}

/** The C ABI, loaded with JNA (desktop: x86_64 Windows; Linux for tests). */
interface FtLib : Library {
    fun ft_session_new(stateDir: String, payloadRoot: String, port: Short, policyJson: String?, out: LongByReference): Int
    fun ft_shutdown(h: Long): Int
    fun ft_add_torrent(h: Long, group: String, bytes: ByteArray, len: Long, selected: String?, mode: Int, out: LongByReference): Int
    fun ft_add_magnet(h: Long, group: String, magnet: String, selected: String?, out: LongByReference): Int
    fun ft_add_peer(h: Long, id: Long, addr: String): Int
    fun ft_status_json(h: Long, id: Long, out: FtBuf): Int
    fun ft_metadata_json(h: Long, id: Long, out: FtBuf): Int
    fun ft_list_groups_json(h: Long, out: FtBuf): Int
    fun ft_select_files(h: Long, id: Long, selected: String, out: LongByReference): Int
    fun ft_pause(h: Long, id: Long): Int
    fun ft_resume(h: Long, id: Long): Int
    fun ft_remove(h: Long, id: Long, deletePayload: Boolean): Int
    fun ft_set_seeding(h: Long, id: Long, on: Boolean): Int
    fun ft_set_limits(h: Long, down: Int, up: Int): Int
    fun ft_set_lan(h: Long, on: Boolean): Int
    fun ft_open_file(h: Long, id: Long, index: Int, out: Pointer): Int
    fun ft_stream_open(h: Long, id: Long, file: Int, out: LongByReference): Int
    fun ft_stream_read(h: Long, stream: Long, readId: Long, offset: Long, buf: Pointer, len: Long, timeoutMs: Int, outN: LongByReference): Int
    fun ft_stream_cancel_read(h: Long, stream: Long, readId: Long): Int
    fun ft_stream_cancel_reads(h: Long, stream: Long): Int
    fun ft_stream_close(h: Long, stream: Long): Int
    fun ft_stream_status_json(h: Long, stream: Long, out: FtBuf): Int
    fun ft_file_status_json(h: Long, id: Long, file: Int, out: FtBuf): Int
    fun ft_group_remove(h: Long, id: Long, deletePayload: Boolean): Int
    fun ft_group_state(h: Long, id: Long, out: com.sun.jna.ptr.IntByReference): Int
    fun ft_last_error_message(): FtBuf.ByValue
    fun ft_buf_free(b: FtBuf.ByValue)
}

class JnaTorrentEngine private constructor(private val lib: FtLib, private val session: Long) : TorrentEngine {
    @Volatile private var closed = false

    companion object {
        private val json = Json { ignoreUnknownKeys = true }

        fun load(): FtLib = Native.load("fidelis_torrent", FtLib::class.java)

        /** Opens the process's one session. Blocking-free; [close] blocks. */
        fun open(stateDir: File, payloadRoot: File, port: Int, policy: TorrentNetworkPolicy, testLoopback: Boolean = false, lib: FtLib = load()): JnaTorrentEngine {
            val pol = buildJsonObject {
                put("allow_lan", policy.allowLan); put("dht", policy.dht); put("trackers", policy.trackers)
                if (testLoopback) put("allow_loopback", true)
            }.toString()
            val out = LongByReference()
            check(lib, lib.ft_session_new(stateDir.absolutePath, payloadRoot.absolutePath, port.toShort(), pol, out))
            return JnaTorrentEngine(lib, out.value)
        }

        private fun check(lib: FtLib, rc: Int) {
            if (rc == 0) return
            // Read the thread-local message right away, on this thread.
            val b = lib.ft_last_error_message()
            val msg = try { b.ptr?.getByteArray(0, b.len.toInt())?.toString(Charsets.UTF_8) ?: "" } finally { if (b.ptr != null) lib.ft_buf_free(b) }
            val e = FtError.of(rc)
            when (e) {
                FtError.SHUT_DOWN -> throw EngineClosed(msg.ifEmpty { "the torrent engine is closed" })
                FtError.INVALID_HANDLE -> throw IllegalStateException("bug: invalid engine handle ($msg)")
                FtError.INVALID_ARG -> throw IllegalArgumentException("bug: invalid argument ($msg)")
                else -> throw TorrentException(e, rc, msg)
            }
        }

        private fun sel(s: List<Int>?) = s?.joinToString(",", "[", "]")

        internal fun parseStatus(s: String): TorrentStatus {
            val o = json.parseToJsonElement(s).jsonObject
            fun l(k: String) = (o[k] as? JsonElement)?.takeIf { it !is JsonNull }?.jsonPrimitive?.longOrNull
            fun list(k: String) = (o[k] as? JsonArray)?.map { it.jsonPrimitive.long } ?: emptyList()
            return TorrentStatus(
                state = (o["state"] as? JsonElement)?.takeIf { it !is JsonNull }?.jsonPrimitive?.content ?: "unknown",
                paused = o["paused"]?.jsonPrimitive?.boolean ?: false,
                finished = o["finished"]?.jsonPrimitive?.boolean ?: false,
                error = (o["error"] as? JsonElement)?.takeIf { it !is JsonNull }?.jsonPrimitive?.content,
                progressBytes = l("progress_bytes") ?: 0, uploadedBytes = l("uploaded_bytes") ?: 0, totalBytes = l("total_bytes") ?: 0,
                fileProgress = list("file_progress"), fileLengths = list("file_lengths"),
                downBps = l("down_bps"), upBps = l("up_bps"), peers = l("peers")?.toInt(),
            )
        }

        internal fun parseMetadata(s: String): TorrentMetadata {
            val o = json.parseToJsonElement(s).jsonObject
            return TorrentMetadata(
                group = o["group"]!!.jsonPrimitive.content,
                infoHash = o["info_hash"]!!.jsonPrimitive.content,
                name = (o["name"] as? JsonElement)?.takeIf { it !is JsonNull }?.jsonPrimitive?.content,
                torrent = Base64.getDecoder().decode(o["torrent_b64"]!!.jsonPrimitive.content),
                files = o["files"]!!.jsonArray.map { f ->
                    val x = f.jsonObject
                    TorrentFile(x["index"]!!.jsonPrimitive.long.toInt(), x["path"]!!.jsonPrimitive.content, x["length"]!!.jsonPrimitive.long, x["selected"]!!.jsonPrimitive.boolean)
                },
            )
        }
    }

    private fun check(rc: Int) = check(lib, rc)

    private fun jsonCall(f: (FtBuf) -> Int): String {
        val b = FtBuf()
        check(f(b))
        b.read()
        val p = b.ptr ?: return ""
        // Copy, then free exactly once.
        val bv = FtBuf.ByValue().also { it.ptr = p; it.len = b.len }
        return try { p.getByteArray(0, b.len.toInt()).toString(Charsets.UTF_8) } finally { lib.ft_buf_free(bv) }
    }

    private fun idCall(f: (LongByReference) -> Int): Long { val r = LongByReference(); check(f(r)); return r.value }

    override fun addTorrent(group: String, torrent: ByteArray, selection: List<Int>?, resume: Boolean) =
        idCall { lib.ft_add_torrent(session, group, torrent, torrent.size.toLong(), sel(selection), if (resume) 1 else 0, it) }
    override fun addMagnet(group: String, magnet: String, selection: List<Int>?) = idCall { lib.ft_add_magnet(session, group, magnet, sel(selection), it) }
    override fun addPeer(id: Long, address: String) = check(lib.ft_add_peer(session, id, address))
    override fun status(id: Long) = parseStatus(jsonCall { lib.ft_status_json(session, id, it) })
    override fun metadata(id: Long) = parseMetadata(jsonCall { lib.ft_metadata_json(session, id, it) })
    override fun groups(): List<EngineGroup> = json.parseToJsonElement(jsonCall { lib.ft_list_groups_json(session, it) }.ifEmpty { "[]" }).jsonArray.map {
        val o = it.jsonObject
        EngineGroup(o["group"]!!.jsonPrimitive.content, o["torrent_id"]!!.jsonPrimitive.long,
            (o["info_hash"] as? JsonElement)?.takeIf { x -> x !is JsonNull }?.jsonPrimitive?.content,
            o["dir_name"]!!.jsonPrimitive.content, o["state"]!!.jsonPrimitive.content)
    }
    override fun selectFiles(id: Long, selection: List<Int>) = idCall { lib.ft_select_files(session, id, sel(selection)!!, it) }
    override fun pause(id: Long) = check(lib.ft_pause(session, id))
    override fun resume(id: Long) = check(lib.ft_resume(session, id))
    override fun remove(id: Long, deletePayload: Boolean) = check(lib.ft_remove(session, id, deletePayload))
    override fun setSeeding(id: Long, on: Boolean) = check(lib.ft_set_seeding(session, id, on))
    override fun setLimits(downBps: Int, upBps: Int) = check(lib.ft_set_limits(session, downBps, upBps))
    override fun setLan(on: Boolean) = check(lib.ft_set_lan(session, on))

    override fun streamOpen(id: Long, file: Int): Long { val out = LongByReference(); check(lib.ft_stream_open(session, id, file, out)); return out.value }

    override fun streamRead(stream: Long, readId: Long, offset: Long, buf: ByteArray, off: Int, len: Int, timeoutMs: Int): Int {
        if (len == 0) return 0
        val mem = Memory(len.toLong())
        val n = LongByReference()
        val rc = lib.ft_stream_read(session, stream, readId, offset, mem, len.toLong(), timeoutMs, n)
        return when (rc) {
            0 -> { val k = n.value.toInt(); if (k > 0) mem.read(0, buf, off, k); k }
            FtError.TIMEOUT.code, FtError.CANCELLED.code, FtError.REMOVED.code -> rc
            else -> { check(rc); rc }
        }
    }

    override fun streamCancelRead(stream: Long, readId: Long) = check(lib.ft_stream_cancel_read(session, stream, readId))
    override fun streamCancelReads(stream: Long) = check(lib.ft_stream_cancel_reads(session, stream))
    override fun streamClose(stream: Long) = check(lib.ft_stream_close(session, stream))
    override fun streamStatus(stream: Long) = StreamFileStatus.parse(jsonCall { lib.ft_stream_status_json(session, stream, it) })
    override fun fileStatus(id: Long, file: Int) = StreamFileStatus.parse(jsonCall { lib.ft_file_status_json(session, id, file, it) })
    override fun groupRemove(id: Long, deletePayload: Boolean) = check(lib.ft_group_remove(session, id, deletePayload))
    override fun groupState(id: Long): Int { val out = com.sun.jna.ptr.IntByReference(); check(lib.ft_group_state(session, id, out)); return out.value }

    override fun openFile(id: Long, index: Int): TransferSource {
        val out = Memory(8).apply { setLong(0, -1) }
        check(lib.ft_open_file(session, id, index, out))
        return if (Platform.isWindows()) {
            val h = out.getLong(0)
            check(h != -1L) { "engine returned the invalid handle sentinel" }
            NativeHandleChannel(h)
        } else {
            val fd = out.getInt(0)
            check(fd >= 0) { "engine returned the invalid descriptor sentinel" }
            FdChannel(fd)
        }
    }

    /** Blocks until the engine has stopped. Idempotent. */
    override fun close() {
        if (closed) return
        closed = true
        lib.ft_shutdown(session)
    }
}
