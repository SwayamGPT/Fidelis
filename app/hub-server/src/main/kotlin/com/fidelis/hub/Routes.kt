package com.fidelis.hub

import com.fidelis.hub.api.ApiError
import com.fidelis.hub.api.DownloadRequest
import com.fidelis.hub.api.Health
import com.fidelis.hub.api.HubEvent
import com.fidelis.hub.api.HubJson
import com.fidelis.hub.api.PairRequest
import com.fidelis.hub.api.PairResponse
import com.fidelis.hub.api.Scopes
import com.fidelis.hub.api.SelectCandidate
import com.fidelis.hub.api.SnapshotDto
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.EntityTagVersion
import io.ktor.server.http.content.LocalFileContent
import io.ktor.http.content.versions
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.createApplicationPlugin
import io.ktor.server.application.createRouteScopedPlugin
import io.ktor.server.application.install
import io.ktor.server.plugins.BadRequestException
import io.ktor.server.plugins.autohead.AutoHeadResponse
import io.ktor.server.plugins.conditionalheaders.ConditionalHeaders
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.plugins.origin
import io.ktor.server.plugins.partialcontent.PartialContent
import io.ktor.server.plugins.statuspages.StatusPages
import io.ktor.server.request.receive
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.RouteSelector
import io.ktor.server.routing.RouteSelectorEvaluation
import io.ktor.server.routing.RoutingResolveContext
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.server.sse.SSE
import io.ktor.server.sse.sse
import io.ktor.util.AttributeKey
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.map

private val DeviceKey = AttributeKey<Device>("fidelis.device")
val ApplicationCall.device: Device get() = attributes[DeviceKey]
private fun ApplicationCall.clientKey() = request.origin.remoteAddress

private class ScopeConfig { var scope: String = ""; var auth: Auth? = null }

/** Bearer-token check for one scope. 401 without a valid token, 403 without the scope. */
private val RequireScope = createRouteScopedPlugin("RequireScope", ::ScopeConfig) {
    val scope = pluginConfig.scope
    val auth = pluginConfig.auth!!
    onCall { call ->
        if (auth.tokenFailures.blocked(call.clientKey())) { call.respond(HttpStatusCode.TooManyRequests, ApiError("rate_limited")); return@onCall }
        val dev = auth.authenticate(call.request.headers[HttpHeaders.Authorization], call.clientKey())
        when {
            dev == null -> {
                call.response.header(HttpHeaders.WWWAuthenticate, "Bearer")
                call.respond(HttpStatusCode.Unauthorized, ApiError("unauthorized"))
            }
            scope !in dev.scopes -> call.respond(HttpStatusCode.Forbidden, ApiError("forbidden", "token lacks scope $scope"))
            else -> call.attributes.put(DeviceKey, dev)
        }
    }
}

private class ScopeSelector(val scope: String) : RouteSelector() {
    override suspend fun evaluate(context: RoutingResolveContext, segmentIndex: Int) = RouteSelectorEvaluation.Transparent
    override fun toString() = "(scope $scope)"
}

private fun Route.scoped(scope: String, auth: Auth, build: Route.() -> Unit) {
    val child = createChild(ScopeSelector(scope))
    child.install(RequireScope) { this.scope = scope; this.auth = auth }
    child.build()
}

/** Small JSON bodies only. */
private val BodyLimit = createApplicationPlugin("BodyLimit") {
    onCall { call ->
        val len = call.request.headers[HttpHeaders.ContentLength]?.toLongOrNull()
        if (len != null && len > 64 * 1024) call.respond(HttpStatusCode.PayloadTooLarge, ApiError("too_large"))
    }
}

