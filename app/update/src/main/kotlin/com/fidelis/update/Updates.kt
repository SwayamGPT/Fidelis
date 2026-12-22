package com.fidelis.update

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.security.MessageDigest

/** X.Y.Z or X.Y.Z-suffix; a suffix sorts before the plain version (0.2.0-rc1 < 0.2.0). */
data class Version(val major: Int, val minor: Int, val patch: Int, val suffix: String?) : Comparable<Version> {
    override fun compareTo(other: Version): Int = compareValuesBy(this, other, { it.major }, { it.minor }, { it.patch }).takeIf { it != 0 } ?: when {
        suffix == other.suffix -> 0
        suffix == null -> 1
        other.suffix == null -> -1
        else -> suffix.compareTo(other.suffix)
    }
    override fun toString() = "$major.$minor.$patch" + (suffix?.let { "-$it" } ?: "")

    companion object {
        private val re = Regex("""^v?(\d+)\.(\d+)\.(\d+)(?:-([0-9A-Za-z.-]+))?$""")
        fun parse(s: String): Version? = re.matchEntire(s.trim())?.destructured?.let { (a, b, c, d) -> Version(a.toInt(), b.toInt(), c.toInt(), d.ifEmpty { null }) }
    }
}

data class Asset(val name: String, val url: String, val size: Long, val sha256: String?)
data class Release(val version: Version, val tag: String, val prerelease: Boolean, val notes: String, val page: String, val assets: List<Asset>)

/** Which file of a release this installation can use. */
enum class Target { ANDROID_SIGNED, ANDROID_DEBUG, WINDOWS_MSI }

/**
 * Finds updates in the project's GitHub Releases. Nothing is installed without a matching
 * SHA-256 (from the API's asset digest or the release's `.sha256` file).
 */
class Updater(
    private val repo: String = "SwayamGPT/Fidelis",
    private val get: (String) -> String = ::httpGet,
) {
    private val json = Json { ignoreUnknownKeys = true }

    fun releases(): List<Release> = json.parseToJsonElement(get("https://api.github.com/repos/$repo/releases?per_page=20")).jsonArray.mapNotNull { e ->
        val o = e.jsonObject
        if (o["draft"]?.jsonPrimitive?.booleanOrNull == true) return@mapNotNull null
        val tag = o["tag_name"]?.jsonPrimitive?.content ?: return@mapNotNull null
        val v = Version.parse(tag) ?: return@mapNotNull null
        val assets = o["assets"]?.jsonArray?.map { a -> a.jsonObject.let {
            Asset(it.s("name"), it.s("browser_download_url"), it["size"]?.jsonPrimitive?.longOrNull ?: 0,
                it["digest"]?.jsonPrimitive?.content?.removePrefix("sha256:")?.takeIf { d -> d.length == 64 })
        } }.orEmpty()
        Release(v, tag, o["prerelease"]?.jsonPrimitive?.booleanOrNull == true, o["body"]?.jsonPrimitive?.content.orEmpty(), o.s("html_url"), assets)
    }

    /** The newest release above [current] that has a file for [target], or null. */
    fun check(current: String, target: Target, includePrereleases: Boolean): Pair<Release, Asset>? {
        val now = Version.parse(current) ?: return null
        return releases().asSequence()
            .filter { includePrereleases || !it.prerelease }
            .filter { it.version > now }
            .sortedByDescending { it.version }
            .mapNotNull { r -> assetFor(r, target)?.let { r to it } }
            .firstOrNull()
    }

    /**
     * Downloads [asset] to [dir] and verifies its SHA-256 against the API digest or the release's
     * `<name>.sha256` file. A mismatch or a missing checksum deletes the file and throws.
     */
    fun download(release: Release, asset: Asset, dir: File, progress: (Long, Long) -> Unit = { _, _ -> }): File {
        dir.mkdirs()
        val out = File(dir, asset.name)
        val tmp = File(dir, asset.name + ".part")
        val md = MessageDigest.getInstance("SHA-256")
        val c = URI(asset.url).toURL().openConnection() as HttpURLConnection
        c.connectTimeout = 10_000; c.readTimeout = 30_000; c.setRequestProperty("User-Agent", "Fidelis-updater")
        try {
            if (c.responseCode != 200) throw IOException("download: HTTP ${c.responseCode}")
            val total = c.contentLengthLong.takeIf { it > 0 } ?: asset.size
            var done = 0L
            c.inputStream.use { ins -> tmp.outputStream().use { os ->
                val buf = ByteArray(1 shl 16)
                while (true) { val n = ins.read(buf); if (n < 0) break; os.write(buf, 0, n); md.update(buf, 0, n); done += n; progress(done, total) }
            } }
        } finally { c.disconnect() }
        val got = md.digest().joinToString("") { "%02x".format(it) }
        val want = expectedSha256(release, asset)
        if (want == null || !want.equals(got, ignoreCase = true)) {
            tmp.delete()
            throw IOException(if (want == null) "no checksum published for ${asset.name}; not installing" else "checksum mismatch for ${asset.name}; not installing")
        }
        out.delete(); tmp.renameTo(out)
        return out
    }

    fun expectedSha256(release: Release, asset: Asset): String? = asset.sha256
        ?: release.assets.firstOrNull { it.name == asset.name + ".sha256" }?.let { s -> runCatching { get(s.url).trim().split(Regex("\\s+")).first() }.getOrNull() }
            ?.takeIf { it.length == 64 }

    companion object {
        fun assetFor(r: Release, target: Target): Asset? = r.assets.firstOrNull { a ->
            when (target) {
                Target.ANDROID_SIGNED -> a.name == "fidelis-${r.version}.apk"
                Target.ANDROID_DEBUG -> a.name == "fidelis-${r.version}-debug.apk"
                Target.WINDOWS_MSI -> a.name == "fidelis-player-windows-${r.version}.msi"
            }
        }

        fun httpGet(url: String): String {
            val c = URI(url).toURL().openConnection() as HttpURLConnection
            c.connectTimeout = 10_000; c.readTimeout = 20_000
            c.setRequestProperty("Accept", "application/vnd.github+json"); c.setRequestProperty("User-Agent", "Fidelis-updater")
            try {
                if (c.responseCode != 200) throw IOException("$url: HTTP ${c.responseCode}")
                return c.inputStream.use { it.readBytes().toString(Charsets.UTF_8) }
            } finally { c.disconnect() }
        }
    }

    private fun JsonObject.s(k: String) = this[k]?.jsonPrimitive?.content.orEmpty()
}
