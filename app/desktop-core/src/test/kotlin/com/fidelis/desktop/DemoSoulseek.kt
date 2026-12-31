package com.fidelis.desktop

import com.fidelis.codec.flac.FlacWriter
import com.fidelis.soulseek.Attr
import com.fidelis.soulseek.FakeServer
import com.fidelis.soulseek.FileInfo
import com.fidelis.soulseek.ShareIndex
import com.fidelis.soulseek.SharedEntry
import com.fidelis.soulseek.SoulseekClient
import com.fidelis.soulseek.SoulseekConfig
import java.awt.Color
import java.awt.GradientPaint
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.File
import javax.imageio.ImageIO
import kotlin.math.PI
import kotlin.math.sin

/**
 * A stand-in Soulseek network for trying the desktop UI without the real one: a fake server on
 * [port] and a peer sharing one album (24/96 FLACs and a cover.jpg). Run with
 * `./gradlew :desktop-core:demoSoulseek`, then start the app with FIDELIS_SLSK_SERVER=127.0.0.1:<port> (the Windows UI
 * smoke test does exactly this).
 */
fun main(args: Array<String>) {
    val dir = File(args.getOrNull(0) ?: "build/demo-share").apply { mkdirs() }
    val srv = FakeServer()
    File(dir, "server.port").writeText(srv.port.toString())
    val cover = BufferedImage(600, 600, BufferedImage.TYPE_INT_RGB).also { img ->
        img.createGraphics().apply { paint = GradientPaint(0f, 0f, Color(0x1E, 0x6F, 0xD9), 600f, 600f, Color(0x0B, 0x1E, 0x3C)); fillRect(0, 0, 600, 600)
            color = Color(0xF2, 0xB8, 0x4B); fillOval(170, 170, 260, 260); dispose() }
    }
    val jpg = ByteArrayOutputStream().also { ImageIO.write(cover, "jpg", it) }.toByteArray()
    val folder = "@@demo\\Aurora Lanes\\2024 - Night Signal [24-96 FLAC]"
    val files = linkedMapOf<String, File>()
    listOf("Static Bloom", "Night Signal", "Glass Harbour").forEachIndexed { i, title ->
        val f = File(dir, "0${i + 1}.flac")
        if (!f.isFile) {
            val rate = 96000; val n = rate * 6
            val s = IntArray(n * 2) { k -> val t = (k / 2).toDouble() / rate; (sin(2 * PI * (220.0 * (i + 1)) * t) * 3_000_000 * (1 - t / 6)).toInt() }
            FlacWriter.write(f, s, rate, 2, 24, mapOf("ARTIST" to listOf("Aurora Lanes"), "ALBUM" to listOf("Night Signal"), "TITLE" to listOf(title),
                "TRACKNUMBER" to listOf("${i + 1}"), "DATE" to listOf("2024")))
        }
        files["$folder\\0${i + 1} - Aurora Lanes - $title.flac"] = f
    }
    val coverFile = File(dir, "cover.jpg").apply { writeBytes(jpg) }
    val peer = SoulseekClient(SoulseekConfig("aurora-fan", "pw", host = "127.0.0.1", port = srv.port, listenPort = 0))
    peer.start()
    peer.setShares(ShareIndex(files.map { (p, f) -> SharedEntry(FileInfo(p, f.length(), mapOf(Attr.DURATION to 6, Attr.SAMPLE_RATE to 96000, Attr.BIT_DEPTH to 24))) { f.inputStream() } } +
        SharedEntry(FileInfo("$folder\\cover.jpg", coverFile.length())) { coverFile.inputStream() }))
    peer.setSharing(true)
    // A stand-in MusicBrainz + Cover Art Archive with a GREEN cover (the sharer's folder cover is blue),
    // so screenshots show where each image came from. FIDELIS_MUSICBRAINZ_BASE=<base>/ws/2, FIDELIS_COVERART_BASE=<base>/caa.
    val green = BufferedImage(250, 250, BufferedImage.TYPE_INT_RGB).also { img ->
        img.createGraphics().apply { paint = GradientPaint(0f, 0f, Color(0x2E, 0xC4, 0x6A), 250f, 250f, Color(0x0B, 0x3C, 0x22)); fillRect(0, 0, 250, 250); dispose() }
    }
    val greenJpg = ByteArrayOutputStream().also { ImageIO.write(green, "jpg", it) }.toByteArray()
    val http = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/ws/2/release-group/") { ex ->
            val b = """{"release-groups":[{"id":"rg-demo","score":100,"title":"Night Signal","artist-credit":[{"name":"Aurora Lanes"}]}]}""".toByteArray()
            ex.sendResponseHeaders(200, b.size.toLong()); ex.responseBody.use { it.write(b) }
        }
        createContext("/caa/") { ex -> ex.sendResponseHeaders(200, greenJpg.size.toLong()); ex.responseBody.use { it.write(greenJpg) } }
        start()
    }
    File(dir, "art.base").writeText("http://127.0.0.1:${http.address.port}")
    println("fake Soulseek server on 127.0.0.1:${srv.port}; peer 'aurora-fan' shares ${files.size} tracks")
    Thread.currentThread().join()
}
