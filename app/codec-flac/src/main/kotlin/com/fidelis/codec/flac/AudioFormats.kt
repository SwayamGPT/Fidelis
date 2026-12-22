package com.fidelis.codec.flac

/**
 * The one list of audio formats Fidelis knows. Every extension set, MIME filter and "is this
 * lossless" question comes from here instead of hard-coded sets. A file found by name or MIME
 * type is always confirmed by [Codecs.find] (the decoder's sniff wins).
 */
data class AudioFormat(
    val codec: String,
    val extensions: Set<String>,
    val mimeTypes: Set<String>,
    val lossless: Boolean,
    val provider: CodecProvider,
    /** PCM codecs take part in canonical PCM identity; DSD does not. */
    val pcm: Boolean = true,
) {
    val playable: Boolean get() = provider.implemented
}

object AudioFormats {
    val FLAC = AudioFormat("FLAC", setOf("flac"), setOf("audio/flac", "audio/x-flac"), lossless = true, provider = Codecs.FLAC)
    val DSD = AudioFormat("DSD", setOf("dsf", "dff"), setOf("audio/dsf", "audio/x-dsf", "audio/dff", "audio/x-dff"), lossless = true, provider = Codecs.DSD, pcm = false)
    val WAV = AudioFormat("WAV", setOf("wav", "wave"), setOf("audio/wav", "audio/x-wav", "audio/wave", "audio/vnd.wave"), lossless = true, provider = Codecs.WAV)
    val AIFF = AudioFormat("AIFF", setOf("aif", "aiff", "aifc"), setOf("audio/aiff", "audio/x-aiff"), lossless = true, provider = Codecs.AIFF)

    val ALL = listOf(FLAC, DSD, WAV, AIFF)
    /** Formats Fidelis can actually decode today. */
    val PLAYABLE get() = ALL.filter { it.playable }

    val playableExtensions: Set<String> get() = PLAYABLE.flatMap { it.extensions }.toSet()
    val playableMimeTypes: Set<String> get() = PLAYABLE.flatMap { it.mimeTypes }.toSet()

    fun byExtension(ext: String): AudioFormat? = ext.lowercase().let { e -> ALL.firstOrNull { e in it.extensions } }
    fun byCodec(codec: String): AudioFormat? = ALL.firstOrNull { it.codec.equals(codec, ignoreCase = true) }
    fun isLossless(ext: String): Boolean? = byExtension(ext)?.lossless
}
