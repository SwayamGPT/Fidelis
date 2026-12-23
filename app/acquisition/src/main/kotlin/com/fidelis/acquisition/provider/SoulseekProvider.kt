package com.fidelis.acquisition.provider

import com.fidelis.acquisition.PeerNetwork
import com.fidelis.library.db.LibraryDatabase
import com.fidelis.library.db.Provider_tasks
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import java.io.File
import java.nio.channels.FileChannel
import java.nio.channels.ReadableByteChannel
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardOpenOption
import java.util.concurrent.ConcurrentHashMap

/**
 * Soulseek (the built-in client or slskd) behind the provider boundary. Its attempt records live in
 * `provider_tasks`: written before a transfer starts, and the terminal outcome is written before it
 * is announced. Poll-driven: [lookup] first brings the record up to date from the network.
 */
class SoulseekProvider(
    private val db: LibraryDatabase,
    private val net: PeerNetwork,
    private val clock: () -> Long = System::currentTimeMillis,
) : AcquisitionProvider {
    override val id = ProviderId("soulseek")
    override val capabilities = ProviderCapabilities(search = true, fileSelection = false, resume = false, seeding = false)

    private val q get() = db.acquisitionQueries
    private val flows = ConcurrentHashMap<String, MutableStateFlow<TransferEvent>>()

    private fun split(p: String) = p.substringBefore('|') to p.substringAfter('|')

    override fun download(taskId: TaskId, attempt: AttemptId, candidate: ResolvedCandidate): DownloadHandle {
        val pid = "${candidate.user}|${candidate.path}"
        // Persisted first: a crash after this line finds the attempt with lookup and never starts a second one.
        q.insertProviderTask(taskId.value, attempt.number.toLong(), id.value, pid, candidate.size, null, clock())
        val row = q.providerTask(taskId.value, attempt.number.toLong()).executeAsOne()
        if (row.state == "STARTING") {
            net.enqueue(candidate.user, candidate.path, candidate.size)
            q.setProviderTaskState("RUNNING", null, clock(), taskId.value, attempt.number.toLong())
        }
        return handleOf(taskId, attempt, refresh(q.providerTask(taskId.value, attempt.number.toLong()).executeAsOne()))
    }

    override fun reattach(taskId: TaskId, attempt: AttemptId): DownloadHandle? {
        val row = q.providerTask(taskId.value, attempt.number.toLong()).executeAsOneOrNull() ?: return null
        if (row.state == "STARTING") {
            // Recorded but never enqueued (a crash in between): enqueue now, once.
            val (user, path) = split(row.provider_task_id)
            net.enqueue(user, path, row.expected_size)
            q.setProviderTaskState("RUNNING", null, clock(), taskId.value, attempt.number.toLong())
        }
        return handleOf(taskId, attempt, refresh(q.providerTask(taskId.value, attempt.number.toLong()).executeAsOne()))
    }

    /** Network work stops (mobile data, user pause): the transfer is dropped, its partial file kept, and re-enqueued on resume. */
    override fun pause(taskId: TaskId) {
        val row = q.latestProviderTask(taskId.value).executeAsOneOrNull()?.takeIf { it.state == "RUNNING" } ?: return
        val (user, path) = split(row.provider_task_id)
        runCatching { net.cancel(user, path) }
        q.setProviderTaskState("STARTING", null, clock(), row.task_id, row.attempt_no)
    }

    override fun cancel(taskId: TaskId) {
        val row = q.latestProviderTask(taskId.value).executeAsOneOrNull() ?: return
        val (user, path) = split(row.provider_task_id)
        runCatching { net.cancel(user, path, remove = true) }
        if (row.state != "FINISHED") finish(row, TerminalRecord.Cancelled)
    }

    override fun release(taskId: TaskId) {
        val row = q.latestProviderTask(taskId.value).executeAsOneOrNull() ?: return
        val (user, path) = split(row.provider_task_id)
        row.local_path?.let { File(it).delete() }
        runCatching { net.cancel(user, path, remove = true) }
    }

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
        val row = q.providerTask(taskId.value, attempt.number.toLong()).executeAsOneOrNull()
            ?: throw PayloadLostException("no such attempt")
        val term = row.terminal?.let(::decode)
        if (term !is TerminalRecord.Completed) throw PayloadLostException("attempt is not completed")
        val path = row.local_path?.let { File(it).toPath() }
        val ok = path != null && Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) && Files.size(path) == term.expectedSize
        if (!ok) {
            // Durable correction first: lookup must never keep returning a stale Completed.
            val lost = TerminalRecord.Failed(ProviderError(true, "completed file missing or changed", ProviderError.PAYLOAD_LOST))
            q.setProviderTaskState("FINISHED", encode(lost), clock(), taskId.value, attempt.number.toLong())
            flows[attempt.text]?.value = TransferEvent.Failed(lost.error)
            throw PayloadLostException("completed file missing or changed")
        }
        val ch = FileChannel.open(path!!, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)
        return object : TransferSource {
            override val size = ch.size()
            override val channel: ReadableByteChannel = ch
            override fun close() = ch.close()
        }
    }

    /** Current progress of the latest attempt (null when unknown). */
    override fun progress(taskId: TaskId): TransferEvent? = q.latestProviderTask(taskId.value).executeAsOneOrNull()
        ?.let { flows[AttemptId(taskId, it.attempt_no.toInt()).text]?.value }

    // ---- internals -----------------------------------------------------------------------------

    /** Advances a RUNNING record from the network; returns the up-to-date row. */
    private fun refresh(row: Provider_tasks): Provider_tasks {
        if (row.state != "RUNNING") return row
        val (user, path) = split(row.provider_task_id)
        val t = net.transfer(user, path)
        if (t == null) {
            // The transfer was lost (e.g. the app restarted before the peer answered): ask again, at most every 30 s.
            if (clock() - row.updated_at > 30_000) { net.enqueue(user, path, row.expected_size); q.touchProviderTask(clock(), row.task_id, row.attempt_no) }
            return row
        }
        val key = AttemptId(TaskId(row.task_id), row.attempt_no.toInt()).text
        when {
            t.succeeded && t.localFile != null -> {
                val rec = TerminalRecord.Completed(ProviderTaskId(row.provider_task_id), null, row.expected_size, clock())
                q.transaction {
                    q.setProviderLocalPath(t.localFile.path, clock(), row.task_id, row.attempt_no)
                    q.setProviderTaskState("FINISHED", encode(rec), clock(), row.task_id, row.attempt_no)
                }
            }
            t.completed -> finish(row, TerminalRecord.Failed(ProviderError(true, "transfer ${t.state}")))
            else -> flows.getOrPut(key) { MutableStateFlow(TransferEvent.Queued(null)) }.value =
                if (t.bytes > 0) TransferEvent.Progress(t.bytes, t.size) else TransferEvent.Queued(t.state.substringAfter("#").substringBefore(")").toIntOrNull())
        }
        return q.providerTask(row.task_id, row.attempt_no).executeAsOne().also { emitTerminal(it) }
    }

    private fun finish(row: Provider_tasks, rec: TerminalRecord) {
        q.setProviderTaskState("FINISHED", encode(rec), clock(), row.task_id, row.attempt_no)
        emitTerminal(q.providerTask(row.task_id, row.attempt_no).executeAsOne())
    }

    private fun emitTerminal(row: Provider_tasks) {
        val term = row.terminal?.let(::decode) ?: return
        val a = AttemptId(TaskId(row.task_id), row.attempt_no.toInt())
        flows.getOrPut(a.text) { MutableStateFlow(TransferEvent.Queued(null)) }.value = event(a, row, term)
    }

    private fun event(a: AttemptId, row: Provider_tasks, t: TerminalRecord): TransferEvent = when (t) {
        is TerminalRecord.Completed -> TransferEvent.Completed(CompletedTransfer(a.task, a, ProviderTaskId(row.provider_task_id), t.expectedSize))
        is TerminalRecord.Failed -> TransferEvent.Failed(t.error)
        TerminalRecord.Cancelled -> TransferEvent.Cancelled
    }

    private fun handleOf(taskId: TaskId, attempt: AttemptId, row: Provider_tasks): DownloadHandle {
        val flow = flows.getOrPut(attempt.text) { MutableStateFlow(TransferEvent.Queued(null)) }
        row.terminal?.let(::decode)?.let { flow.value = event(attempt, row, it) }
        return DownloadHandle(ProviderTaskId(row.provider_task_id), attempt, flow as StateFlow<TransferEvent>)
    }

    companion object {
        private val json = Json { ignoreUnknownKeys = true }

        fun encode(t: TerminalRecord): String = when (t) {
            is TerminalRecord.Completed -> buildJsonObject { put("t", "completed"); put("pid", t.providerTaskId.value); put("size", t.expectedSize); put("at", t.completedAt); t.fileIndex?.let { put("index", it) } }
            is TerminalRecord.Failed -> buildJsonObject { put("t", "failed"); put("retryable", t.error.retryable); put("message", t.error.message); t.error.reason?.let { put("reason", it) } }
            TerminalRecord.Cancelled -> buildJsonObject { put("t", "cancelled") }
        }.toString()

        fun decode(s: String): TerminalRecord {
            val o = json.parseToJsonElement(s) as JsonObject
            fun str(k: String) = o[k]?.jsonPrimitive?.content
            return when (str("t")) {
                "completed" -> TerminalRecord.Completed(ProviderTaskId(str("pid")!!), str("index")?.toInt(), o["size"]!!.jsonPrimitive.long, o["at"]!!.jsonPrimitive.long)
                "failed" -> TerminalRecord.Failed(ProviderError(o["retryable"]!!.jsonPrimitive.boolean, str("message") ?: "", str("reason")))
                "cancelled" -> TerminalRecord.Cancelled
                else -> throw IllegalStateException("unknown terminal record")
            }
        }
    }
}
