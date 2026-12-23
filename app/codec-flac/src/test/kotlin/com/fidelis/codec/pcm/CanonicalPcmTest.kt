package com.fidelis.codec.pcm

import com.fidelis.codec.flac.AudioFormats
import com.fidelis.codec.flac.Decoders
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Spec vectors from docs/canonical-pcm.md. They were computed by an independent Python
 * implementation of the spec, not by this code.
 */
class CanonicalPcmTest {
    private fun hash(fmt: PcmFormat, frames: List<IntArray>): PcmIdentity {
        val h = PcmHasher(fmt, frames.size.toLong())
        val planar = Array(fmt.channels) { c -> IntArray(frames.size) { frames[it][c] } }
        h.update(planar, frames.size)
        return h.finish()!!
    }

    @Test fun vector1_16bitStereo() {
        val fmt = PcmFormat(44100, 2, 16, IdentityLayout.mask(3))
        val id = hash(fmt, listOf(intArrayOf(0, 1), intArrayOf(-1, 32767), intArrayOf(-32768, 2)))
        assertEquals("4650434d0100020044ac00001000010003000000000000000300000000000000", id.headerHex)
        assertEquals("37e5efd36e9b0387777582e00ac859a9aff0f843d4f1466203c1455e92039d4e", id.sha256Hex)
        assertEquals("v1;rate=44100;ch=2;bits=16;layout=1:00000003", fmt.text())
    }

    @Test fun vector2_20bitSerialisation() {
        fun ser(v: Int) = ByteArray(3).also { CanonicalPcm.putSample(v, 20, it, 0) }.let(CanonicalPcm::hex)
        assertEquals("010000", ser(1)); assertEquals("ffffff", ser(-1))
        assertEquals("0000f8", ser(-524288)); assertEquals("ffff07", ser(524287)); assertEquals("000000", ser(0))
        val id = hash(PcmFormat(96000, 1, 20, IdentityLayout.mask(4)), listOf(1, -1, -524288, 524287, 0).map { intArrayOf(it) })
        assertEquals("4650434d01000100007701001400010004000000000000000500000000000000", id.headerHex)
        assertEquals("94deb23191dd99ca17fb7bf23dfab887068b4553a556af22eb38b580f36edb37", id.sha256Hex)
    }

    @Test fun vector3_unspecified24bit6ch() {
        val id = hash(PcmFormat(48000, 6, 24, IdentityLayout.UNSPECIFIED), listOf(IntArray(6) { it * 1000 - 3000 }))
        assertEquals("4650434d0100060080bb00001800000000000000000000000100000000000000", id.headerHex)
        assertEquals("b05507800647f8781bca25e453e41e2b30a78bd55432455663bbae613ac74bb0", id.sha256Hex)
    }

    @Test fun vector4_channelDescriptions() {
        val list = listOf(ChannelDescription(1, 0, Float.NaN, 0f, 0f), ChannelDescription(2, 5, -0f, 1.5f, -2.25f))
        assertEquals("00000001000000000000000200000005000000003fc00000c0100000", CanonicalPcm.hex(ChannelDescriptions.canonicalBytes(list)))
        val layout = ChannelDescriptions.layout(list)
        assertEquals("2f35a984643ed914e06ab10dbfeac7147a05d129d315e478adea4ded7b03ee34", CanonicalPcm.hex(layout.descriptionDigest!!))
        val id = hash(PcmFormat(48000, 2, 24, layout), listOf(intArrayOf(5, -5)))
        assertEquals(64, id.header.size)
        assertEquals("4650434d0100020080bb00001800030084a9352f000000000100000000000000" +
            "2f35a984643ed914e06ab10dbfeac7147a05d129d315e478adea4ded7b03ee34", id.headerHex)
        assertEquals("e4343c2e5665ffeae00ca62d69499d82fc91c6eb497dcdd0a7563524612f7c08", id.sha256Hex)
    }

