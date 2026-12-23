package com.fidelis.acquisition.provider

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import java.io.Closeable
import java.nio.channels.ReadableByteChannel

/**
 * The boundary between Fidelis and anything that fetches bytes (Soulseek today, BitTorrent later).
 * A provider supplies bytes and transfer metadata. It never establishes audio identity, quality
 * or library integrity: Fidelis inspects, verifies and owns every file it imports.
 */
interface AcquisitionProvider {
    val id: ProviderId
    val capabilities: ProviderCapabilities

    /**
     * Starts attempt [attempt] of coordinator task [taskId]. Idempotent per attempt: calling it again
     * with the same [AttemptId] returns the existing provider task. The provider persists
     * `taskId → attempts` itself before it starts transferring.
     */
    fun download(taskId: TaskId, attempt: AttemptId, candidate: ResolvedCandidate): DownloadHandle

    /** After a restart: re-attaches to the journalled attempt; null if the provider no longer has it. */
    fun reattach(taskId: TaskId, attempt: AttemptId): DownloadHandle?

    /** Only if [ProviderCapabilities.resume]. */
    fun pause(taskId: TaskId) {}
    fun resume(taskId: TaskId) {}

    /** Stops the task. What is deleted is provider-specific (Soulseek: its own partial file). */
    fun cancel(taskId: TaskId)

    /** After the coordinator journalled `handed_over`: releases provider-owned completed data. */
    fun release(taskId: TaskId)

    /** The provider's own durable answer about the **latest** attempt of [taskId]. */
    fun lookup(taskId: TaskId): LookupResult

    /**
     * Opens a fresh, validated read handle of a completed attempt's file. The caller owns it and closes
     * it. If the file is gone or invalid, the attempt's terminal record is rewritten to
     * `Failed(PAYLOAD_LOST)` **before** this throws [PayloadLostException].
     */
    fun openCompleted(taskId: TaskId, attempt: AttemptId): TransferSource

    /** The latest progress of [taskId]'s current attempt, if known (not journalled). */
    fun progress(taskId: TaskId): TransferEvent? = null
}

@JvmInline value class ProviderId(val value: String)
@JvmInline value class TaskId(val value: String)

/** One try of a logical task. */
data class AttemptId(val task: TaskId, val number: Int) {
    val text get() = "${task.value}#$number"
}

/** A stable provider resource (a Soulseek user+path, a torrent file slot); attempts are told apart by [AttemptId]. */
data class ProviderTaskId(val value: String)

data class ProviderCapabilities(val search: Boolean, val fileSelection: Boolean, val resume: Boolean, val seeding: Boolean)

/** What the provider actually listed for a candidate (claims, never verified facts). For a torrent, [groupId] and [fileIndex] name the file slot. */
data class ResolvedCandidate(val user: String, val path: String, val size: Long, val extension: String?, val groupId: String? = null, val fileIndex: Int? = null)

/** A handle on one attempt. Completion is only the [TransferEvent.Completed] event. */
class DownloadHandle(val providerTaskId: ProviderTaskId, val attempt: AttemptId, val events: StateFlow<TransferEvent>)

sealed interface TransferEvent {
    data class Queued(val position: Int?) : TransferEvent
    data class Progress(val bytes: Long, val total: Long?, val rateBps: Long? = null, val peers: Int? = null) : TransferEvent
    data class Paused(val reason: String) : TransferEvent
    /** Terminal. Carries no file handle: the importer calls [AcquisitionProvider.openCompleted]. */
    data class Completed(val transfer: CompletedTransfer) : TransferEvent
    data class Failed(val error: ProviderError) : TransferEvent
    data object Cancelled : TransferEvent

    val terminal get() = this is Completed || this is Failed || this is Cancelled
}

data class CompletedTransfer(val taskId: TaskId, val attempt: AttemptId, val providerTaskId: ProviderTaskId, val expectedSize: Long)

data class ProviderError(val retryable: Boolean, val message: String, val reason: String? = null) {
    companion object { const val PAYLOAD_LOST = "PAYLOAD_LOST" }
}

/** The durable terminal record a provider journals before emitting a terminal event. */
sealed interface TerminalRecord {
    data class Completed(val providerTaskId: ProviderTaskId, val fileIndex: Int?, val expectedSize: Long, val completedAt: Long) : TerminalRecord
    data class Failed(val error: ProviderError) : TerminalRecord
    data object Cancelled : TerminalRecord
}

sealed interface LookupResult {
    /** Never created: the coordinator may call download (counts as attempt 0). */
    data object NotFound : LookupResult
    data class Starting(val id: ProviderTaskId, val attempt: Int) : LookupResult
    data class Running(val id: ProviderTaskId, val attempt: Int) : LookupResult
    data class Finished(val id: ProviderTaskId, val attempt: Int, val terminal: TerminalRecord) : LookupResult
    /** The provider journal is damaged or unreadable: pause and tell the user; never re-download blindly. */
    data class Unavailable(val reason: String) : LookupResult

    val attemptNumber: Int get() = when (this) {
        NotFound, is Unavailable -> 0
        is Starting -> attempt
        is Running -> attempt
        is Finished -> attempt
    }
}

/** An already-opened read capability of a completed file. Never a path to reopen. */
interface TransferSource : Closeable {
    val size: Long
    val channel: ReadableByteChannel
}

class PayloadLostException(message: String) : Exception(message)
