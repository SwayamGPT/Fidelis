package com.fidelis.acquisition

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.jsonArray
import java.io.File
import java.net.InetSocketAddress
import java.net.URLDecoder
import java.util.UUID

/**
 * In-process stand-in for slskd's REST API v0, enough to drive C1 in CI: searches complete
 * after one poll; downloads move Queued -> InProgress -> Completed at [bytesPerSecond];
 * cancel works; re-enqueuing a cancelled file resumes from where it stopped.
 */
class FakeSlskd(
    private val downloadsDir: File,
    private val responses: List<SearchResponse>,
    /** remote filename -> local file served as its content */
    private val content: Map<String, File>,
    private val apiKey: String = "test-key",
    private val bytesPerSecond: Long = 1_000_000,
    private val loggedIn: Boolean = true,
) : AutoCloseable {
    private val json = Json { encodeDefaults = true }
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    val url get() = "http://127.0.0.1:${server.address.port}"
    private val searches = mutableMapOf<String, Int>() // id -> polls
    private val searchText = mutableMapOf<String, String>()

    private inner class Xfer(val id: String, val user: String, val filename: String, val size: Long, val startOffset: Long) {
        val started = System.nanoTime()
        var cancelledAt: Long? = null
        var finished = false
        fun bytes(): Long {
            val ms = (System.nanoTime() - started) / 1_000_000 - 100 // 100 ms "queued"
            if (ms <= 0) return startOffset
            return minOf(size, startOffset + ms * bytesPerSecond / 1000)
        }
        fun snapshot(): Transfer {
            val b = cancelledAt ?: bytes()
            val state = when {
                cancelledAt != null -> "Completed, Cancelled"
                b >= size -> { if (!finished) complete(); "Completed, Succeeded" }
                (System.nanoTime() - started) / 1_000_000 < 100 -> "Queued, Remotely"
                else -> "InProgress"
            }
            return Transfer(id, user, filename, size, startOffset, state, b, 100.0 * b / size, bytesPerSecond.toDouble())
        }
        private fun complete() {
            finished = true
            val dest = localPathFor(downloadsDir, filename)
            dest.parentFile.mkdirs()
            content.getValue(filename).copyTo(dest, overwrite = true)
        }
    }

    private val transfers = mutableListOf<Xfer>()
    var requests = 0; private set

    init {
        server.createContext("/api/v0/") { ex -> synchronized(this) { handle(ex) } }
        server.start()
    }

    private fun reply(ex: HttpExchange, code: Int, body: String = "") {
        val bytes = body.toByteArray()
        ex.responseHeaders.add("Content-Type", "application/json")
        ex.sendResponseHeaders(code, if (bytes.isEmpty()) -1 else bytes.size.toLong())
        if (bytes.isNotEmpty()) ex.responseBody.use { it.write(bytes) }
        ex.close()
    }

    private fun handle(ex: HttpExchange) {
        requests++
        if (ex.requestHeaders.getFirst("X-API-Key") != apiKey) return reply(ex, 401, "{\"error\":\"unauthorized\"}")
        val path = ex.requestURI.rawPath.removePrefix("/api/v0/").split('/').map { URLDecoder.decode(it, Charsets.UTF_8) }
        val body = ex.requestBody.readBytes().decodeToString()
        when {
            path == listOf("application") ->
                reply(ex, 200, """{"version":{"full":"0.0.0-fake"},"server":{"state":"${if (loggedIn) "Connected, LoggedIn" else "Disconnected"}","isConnected":$loggedIn,"isLoggedIn":$loggedIn}}""")
            path == listOf("searches") && ex.requestMethod == "POST" -> {
                val o = Json.parseToJsonElement(body).jsonObject
                val id = o["id"]!!.jsonPrimitive.content
                searches[id] = 0; searchText[id] = o["searchText"]!!.jsonPrimitive.content
                reply(ex, 200, json.encodeToString(Search(id, searchText[id]!!, "InProgress", false)))
            }
            path.size == 2 && path[0] == "searches" && ex.requestMethod == "GET" -> {
                val n = searches.merge(path[1], 1, Int::plus)!!
                val done = n >= 1
                reply(ex, 200, json.encodeToString(Search(path[1], searchText[path[1]] ?: "", if (done) "Completed, TimedOut" else "InProgress", done,
                    responses.size, responses.sumOf { it.files.size })))
            }
            path.size == 2 && path[0] == "searches" && ex.requestMethod == "DELETE" -> reply(ex, 204)
            path.size == 3 && path[0] == "searches" && path[2] == "responses" -> reply(ex, 200, json.encodeToString(responses))
            path.size == 3 && path[0] == "transfers" && path[1] == "downloads" && ex.requestMethod == "POST" -> {
                val user = path[2]
                for (f in Json.parseToJsonElement(body).jsonArray) {
                    val name = f.jsonObject["filename"]!!.jsonPrimitive.content
                    val size = f.jsonObject["size"]!!.jsonPrimitive.content.toLong()
                    val prev = transfers.lastOrNull { it.user == user && it.filename == name }
                    val offset = prev?.cancelledAt ?: 0
                    transfers += Xfer(UUID.randomUUID().toString(), user, name, size, offset)
                }
                reply(ex, 201)
            }
            path == listOf("transfers", "downloads") && ex.requestMethod == "GET" -> {
                val list = transfers.groupBy { it.user }.map { (u, xs) ->
                    UserTransfers(u, xs.groupBy { it.filename.substringBeforeLast('\\') }.map { (d, fs) -> TransferDirectory(d, fs.map { it.snapshot() }) })
                }
                reply(ex, 200, json.encodeToString(list))
            }
            path.size == 4 && path[0] == "transfers" && path[1] == "downloads" && ex.requestMethod == "DELETE" -> {
                val x = transfers.firstOrNull { it.user == path[2] && it.id == path[3] } ?: return reply(ex, 404)
                if (x.cancelledAt == null && !x.snapshot().isCompleted) x.cancelledAt = x.bytes()
                reply(ex, 204)
            }
            else -> reply(ex, 404, "{\"error\":\"no route ${ex.requestMethod} ${path.joinToString("/")}\"}")
        }
    }

    override fun close() = server.stop(0)
}
