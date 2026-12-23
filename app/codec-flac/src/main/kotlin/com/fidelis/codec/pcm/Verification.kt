package com.fidelis.codec.pcm

/**
 * What verifying one file established, one dimension per field, so integrity is never confused
 * with source quality. "Verified" (for promotion and merging) = container PASSED, decode COMPLETE
 * and no checksum MISMATCH.
 */
data class VerificationResult(
    val recognition: RecognitionStatus,
    val playback: PlaybackStatus,
    val containerIntegrity: IntegrityStatus,
    val decodeCompleteness: DecodeStatus,
    val embeddedChecksum: ChecksumStatus,
    /** Only when container PASSED, decode COMPLETE and checksum is not MISMATCH. */
    val pcmIdentity: PcmIdentity?,
    val sourceAssessment: SourceAssessment = SourceAssessment.NotRun,
    /** A transient failure (I/O): the file stays PENDING and is retried; never marks it damaged. */
    val operationalError: String? = null,
    val problems: List<String> = emptyList(),
) {
    val verified: Boolean get() = operationalError == null && containerIntegrity == IntegrityStatus.PASSED &&
        decodeCompleteness == DecodeStatus.COMPLETE && embeddedChecksum != ChecksumStatus.MISMATCH

    val state: VerificationState get() = when {
        operationalError != null -> VerificationState.PENDING
        verified -> VerificationState.VERIFIED
        decodeCompleteness == DecodeStatus.PENDING -> VerificationState.PENDING
        else -> VerificationState.DAMAGED
    }

    init {
        if (pcmIdentity != null) require(verified) { "a PCM identity requires a verified decode" }
    }
}

enum class RecognitionStatus { RECOGNISED, UNRECOGNISED }
enum class PlaybackStatus { PLAYABLE, PARTIAL, NOT_PLAYABLE }
enum class IntegrityStatus { PASSED, FAILED, NOT_CHECKED }
enum class DecodeStatus { COMPLETE, TRUNCATED, ERROR, PENDING }
enum class ChecksumStatus { PASSED, MISMATCH, ABSENT }

/** Persisted per file. There is no generic FAILED: real damage is DAMAGED, transient errors stay PENDING. */
enum class VerificationState { PENDING, VERIFIED, DAMAGED, NOT_APPLICABLE }

/** The inspector's verdict, separate from integrity and never required for identity. */
sealed interface SourceAssessment {
    data object NotRun : SourceAssessment
    data object NotApplicable : SourceAssessment
    data class Inconclusive(val reason: String) : SourceAssessment
    data class Assessed(val verdict: String) : SourceAssessment
}

/** The exact wording, used everywhere the state is shown. */
object VerificationWording {
    const val FLAC_FULL = "Complete decode and embedded checksums passed"
    const val FLAC_NO_MD5 = "Complete decode; frame CRCs passed; no stream MD5"
    const val FLAC_FAILED = "Verification failed: embedded checksum mismatch"
    const val CONTAINER_ONLY = "Complete decode and structural checks passed; no embedded checksum available"
    const val DAMAGED = "Damaged: playable up to the damage; no audio identity"
    const val PENDING = "Verification pending"

    fun of(codec: String, r: VerificationResult): String = when {
        r.state == VerificationState.PENDING -> PENDING
        r.embeddedChecksum == ChecksumStatus.MISMATCH -> FLAC_FAILED
        !r.verified -> DAMAGED
        codec == "FLAC" && r.embeddedChecksum == ChecksumStatus.PASSED -> FLAC_FULL
        codec == "FLAC" -> FLAC_NO_MD5
        else -> CONTAINER_ONLY
    }
}
