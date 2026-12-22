package com.fidelis.update

import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.nio.file.Files
import java.security.MessageDigest
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class UpdaterTest {
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply { start() }
    private val base = "http://127.0.0.1:${server.address.port}"
    @AfterTest fun stop() = server.stop(0)

    private fun serve(path: String, body: ByteArray) = server.createContext(path) { ex -> ex.sendResponseHeaders(200, body.size.toLong()); ex.responseBody.write(body); ex.close() }
    private fun sha(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }

    @Test fun versionsCompareLikeReleases() {
        assertTrue(Version.parse("0.2.0")!! > Version.parse("0.1.9")!!)
        assertTrue(Version.parse("0.2.0")!! > Version.parse("0.2.0-rc1")!!)
        assertTrue(Version.parse("v1.0.0")!! > Version.parse("0.9.9")!!)
        assertNull(Version.parse("0.0.0-dev")?.let { null } ?: Version.parse("nonsense"))
    }

    @Test fun picksTheNewestFittingReleaseAndVerifiesTheDownload() {
        val apk = ByteArray(5000) { (it % 251).toByte() }
        val msi = ByteArray(3000) { 7 }
        serve("/apk", apk); serve("/msi", msi)
        serve("/msi.sha256", "${sha(msi)}  fidelis-player-windows-0.3.0.msi\n".toByteArray())
        serve("/bad", ByteArray(5000))
        val releases = """[
          {"tag_name":"v0.3.0","prerelease":true,"draft":false,"body":"notes","html_url":"$base/r3","assets":[
            {"name":"fidelis-0.3.0.apk","browser_download_url":"$base/apk","size":5000,"digest":"sha256:${sha(apk)}"},
            {"name":"fidelis-player-windows-0.3.0.msi","browser_download_url":"$base/msi","size":3000},
            {"name":"fidelis-player-windows-0.3.0.msi.sha256","browser_download_url":"$base/msi.sha256","size":90}]},
          {"tag_name":"v0.4.0","prerelease":false,"draft":true,"assets":[]},
          {"tag_name":"v0.2.0","prerelease":false,"draft":false,"body":"","html_url":"x","assets":[
            {"name":"fidelis-0.2.0.apk","browser_download_url":"$base/bad","size":5000,"digest":"sha256:${sha(apk)}"}]}
        ]""".toByteArray()
        serve("/repos/me/app/releases", releases)
        val u = Updater("me/app") { url -> Updater.httpGet(url.replace("https://api.github.com", base)) }
        val (r, a) = u.check("0.1.0", Target.ANDROID_SIGNED, includePrereleases = true)!!
        assertEquals("0.3.0", r.version.toString()); assertEquals("fidelis-0.3.0.apk", a.name)
        assertEquals("0.2.0", u.check("0.1.0", Target.ANDROID_SIGNED, includePrereleases = false)!!.first.version.toString(), "stable only")
        assertNull(u.check("0.3.0", Target.ANDROID_SIGNED, true), "already up to date")
        assertNull(u.check("0.1.0", Target.ANDROID_DEBUG, true), "no debug build published")
        val dir = Files.createTempDirectory("upd").toFile()
        assertEquals(apk.toList(), u.download(r, a, dir).readBytes().toList())
        val (rw, aw) = u.check("0.1.0", Target.WINDOWS_MSI, true)!!
        assertEquals(msi.toList(), u.download(rw, aw, dir).readBytes().toList(), "checksum from the .sha256 file")
        val stable = u.check("0.1.0", Target.ANDROID_SIGNED, false)!!
        assertFailsWith<java.io.IOException> { u.download(stable.first, stable.second, dir) }
        assertTrue(dir.listFiles()!!.none { it.name.startsWith("fidelis-0.2.0") }, "a bad download is deleted")
    }
}
