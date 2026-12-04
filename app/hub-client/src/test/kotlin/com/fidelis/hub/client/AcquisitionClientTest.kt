package com.fidelis.hub.client

import com.fidelis.acquisition.Acquisition
import com.fidelis.hub.Hub
import com.fidelis.hub.HubConfig
import com.fidelis.hub.HubTls
import com.fidelis.hub.api.CandidateDto
import com.fidelis.hub.api.DownloadDto
import com.fidelis.hub.api.DownloadRequest
import com.fidelis.hub.api.PairingLink
import com.fidelis.hub.api.Scopes
import com.fidelis.hub.hubModule
import io.ktor.server.engine.applicationEnvironment
import io.ktor.server.engine.embeddedServer
import io.ktor.server.engine.sslConnector
import io.ktor.server.netty.Netty
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import kotlin.io.path.createTempDirectory
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** A hub acquisition that never touches slskd: every request waits for the user's pick. */
private class FakeAcquisition : Acquisition {
    val items = ConcurrentHashMap<String, DownloadDto>()
    override val status = "fake"
    override fun request(req: DownloadRequest, deviceId: String): DownloadDto {
        val id = "d${items.size + 1}"
        val d = DownloadDto(id, "AwaitingSelection", req.artist, req.title, req.album,
            candidates = listOf(CandidateDto("c1", "peer", "${req.artist} - ${req.title}.flac", 30_000_000, 0.71, "16/44.1", 240_000, listOf("live suspect"))),
            createdAt = 1, updatedAt = 1)
        items[id] = d; return d
    }
    override fun list() = items.values.sortedBy { it.id }
    override fun get(id: String) = items[id]
    override fun cancel(id: String) = items.remove(id) != null
    override fun select(id: String, candidateId: String): DownloadDto? {
        val d = items[id]?.takeIf { it.state == "AwaitingSelection" && it.candidates.any { c -> c.id == candidateId } } ?: return null
        return d.copy(state = "Downloading").also { items[id] = it }
    }
    override fun requestsToday(deviceId: String) = items.size
}

class AcquisitionClientTest {
    private val base = createTempDirectory("fidelis-acqclient").toFile()
    private val config = HubConfig(dataDir = File(base, "data"), musicDir = File(base, "music").apply { mkdirs() })
    private val fake = FakeAcquisition()
    private val hub = Hub.open(config) { fake }
    private val tls = HubTls.loadOrCreate(config.dataDir).also { hub.certificateSha256 = it.certificateSha256 }
    private val server = embeddedServer(Netty, applicationEnvironment { }, configure = {
        sslConnector(tls.keyStore, tls.alias, { tls.password }, { tls.password }) { host = "127.0.0.1"; port = 0 }
    }) { hubModule(hub) }.start()
    private val port = kotlinx.coroutines.runBlocking { server.engine.resolvedConnectors().first().port }

    @AfterTest fun close() { server.stop(100, 1000); hub.close(); base.deleteRecursively() }

    @Test fun phoneRequestsChoosesAndCancels() {
        val link = PairingLink(hub.auth.createPairingCode(Scopes.PHONE).first, tls.certificateSha256, listOf("127.0.0.1:$port"))
        val c = HubClient(HubClient.pair(link, "Pixel"))
        val d = c.requestDownload(DownloadRequest("Artist", "Song", durationMs = 240_000))
        assertEquals("AwaitingSelection", d.state)
        assertEquals(listOf("d1"), c.downloads().map { it.id })
        assertEquals("Downloading", c.selectCandidate(d.id, "c1").state)
        val e = assertFailsWith<HubHttpException> { c.selectCandidate(d.id, "c1") }
        assertEquals(409, e.status)
        assertTrue("not_awaiting_selection" in e.message!!, e.message)
        c.cancelDownload(d.id)
        assertTrue(c.downloads().isEmpty())
        assertFailsWith<HubHttpException> { c.requestDownload(DownloadRequest(" ", "x")) }
    }
}
