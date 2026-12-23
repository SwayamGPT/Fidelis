package com.fidelis.codec.pcm

import com.fidelis.codec.flac.FlacDecoder
import com.fidelis.codec.flac.FlacFormatException
import com.fidelis.codec.flac.Md5Status
import com.fidelis.codec.flac.TrackDecoder

/**
 * Decodes a whole track once and reports what was established: container, decode completeness,
 * embedded checksum and (only for a clean, complete decode) the canonical PCM identity.
 * I/O errors are operational (the file stays PENDING); format errors are damage.
 */
object PcmVerify {
    /** FLAC's default channel order (RFC 9639 §9.1.3) as WAVE masks; all are ascending speaker-bit order. */
    private val FLAC_DEFAULT = mapOf(1 to 0x4L, 2 to 0x3L, 3 to 0x7L, 4 to 0x33L, 5 to 0x37L, 6 to 0x3FL, 7 to 0x70FL, 8 to 0x63FL)

    fun formatOf(dec: TrackDecoder): PcmFormat? = when (dec) {
        is PcmTrack -> dec.pcmFormat
        is FlacDecoder -> {
            val i = dec.info
            val tagged = dec.comments?.first("WAVEFORMATEXTENSIBLE_CHANNEL_MASK")?.trim()
            val layout = if (tagged != null) {
                val m = tagged.removePrefix("0x").removePrefix("0X").toLongOrNull(16) ?: throw PcmFormatException("bad channel-mask tag '$tagged'")
                IdentityLayout.checkMask(m, i.channels)
                if (m == 0L) IdentityLayout.UNSPECIFIED else IdentityLayout.mask(m)
            } else IdentityLayout.mask(FLAC_DEFAULT.getValue(i.channels))
            PcmFormat(i.sampleRate, i.channels, i.bitsPerSample, layout)
        }
        else -> null      // DSD: not part of PCM identity
    }

    fun verify(dec: TrackDecoder, withMd5: Boolean = false, observer: ((com.fidelis.codec.flac.Frame) -> Unit)? = null): VerificationResult {
        val isFlac = dec is FlacDecoder
        val problems = mutableListOf<String>()
        (dec as? PcmTrack)?.let { problems += it.problems }
        val fmt = try { formatOf(dec) } catch (e: PcmFormatException) { problems += e.message ?: "bad format"; null }
        val declared = when (dec) { is PcmTrack -> dec.declaredFrames; else -> dec.info.totalSamples }
        val hasher = if (fmt != null && declared > 0 && problems.isEmpty()) PcmHasher(fmt, declared, withMd5) else null
        var frames = 0L
        var formatError: String? = null
        var ioError: String? = null
        try {
            while (true) {
                val f = dec.decodeFrame() ?: break
                hasher?.update(f.samples, f.blockSize)
                observer?.invoke(f)
                frames += f.blockSize
            }
        } catch (e: java.io.IOException) {
            ioError = e.message ?: "read error"
        } catch (e: PcmFormatException) {
            formatError = e.message
        } catch (e: FlacFormatException) {
            formatError = e.message
        }
        formatError?.let { problems += it }
        val checksum = when {
            !isFlac -> ChecksumStatus.ABSENT
            dec.md5Status == Md5Status.MISMATCH -> ChecksumStatus.MISMATCH
            dec.md5Status == Md5Status.VERIFIED -> ChecksumStatus.PASSED
            else -> ChecksumStatus.ABSENT
        }
        val complete = formatError == null && ioError == null && declared > 0 && frames == declared
        val decode = when {
            ioError != null -> DecodeStatus.PENDING
            formatError != null -> DecodeStatus.ERROR
            complete -> DecodeStatus.COMPLETE
            else -> DecodeStatus.TRUNCATED
        }
        val container = if (problems.isEmpty()) IntegrityStatus.PASSED else IntegrityStatus.FAILED
        val clean = ioError == null && container == IntegrityStatus.PASSED && decode == DecodeStatus.COMPLETE && checksum != ChecksumStatus.MISMATCH
        return VerificationResult(
            recognition = RecognitionStatus.RECOGNISED,
            playback = when { frames == 0L -> PlaybackStatus.NOT_PLAYABLE; decode == DecodeStatus.COMPLETE -> PlaybackStatus.PLAYABLE; else -> PlaybackStatus.PARTIAL },
            containerIntegrity = container,
            decodeCompleteness = decode,
            embeddedChecksum = checksum,
            pcmIdentity = if (clean) hasher?.finish() else null,
            sourceAssessment = if (fmt == null) SourceAssessment.NotApplicable else SourceAssessment.NotRun,
            operationalError = ioError,
            problems = problems,
        )
    }
}
