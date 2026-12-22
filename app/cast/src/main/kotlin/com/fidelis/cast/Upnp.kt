package com.fidelis.cast

import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URI
import java.net.SocketTimeoutException
import javax.xml.parsers.DocumentBuilderFactory

/** A UPnP AV media renderer found on the network. */
data class Renderer(
    val usn: String,
    val name: String,
    val location: String,
    val avTransport: String,
    val renderingControl: String?,
    val connectionManager: String?,
    val manufacturer: String? = null,
    val model: String? = null,
)

private fun xml(s: String) = DocumentBuilderFactory.newInstance().apply {
    isNamespaceAware = true; setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
}.newDocumentBuilder().parse(s.byteInputStream())

internal fun httpGet(url: String, timeoutMs: Int = 4000): String {
    val c = URI(url).toURL().openConnection() as HttpURLConnection
    c.connectTimeout = timeoutMs; c.readTimeout = timeoutMs
    try {
        if (c.responseCode != 200) throw IOException("$url: HTTP ${c.responseCode}")
        return c.inputStream.use { it.readBytes().toString(Charsets.UTF_8) }
    } finally { c.disconnect() }
}

/**
 * SSDP discovery (M-SEARCH for MediaRenderer:1), then each device's description for its
 * AVTransport, RenderingControl and ConnectionManager control URLs. [target] can be a unicast
 * address for tests; the default is the SSDP multicast group.
 */
object Ssdp {
    const val RENDERER = "urn:schemas-upnp-org:device:MediaRenderer:1"

    fun search(timeoutMs: Int = 2500, target: InetSocketAddress = InetSocketAddress("239.255.255.250", 1900)): List<Renderer> {
        val msg = ("M-SEARCH * HTTP/1.1\r\nHOST: 239.255.255.250:1900\r\nMAN: \"ssdp:discover\"\r\nMX: 2\r\nST: $RENDERER\r\n\r\n").toByteArray()
        val found = LinkedHashMap<String, String>() // usn -> location
        DatagramSocket().use { s ->
            s.soTimeout = 300
            repeat(2) { s.send(DatagramPacket(msg, msg.size, target)) }
            val end = System.currentTimeMillis() + timeoutMs
            val buf = ByteArray(4096)
            while (System.currentTimeMillis() < end) {
                val p = DatagramPacket(buf, buf.size)
                try { s.receive(p) } catch (_: SocketTimeoutException) { continue }
                val headers = parseHeaders(String(p.data, 0, p.length, Charsets.UTF_8))
                val loc = headers["location"] ?: continue
                found.putIfAbsent(headers["usn"] ?: loc, loc)
            }
        }
        return found.mapNotNull { (usn, loc) -> runCatching { describe(loc, usn) }.getOrNull() }
    }

    /**
     * Listens for SSDP NOTIFY on [group]:[port] (best effort: some networks drop multicast) and
     * calls [onGone] when [usn]'s device says ssdp:byebye. Close the result to stop.
     */
    fun monitor(usn: String, port: Int = 1900, group: String? = "239.255.255.250", bind: InetAddress? = null, onGone: () -> Unit): AutoCloseable {
        val sock = java.net.MulticastSocket(null as java.net.SocketAddress?).apply {
            reuseAddress = true; bind(InetSocketAddress(bind, port)); soTimeout = 1000
            if (group != null) runCatching { joinGroup(InetSocketAddress(InetAddress.getByName(group), port), null) }
        }
        val uuid = usn.substringBefore("::")
        val t = Thread({
            val buf = ByteArray(4096)
            while (!sock.isClosed) {
                val p = DatagramPacket(buf, buf.size)
                try { sock.receive(p) } catch (_: SocketTimeoutException) { continue } catch (_: Exception) { break }
                val text = String(p.data, 0, p.length, Charsets.UTF_8)
                if (!text.startsWith("NOTIFY")) continue
                val h = parseHeaders(text)
                if (h["nts"] == "ssdp:byebye" && h["usn"]?.substringBefore("::") == uuid) onGone()
            }
        }, "fidelis-ssdp-monitor").apply { isDaemon = true; start() }
        return AutoCloseable { sock.close(); t.interrupt() }
    }

    internal fun parseHeaders(text: String): Map<String, String> = text.split("\r\n", "\n").drop(1)
        .mapNotNull { l -> l.indexOf(':').takeIf { it > 0 }?.let { l.substring(0, it).trim().lowercase() to l.substring(it + 1).trim() } }.toMap()

