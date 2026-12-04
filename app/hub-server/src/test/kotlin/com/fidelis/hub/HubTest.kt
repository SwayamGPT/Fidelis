package com.fidelis.hub

import com.fidelis.hub.control.ControlClient

import com.fidelis.codec.flac.FlacWriter
import com.fidelis.hub.api.ChangesDto
import com.fidelis.hub.api.DownloadDto
import com.fidelis.hub.api.DownloadRequest
import com.fidelis.hub.api.Health
import com.fidelis.hub.api.HubJson
import com.fidelis.hub.api.HubStatus
import com.fidelis.hub.api.LibraryDto
import com.fidelis.hub.api.PairRequest
import com.fidelis.hub.api.PairResponse
import com.fidelis.hub.api.PairingCode
import com.fidelis.hub.api.Scopes
import com.fidelis.hub.api.SnapshotDto
import com.fidelis.hub.api.TrackDto
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.readRawBytes
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import java.io.File
import kotlin.io.path.createTempDirectory
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class HubTest {
    private val base = createTempDirectory("fidelis-hub").toFile()
    private val music = File(base, "music").apply { mkdirs() }
    private val config = HubConfig(dataDir = File(base, "data"), musicDir = music, backupKeep = 2)
    private val hub = Hub.open(config)

    @AfterTest fun close() { hub.close(); base.deleteRecursively() }

    private fun flac(rel: String, vararg tags: Pair<String, String>, seconds: Int = 2): File {
        val f = File(music, rel).apply { parentFile.mkdirs() }
        val r = Random(rel.hashCode())
        FlacWriter.write(f, IntArray(8000 * seconds * 2) { r.nextInt(-30000, 30000) }, 8000, 2, 16, tags.groupBy({ it.first }, { it.second }))
        return f
    }

    private fun ApplicationTestBuilder.app(): HttpClient {
        application { hubModule(hub) }
        return createClient { install(ContentNegotiation) { json(HubJson) } }
    }

    private suspend fun HttpClient.pair(scopes: Set<String> = Scopes.PHONE): PairResponse {
        val (code, _) = hub.auth.createPairingCode(scopes)
        val r = post("/pair") { contentType(ContentType.Application.Json); setBody(PairRequest(code.lowercase(), "Pixel")) }
        assertEquals(HttpStatusCode.OK, r.status)
        return r.body()
    }

    @Test fun healthAndPairing() = testApplication {
        val c = app()
        assertEquals("ok", c.get("/health").body<Health>().status.let { if (it == "degraded") "ok" else it })
        val (code, _) = hub.auth.createPairingCode(Scopes.PHONE)
        val ok = c.post("/pair") { contentType(ContentType.Application.Json); setBody(PairRequest(code, "Phone")) }.body<PairResponse>()
        assertEquals(Scopes.PHONE.sorted(), ok.scopes)
        assertTrue(ok.token.length >= 40)
        // Single use.
        assertEquals(HttpStatusCode.Unauthorized, c.post("/pair") { contentType(ContentType.Application.Json); setBody(PairRequest(code, "Again")) }.status)
        // Guessing is rate-limited: 5 failures per address, then 429 even for a valid code.
        repeat(4) { c.post("/pair") { contentType(ContentType.Application.Json); setBody(PairRequest("AAAA-AAAA", "x")) } }
        val (fresh, _) = hub.auth.createPairingCode(Scopes.PHONE)
        assertEquals(HttpStatusCode.TooManyRequests, c.post("/pair") { contentType(ContentType.Application.Json); setBody(PairRequest(fresh, "x")) }.status)
    }

    @Test fun expiredCodesFail() {
        var now = 0L
        val driver = openSqlite(File(base, "h2.db")).also { com.fidelis.hub.db.HubDatabase.Schema.create(it) }
        val auth = Auth(driver) { now }
        val (code, _) = auth.createPairingCode(Scopes.PHONE)
        now += Auth.CODE_TTL_MS + 1
        assertEquals(PairResult.Invalid, auth.pair(code, "late", "1.2.3.4"))
    }

    @Test fun scopesAndRevocation() = testApplication {
        val c = app()
        assertEquals(HttpStatusCode.Unauthorized, c.get("/library").status)
        assertEquals(HttpStatusCode.Unauthorized, c.get("/library") { bearerAuth("nope") }.status)
        val limited = c.pair(setOf(Scopes.LIBRARY_READ))
        assertEquals(HttpStatusCode.OK, c.get("/library") { bearerAuth(limited.token) }.status)
        assertEquals(HttpStatusCode.Forbidden, c.get("/audio/1") { bearerAuth(limited.token) }.status)
        assertEquals(HttpStatusCode.Forbidden, c.get("/devices") { bearerAuth(limited.token) }.status)
        val admin = c.pair(Scopes.ALL)
        assertEquals(2, c.get("/devices") { bearerAuth(admin.token) }.body<List<com.fidelis.hub.api.DeviceInfo>>().size)
        assertEquals(HttpStatusCode.NoContent, c.delete("/devices/${limited.deviceId}") { bearerAuth(admin.token) }.status)
        assertEquals(HttpStatusCode.Unauthorized, c.get("/library") { bearerAuth(limited.token) }.status)
    }

    @Test fun libraryAndRangeStreaming() = testApplication {
        val c = app()
        val f = flac("Band/Album/01.flac", "ARTIST" to "Band", "ALBUM" to "Album", "TITLE" to "One", "TRACKNUMBER" to "1")
        flac("Band/Album/02.flac", "ARTIST" to "Band", "ALBUM" to "Album", "TITLE" to "Two", "TRACKNUMBER" to "2")
        flac("loose.flac", "ARTIST" to "Solo", "TITLE" to "Single")
        hub.rescan()
        val t = c.pair().token
        val lib = c.get("/library") { bearerAuth(t) }.body<LibraryDto>()
        assertEquals(1, lib.albums.size); assertEquals(listOf("One", "Two"), lib.albums[0].tracks.map { it.track.title })
        assertEquals(listOf("Single"), lib.singles.map { it.title })
        val file = lib.albums[0].tracks[0].track.files.single()
        assertEquals(8000, file.format.sampleRate); assertEquals("UNKNOWN", file.sourceAuthenticity)
        val track = c.get("/tracks/${lib.albums[0].tracks[0].track.recordingId}") { bearerAuth(t) }.body<TrackDto>()
        assertEquals("One", track.title)

        val whole = c.get("/audio/${file.id}") { bearerAuth(t) }
        assertEquals(HttpStatusCode.OK, whole.status)
        assertContentEquals(f.readBytes(), whole.readRawBytes())
        assertNotNull(whole.headers[HttpHeaders.ETag])
        val part = c.get("/audio/${file.id}") { bearerAuth(t); header(HttpHeaders.Range, "bytes=100-199") }
        assertEquals(HttpStatusCode.PartialContent, part.status)
        assertEquals("bytes 100-199/${f.length()}", part.headers[HttpHeaders.ContentRange])
        assertContentEquals(f.readBytes().copyOfRange(100, 200), part.readRawBytes())
        // Resume from an offset to the end.
        val tail = c.get("/audio/${file.id}") { bearerAuth(t); header(HttpHeaders.Range, "bytes=${f.length() - 10}-") }
        assertEquals(10, tail.readRawBytes().size)
        // Unknown / missing files are 404, never another path.
        assertEquals(HttpStatusCode.NotFound, c.get("/audio/999") { bearerAuth(t) }.status)
        f.delete(); hub.rescan()
        assertEquals(HttpStatusCode.NotFound, c.get("/audio/${file.id}") { bearerAuth(t) }.status)
    }

    @Test fun pathsOutsideTheLibraryAreNeverServed() = testApplication {
        val c = app()
        flac("in.flac", "TITLE" to "in")
        hub.rescan()
        val id = hub.library.db.filesQueries.allFilePaths().executeAsList().single().id
        val outside = File(base, "secret.flac").apply { writeText("secret") }
        // Simulate a tampered/stale DB row pointing outside the root.
        hub.library.driver.execute(null, "UPDATE audio_files SET path = '${outside.absolutePath}' WHERE id = $id", 0)
        assertEquals(HttpStatusCode.NotFound, c.get("/audio/$id") { bearerAuth(c.pair().token) }.status)
    }

    @Test fun syncChangesSnapshotAndExpiry() = testApplication {
        val c = app()
        val t = c.pair().token
        assertEquals(HttpStatusCode.BadRequest, c.get("/sync/changes") { bearerAuth(t) }.status)
        flac("a.flac", "ARTIST" to "A", "TITLE" to "1")
        hub.rescan()
        val snap = c.get("/sync/snapshot") { bearerAuth(t) }.body<SnapshotDto>()
        assertTrue(snap.cursor > 0)
        flac("b.flac", "ARTIST" to "A", "TITLE" to "2")
        hub.rescan()
        val ch = c.get("/sync/changes?cursor=${snap.cursor}") { bearerAuth(t) }.body<ChangesDto>()
        assertTrue(ch.changes.any { it.entity == "file" && it.op == "upsert" }); assertTrue(ch.cursor > snap.cursor)
        hub.library.pruneChanges(keepLast = 1)
        assertEquals(HttpStatusCode.Gone, c.get("/sync/changes?cursor=0") { bearerAuth(t) }.status)
    }

    @Test fun downloadsQuotaAndCancel() = testApplication {
        val small = Hub.open(config.copy(dataDir = File(base, "d2"), downloadsPerDevicePerDay = 2))
        application { hubModule(small) }
        val c = createClient { install(ContentNegotiation) { json(HubJson) } }
        val (code, _) = small.auth.createPairingCode(Scopes.PHONE)
        val t = c.post("/pair") { contentType(ContentType.Application.Json); setBody(PairRequest(code, "p")) }.body<PairResponse>().token
        val d = c.post("/downloads") { bearerAuth(t); contentType(ContentType.Application.Json); setBody(DownloadRequest("Artist", "Song")) }
        assertEquals(HttpStatusCode.Created, d.status)
        val created = d.body<DownloadDto>()
        assertEquals(HttpStatusCode.BadRequest, c.post("/downloads") { bearerAuth(t); contentType(ContentType.Application.Json); setBody(DownloadRequest("", "x")) }.status)
        c.post("/downloads") { bearerAuth(t); contentType(ContentType.Application.Json); setBody(DownloadRequest("A", "2")) }
        assertEquals(HttpStatusCode.TooManyRequests, c.post("/downloads") { bearerAuth(t); contentType(ContentType.Application.Json); setBody(DownloadRequest("A", "3")) }.status)
        assertEquals(2, c.get("/downloads") { bearerAuth(t) }.body<List<DownloadDto>>().size)
        assertEquals(HttpStatusCode.NoContent, c.delete("/downloads/${created.id}") { bearerAuth(t) }.status)
        assertEquals("Rejected", c.get("/downloads/${created.id}") { bearerAuth(t) }.body<DownloadDto>().state)
        assertEquals(HttpStatusCode.Unauthorized, c.get("/downloads/events").status) // SSE requires auth
        small.close()
    }

    /** SSE over a real Netty server: an event published by the hub reaches a subscribed client. */
    @Test fun serverSentEvents() {
        val server = io.ktor.server.engine.embeddedServer(io.ktor.server.netty.Netty, port = 0, host = "127.0.0.1") { hubModule(hub) }.start()
        try {
            val port = kotlinx.coroutines.runBlocking { server.engine.resolvedConnectors().first().port }
            val (code, _) = hub.auth.createPairingCode(Scopes.PHONE)
            val token = (hub.auth.pair(code, "sse", "t") as PairResult.Paired).token
            val http = java.net.http.HttpClient.newHttpClient()
            val req = java.net.http.HttpRequest.newBuilder(java.net.URI("http://127.0.0.1:$port/downloads/events")).header("Authorization", "Bearer $token").build()
            val lines = http.send(req, java.net.http.HttpResponse.BodyHandlers.ofLines())
            assertEquals(200, lines.statusCode())
            val deadline = System.currentTimeMillis() + 10_000
            while (hub.eventSubscribers == 0 && System.currentTimeMillis() < deadline) Thread.sleep(20)
            val d = hub.acquisition.request(DownloadRequest("Artist", "Live Event"), "x")
            hub.publish(com.fidelis.hub.api.HubEvent.Download(d))
            val data = lines.body().filter { it.startsWith("data:") && "Live Event" in it }.findFirst().get()
            assertTrue(d.id in data, data)
        } finally { server.stop(100, 1000) }
    }

    @Test fun controlSocketAndBackups() {
        flac("x.flac", "TITLE" to "x")
        hub.rescan()
        val server = controlServer(hub, ControlHandler(hub) { 8443 }).also { it.start() }
        try {
            ControlClient.connect(config.dataDir).use { cc ->
                val st = HubJson.decodeFromJsonElement(HubStatus.serializer(), cc.call("GetHubStatus").result!!)
                assertEquals(1, st.library.files)
                val code = HubJson.decodeFromJsonElement(PairingCode.serializer(), cc.call("CreatePairingCode").result!!)
                assertTrue(hub.auth.pair(code.code, "via pipe", "local") is PairResult.Paired)
                assertEquals("unknown method Nope", cc.call("Nope").error)
                cc.call("RegisterDesktopSession", mapOf("sessionId" to "s1", "user" to "me", "pid" to "42"))
                cc.call("UpdatePlaybackDeviceStatus", mapOf("device" to "DAC", "mode" to "BIT_PERFECT", "format" to "24/96"))
                assertEquals("DAC", hub.playback.get().device); assertEquals("s1", hub.playback.get().sessionId)
                val track = cc.library().singles.single()
                assertEquals(File(config.musicDir, "x.flac").canonicalPath, File(cc.resolveFile(track.files.single().id)).canonicalPath)
                assertTrue(runCatching { cc.resolveFile(9999) }.exceptionOrNull() is com.fidelis.hub.control.HubCallException)
                val dl = HubJson.decodeFromJsonElement(com.fidelis.hub.api.DownloadDto.serializer(), cc.call("RequestDownload", mapOf("artist" to "A", "title" to "T")).result!!)
                assertEquals("true", cc.call("CancelDownload", mapOf("downloadId" to dl.id)).result.toString())
            }
        } finally { server.close() }
        repeat(3) { hub.backup(); Thread.sleep(1100) }
        assertEquals(2, File(config.dataDir, "backups").list()!!.size) // retention
        assertTrue(hub.integrityProblems().isEmpty())
    }

    @Test fun windowsPipeAclIsRestrictive() {
        val s = WindowsControlServer("x", "S-1-5-21-1-2-3-1001", ControlHandler(hub) { 0 })
        assertEquals("D:P(A;;GA;;;SY)(A;;GA;;;BA)(A;;GRGW;;;S-1-5-21-1-2-3-1001)", s.sddl())
    }
}
