package com.fidelis.desktop.bridge

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.lang.reflect.Modifier
import java.util.concurrent.ConcurrentHashMap

/**
 * State objects to JSON for the WinUI front end, from their fields (data classes in declaration order).
 *
 * What cannot cross a process is left out: functions (file openers, callbacks), byte sources, stream handles
 * and threads. A [com.fidelis.desktop.library.DesktopTrack] becomes its plain fields plus `streamed`.
 * A case of a sealed state (such as `DesktopUpdate.Available`) carries `"type"`: its simple name.
 * The format is pinned by the fixtures the bridge tests write; the C# side reads them strictly.
 */
object JsonOut {
    private const val MAX_DEPTH = 24
    private val fieldsOf = ConcurrentHashMap<Class<*>, List<java.lang.reflect.Field>>()
    private val skipped = listOf(
        Function::class.java, com.fidelis.codec.flac.ByteSource::class.java,
        AutoCloseable::class.java, Thread::class.java, java.util.concurrent.Executor::class.java, Lazy::class.java,
        kotlinx.coroutines.flow.Flow::class.java, java.io.InputStream::class.java, java.io.OutputStream::class.java,
    )

    fun encode(v: Any?): JsonElement = enc(v, 0)

    private fun skip(c: Class<*>) = skipped.any { it.isAssignableFrom(c) } || c.name.startsWith("kotlinx.coroutines.") || c.isSynthetic

    private fun enc(v: Any?, depth: Int): JsonElement {
        if (depth > MAX_DEPTH) return JsonNull
        return when (v) {
            null, Unit -> JsonNull
            is JsonElement -> v
            is String -> JsonPrimitive(v)
            is Boolean -> JsonPrimitive(v)
            is Float -> if (v.isFinite()) JsonPrimitive(v) else JsonNull
            is Double -> if (v.isFinite()) JsonPrimitive(v) else JsonNull
            is Number -> JsonPrimitive(v)
            is Char -> JsonPrimitive(v.toString())
            is Enum<*> -> JsonPrimitive(v.name)
            is java.io.File -> JsonPrimitive(v.path)
            is java.nio.file.Path -> JsonPrimitive(v.toString())
            is java.net.URI -> JsonPrimitive(v.toString())
            is java.util.BitSet -> JsonArray(v.stream().toArray().map { JsonPrimitive(it) })
            is IntArray -> JsonArray(v.map { JsonPrimitive(it) })
            is LongArray -> JsonArray(v.map { JsonPrimitive(it) })
            is FloatArray -> JsonArray(v.map { if (it.isFinite()) JsonPrimitive(it) else JsonNull })
            is DoubleArray -> JsonArray(v.map { if (it.isFinite()) JsonPrimitive(it) else JsonNull })
            is ByteArray -> JsonNull // raw bytes never go to the UI
            is Array<*> -> JsonArray(v.map { enc(it, depth + 1) })
            is Collection<*> -> JsonArray(v.map { enc(it, depth + 1) })
            is Map<*, *> -> JsonObject(v.entries.associate { (k, x) -> k.toString() to enc(x, depth + 1) })
            is Pair<*, *> -> JsonArray(listOf(enc(v.first, depth + 1), enc(v.second, depth + 1)))
            is com.fidelis.desktop.library.DesktopTrack -> JsonObject(fields(v, depth) + ("streamed" to JsonPrimitive(v.streamed != null)))
            else -> if (skip(v.javaClass)) JsonNull else JsonObject(fields(v, depth))
        }
    }

    private fun fields(v: Any, depth: Int): Map<String, JsonElement> {
        val c = v.javaClass
        val out = LinkedHashMap<String, JsonElement>()
        // Only a case of a sealed type needs its name (DesktopUpdate.Available); other nested classes (an indexer in the
        // torrent settings, a cover) are plain data and carry none.
        if (c.enclosingClass != null && !c.isAnonymousClass && sealedCase(c)) out["type"] = JsonPrimitive(c.simpleName)
        for (f in fieldsOf.getOrPut(c) { declared(c) }) {
            val x = runCatching { f.get(v) }.getOrNull()
            if (x != null && skip(x.javaClass)) continue
            out[f.name] = enc(x, depth + 1)
        }
        return out
    }

    private fun declared(c: Class<*>): List<java.lang.reflect.Field> {
        val chain = generateSequence(c) { it.superclass }.takeWhile { it != Any::class.java && !it.name.startsWith("java.") }.toList().reversed()
        return chain.flatMap { k -> k.declaredFields.filter { f ->
            !Modifier.isStatic(f.modifiers) && !f.isSynthetic && !f.name.contains('$') && !skip(f.type) &&
                // A streamed queue item is reported as `streamed`, never itself.
                f.type != com.fidelis.playback.QueueItem::class.java
        } }.onEach { it.isAccessible = true }
    }

    /**
     * A case of a sealed state: nested inside the type it extends (`DesktopUpdate.Available : DesktopUpdate`). The
     * front end tells the cases apart by "type". Plain Java reflection (the core ships no kotlin-reflect).
     */
    private fun sealedCase(c: Class<*>): Boolean {
        val outer = c.enclosingClass ?: return false
        return c.superclass == outer || outer in c.interfaces
    }
}
