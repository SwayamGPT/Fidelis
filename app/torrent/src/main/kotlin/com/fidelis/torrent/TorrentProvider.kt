package com.fidelis.torrent

import com.fidelis.acquisition.provider.AcquisitionProvider
import com.fidelis.acquisition.provider.AttemptId
import com.fidelis.acquisition.provider.CompletedTransfer
import com.fidelis.acquisition.provider.DownloadHandle
import com.fidelis.acquisition.provider.LookupResult
import com.fidelis.acquisition.provider.PayloadLostException
import com.fidelis.acquisition.provider.ProviderCapabilities
import com.fidelis.acquisition.provider.ProviderError
import com.fidelis.acquisition.provider.ProviderId
import com.fidelis.acquisition.provider.ProviderTaskId
import com.fidelis.acquisition.provider.ResolvedCandidate
import com.fidelis.acquisition.provider.SoulseekProvider.Companion.decode
import com.fidelis.acquisition.provider.SoulseekProvider.Companion.encode
import com.fidelis.acquisition.provider.TaskId
import com.fidelis.acquisition.provider.TerminalRecord
import com.fidelis.acquisition.provider.TransferEvent
import com.fidelis.acquisition.provider.TransferSource
import com.fidelis.library.db.LibraryDatabase
import com.fidelis.library.db.Provider_tasks
import com.fidelis.library.db.Transfer_groups
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.io.File
import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * BitTorrent behind the provider boundary (experimental, off by default).
 *
 * - A **transfer group** is one torrent: its info-hash, its private payload directory (`g-<group>`,
 *   created and written only by the Rust storage layer), the selection and seeding. Journalled in
 *   `transfer_groups`: PREPARING → ENGINE_CREATED → ACTIVE.
 * - A **coordinator task** is one file of a group: `ProviderTaskId = "<group>|<file index>"`, the same
 *   for every attempt; attempts are told apart by [AttemptId] (`provider_tasks`).
 * - Completed files are never copied or opened by path here: [openCompleted] hands the importer a
 *   fresh OS handle from the engine. The payload stays in place for seeding ([release] keeps it).
 */
