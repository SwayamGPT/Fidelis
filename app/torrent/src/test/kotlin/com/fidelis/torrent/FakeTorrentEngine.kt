package com.fidelis.torrent

import com.fidelis.acquisition.provider.TransferSource
import java.io.File
import java.nio.channels.Channels

/** An in-memory engine for provider logic tests: files complete when the test says so. */
class FakeTorrentEngine(private val payloadRoot: File) : TorrentEngine {
    data class Entry(val group: String, var selection: List<Int>?, var paused: Boolean = false, var seeding: Boolean = true)
    val lengths = mutableListOf(1000L, 2000L, 3000L)
    val names = listOf("Album/01.flac", "Album/02.flac", "Album/cover.jpg")
    val entries = LinkedHashMap<Long, Entry>()
    val progress = HashMap<String, MutableMap<Int, Long>>() // group → index → bytes
    val content = HashMap<String, MutableMap<Int, ByteArray>>()
    val calls = mutableListOf<String>()
    private var next = 1L

    fun complete(group: String, index: Int, bytes: ByteArray? = null) {
        if (bytes != null) lengths[index] = bytes.size.toLong()
        progress.getOrPut(group) { mutableMapOf() }[index] = lengths[index]
        content.getOrPut(group) { mutableMapOf() }[index] = bytes ?: ByteArray(lengths[index].toInt()) { (it * 7 + index).toByte() }
    }

    private fun add(group: String, selection: List<Int>?, resume: Boolean): Long {
        entries.entries.firstOrNull { it.value.group == group }?.let { return it.key }
        val dir = payloadRoot.resolve("g-$group")
        if (!resume && dir.exists()) throw TorrentException(FtError.IO, -5, "unexpected existing entry")
        dir.mkdirs()
        val id = next++
        entries[id] = Entry(group, selection)
        calls += "add $group resume=$resume sel=$selection"
        return id
    }

    override fun addTorrent(group: String, torrent: ByteArray, selection: List<Int>?, resume: Boolean) = add(group, selection, resume)
    override fun addMagnet(group: String, magnet: String, selection: List<Int>?) = add(group, selection, false)
    override fun addPeer(id: Long, address: String) {}
    private fun e(id: Long) = entries[id] ?: throw TorrentException(FtError.NOT_FOUND, -11, "no torrent $id")
    override fun status(id: Long): TorrentStatus {
        val en = e(id)
        val p = progress[en.group] ?: emptyMap()
        return TorrentStatus("live", en.paused, false, null, p.values.sum(), 0, lengths.sum(), lengths.indices.map { p[it] ?: 0 }, lengths, null, null, 1)
    }
    override fun metadata(id: Long) = TorrentMetadata(e(id).group, "aa".repeat(20), "Album", "d4:infod4:name5:Albumee".toByteArray(),
        lengths.indices.map { TorrentFile(it, names[it], lengths[it], e(id).selection?.contains(it) ?: true) })
    override fun groups() = entries.map { (id, en) -> EngineGroup(en.group, id, "aa".repeat(20), "g-${en.group}", if (en.paused) "paused" else "live") }
    override fun selectFiles(id: Long, selection: List<Int>): Long {
        val en = e(id); entries.remove(id)
        val n = next++
        entries[n] = en.copy(selection = selection)
        calls += "select ${en.group} $selection"
        return n
    }
    override fun pause(id: Long) { e(id).paused = true; calls += "pause $id" }
    override fun resume(id: Long) { e(id).paused = false; calls += "resume $id" }
    override fun remove(id: Long, deletePayload: Boolean) {
        val en = entries.remove(id) ?: return
        calls += "remove ${en.group} delete=$deletePayload"
        if (deletePayload) payloadRoot.resolve("g-${en.group}").deleteRecursively()
    }
    override fun setSeeding(id: Long, on: Boolean) { e(id).seeding = on; calls += "seeding $id $on" }
    override fun setLimits(downBps: Int, upBps: Int) {}
    override fun setLan(on: Boolean) {}
    override fun openFile(id: Long, index: Int): TransferSource {
        val en = e(id)
        if (progress[en.group]?.get(index) != lengths[index]) throw TorrentException(FtError.NOT_COMPLETE, -12, "not complete")
        val b = content[en.group]?.get(index) ?: throw TorrentException(FtError.NOT_COMPLETE, -12, "gone")
        val ch = Channels.newChannel(b.inputStream())
        return object : TransferSource { override val size = b.size.toLong(); override val channel = ch; override fun close() = ch.close() }
    }
    override fun close() {}
}
