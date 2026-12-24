package com.fidelis.torrent

import com.fidelis.acquisition.provider.TransferSource
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import java.io.File

/** Android: the JNI shim (windows/fidelis-torrent/src/jni.rs). Same codes as the C ABI. */
object TorrentJni {
    @JvmStatic external fun sessionNew(stateDir: String, payloadRoot: String, port: Int, policyJson: String?, out: LongArray): Int
    @JvmStatic external fun shutdown(h: Long): Int
    @JvmStatic external fun addTorrent(h: Long, group: String, bytes: ByteArray, selected: String?, mode: Int, out: LongArray): Int
    @JvmStatic external fun addMagnet(h: Long, group: String, magnet: String, selected: String?, out: LongArray): Int
    @JvmStatic external fun addPeer(h: Long, id: Long, addr: String): Int
    @JvmStatic external fun json(which: Int, h: Long, id: Long, out: Array<String?>): Int
    @JvmStatic external fun selectFiles(h: Long, id: Long, selected: String, out: LongArray): Int
    @JvmStatic external fun control(which: Int, h: Long, id: Long, flag: Boolean, a: Int, b: Int): Int
    @JvmStatic external fun openFile(h: Long, id: Long, index: Int, out: IntArray): Int
    @JvmStatic external fun streamOpen(h: Long, id: Long, file: Int, out: LongArray): Int
    /** Bytes read into [buf] from [off] in [outN][0]; returns the C ABI code. */
    @JvmStatic external fun streamRead(h: Long, stream: Long, readId: Long, offset: Long, buf: ByteArray, off: Int, len: Int, timeoutMs: Int, outN: IntArray): Int
    /** 0 cancel_read, 1 cancel_reads, 2 close. */
    @JvmStatic external fun streamControl(which: Int, h: Long, stream: Long, readId: Long): Int
    @JvmStatic external fun streamStatus(h: Long, stream: Long, out: Array<String?>): Int
    @JvmStatic external fun fileStatus(h: Long, id: Long, file: Int, out: Array<String?>): Int
    @JvmStatic external fun groupRemove(h: Long, id: Long, deletePayload: Boolean): Int
    @JvmStatic external fun groupState(h: Long, id: Long, out: IntArray): Int
    @JvmStatic external fun lastError(): String?

    /** Loads libfidelis_torrent.so; false when it is not in the APK (the feature then stays unavailable). */
    fun load(): Boolean = runCatching { System.loadLibrary("fidelis_torrent") }.isSuccess
}

/**
 * [TorrentEngine] over JNI. [adoptFd] wraps an owned descriptor from `ft_open_file` (Android:
 * ParcelFileDescriptor.adoptFd → FileInputStream channel); it is never called with -1.
 */
class JniTorrentEngine private constructor(private val session: Long, private val adoptFd: (Int) -> TransferSource) : TorrentEngine {
    @Volatile private var closed = false

    companion object {
        private val json = Json { ignoreUnknownKeys = true }

        fun open(stateDir: File, payloadRoot: File, port: Int, policy: TorrentNetworkPolicy, adoptFd: (Int) -> TransferSource): JniTorrentEngine {
            val pol = buildJsonObject { put("allow_lan", policy.allowLan); put("dht", policy.dht); put("trackers", policy.trackers) }.toString()
            val out = LongArray(1)
            check(TorrentJni.sessionNew(stateDir.absolutePath, payloadRoot.absolutePath, port, pol, out))
            return JniTorrentEngine(out[0], adoptFd)
        }

        private fun check(rc: Int) {
            if (rc == 0) return
            val msg = TorrentJni.lastError().orEmpty()
            when (val e = FtError.of(rc)) {
                FtError.SHUT_DOWN -> throw EngineClosed(msg.ifEmpty { "the torrent engine is closed" })
                FtError.INVALID_HANDLE -> throw IllegalStateException("bug: invalid engine handle ($msg)")
                FtError.INVALID_ARG -> throw IllegalArgumentException("bug: invalid argument ($msg)")
                else -> throw TorrentException(e, rc, msg)
            }
        }
        private fun sel(s: List<Int>?) = s?.joinToString(",", "[", "]")
    }

