package com.fidelis.netsource

import com.fidelis.codec.flac.ByteSource
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.io.IOException
import java.net.URLDecoder
import java.net.URLEncoder
import java.security.MessageDigest
import java.security.SecureRandom
import javax.xml.parsers.DocumentBuilderFactory

private fun enc(s: String) = URLEncoder.encode(s, "UTF-8").replace("+", "%20")

/** WebDAV (and plain HTTP files): PROPFIND listings, HTTP Range reads. */
class WebDavLibrary(
    override val name: String,
    private val baseUrl: String,
    credentials: Credentials?,
    pin: CertificatePin? = null,
    private val cache: BlockCache? = null,
) : RemoteLibrary {
    private val http = HttpTransport({ credentials }, pin)
    private val root = baseUrl.trimEnd('/')

    override fun list(path: String): List<RemoteEntry> {
        val url = if (path.isEmpty()) "$root/" else if (path.startsWith("http")) path else root + "/" + path.trim('/').split('/').joinToString("/") { enc(it) } + "/"
        val body = """<?xml version="1.0" encoding="utf-8"?><d:propfind xmlns:d="DAV:"><d:prop><d:resourcetype/><d:getcontentlength/><d:getlastmodified/><d:displayname/></d:prop></d:propfind>"""
        val r = http.request(url, "PROPFIND", mapOf("Depth" to "1"), body.toByteArray())
        if (r.code == 401 || r.code == 403) throw AuthException("WebDAV: HTTP ${r.code}")
        if (r.code != 207 && r.code != 200) throw IOException("WebDAV PROPFIND: HTTP ${r.code}")
        return parseMultistatus(String(r.body, Charsets.UTF_8), url)
    }

    internal fun parseMultistatus(xml: String, requestUrl: String): List<RemoteEntry> {
        val f = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true; setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
        val doc = f.newDocumentBuilder().parse(xml.byteInputStream())
        val dav = "DAV:"
        val responses = doc.getElementsByTagNameNS(dav, "response")
        val selfPath = java.net.URI(requestUrl).path.trimEnd('/')
        val out = ArrayList<RemoteEntry>()
        for (i in 0 until responses.length) {
            val r = responses.item(i) as org.w3c.dom.Element
            val href = r.getElementsByTagNameNS(dav, "href").item(0)?.textContent?.trim() ?: continue
            val hrefPath = (if (href.startsWith("http")) java.net.URI(href).rawPath else href)
            if (URLDecoder.decode(hrefPath, "UTF-8").trimEnd('/') == URLDecoder.decode(selfPath, "UTF-8")) continue
            val isDir = r.getElementsByTagNameNS(dav, "collection").length > 0
            val size = r.getElementsByTagNameNS(dav, "getcontentlength").item(0)?.textContent?.trim()?.toLongOrNull()
            val mod = r.getElementsByTagNameNS(dav, "getlastmodified").item(0)?.textContent?.trim()?.let { runCatching {
                java.time.ZonedDateTime.parse(it, java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli() }.getOrNull() }
            val decoded = URLDecoder.decode(hrefPath.trimEnd('/'), "UTF-8")
            val url = java.net.URI(requestUrl).resolve(hrefPath).toString()
            out += RemoteEntry(decoded.substringAfterLast('/'), url, isDir, size, mod)
        }
        return out.sortedWith(compareBy({ !it.dir }, { it.name.lowercase() }))
    }

    override fun open(entry: RemoteEntry): ByteSource {
        val url = entry.path
        val length = entry.size ?: http.range(url, 0, 1).second ?: throw IOException("$url: unknown length")
        return RemoteByteSource("webdav|$url|$length|${entry.modified}", length, cache) { from, len -> http.range(url, from, len).first }
    }
}

/**
 * Subsonic / OpenSubsonic. Only the `download` endpoint is used: it returns the original file,
 * where `stream` may transcode. Token authentication (salted MD5), never the plain password on
 * the wire.
 */
class SubsonicLibrary(
    override val name: String,
    private val baseUrl: String,
    private val credentials: Credentials,
    pin: CertificatePin? = null,
    private val cache: BlockCache? = null,
) : RemoteLibrary {
    private val http = HttpTransport({ null }, pin)
    private val root = baseUrl.trimEnd('/')
    private val json = Json { ignoreUnknownKeys = true }
    private val rnd = SecureRandom()

    private fun auth(): String {
        val salt = ByteArray(8).also { rnd.nextBytes(it) }.joinToString("") { "%02x".format(it) }
        val token = MessageDigest.getInstance("MD5").digest((credentials.password + salt).toByteArray()).joinToString("") { "%02x".format(it) }
        return "u=${enc(credentials.user)}&t=$token&s=$salt&v=1.16.1&c=Fidelis&f=json"
    }

    private fun call(method: String, params: String = ""): JsonObject {
        val r = http.request("$root/rest/$method.view?${auth()}${if (params.isNotEmpty()) "&$params" else ""}")
        if (r.code != 200) throw IOException("Subsonic $method: HTTP ${r.code}")
        val resp = json.parseToJsonElement(String(r.body, Charsets.UTF_8)).jsonObject["subsonic-response"]?.jsonObject ?: throw IOException("not a Subsonic response")
        if (resp["status"]?.jsonPrimitive?.content != "ok") {
            val err = resp["error"]?.jsonObject
            val code = err?.get("code")?.jsonPrimitive?.content?.toIntOrNull()
            val msg = err?.get("message")?.jsonPrimitive?.content ?: "error"
            if (code == 40 || code == 41) throw AuthException("Subsonic: $msg")
            throw IOException("Subsonic $method: $msg")
        }
        return resp
    }

    fun ping() { call("ping") }

    private fun JsonElement?.list(): List<JsonObject> = when (this) { is JsonArray -> map { it.jsonObject }; is JsonObject -> listOf(this); else -> emptyList() }
    private fun JsonObject.s(k: String) = this[k]?.jsonPrimitive?.content

    /** "" = the artist index; "artist:<id>" = albums; "album:<id>" = tracks. Folder-agnostic (ID3 browsing). */
    override fun list(path: String): List<RemoteEntry> = when {
        path.isEmpty() -> call("getArtists")["artists"]?.jsonObject?.get("index").list()
            .flatMap { it["artist"].list() }.map { RemoteEntry(it.s("name") ?: "?", "artist:${it.s("id")}", true) }
        path.startsWith("artist:") -> call("getArtist", "id=${enc(path.removePrefix("artist:"))}")["artist"]?.jsonObject?.get("album").list()
            .map { RemoteEntry(it.s("name") ?: "?", "album:${it.s("id")}", true, artist = it.s("artist")) }
        path.startsWith("album:") -> call("getAlbum", "id=${enc(path.removePrefix("album:"))}")["album"]?.jsonObject?.get("song").list()
            .map { RemoteEntry(it.s("title") ?: "?", "song:${it.s("id")}", false, it.s("size")?.toLongOrNull(), artist = it.s("artist"), album = it.s("album")) }
        else -> emptyList()
    }

    fun search(query: String): List<RemoteEntry> = call("search3", "query=${enc(query)}&songCount=50&albumCount=0&artistCount=0")["searchResult3"]?.jsonObject?.get("song").list()
        .map { RemoteEntry(it.s("title") ?: "?", "song:${it.s("id")}", false, it.s("size")?.toLongOrNull(), artist = it.s("artist"), album = it.s("album")) }

    /** The original-file URL (never `stream`). */
    fun downloadUrl(id: String) = "$root/rest/download.view?${auth()}&id=${enc(id)}"

    override fun open(entry: RemoteEntry): ByteSource {
        val id = entry.path.removePrefix("song:")
        val length = entry.size ?: http.range(downloadUrl(id), 0, 1).second ?: throw IOException("unknown length")
        // A fresh token per request: the URL carries the salted token, so build it each time.
        return RemoteByteSource("subsonic|$root|$id|$length", length, cache) { from, len -> http.range(downloadUrl(id), from, len).first }
    }
}

/** SMB2/3 shares (smbj). Paths are relative to the share. */
class SmbLibrary(
    override val name: String,
    private val host: String,
    private val share: String,
    private val credentials: Credentials?,
    private val domain: String? = null,
    private val cache: BlockCache? = null,
) : RemoteLibrary {
    private val client = com.hierynomus.smbj.SMBClient()
    private var disk: com.hierynomus.smbj.share.DiskShare? = null

    @Synchronized private fun share(): com.hierynomus.smbj.share.DiskShare {
        disk?.takeIf { it.isConnected }?.let { return it }
        val conn = client.connect(host)
        val ctx = if (credentials == null) com.hierynomus.smbj.auth.AuthenticationContext.anonymous()
            else com.hierynomus.smbj.auth.AuthenticationContext(credentials.user, credentials.password.toCharArray(), domain)
        return (conn.authenticate(ctx).connectShare(share) as com.hierynomus.smbj.share.DiskShare).also { disk = it }
    }

    /** Runs [op], reconnecting once if the connection dropped (sleep, network change). */
    private fun <T> withShare(op: (com.hierynomus.smbj.share.DiskShare) -> T): T = try { op(share()) } catch (e: Exception) {
        synchronized(this) { runCatching { disk?.close() }; disk = null }
        try { op(share()) } catch (e2: com.hierynomus.mssmb2.SMBApiException) { throw IOException("SMB: ${e2.message}", e2) }
    }

    override fun list(path: String): List<RemoteEntry> = withShare { s ->
        s.list(path.replace('/', '\\')).filter { it.fileName != "." && it.fileName != ".." }.map {
            val dir = (it.fileAttributes and 0x10L) != 0L
            RemoteEntry(it.fileName, (if (path.isEmpty()) "" else path.trimEnd('/') + "/") + it.fileName, dir, it.endOfFile, it.changeTime.toEpochMillis())
        }.sortedWith(compareBy({ !it.dir }, { it.name.lowercase() }))
    }

    override fun open(entry: RemoteEntry): ByteSource {
        val p = entry.path.replace('/', '\\')
        val length = entry.size ?: withShare { it.getFileInformation(p).standardInformation.endOfFile }
        return RemoteByteSource("smb|$host|$share|${entry.path}|$length|${entry.modified}", length, cache) { from, len ->
            withShare { s ->
                s.openFile(p, java.util.EnumSet.of(com.hierynomus.msdtyp.AccessMask.GENERIC_READ), null,
                    com.hierynomus.mssmb2.SMB2ShareAccess.ALL, com.hierynomus.mssmb2.SMB2CreateDisposition.FILE_OPEN, null).use { f ->
                    val out = ByteArray(len); var n = 0
                    while (n < len) { val k = f.read(out, from + n, n, len - n); if (k <= 0) break; n += k }
                    out.copyOf(n)
                }
            }
        }
    }

    override fun close() { runCatching { disk?.close() }; runCatching { client.close() } }
}

/** A saved source (no secrets: the password lives in the platform's secret store under [id]). */
@kotlinx.serialization.Serializable
data class SourceConfig(val id: String, val kind: String, val name: String, val url: String, val user: String? = null,
                        val share: String? = null, val domain: String? = null, val certificateSha256: String? = null) {
    fun open(password: String?, cacheDir: File?): RemoteLibrary {
        val creds = user?.let { Credentials(it, password.orEmpty()) }
        val pin = certificateSha256?.let { CertificatePin(it) }
        val cache = cacheDir?.let { BlockCache(File(it, id)) }
        return when (kind) {
            "subsonic" -> SubsonicLibrary(name, url, creds ?: throw IOException("Subsonic needs a user"), pin, cache)
            "webdav" -> WebDavLibrary(name, url, creds, pin, cache)
            "smb" -> SmbLibrary(name, url, share ?: throw IOException("SMB needs a share"), creds, domain, cache)
            else -> throw IOException("unknown source kind $kind")
        }
    }
}
