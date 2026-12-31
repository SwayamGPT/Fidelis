package com.fidelis.desktop.bridge

import com.fidelis.desktop.library.DesktopTrack
import com.fidelis.netsource.RemoteEntry
import com.fidelis.netsource.SourceManager

/** A network source as the front end lists it (never its password). */
data class SourceView(val id: String, val kind: String, val name: String, val url: String, val user: String?, val share: String?, val pinned: Boolean)

/** A folder or file on a source. */
data class EntryView(val name: String, val path: String, val dir: Boolean, val size: Long?, val artist: String?, val album: String?, val playable: Boolean)

/** The result of "Check": connected (with the entries at the top), or why not, with a certificate to pin if that is what is missing. */
data class CheckResult(val ok: Boolean, val message: String, val fingerprint: String?)

/**
 * Network sources (Subsonic, WebDAV, SMB) for the Windows front end, as the old Network page used them. Listing and
 * checking reach the server, so the bridge answers those calls in the background.
 */
class NetworkBridge(private val sources: SourceManager, private val play: (List<DesktopTrack>, Int) -> Unit) {
    fun list(): List<SourceView> = sources.sources().map { SourceView(it.id, it.kind, it.name, it.url, it.user, it.share, it.certificateSha256 != null) }

    fun browse(id: String, path: String): List<EntryView> {
        val kind = kindOf(id)
        return sources.library(id).list(path).map { EntryView(it.name, it.path, it.dir, it.size, it.artist, it.album, !it.dir && playable(kind, it)) }
    }

    /** Plays the playable files of folder [path], starting at [file]. */
    fun play(id: String, path: String, file: String) {
        val kind = kindOf(id)
        val lib = sources.library(id)
        val files = lib.list(path).filter { !it.dir && playable(kind, it) }.ifEmpty { error("nothing here can be played") }
        val tracks = files.map { f -> DesktopTrack("net:$id:${f.path}", f.name, f.artist ?: "", f.album ?: "", 1, 0, 0, "network") { lib.open(f) } }
        play(tracks, files.indexOfFirst { it.path == file }.coerceAtLeast(0))
    }

    /** As the old form: a failed HTTPS check without a pin offers the server's certificate fingerprint to confirm. */
    fun check(kind: String, url: String, user: String?, password: String?, share: String?, domain: String?, pin: String?): CheckResult {
        val first = sources.test(kind, url, user, password, share, domain, pin)
        first.onSuccess { return CheckResult(true, "Connected: $it entries at the top level", null) }
        if (url.startsWith("https") && pin == null) SourceManager.certificateFingerprint(url)?.let { fp ->
            return CheckResult(false, "Not connected: confirm the certificate fingerprint shown, then check again", fp)
        }
        return CheckResult(false, "Not connected: ${first.exceptionOrNull()?.message}", null)
    }

    fun add(kind: String, name: String, url: String, user: String?, password: String?, share: String?, domain: String?, pin: String?): SourceView =
        sources.add(kind, name, url, user, password, share, domain, pin).let { SourceView(it.id, it.kind, it.name, it.url, it.user, it.share, it.certificateSha256 != null) }

    fun remove(id: String) = sources.remove(id)

    private fun kindOf(id: String) = sources.sources().firstOrNull { it.id == id }?.kind ?: error("no source $id")
    private fun playable(kind: String, e: RemoteEntry) = kind == "subsonic" || e.name.substringAfterLast('.').lowercase() in com.fidelis.codec.flac.AudioFormats.playableExtensions
}