    private fun id(f: (LongArray) -> Int): Long { val o = LongArray(1); check(f(o)); return o[0] }
    private fun text(which: Int, id: Long): String { val o = arrayOfNulls<String>(1); check(TorrentJni.json(which, session, id, o)); return o[0].orEmpty() }
    private fun ctl(which: Int, id: Long = 0, flag: Boolean = false, a: Int = 0, b: Int = 0) = check(TorrentJni.control(which, session, id, flag, a, b))

    override fun addTorrent(group: String, torrent: ByteArray, selection: List<Int>?, resume: Boolean) = id { TorrentJni.addTorrent(session, group, torrent, sel(selection), if (resume) 1 else 0, it) }
    override fun addMagnet(group: String, magnet: String, selection: List<Int>?) = id { TorrentJni.addMagnet(session, group, magnet, sel(selection), it) }
    override fun addPeer(id: Long, address: String) = check(TorrentJni.addPeer(session, id, address))
    override fun status(id: Long) = JnaTorrentEngine.parseStatus(text(0, id))
    override fun metadata(id: Long) = JnaTorrentEngine.parseMetadata(text(1, id))
    override fun groups(): List<EngineGroup> = json.parseToJsonElement(text(2, 0).ifEmpty { "[]" }).jsonArray.map {
        val o = it.jsonObject
        EngineGroup(o["group"]!!.jsonPrimitive.content, o["torrent_id"]!!.jsonPrimitive.long,
            (o["info_hash"] as? JsonElement)?.takeIf { x -> x !is JsonNull }?.jsonPrimitive?.content, o["dir_name"]!!.jsonPrimitive.content, o["state"]!!.jsonPrimitive.content)
    }
    override fun selectFiles(id: Long, selection: List<Int>) = id { TorrentJni.selectFiles(session, id, sel(selection)!!, it) }
    override fun pause(id: Long) = ctl(0, id)
    override fun resume(id: Long) = ctl(1, id)
    override fun remove(id: Long, deletePayload: Boolean) = ctl(2, id, deletePayload)
    override fun setSeeding(id: Long, on: Boolean) = ctl(3, id, on)
    override fun setLimits(downBps: Int, upBps: Int) = ctl(4, a = downBps, b = upBps)
    override fun setLan(on: Boolean) = ctl(5, flag = on)

    override fun openFile(id: Long, index: Int): TransferSource {
        val o = intArrayOf(-1)
        check(TorrentJni.openFile(session, id, index, o))
        check(o[0] >= 0) { "engine returned the invalid descriptor sentinel" }
        return adoptFd(o[0])
    }

    override fun streamOpen(id: Long, file: Int): Long { val o = longArrayOf(0); check(TorrentJni.streamOpen(session, id, file, o)); return o[0] }

    override fun streamRead(stream: Long, readId: Long, offset: Long, buf: ByteArray, off: Int, len: Int, timeoutMs: Int): Int {
        if (len == 0) return 0
        val n = intArrayOf(0)
        return when (val rc = TorrentJni.streamRead(session, stream, readId, offset, buf, off, len, timeoutMs, n)) {
            0 -> n[0]
            FtError.TIMEOUT.code, FtError.CANCELLED.code, FtError.REMOVED.code -> rc
            else -> { check(rc); rc }
        }
    }

    override fun streamCancelRead(stream: Long, readId: Long) = check(TorrentJni.streamControl(0, session, stream, readId))
    override fun streamCancelReads(stream: Long) = check(TorrentJni.streamControl(1, session, stream, 0))
    override fun streamClose(stream: Long) = check(TorrentJni.streamControl(2, session, stream, 0))
    override fun streamStatus(stream: Long): StreamFileStatus { val o = arrayOfNulls<String>(1); check(TorrentJni.streamStatus(session, stream, o)); return StreamFileStatus.parse(o[0] ?: "{}") }
    override fun fileStatus(id: Long, file: Int): StreamFileStatus { val o = arrayOfNulls<String>(1); check(TorrentJni.fileStatus(session, id, file, o)); return StreamFileStatus.parse(o[0] ?: "{}") }
    override fun groupRemove(id: Long, deletePayload: Boolean) = check(TorrentJni.groupRemove(session, id, deletePayload))
    override fun groupState(id: Long): Int { val o = intArrayOf(0); check(TorrentJni.groupState(session, id, o)); return o[0] }

    override fun close() { if (closed) return; closed = true; TorrentJni.shutdown(session) }
}