class TorrentProvider(
    private val db: LibraryDatabase,
    private val engine: TorrentEngine,
    /** The engine's payload root (Rust owns everything inside; Kotlin only lists and removes orphans). */
    private val payloadRoot: File,
    private val clock: () -> Long = System::currentTimeMillis,
    private val newGroupId: () -> String = { UUID.randomUUID().toString() },
    /** Most files a group may select (plan: 200). */
    private val maxSelectedFiles: Int = 200,
) : AcquisitionProvider {
    override val id = ProviderId(ID)
    override val capabilities = ProviderCapabilities(search = false, fileSelection = true, resume = true, seeding = true)

    private val q get() = db.acquisitionQueries
    private val engineIds = ConcurrentHashMap<String, Long>()
    private val flows = ConcurrentHashMap<String, MutableStateFlow<TransferEvent>>()

    // ---- groups ----------------------------------------------------------------------------------

    /**
     * Adds a torrent (bytes of a `.torrent`, or a magnet) as a new group with nothing selected yet;
     * tasks select their files with [download]. Journalled before the engine sees it.
     */
    fun addGroup(torrent: ByteArray?, magnet: String?, title: String?, seeding: Boolean): String {
        require((torrent != null) != (magnet != null)) { "exactly one of torrent or magnet" }
        val gid = newGroupId()
        q.insertGroup(gid, torrent, magnet, title, "[]", if (seeding) 1 else 0, clock(), clock())
        create(q.groupById(gid).executeAsOne())
        return gid
    }

    /** The files of a group as Fidelis validated them (for the Add sheet). */
    fun files(groupId: String): List<TorrentFile> = engine.metadata(engineId(groupId)).files

    fun group(groupId: String): Transfer_groups? = q.groupById(groupId).executeAsOneOrNull()
    fun groups(): List<Transfer_groups> = q.allGroups().executeAsList()

    fun status(groupId: String): TorrentStatus? = engineIds[groupId]?.let { runCatching { engine.status(it) }.getOrNull() }

    fun setSeeding(groupId: String, on: Boolean) {
        q.setGroupSeeding(if (on) 1 else 0, clock(), groupId)
        engineIds[groupId]?.let { id -> if (complete(groupId)) engine.setSeeding(id, on) }
    }

    /**
     * Seeding allowed by the platform (Android: only while Fidelis is open or a download job runs).
     * When false, every complete group is paused; when true, groups with seeding on resume.
     */
    fun setSeedingAllowed(allowed: Boolean) {
        for (g in groups()) {
            val id = engineIds[g.group_id] ?: continue
            if (!complete(g.group_id)) continue
            runCatching { engine.setSeeding(id, allowed && g.seeding == 1L) }
        }
    }

    /**
     * Removes a group. Allowed only when every task in it is finished (imported or cancelled) and
     * seeding has stopped; the payload is deleted only with [deletePayload].
     */
    fun removeGroup(groupId: String, deletePayload: Boolean) {
        val g = q.groupById(groupId).executeAsOneOrNull() ?: return
        check(g.seeding == 0L) { "stop seeding first" }
        val open = q.providerTasksOfGroup(groupId).executeAsList().filter { it.state != "FINISHED" }
        check(open.isEmpty()) { "${open.size} file(s) of this torrent are still transferring" }
        engineIds.remove(groupId)?.let { engine.remove(it, deletePayload) }
        if (deletePayload) deleteDir(payloadRoot.resolve(dirName(groupId)))
        q.deleteGroup(groupId)
    }

    /** Selects a file that is not an import task (the album's artwork, fetched as its cover). */
    fun selectExtra(groupId: String, index: Int) {
        val g = q.groupById(groupId).executeAsOneOrNull() ?: return
        val sel = selectionOf(g)
        if (index !in sel) setSelection(groupId, sel + index)
    }

    fun fileComplete(groupId: String, index: Int): Boolean = status(groupId)?.fileComplete(index) == true

    /** A fresh owned handle of a completed file of the group (for the cover). */
    fun openFile(groupId: String, index: Int): TransferSource = engine.openFile(engineId(groupId), index)

    /** Drops a group nobody picked anything from (e.g. an Add sheet that was cancelled). */
    fun removeGroupNow(groupId: String) {
        check(q.providerTasksOfGroup(groupId).executeAsList().isEmpty()) { "files of this torrent were already picked" }
        engineIds.remove(groupId)?.let { engine.remove(it, true) }
        deleteDir(payloadRoot.resolve(dirName(groupId)))
        q.deleteGroup(groupId)
    }

    private fun create(g: Transfer_groups) {
        val selection = selectionOf(g)
        val resume = g.state != "PREPARING"
        val bytes = g.torrent
        val magnet = g.magnet
        val id = when {
            bytes != null -> engine.addTorrent(g.group_id, bytes, selection, resume)
            magnet != null -> engine.addMagnet(g.group_id, magnet, selection)
            else -> error("group ${g.group_id} has neither torrent nor magnet")
        }
        engineIds[g.group_id] = id
        if (g.state == "PREPARING") q.setGroupState("ENGINE_CREATED", clock(), g.group_id)
        if (bytes == null || g.info_hash == null) {
            // Keep the metadata (for a magnet, so a restart can re-add it without the swarm).
            val m = engine.metadata(id)
            q.setGroupTorrent(bytes ?: m.torrent, m.infoHash, g.title ?: m.name, clock(), g.group_id)
        }
        q.setGroupState("ACTIVE", clock(), g.group_id)
    }

    private fun engineId(groupId: String): Long = engineIds[groupId] ?: throw IllegalStateException("group $groupId is not loaded")

    private fun complete(groupId: String): Boolean {
        val g = q.groupById(groupId).executeAsOneOrNull() ?: return false
        val st = status(groupId) ?: return false
        return selectionOf(g).all { st.fileComplete(it) }
    }

    private fun setSelection(groupId: String, selection: List<Int>) {
        require(selection.size <= maxSelectedFiles) { "a torrent may select at most $maxSelectedFiles files" }
        val sorted = selection.distinct().sorted()
        val id = engineId(groupId)
        q.setGroupSelection(sorted.joinToString(",", "[", "]"), clock(), groupId)
        engineIds[groupId] = engine.selectFiles(id, sorted)
    }

    // ---- startup reconciliation (plan step 6, transfer groups matrix) -----------------------------

    data class ReconcileReport(val adopted: Int, val readded: Int, val recreated: Int, val removedEngine: Int, val removedDirs: Int, val failedGroups: Int)

    /**
     * Brings the journal, the engine and the payload directories into agreement. Deterministic and
     * idempotent: run it on every start, after `import_steps` and `tag_rewrites` were reconciled.
     */
    fun reconcile(): ReconcileReport {
        var adopted = 0; var readded = 0; var recreated = 0; var removedEngine = 0; var removedDirs = 0; var failed = 0
        val inEngine = engine.groups().associateBy { it.group }
        val journal = groups().associateBy { it.group_id }
        for (g in journal.values) {
            val e = inEngine[g.group_id]
            val dir = payloadRoot.resolve(dirName(g.group_id))
            val dirPresent = Files.isDirectory(dir.toPath(), LinkOption.NOFOLLOW_LINKS)
            when {
                e != null && dirPresent && g.state != "PREPARING" -> { engineIds[g.group_id] = e.engineId; adopted++ }
                e != null && g.state == "PREPARING" -> {
                    engineIds[g.group_id] = e.engineId
                    q.setGroupState("ENGINE_CREATED", clock(), g.group_id)
                    create(q.groupById(g.group_id).executeAsOne()); adopted++
                }
                e == null && dirPresent && g.state == "PREPARING" -> {
                    // Nothing can have been downloaded before ACTIVE: start creation again from scratch.
                    deleteDir(dir); create(g); recreated++
                }
                e == null && dirPresent -> {
                    if (g.torrent != null) { create(g); readded++ } // resume: the engine rechecks every piece
                    else { deleteDir(dir); q.setGroupState("PREPARING", clock(), g.group_id); create(q.groupById(g.group_id).executeAsOne()); recreated++ }
                }
                e != null -> {
                    // Engine entry without its directory: drop the entry and re-create with a fresh directory.
                    engine.remove(e.engineId, false); removedEngine++
                    q.setGroupState("PREPARING", clock(), g.group_id)
                    create(q.groupById(g.group_id).executeAsOne()); recreated++
                }
                else -> {
                    if (g.state != "PREPARING") {
                        for (t in q.providerTasksOfGroup(g.group_id).executeAsList().filter { it.state != "FINISHED" }) {
                            finish(t, TerminalRecord.Failed(ProviderError(true, "torrent data was lost; retry to download again", ProviderError.PAYLOAD_LOST)))
                        }
                        failed++
                    }
                    q.deleteGroup(g.group_id)
                }
            }
        }
        for (e in inEngine.values) if (e.group !in journal) { runCatching { engine.remove(e.engineId, true) }; removedEngine++ }
        payloadRoot.listFiles()?.forEach { f ->
            val gid = f.name.removePrefix("g-")
            if (f.name.startsWith("g-") && UUID_RE.matches(gid) && gid !in journal) { deleteDir(f); removedDirs++ }
        }
        return ReconcileReport(adopted, readded, recreated, removedEngine, removedDirs, failed)
    }

    // ---- provider contract ------------------------------------------------------------------------

    override fun download(taskId: TaskId, attempt: AttemptId, candidate: ResolvedCandidate): DownloadHandle {
        val gid = requireNotNull(candidate.groupId) { "a torrent candidate names its group" }
        val index = requireNotNull(candidate.fileIndex) { "a torrent candidate names its file" }
        val pid = "$gid|$index"
        // Persisted first; a crash after this line finds the attempt with lookup.
        q.insertProviderTask(taskId.value, attempt.number.toLong(), id.value, pid, candidate.size, null, clock())
        val row = q.providerTask(taskId.value, attempt.number.toLong()).executeAsOne()
        if (row.state == "STARTING") start(row)
        return handleOf(attempt, refresh(q.providerTask(taskId.value, attempt.number.toLong()).executeAsOne()))
    }

    override fun reattach(taskId: TaskId, attempt: AttemptId): DownloadHandle? {
        val row = q.providerTask(taskId.value, attempt.number.toLong()).executeAsOneOrNull() ?: return null
        if (row.state == "STARTING") start(row)
        return handleOf(attempt, refresh(q.providerTask(taskId.value, attempt.number.toLong()).executeAsOne()))
    }

    /** Selects the file (a retry rechecks its pieces and fetches the bad ones). */
    private fun start(row: Provider_tasks) {
        val (gid, index) = split(row.provider_task_id)
        val g = q.groupById(gid).executeAsOneOrNull()
        if (g == null) { finish(row, TerminalRecord.Failed(ProviderError(false, "the torrent was removed"))); return }
        val sel = selectionOf(g)
        if (index !in sel) setSelection(gid, sel + index)
        else engineIds[gid]?.let { id -> runCatching { engine.resume(id) } }
        q.setProviderTaskState("RUNNING", null, clock(), row.task_id, row.attempt_no)
    }

    override fun pause(taskId: TaskId) {
        val row = q.latestProviderTask(taskId.value).executeAsOneOrNull()?.takeIf { it.state == "RUNNING" } ?: return
        engineIds[split(row.provider_task_id).first]?.let { runCatching { engine.pause(it) } }
    }

    override fun resume(taskId: TaskId) {
        val row = q.latestProviderTask(taskId.value).executeAsOneOrNull()?.takeIf { it.state == "RUNNING" } ?: return
        engineIds[split(row.provider_task_id).first]?.let { runCatching { engine.resume(it) } }
    }

    /** Deselects the file and deletes nothing shared (boundary pieces stay in the group's `parts/`). */
    override fun cancel(taskId: TaskId) {
        val row = q.latestProviderTask(taskId.value).executeAsOneOrNull() ?: return
        val (gid, index) = split(row.provider_task_id)
        val others = q.providerTasksOfGroup(gid).executeAsList().any { it.task_id != row.task_id && it.state != "FINISHED" && split(it.provider_task_id).second == index }
        val g = q.groupById(gid).executeAsOneOrNull()
        if (g != null && !others && engineIds.containsKey(gid)) runCatching { setSelection(gid, selectionOf(g) - index) }
        if (row.state != "FINISHED") finish(row, TerminalRecord.Cancelled)
    }

    /** Torrent payloads stay for seeding; nothing is released here (the group is removed explicitly). */
    override fun release(taskId: TaskId) {}

    override fun lookup(taskId: TaskId): LookupResult {
        val row = try { q.latestProviderTask(taskId.value).executeAsOneOrNull() } catch (e: Exception) {
            return LookupResult.Unavailable("provider journal unreadable: ${e.message}")
        } ?: return LookupResult.NotFound
        val r = try { refresh(row) } catch (e: Exception) { return LookupResult.Unavailable("provider journal damaged: ${e.message}") }
        val pid = ProviderTaskId(r.provider_task_id)
        val n = r.attempt_no.toInt()
        return when (r.state) {
            "STARTING" -> LookupResult.Starting(pid, n)
            "RUNNING" -> LookupResult.Running(pid, n)
            else -> LookupResult.Finished(pid, n, decode(r.terminal ?: return LookupResult.Unavailable("finished without a terminal record")))
        }
    }

    override fun openCompleted(taskId: TaskId, attempt: AttemptId): TransferSource {
        val row = q.providerTask(taskId.value, attempt.number.toLong()).executeAsOneOrNull() ?: throw PayloadLostException("no such attempt")
        val term = row.terminal?.let(::decode)
        if (term !is TerminalRecord.Completed) throw PayloadLostException("attempt is not completed")
        val (gid, index) = split(row.provider_task_id)
        val src = try {
            engine.openFile(engineId(gid), index)
        } catch (e: Exception) {
            lost(row, "completed file is no longer available: ${e.message}")
        }
        if (src.size != term.expectedSize) { src.close(); lost(row, "completed file changed size") }
        return src
    }

    /** Durable correction first (lookup never keeps returning a stale Completed), then the event. */
    private fun lost(row: Provider_tasks, why: String): Nothing {
        val rec = TerminalRecord.Failed(ProviderError(true, why, ProviderError.PAYLOAD_LOST))
        q.setProviderTaskState("FINISHED", encode(rec), clock(), row.task_id, row.attempt_no)
        flows[AttemptId(TaskId(row.task_id), row.attempt_no.toInt()).text]?.value = TransferEvent.Failed(rec.error)
        throw PayloadLostException(why)
    }

    /** Current progress of the latest attempt (null when unknown). */
    override fun progress(taskId: TaskId): TransferEvent? = q.latestProviderTask(taskId.value).executeAsOneOrNull()
        ?.let { flows[AttemptId(taskId, it.attempt_no.toInt()).text]?.value }

    /** Polls every running task (call at 1 Hz while any is active). */
    fun poll() {
        for (g in groups()) for (t in q.providerTasksOfGroup(g.group_id).executeAsList()) if (t.state == "RUNNING") runCatching { refresh(t) }
    }

    // ---- internals --------------------------------------------------------------------------------

    private fun refresh(row: Provider_tasks): Provider_tasks {
        if (row.state != "RUNNING") return row
        val (gid, index) = split(row.provider_task_id)
        val eid = engineIds[gid] ?: return row
        val st = try { engine.status(eid) } catch (e: TorrentException) {
            if (e.error == FtError.NOT_FOUND) return row
            finish(row, TerminalRecord.Failed(e.toProviderError())); return q.providerTask(row.task_id, row.attempt_no).executeAsOne()
        }
        val key = AttemptId(TaskId(row.task_id), row.attempt_no.toInt()).text
        when {
            st.fileComplete(index) -> {
                // Piece-verified by the engine; the terminal record is journalled before it is announced.
                finish(row, TerminalRecord.Completed(ProviderTaskId(row.provider_task_id), index, st.fileLengths[index], clock()))
                val g = q.groupById(gid).executeAsOneOrNull()
                if (g != null && selectionOf(g).all { st.fileComplete(it) } && g.seeding == 0L) runCatching { engine.setSeeding(eid, false) }
            }
            st.error != null -> finish(row, TerminalRecord.Failed(ProviderError(true, st.error)))
            else -> flows.getOrPut(key) { MutableStateFlow(TransferEvent.Queued(null)) }.value =
                if (st.paused) TransferEvent.Paused("paused")
                else TransferEvent.Progress(st.fileProgress.getOrElse(index) { 0 }, st.fileLengths.getOrNull(index), st.downBps, st.peers)
        }
        return q.providerTask(row.task_id, row.attempt_no).executeAsOne()
    }

    private fun finish(row: Provider_tasks, rec: TerminalRecord) {
        q.setProviderTaskState("FINISHED", encode(rec), clock(), row.task_id, row.attempt_no)
        val a = AttemptId(TaskId(row.task_id), row.attempt_no.toInt())
        flows.getOrPut(a.text) { MutableStateFlow(TransferEvent.Queued(null)) }.value = event(a, row, rec)
    }

    private fun event(a: AttemptId, row: Provider_tasks, t: TerminalRecord): TransferEvent = when (t) {
        is TerminalRecord.Completed -> TransferEvent.Completed(CompletedTransfer(a.task, a, ProviderTaskId(row.provider_task_id), t.expectedSize))
        is TerminalRecord.Failed -> TransferEvent.Failed(t.error)
        TerminalRecord.Cancelled -> TransferEvent.Cancelled
    }

    private fun handleOf(attempt: AttemptId, row: Provider_tasks): DownloadHandle {
        val flow = flows.getOrPut(attempt.text) { MutableStateFlow(TransferEvent.Queued(null)) }
        row.terminal?.let(::decode)?.let { flow.value = event(attempt, row, it) }
        return DownloadHandle(ProviderTaskId(row.provider_task_id), attempt, flow as StateFlow<TransferEvent>)
    }

    private fun split(pid: String): Pair<String, Int> = pid.substringBeforeLast('|') to pid.substringAfterLast('|').toInt()

    private fun selectionOf(g: Transfer_groups): List<Int> =
        g.selection.trim('[', ']').split(',').mapNotNull { it.trim().toIntOrNull() }

    /** Removes a directory tree without following links (a link is removed, never its target). */
    private fun deleteDir(dir: File) {
        val root = dir.toPath()
        if (!Files.exists(root, LinkOption.NOFOLLOW_LINKS)) return
        require(root.toAbsolutePath().normalize().startsWith(payloadRoot.toPath().toAbsolutePath().normalize())) { "outside the payload root" }
        if (!Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) { Files.delete(root); return }
        Files.walkFileTree(root, object : SimpleFileVisitor<Path>() {
            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult { Files.delete(file); return FileVisitResult.CONTINUE }
            override fun postVisitDirectory(d: Path, exc: IOException?): FileVisitResult { Files.delete(d); return FileVisitResult.CONTINUE }
        })
    }

    companion object {
        const val ID = "torrent"
        private val UUID_RE = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
        fun dirName(groupId: String) = "g-$groupId"
    }
}