    @Test fun headerRoundTripsForAllFourKinds() {
        val digest = ChannelDescriptions.digest(listOf(ChannelDescription(1, 0, 0f, 0f, 0f), ChannelDescription(2, 0, 0f, 0f, 0f)))
        for (layout in listOf(IdentityLayout.UNSPECIFIED, IdentityLayout.mask(3), IdentityLayout.tag(0x650006), IdentityLayout.descriptions(digest))) {
            val ch = if (layout.kind == LayoutKind.UNSPECIFIED) 3 else 2
            val fmt = PcmFormat(88200, ch, 24, layout)
            val h = CanonicalPcm.header(fmt, 1234)
            assertEquals(if (layout.kind == LayoutKind.DESCRIPTIONS) 64 else 32, h.size)
            val (back, frames) = CanonicalPcm.parseHeader(h)
            assertEquals(fmt, back); assertEquals(1234, frames)
            assertEquals(fmt, PcmFormat.parse(fmt.text()))
        }
    }

    @Test fun wrongHeaderLengthForKindIsRejected() {
        val h32 = CanonicalPcm.header(PcmFormat(48000, 2, 16, IdentityLayout.mask(3)), 1)
        assertFailsWith<IllegalArgumentException> { CanonicalPcm.parseHeader(h32 + ByteArray(32)) }
        val h64 = CanonicalPcm.header(PcmFormat(48000, 2, 16, IdentityLayout.descriptions(ByteArray(32) { 7 })), 1)
        assertFailsWith<IllegalArgumentException> { CanonicalPcm.parseHeader(h64.copyOf(32)) }
    }

    @Test fun formatTextGrammarIsStrict() {
        assertFailsWith<IllegalArgumentException> { PcmFormat.parse("v1;rate=048000;ch=2;bits=16;layout=1:00000003") }
        assertFailsWith<IllegalArgumentException> { PcmFormat.parse("v1;rate=48000;ch=2;bits=16;layout=1:00000003a") }
        assertFailsWith<IllegalArgumentException> { PcmFormat.parse("v1;rate=48000;ch=2;bits=16;layout=3:00000003") }
        assertFailsWith<IllegalArgumentException> { PcmFormat.parse("v1;rate=48000;ch=2;bits=16;layout=1:0000000A") }
    }

    @Test fun conventionalStereoAndExplicitMaskAreTheSameIdentity() {
        val frames = listOf(intArrayOf(10, -10), intArrayOf(20, -20))
        val conventional = hash(PcmFormat(48000, 2, 24, IdentityLayout.conventional(2)), frames)
        val explicit = hash(PcmFormat(48000, 2, 24, IdentityLayout.mask(IdentityLayout.FL or IdentityLayout.FR)), frames)
        assertTrue(conventional.header.contentEquals(explicit.header))
        assertEquals(conventional, explicit)
        val mono = hash(PcmFormat(48000, 1, 16, IdentityLayout.conventional(1)), listOf(intArrayOf(3)))
        assertEquals(mono, hash(PcmFormat(48000, 1, 16, IdentityLayout.mask(IdentityLayout.FC)), listOf(intArrayOf(3))))
    }

    @Test fun differentLayoutsNeverMatchEvenWithEqualSamples() {
        val frames = listOf(intArrayOf(1, 2, 3, 4, 5, 6))
        val ids = listOf(
            IdentityLayout.mask(0x3F), IdentityLayout.mask(0x60F), IdentityLayout.UNSPECIFIED, IdentityLayout.tag(0x790006),
            IdentityLayout.descriptions(ByteArray(32) { 1 }), IdentityLayout.descriptions(ByteArray(32) { 2 }),
        ).map { hash(PcmFormat(48000, 6, 24, it), frames) }
        assertEquals(ids.size, ids.toSet().size)
    }

    @Test fun maskRuleIsTheSameEverywhere() {
        assertFailsWith<PcmFormatException> { IdentityLayout.checkMask(0x7, 2) }      // more bits
        assertFailsWith<PcmFormatException> { IdentityLayout.checkMask(0x1, 2) }      // fewer bits
        assertFailsWith<PcmFormatException> { IdentityLayout.checkMask(0x80000003L, 3) } // undefined bit
        IdentityLayout.checkMask(0, 6); IdentityLayout.checkMask(0x3F, 6)
        assertFailsWith<PcmFormatException> { PcmFormat(48000, 33, 16, IdentityLayout.UNSPECIFIED) }
    }

