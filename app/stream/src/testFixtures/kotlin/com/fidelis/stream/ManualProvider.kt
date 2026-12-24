package com.fidelis.stream

/**
 * A provider whose transfers do nothing on their own: the test drives [writer] directly, so crash and
 * accounting tests are deterministic.
 */
class ManualProvider(override val name: String = "manual") : StreamProvider {
    val sizes = HashMap<String, Long>()
    @Volatile var writer: BlockWriter? = null
    var completeCheck: (com.fidelis.codec.flac.ByteSource) -> Boolean = { true }

    fun byteAt(ref: String, pos: Long): Byte = ((pos * 131 + ref.hashCode() * 7 + (pos ushr 8)) and 0xff).toByte()
    fun block(ref: String, i: Int, blockSize: Int): ByteArray {
        val size = sizes[ref]!!; val start = i.toLong() * blockSize
        return ByteArray(minOf(blockSize.toLong(), size - start).toInt()) { byteAt(ref, start + it) }
    }

    override fun describe(ref: String) = SourceDescription(SourceKey(name, ref), sizes[ref] ?: error("no $ref"), mapOf("v" to "1"), 1_411_200)
    override fun start(ref: String, desc: SourceDescription, writer: BlockWriter, fromOffset: Long): Transfer {
        this.writer = writer
        return object : Transfer { override fun aim(offset: Long) {}; override fun cancel() {}; override fun join(timeoutMs: Long) = true }
    }
    override fun verifyComplete(content: com.fidelis.codec.flac.ByteSource) = completeCheck(content)
    override fun completionLabel() = "manual"
}
