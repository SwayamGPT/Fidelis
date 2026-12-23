package com.fidelis.codec.pcm

import com.fidelis.codec.flac.ByteArraySource
import com.fidelis.codec.flac.Decoders
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Golden fixtures encoded by independent tools (the `flac` CLI, ffmpeg, and a Python writer for
 * 12/20-bit), with expected canonical hashes computed by an independent Python implementation
 * (src/test/resources/golden/expected.txt). The same samples must give the same `pcm_sha256`
 * in every container.
 */
class GoldenIdentityTest {
    private val expected: Map<String, String> = javaClass.getResource("/golden/expected.txt")!!.readText()
        .lines().filter { it.isNotBlank() }.associate { it.substringBefore(' ') to it.substringAfter(' ') }

    private fun verify(name: String): VerificationResult {
        val bytes = javaClass.getResource("/golden/$name")!!.readBytes()
        return Decoders.open(ByteArraySource(bytes)).use { PcmVerify.verify(it) }
    }

    private fun check(group: String, vararg files: String) {
        for (f in files) {
            val r = verify(f)
            assertTrue(r.verified, "$f: ${r.problems}")
            assertNotNull(r.pcmIdentity, f)
            assertEquals(expected.getValue(group), r.pcmIdentity!!.sha256Hex, "$f does not match the independent hash for $group")
        }
    }

    @Test fun twentyFourBitAcrossFlacWavAiff() = check("s24", "s24.flac", "s24.wav", "s24.aiff")
    @Test fun sixteenBitAcrossFlacWavAndSowt() = check("s16", "s16.flac", "s16.wav", "s16_sowt.aifc")
    @Test fun twentyBitLeftJustifiedAcrossFlacWavExtensibleAiff() = check("s20", "s20.flac", "s20_ext.wav", "s20.aiff")
    @Test fun twelveBitAiffLeftJustified() = check("s12", "s12_mono.aiff")
    @Test fun eightBitWavUnsignedMatchesAiffSigned() = check("s8", "s8.wav", "s8.aiff")
    @Test fun fivePointOneExtensibleMask() = check("s24_51", "s24_51.wav")

    @Test fun wordingForContainerOnlyFormats() {
        assertEquals(VerificationWording.CONTAINER_ONLY, VerificationWording.of("WAV", verify("s24.wav")))
        assertEquals(VerificationWording.FLAC_FULL, VerificationWording.of("FLAC", verify("s24.flac")))
    }
}