fun Application.hubModule(hub: Hub) {
    install(ContentNegotiation) { json(HubJson) }
    install(AutoHeadResponse)
    install(ConditionalHeaders)
    install(PartialContent)
    install(SSE)
    install(BodyLimit)
    install(StatusPages) {
        exception<BadRequestException> { call, e -> call.respond(HttpStatusCode.BadRequest, ApiError("bad_request", e.message)) }
        exception<Throwable> { call, e ->
            Log.warn("request failed", "path" to call.request.local.uri, "error" to e.javaClass.simpleName)
            call.respond(HttpStatusCode.InternalServerError, ApiError("internal"))
        }
    }
    val auth = hub.auth

    routing {
        get("/health") {
            val problems = hub.problems + listOfNotNull(
                "music directory missing".takeIf { !hub.config.musicDir.isDirectory },
                "low disk space".takeIf { hub.diskFree() < 2L * 1024 * 1024 * 1024 },
            )
            call.respond(Health(if (problems.isEmpty()) "ok" else "degraded", hub.version, diskFreeBytes = hub.diskFree(), problems = problems))
        }

        post("/pair") {
            val req = call.receive<PairRequest>()
            when (val r = auth.pair(req.code, req.deviceName, call.clientKey())) {
                is PairResult.Paired -> {
                    Log.info("device paired", "device" to r.deviceId)
                    call.respond(PairResponse(r.deviceId, r.token, r.scopes.sorted(), hub.config.name))
                }
                PairResult.Invalid -> call.respond(HttpStatusCode.Unauthorized, ApiError("invalid_code"))
                PairResult.RateLimited -> call.respond(HttpStatusCode.TooManyRequests, ApiError("rate_limited"))
            }
        }

        scoped(Scopes.LIBRARY_READ, auth) {
            get("/library") { call.respond(hub.libraryDto()) }
            get("/tracks/{id}") {
                val t = call.parameters["id"]?.toLongOrNull()?.let(hub::track)
                if (t == null) call.respond(HttpStatusCode.NotFound, ApiError("not_found")) else call.respond(t)
            }
            get("/albums/{id}") {
                val a = call.parameters["id"]?.toLongOrNull()?.let(hub::album)
                if (a == null) call.respond(HttpStatusCode.NotFound, ApiError("not_found")) else call.respond(a)
            }
        }

        scoped(Scopes.AUDIO_STREAM, auth) {
            get("/audio/{id}") {
                val found = call.parameters["id"]?.toLongOrNull()?.let(hub::audioFile)
                if (found == null) { call.respond(HttpStatusCode.NotFound, ApiError("not_found")); return@get }
                val (file, row) = found
                // Strong validator: the content hash when known, else size+mtime (Range resume relies on it).
                val etag = row.content_sha256 ?: "${row.file_size}-${row.modified_at}"
                val content = LocalFileContent(file, ContentType.parse("audio/flac"))
                content.versions += EntityTagVersion(etag)
                row.content_sha256?.let { call.response.header("X-Content-SHA256", it) }
                call.respond(content)
            }
        }

        scoped(Scopes.SYNC_READ, auth) {
            get("/sync/changes") {
                val cursor = call.request.queryParameters["cursor"]?.toLongOrNull() ?: throw BadRequestException("cursor required")
                val limit = call.request.queryParameters["limit"]?.toLongOrNull() ?: 500
                when (val r = hub.changes(cursor, limit)) {
                    is Hub.ChangesResult.Ok -> call.respond(r.dto)
                    Hub.ChangesResult.Expired -> call.respond(HttpStatusCode.Gone, ApiError("cursor_expired", "take GET /sync/snapshot"))
                }
            }
            get("/sync/snapshot") { val l = hub.libraryDto(); call.respond(SnapshotDto(l, l.cursor)) }
        }

        scoped(Scopes.DOWNLOADS_READ, auth) {
            get("/downloads") { call.respond(hub.acquisition.list()) }
            get("/downloads/{id}") {
                val d = hub.acquisition.get(call.parameters["id"]!!)
                if (d == null) call.respond(HttpStatusCode.NotFound, ApiError("not_found")) else call.respond(d)
            }
            sse("/downloads/events") {
                // First event right away: flushes headers so clients (and proxies) see the stream is live.
                send(data = "{}", event = "hello")
                hub.events.filterIsInstance<HubEvent.Download>().map { HubJson.encodeToString(HubEvent.serializer(), it) }.collect { send(data = it, event = "download") }
            }
            sse("/events") {
                send(data = "{}", event = "hello")
                hub.events.collect { send(data = HubJson.encodeToString(HubEvent.serializer(), it), event = it::class.simpleName!!.lowercase()) }
            }
        }

        scoped(Scopes.DOWNLOADS_CREATE, auth) {
            post("/downloads") {
                val req = call.receive<DownloadRequest>()
                if (req.artist.isBlank() || req.title.isBlank()) throw BadRequestException("artist and title are required")
                if (hub.acquisition.requestsToday(call.device.id) >= hub.config.downloadsPerDevicePerDay) {
                    call.respond(HttpStatusCode.TooManyRequests, ApiError("quota", "daily download limit reached")); return@post
                }
                val d = hub.acquisition.request(req, call.device.id)
                hub.publish(HubEvent.Download(d))
                call.respond(HttpStatusCode.Created, d)
            }
            post("/downloads/{id}/select") {
                val sel = call.receive<SelectCandidate>()
                val d = hub.acquisition.select(call.parameters["id"]!!, sel.candidateId)
                if (d == null) call.respond(HttpStatusCode.Conflict, ApiError("not_awaiting_selection")) else call.respond(d)
            }
        }

        scoped(Scopes.DOWNLOADS_CANCEL, auth) {
            delete("/downloads/{id}") {
                if (hub.acquisition.cancel(call.parameters["id"]!!)) call.respond(HttpStatusCode.NoContent, "")
                else call.respond(HttpStatusCode.NotFound, ApiError("not_found"))
            }
        }

        scoped(Scopes.DEVICE_MANAGE, auth) {
            get("/devices") { call.respond(auth.devices()) }
            delete("/devices/{id}") {
                if (auth.revoke(call.parameters["id"]!!)) call.respond(HttpStatusCode.NoContent, "")
                else call.respond(HttpStatusCode.NotFound, ApiError("not_found"))
            }
            post("/library/rescan") { call.respond(hub.rescan().let { mapOf("added" to it.added, "updated" to it.updated, "missing" to it.missing, "unreadable" to it.unreadable) }) }
        }
    }
}
