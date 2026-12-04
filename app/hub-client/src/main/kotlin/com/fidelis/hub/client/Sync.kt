package com.fidelis.hub.client

import com.fidelis.hub.api.HubJson
import com.fidelis.hub.api.LibraryDto
import kotlinx.serialization.Serializable
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/** The phone's copy of the hub catalog, with the committed cursor it reflects. */
@Serializable
data class Mirror(val library: LibraryDto, val cursor: Long, val syncedAt: Long)

interface MirrorStore {
    fun load(): Mirror?
    fun save(m: Mirror)
}

/** JSON file replaced atomically: a crash leaves the previous complete mirror, never a partial one. */
class FileMirrorStore(private val file: File) : MirrorStore {
    override fun load(): Mirror? = if (file.isFile) runCatching { HubJson.decodeFromString(Mirror.serializer(), file.readText()) }.getOrNull() else null
    override fun save(m: Mirror) {
        file.parentFile?.mkdirs()
        val tmp = File(file.parentFile, file.name + ".tmp")
        tmp.writeText(HubJson.encodeToString(Mirror.serializer(), m))
        Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
    }
}

/** What the sync client needs from the hub (so tests can run it against a fake). */
interface SyncSource {
    fun changes(cursor: Long): HubClient.Changes
    fun library(): LibraryDto
}

fun HubClient.asSyncSource() = object : SyncSource {
    override fun changes(cursor: Long) = this@asSyncSource.changes(cursor)
    override fun library() = this@asSyncSource.library()
}

sealed interface SyncResult {
    data class UpToDate(val cursor: Long) : SyncResult
    data class Updated(val cursor: Long, val changes: Int, val fullSnapshot: Boolean) : SyncResult
}

/**
 * Keeps the mirror current. The change log decides *whether* anything changed since the cursor
 * (a committed version, never a timestamp); the catalog is then re-read as one consistent document
 * whose own cursor becomes the new one. A cursor the hub no longer has (410) falls back to the
 * full snapshot. v1 trades bandwidth for simplicity: entity-level apply can come later without
 * changing the cursor contract.
 */
class SyncClient(private val source: SyncSource, private val store: MirrorStore, private val clock: () -> Long = System::currentTimeMillis) {
    fun mirror(): Mirror? = store.load()

    @Synchronized
    fun sync(): SyncResult {
        val m = store.load() ?: return full(0)
        var cursor = m.cursor
        var count = 0
        while (true) {
            when (val c = source.changes(cursor)) {
                HubClient.Changes.Expired -> return full(0)
                is HubClient.Changes.Page -> {
                    count += c.dto.changes.size
                    cursor = c.dto.cursor
                    if (!c.dto.more) break
                }
            }
        }
        if (count == 0) return SyncResult.UpToDate(m.cursor)
        val lib = source.library()
        store.save(Mirror(lib, lib.cursor, clock()))
        return SyncResult.Updated(lib.cursor, count, fullSnapshot = false)
    }

    private fun full(count: Int): SyncResult {
        val lib = source.library()
        store.save(Mirror(lib, lib.cursor, clock()))
        return SyncResult.Updated(lib.cursor, count, fullSnapshot = true)
    }
}
