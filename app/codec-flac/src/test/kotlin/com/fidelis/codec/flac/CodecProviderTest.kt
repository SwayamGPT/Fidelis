package com.fidelis.codec.flac

import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class CodecProviderTest {
    private fun flac(bits: Int, seed: Int): ByteArray {
        val r = Random(seed); val lim = 1 shl (bits - 1)
        val s = IntArray(44100 * 2) { r.nextInt(-lim, lim) }
        return ByteArrayOutputStream().also { FlacWriter.write(it, s, 44100, 2, bits) }.toByteArray()
    }

    private fun pcmSha(dec: TrackDecoder): String {
        val md = MessageDigest.getInstance("SHA-256"); val b = ByteArray(4)
        while (true) {
            val f = dec.decodeFrame() ?: break
            for (i in 0 until f.blockSize) for (c in 0 until f.channels) { val v = f.samples[c][i]; b[0] = v.toByte(); b[1] = (v shr 8).toByte(); b[2] = (v shr 16).toByte(); b[3] = (v shr 24).toByte(); md.update(b) }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    @Test fun providersAreFoundByContent() {
        assertEquals("FLAC", Codecs.find(ByteArraySource(flac(16, 1)))!!.codec)
        val wav = "RIFF\u0000\u0000\u0000\u0000WAVEfmt ".toByteArray(Charsets.ISO_8859_1)
        assertEquals("WAV", Codecs.find(ByteArraySource(wav))!!.codec)
        assertTrue(Codecs.find(ByteArraySource(wav))!!.implemented)
        val mp3 = "ID3\u0004\u0000\u0000\u0000\u0000\u0000\u0000\u0000\u0000".toByteArray(Charsets.ISO_8859_1)
        val p = Codecs.find(ByteArraySource(mp3))!!
        assertEquals("MP3", p.codec); assertFalse(p.implemented)
        val e = runCatching { Decoders.open(ByteArraySource(mp3)) }.exceptionOrNull()
        assertTrue(e?.message?.contains("not supported yet") == true, e?.message)
    }

    @Test fun flacDecoderDeclaresWhatItGuarantees() {
        val d = Decoders.open(ByteArraySource(flac(24, 2)))
        val c = d.capabilities
        assertEquals(IntegrityCapability.MD5_AND_FRAME_CRC, c.integrity); assertEquals(SeekCapability.SAMPLE_EXACT, c.seek)
        assertTrue(c.deterministic); assertTrue(c.crossPlatformDeterministic, "golden decode tests run on Linux and Windows CI")
        assertEquals(0, c.delayFrames); assertEquals(0, c.paddingFrames)
    }

    @Test fun decodingIsDeterministic() {
        val f = flac(24, 3)
        assertEquals(pcmSha(Decoders.open(ByteArraySource(f))), pcmSha(Decoders.open(ByteArraySource(f))))
    }
}