    @Test fun partialDecodeHasNoIdentity() {
        val h = PcmHasher(PcmFormat(48000, 1, 16, IdentityLayout.mask(4)), 10)
        h.update(arrayOf(IntArray(5)), 5)
        assertNull(h.finish())
    }

    @Test fun outOfRangeSamplesAreRefused() {
        val h = PcmHasher(PcmFormat(48000, 1, 16, IdentityLayout.mask(4)), 1)
        assertFailsWith<PcmFormatException> { h.update(arrayOf(intArrayOf(40000)), 1) }
    }

    @Test fun normalisation() {
        // 20-in-24 and 12-in-16, signed left-justified
        assertEquals(-1, PcmNormalise.signed(-1 shl 4, 24, 20))
        assertEquals(524287, PcmNormalise.signed(524287 shl 4, 24, 20))
        assertEquals(-524288, PcmNormalise.signed(-524288 shl 4, 24, 20))
        assertEquals(-2048, PcmNormalise.signed(-2048 shl 4, 16, 12))
        assertFailsWith<PcmFormatException> { PcmNormalise.signed((5 shl 4) or 1, 24, 20) }
        // WAV 8-bit offset-binary
        assertEquals(listOf(-128, 0, 127), listOf(0x00, 0x80, 0xFF).map { PcmNormalise.wavUnsigned8(it, 8) })
        assertEquals(listOf(-64, 0, 63), listOf(0x00, 0x80, 0xFE).map { PcmNormalise.wavUnsigned8(it, 7) })
        assertFailsWith<PcmFormatException> { PcmNormalise.wavUnsigned8(0x01, 7) }
    }

    @Test fun descriptionRules() {
        assertFailsWith<PcmFormatException> { ChannelDescriptions.validate(ChannelDescription(1, 8, 0f, 0f, 0f)) }
        assertFailsWith<PcmFormatException> { ChannelDescriptions.validate(ChannelDescription(1, 3, 0f, 0f, 0f)) }
        assertFailsWith<PcmFormatException> { ChannelDescriptions.validate(ChannelDescription(1, 4, 0f, 0f, 0f)) }
        assertFailsWith<PcmFormatException> { ChannelDescriptions.validate(ChannelDescription(1, 1, Float.POSITIVE_INFINITY, 0f, 0f)) }
        ChannelDescriptions.validate(ChannelDescription(1, 0, Float.NaN, 0f, 0f))   // unused coordinates are ignored
        val a = ChannelDescriptions.digest(listOf(ChannelDescription(1, 1, -0f, 0f, 0f)))
        val b = ChannelDescriptions.digest(listOf(ChannelDescription(1, 1, 0f, 0f, 0f)))
        assertTrue(a.contentEquals(b))
        assertNotEquals(CanonicalPcm.hex(a), CanonicalPcm.hex(ChannelDescriptions.digest(listOf(ChannelDescription(2, 1, 0f, 0f, 0f)))))
    }

    @Test fun verificationWordingAndStates() {
        val ok = VerificationResult(RecognitionStatus.RECOGNISED, PlaybackStatus.PLAYABLE, IntegrityStatus.PASSED, DecodeStatus.COMPLETE, ChecksumStatus.ABSENT, null)
        assertEquals(VerificationState.VERIFIED, ok.state)
        assertEquals(VerificationWording.CONTAINER_ONLY, VerificationWording.of("WAV", ok))
        val io = ok.copy(operationalError = "read failed")
        assertEquals(VerificationState.PENDING, io.state)
        val trunc = ok.copy(decodeCompleteness = DecodeStatus.TRUNCATED)
        assertEquals(VerificationState.DAMAGED, trunc.state)
        assertEquals(VerificationWording.FLAC_FAILED, VerificationWording.of("FLAC", ok.copy(embeddedChecksum = ChecksumStatus.MISMATCH)))
    }

    @Test fun registryDrivesExtensions() {
        assertTrue("flac" in Decoders.EXTENSIONS && "dsf" in Decoders.EXTENSIONS)
        assertEquals("WAV", AudioFormats.byExtension("WAVE")?.codec)
        assertEquals(true, AudioFormats.isLossless("aiff"))
        assertEquals(false, AudioFormats.DSD.pcm)
    }
}
