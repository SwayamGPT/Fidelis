package com.fidelis.netsource

import com.fidelis.codec.flac.ByteSource

/** A file or folder on a network source. */
data class RemoteEntry(
    val name: String,
    /** Source-specific locator (a path, a URL or a Subsonic id). */
    val path: String,
    val dir: Boolean,
    val size: Long? = null,
    val modified: Long? = null,
    val artist: String? = null,
    val album: String? = null,
)

/**
 * A network music source. Fidelis always fetches the **original file** and plays it with its
 * own engine (FLAC CRCs and MD5 rechecked on play); nothing is transcoded on the way.
 */
interface RemoteLibrary : AutoCloseable {
    val name: String
    /** Lists a folder ("" = the root). */
    fun list(path: String): List<RemoteEntry>
    /** Opens a file for random-access reads (through the block cache). */
    fun open(entry: RemoteEntry): ByteSource
    override fun close() {}
}

/** Credentials for a source (kept by the platform's secret store: Android Keystore, Windows DPAPI). */
data class Credentials(val user: String, val password: String) {
    override fun toString() = "Credentials($user, ****)"
}

class AuthException(message: String) : java.io.IOException(message)
