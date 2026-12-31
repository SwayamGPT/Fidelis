package com.fidelis.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/**
 * Plain HTTP is permitted on the phone only so it can reach the user's own indexer on their network (see
 * res/xml/network_security_config.xml). These checks keep that from becoming a way to talk plain HTTP to anyone else.
 */
class NetworkSecurityConfigTest {
    private fun file(rel: String) = listOf(File(rel), File("android-app/$rel")).first { it.exists() }

    @Test fun the_manifest_uses_the_config_and_it_trusts_only_system_certificates() {
        val ns = "http://schemas.android.com/apk/res/android"
        val doc = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }.newDocumentBuilder().parse(file("src/main/AndroidManifest.xml"))
        val app = doc.getElementsByTagName("application").item(0) as org.w3c.dom.Element
        assertEquals("@xml/network_security_config", app.getAttributeNS(ns, "networkSecurityConfig"))
        val cfg = file("src/main/res/xml/network_security_config.xml").readText()
        assertTrue("user CAs are never trusted", !cfg.contains("src=\"user\""))
        assertTrue(cfg.contains("src=\"system\""))
    }

    @Test fun nothing_the_phone_ships_calls_a_plain_http_address() {
        // Every module the phone app ships; plain-http literals are allowed only in comments, XML namespaces and
        // the Windows-only Spotify loopback redirect (127.0.0.1, never used on the phone).
        val modules = listOf("android-app", "acquisition", "soulseek", "hub-client", "spotify", "library", "netsource", "stream", "torrent", "dj-model", "dj", "analysis", "core-playback")
        val allowed = listOf("http://schemas.", "http://apache.org/xml", "http://xml.org", "http://www.w3.org", "http://torznab.com", "http://127.0.0.1:\$DESKTOP_PORT")
        val root = listOf(File(".."), File(".")).first { File(it, "settings.gradle.kts").isFile }
        val hits = modules.flatMap { m ->
            File(root, "$m/src/main").walk().filter { it.isFile && it.extension in setOf("kt", "java") }.flatMap { f ->
                f.readLines().mapIndexedNotNull { i, line ->
                    val code = line.substringBefore("//").substringBefore("/*").let { if (line.trimStart().startsWith("*")) "" else it }
                    val lit = Regex("\"http://[^\"]*").find(code)?.value
                    if (lit != null && allowed.none { lit.contains(it) } && !lit.endsWith("\"http://") && lit != "\"http://") "${f.name}:${i + 1}: $lit" else null
                }
            }.toList()
        }
        assertTrue("plain-http addresses in shipped code:\n" + hits.joinToString("\n"), hits.isEmpty())
    }
}