    /** Reads a device description and resolves its service control URLs. */
    fun describe(location: String, usn: String = location): Renderer {
        val doc = xml(httpGet(location))
        fun text(tag: String) = doc.getElementsByTagNameNS("*", tag).item(0)?.textContent?.trim()
        val base = text("URLBase")?.takeIf { it.isNotEmpty() } ?: location
        val services = doc.getElementsByTagNameNS("*", "service")
        var av: String? = null; var rc: String? = null; var cm: String? = null
        for (i in 0 until services.length) {
            val e = services.item(i) as org.w3c.dom.Element
            val type = e.getElementsByTagNameNS("*", "serviceType").item(0)?.textContent?.trim() ?: continue
            val ctrl = e.getElementsByTagNameNS("*", "controlURL").item(0)?.textContent?.trim() ?: continue
            val url = URI(base).resolve(ctrl).toString()
            when {
                type.contains(":AVTransport:") -> av = url
                type.contains(":RenderingControl:") -> rc = url
                type.contains(":ConnectionManager:") -> cm = url
            }
        }
        return Renderer(usn, text("friendlyName") ?: "Renderer", location, av ?: throw IOException("no AVTransport service"), rc, cm, text("manufacturer"), text("modelName"))
    }
}

class SoapFault(message: String) : IOException(message)

/** SOAP actions on a renderer (UPnP AV 1.0). */
class Soap(private val timeoutMs: Int = 5000) {
    fun call(controlUrl: String, service: String, action: String, args: List<Pair<String, String>>): Map<String, String> {
        val body = buildString {
            append("""<?xml version="1.0" encoding="utf-8"?><s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/"><s:Body>""")
            append("<u:$action xmlns:u=\"$service\">")
            for ((k, v) in args) append("<$k>").append(escape(v)).append("</$k>")
            append("</u:$action></s:Body></s:Envelope>")
        }.toByteArray()
        val c = URI(controlUrl).toURL().openConnection() as HttpURLConnection
        c.requestMethod = "POST"; c.doOutput = true
        c.connectTimeout = timeoutMs; c.readTimeout = timeoutMs
        c.setRequestProperty("Content-Type", "text/xml; charset=\"utf-8\"")
        c.setRequestProperty("SOAPACTION", "\"$service#$action\"")
        try {
            c.outputStream.use { it.write(body) }
            val code = c.responseCode
            val text = (if (code >= 400) c.errorStream else c.inputStream)?.use { it.readBytes().toString(Charsets.UTF_8) } ?: ""
            if (code != 200) throw SoapFault("$action: HTTP $code ${Regex("<errorDescription>(.*?)</errorDescription>").find(text)?.groupValues?.get(1) ?: ""}".trim())
            val resp = xml(text).getElementsByTagNameNS("*", "${action}Response").item(0) ?: return emptyMap()
            val out = LinkedHashMap<String, String>()
            val kids = resp.childNodes
            for (i in 0 until kids.length) { val n = kids.item(i); if (n.nodeType == org.w3c.dom.Node.ELEMENT_NODE) out[n.localName ?: n.nodeName] = n.textContent }
            return out
        } finally { c.disconnect() }
    }

    companion object {
        const val AVT = "urn:schemas-upnp-org:service:AVTransport:1"
        const val RC = "urn:schemas-upnp-org:service:RenderingControl:1"
        const val CM = "urn:schemas-upnp-org:service:ConnectionManager:1"
        fun escape(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")
    }
}

/** What to send: the file itself, bit-exact PCM in a WAV, or nothing (with why). */
sealed interface CastFormat {
    data class Original(val mime: String) : CastFormat
    data class Wav(val mime: String) : CastFormat
    /** Raw big-endian 16-bit PCM (audio/L16), for 16-bit sources only. */
    data class L16(val mime: String) : CastFormat
    data class Refused(val why: String) : CastFormat
}

/**
 * Picks the delivery from the renderer's GetProtocolInfo sink list: the original FLAC if it is
 * accepted; else bit-exact LPCM as WAV (the decoded samples, unchanged) if WAV is accepted at the
 * file's rate; else refuse. Nothing is transcoded lossily or resampled.
 */
object CastNegotiator {
    fun choose(sinkProtocols: String, sampleRate: Int, bits: Int, channels: Int): CastFormat {
        val sinks = sinkProtocols.split(',').map { it.trim() }.filter { it.startsWith("http-get:") }
        fun mimes() = sinks.map { it.split(':').getOrNull(2)?.lowercase().orEmpty() }
        val flac = mimes().firstOrNull { it == "audio/flac" || it == "audio/x-flac" }
        if (flac != null) return CastFormat.Original(flac)
        val wav = mimes().firstOrNull { it == "audio/wav" || it == "audio/x-wav" || it == "audio/wave" }
        if (wav != null) return CastFormat.Wav(wav)
        val l16 = mimes().any { it.startsWith("audio/l16") && ("rate=$sampleRate" in it || "rate" !in it) && ("channels=$channels" in it || "channels" !in it) }
        if (l16 && bits == 16) return CastFormat.L16("audio/L16;rate=$sampleRate;channels=$channels")
        if (l16) return CastFormat.Refused("the renderer takes 16-bit L16 only; this is a $bits-bit file and Fidelis does not reduce bit depth")
        return CastFormat.Refused("the renderer accepts neither FLAC nor WAV (it lists: ${mimes().distinct().take(8).joinToString()})")
    }
}
