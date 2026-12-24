package com.fidelis.djmodel

import com.fidelis.analysis.MiniJson
import java.io.File
import java.io.RandomAccessFile

/** One model of the catalogue (spec §14). It is offered only when fully pinned. */
data class ModelEntry(
    val id: String, val name: String, val tier: String, val family: String, val repo: String, val quant: String,
    val minRamGb: Int, val licence: String, val licenceUrl: String?, val nonCommercial: Boolean, val optIn: Boolean, val fallback: Boolean,
    val licenceChecked: Boolean, val layers: Int, val kvDim: Int, val approxBytes: Long,
    val revision: String?, val file: String?, val size: Long?, val sha256: String?,
) {
    /** Pinned: repository, immutable revision, file name, size and SHA-256 are all known (C12). */
    val pinned get() = revision?.matches(Regex("[0-9a-f]{40}")) == true && file != null && size != null && size > 0 && sha256?.matches(Regex("[0-9a-f]{64}")) == true
    /** Non-commercial licences need their exact text checked at the pinned revision before they are offered. */
    val offerable get() = pinned && (!nonCommercial || licenceChecked)
    val url get() = "https://huggingface.co/$repo/resolve/$revision/$file"
    val bytes get() = size ?: approxBytes
}

class Catalog(val runtimeCommit: String, val models: List<ModelEntry>) {
    fun byId(id: String) = models.firstOrNull { it.id == id }

    /**
     * What a device is offered (spec §14): by RAM, never above the device; Large and non-commercial entries are
     * opt-in; the default is the Small tier below 6 GB, Medium from 6 GB and on Windows.
     */
    fun offered(ramGb: Double, windows: Boolean): List<ModelEntry> = models.filter { it.offerable && ramGb >= it.minRamGb }

    fun default(ramGb: Double, windows: Boolean): ModelEntry? {
        val tier = if (windows || ramGb >= 6) "MEDIUM" else "SMALL"
        val o = offered(ramGb, windows).filter { !it.optIn }
        return o.firstOrNull { it.tier == tier && !it.fallback } ?: o.firstOrNull { it.tier == tier } ?: o.firstOrNull { it.tier == "SMALL" }
    }

    companion object {
        fun load(): Catalog = parse(Catalog::class.java.getResourceAsStream("models-v1.json")!!.bufferedReader().readText())
        fun parse(json: String): Catalog {
            val m = MiniJson.parse(json) as Map<*, *>
            val rt = (m["runtime"] as Map<*, *>)["commit"] as String
            return Catalog(rt, (m["models"] as List<*>).map { x ->
                val e = x as Map<*, *>
                fun s(k: String) = e[k] as String?
                fun l(k: String) = (e[k] as Number?)?.toLong()
                ModelEntry(s("id")!!, s("name")!!, s("tier")!!, s("family")!!, s("repo")!!, s("quant")!!, l("minRamGb")!!.toInt(), s("licence")!!, s("licenceUrl"),
                    e["nonCommercial"] == true, e["optIn"] == true, e["fallback"] == true, e["licenceChecked"] != false, l("layers")!!.toInt(), l("kvDim")!!.toInt(),
                    l("approxBytes")!!, s("revision"), s("file"), l("size"), s("sha256"))
            })
        }
    }
}

/** The GGUF header: magic, version, counts, and the metadata the app needs (architecture, dimensions). */
class GgufHeader(val version: Int, val tensors: Long, val kv: Map<String, Any?>) {
    val architecture get() = kv["general.architecture"] as? String
    fun int(key: String) = (kv[key] as? Number)?.toLong()
    val layers get() = architecture?.let { int("$it.block_count") }
    /** Key/value width per layer (heads_kv × head size), for the KV cache estimate. */
    val kvDim: Long? get() {
        val a = architecture ?: return null
        val headsKv = int("$a.attention.head_count_kv") ?: int("$a.attention.head_count") ?: return null
        val keyLen = int("$a.attention.key_length") ?: run { val e = int("$a.embedding_length") ?: return null; val h = int("$a.attention.head_count") ?: return null; e / h }
        return headsKv * keyLen
    }

    companion object {
        /** Reads and checks the header; anything unexpected is refused (C12: verified before loading). */
        fun read(f: File): GgufHeader = RandomAccessFile(f, "r").use { r ->
            fun u8() = r.readUnsignedByte()
            fun u32(): Long { val b = ByteArray(4); r.readFully(b); return (b[0].toLong() and 0xff) or ((b[1].toLong() and 0xff) shl 8) or ((b[2].toLong() and 0xff) shl 16) or ((b[3].toLong() and 0xff) shl 24) }
            fun u64(): Long = u32() or (u32() shl 32)
            fun str(): String { val n = u64(); require(n in 0..65536) { "a GGUF string is too long" }; val b = ByteArray(n.toInt()); r.readFully(b); return String(b, Charsets.UTF_8) }
            val magic = ByteArray(4); r.readFully(magic)
            require(String(magic, Charsets.ISO_8859_1) == "GGUF") { "not a GGUF file" }
            val version = u32().toInt()
            require(version in 2..3) { "unsupported GGUF version $version" }
            val tensors = u64(); val kvCount = u64()
            require(tensors in 1..100_000 && kvCount in 1..10_000) { "implausible GGUF header" }
            val kv = HashMap<String, Any?>()
            fun value(type: Long): Any? = when (type.toInt()) {
                0 -> u8().toLong(); 1 -> r.readByte().toLong(); 2 -> { val b = ByteArray(2); r.readFully(b); ((b[0].toInt() and 0xff) or ((b[1].toInt() and 0xff) shl 8)).toLong() }
                3 -> { val b = ByteArray(2); r.readFully(b); ((b[0].toInt() and 0xff) or (b[1].toInt() shl 8)).toLong() }
                4 -> u32(); 5 -> u32().toInt().toLong(); 6 -> java.lang.Float.intBitsToFloat(u32().toInt()).toDouble(); 7 -> u8() != 0
                8 -> str()
                9 -> { val t = u32(); val n = u64(); require(n in 0..10_000_000) { "a GGUF array is too long" }
                       if (n > 64) { repeat(n.toInt()) { value(t) }; "[array of $n]" } else (0 until n).map { value(t) } }
                10 -> u64(); 11 -> u64(); 12 -> java.lang.Double.longBitsToDouble(u64())
                else -> throw IllegalArgumentException("unknown GGUF value type $type")
            }
            repeat(kvCount.toInt()) { val k = str(); kv[k] = value(u32()) }
            GgufHeader(version, tensors, kv)
        }
    }
}

/**
 * Memory admission (C12): `M_required = M_weights + M_KV(context 2048, f16) + M_runtime + M_headroom`
 * (512 MB on Android, 1 GB on Windows), compared with available memory; then a real load in the host process.
 * A failed load is remembered for that model and runtime and not tried again.
 */
object Admission {
    const val CONTEXT = 2048
    const val RUNTIME_BYTES = 200L shl 20

    fun required(weights: Long, layers: Long, kvDim: Long, windows: Boolean): Long =
        weights + 2L * layers * CONTEXT * kvDim * 2 + RUNTIME_BYTES + (if (windows) 1L shl 30 else 512L shl 20)

    fun fits(available: Long, weights: Long, layers: Long, kvDim: Long, windows: Boolean) = available >= required(weights, layers, kvDim, windows)
}
