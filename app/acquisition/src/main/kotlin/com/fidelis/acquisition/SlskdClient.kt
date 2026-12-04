package com.fidelis.acquisition

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.UUID

// ---- slskd REST API v0 models (only the fields Fidelis uses; unknown fields are ignored) ----

@Serializable
data class SlskdServerState(val state: String = "", val isConnected: Boolean = false, val isLoggedIn: Boolean = false)

@Serializable
data class SlskdApplication(val version: SlskdVersion? = null, val server: SlskdServerState = SlskdServerState())

@Serializable
data class SlskdVersion(val full: String? = null, val current: String? = null)

@Serializable
data class SearchRequest(
    val id: String,
    val searchText: String,
    val searchTimeout: Int = 15_000,
    val responseLimit: Int = 100,
    val fileLimit: Int = 10_000,
    val filterResponses: Boolean = true,
    val minimumResponseFileCount: Int = 1,
)

@Serializable
data class Search(
    val id: String,
    val searchText: String = "",
    val state: String = "",
    val isComplete: Boolean = false,
    val responseCount: Int = 0,
    val fileCount: Int = 0,
)

@Serializable
data class SearchFile(
    val filename: String,
    val size: Long,
    val extension: String? = null,
    val bitDepth: Int? = null,
    val sampleRate: Int? = null,
    val bitRate: Int? = null,
    /** Duration in seconds, when the sharer's client reports it. */
    val length: Int? = null,
    val isLocked: Boolean = false,
)

@Serializable
data class SearchResponse(
    val username: String,
    val files: List<SearchFile> = emptyList(),
    val hasFreeUploadSlot: Boolean = false,
    val queueLength: Long = 0,
    val uploadSpeed: Long = 0,
    val lockedFiles: List<SearchFile> = emptyList(),
)

@Serializable
data class EnqueueFile(val filename: String, val size: Long)

@Serializable
data class Transfer(
    val id: String,
    val username: String,
    val filename: String,
    val size: Long = 0,
    val startOffset: Long = 0,
    val state: String = "",
    val bytesTransferred: Long = 0,
    val percentComplete: Double = 0.0,
    val averageSpeed: Double = 0.0,
    val placeInQueue: Int? = null,
    val exception: String? = null,
) {
    val isCompleted get() = state.startsWith("Completed")
    val succeeded get() = state == "Completed, Succeeded"
}

@Serializable
data class TransferDirectory(val directory: String, val files: List<Transfer> = emptyList())

@Serializable
data class UserTransfers(val username: String, val directories: List<TransferDirectory> = emptyList())

class SlskdException(val status: Int, message: String) : RuntimeException(message)

/**
 * Minimal slskd client. slskd must listen on localhost only (architecture: "slskd listens on
 * localhost only"); the API key is sent in `X-API-Key` and never logged.
 */
class SlskdClient(baseUrl: String, private val apiKey: String?, private val timeout: Duration = Duration.ofSeconds(20)) {
    private val base = baseUrl.trimEnd('/') + "/api/v0"
    private val http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build()
    val json = Json { ignoreUnknownKeys = true; explicitNulls = false; encodeDefaults = true }

    private fun req(path: String) = HttpRequest.newBuilder(URI.create(base + path)).timeout(timeout).apply {
        if (!apiKey.isNullOrEmpty()) header("X-API-Key", apiKey)
        header("Accept", "application/json")
    }

    private fun send(r: HttpRequest, okStatuses: Set<Int> = setOf(200, 201, 204)): String {
        val resp = http.send(r, HttpResponse.BodyHandlers.ofString())
        if (resp.statusCode() !in okStatuses) {
            throw SlskdException(resp.statusCode(), "${r.method()} ${r.uri().path} -> HTTP ${resp.statusCode()}: ${resp.body().take(300)}")
        }
        return resp.body()
    }

    private fun get(path: String) = send(req(path).GET().build())
    private fun post(path: String, body: String) =
        send(req(path).header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body)).build())
    private fun delete(path: String) = send(req(path).DELETE().build())

    private fun enc(s: String) = URLEncoder.encode(s, Charsets.UTF_8).replace("+", "%20")

    fun application(): SlskdApplication = json.decodeFromString(get("/application"))

    fun startSearch(text: String, timeoutMs: Int = 15_000): Search =
        json.decodeFromString(post("/searches", json.encodeToString(SearchRequest(UUID.randomUUID().toString(), text, timeoutMs))))

    fun search(id: String): Search = json.decodeFromString(get("/searches/${enc(id)}"))
    fun searchResponses(id: String): List<SearchResponse> = json.decodeFromString(get("/searches/${enc(id)}/responses"))
    fun deleteSearch(id: String) { delete("/searches/${enc(id)}") }

    fun enqueue(username: String, files: List<EnqueueFile>) {
        post("/transfers/downloads/${enc(username)}", json.encodeToString(files))
    }

    fun downloads(): List<UserTransfers> = json.decodeFromString(get("/transfers/downloads"))

    fun download(username: String, id: String): Transfer =
        json.decodeFromString(get("/transfers/downloads/${enc(username)}/${enc(id)}"))

    /** Cancels a transfer. With [remove] the (completed) record is also removed from slskd's list. */
    fun cancel(username: String, id: String, remove: Boolean = false) {
        delete("/transfers/downloads/${enc(username)}/${enc(id)}?remove=$remove")
    }

    /** Finds the newest transfer record for (username, remote filename). */
    fun findTransfer(username: String, filename: String): Transfer? =
        downloads().filter { it.username == username }
            .flatMap { u -> u.directories.flatMap { it.files } }
            .lastOrNull { it.filename == filename }
}

/** slskd saves `user\\path\\Album\\01 x.flac` as `<downloads>/Album/01 x.flac`. */
fun localPathFor(downloadsDir: java.io.File, remoteFilename: String): java.io.File {
    val parts = remoteFilename.split('\\', '/').filter { it.isNotEmpty() }
    val name = parts.last()
    val dir = if (parts.size >= 2) parts[parts.size - 2] else ""
    return if (dir.isEmpty()) java.io.File(downloadsDir, name) else java.io.File(java.io.File(downloadsDir, dir), name)
}

