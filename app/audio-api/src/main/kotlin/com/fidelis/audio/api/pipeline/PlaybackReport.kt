package com.fidelis.audio.api.pipeline

/** What the source is and what its decoder can guarantee. */
data class SourceReport(
    val codec: String,
    val sampleRate: Int,
    val bits: Int,
    val channels: Int,
    val decoder: String,
    /** Identical PCM across repeated decodes on this build and platform. */
    val deterministic: Boolean,
    /** Claimed only when golden hashes match on every platform in CI. */
    val crossPlatformDeterministic: Boolean,
    val integrity: String,
    val seek: String,
    val label: String,
)

/**
 * A machine-readable record of one playback segment (a track, or until a seek or route change):
 * what the source is, every transformation, what the output granted, what the transport saw,
 * which checks passed at which scope, and the assessment. Verification observes the pipeline;
 * it never changes it.
 */
data class PlaybackReport(
    val track: String?,
    val source: SourceReport,
    val processing: List<Transformation>,
    val planMode: String,
    val grant: OutputGrant?,
    val layout: PcmLayout,
    val transport: Map<String, String>,
    val checks: List<Check>,
    val assessment: Assessment,
) {
    data class Assessment(val bitPerfect: EvidenceState, val scopeReached: VerificationScope?, val summary: String, val notProven: List<String>)

    /** The one-line claim for badges, from the single assessment rule. */
    val badge: String get() = when {
        assessment.bitPerfect == EvidenceState.FAILED -> "Check failed"
        assessment.bitPerfect == EvidenceState.VERIFIED && grant?.backend == OutputBackend.DIRECT_USB && assessment.scopeReached == VerificationScope.TRANSFER_COMPLETION -> "BIT-PERFECT · verified to USB transfer"
        assessment.bitPerfect == EvidenceState.VERIFIED && (grant?.backend == OutputBackend.AAUDIO_EXCLUSIVE || grant?.backend == OutputBackend.WASAPI_EXCLUSIVE) -> "EXCLUSIVE · bit-perfect to the backend"
        assessment.bitPerfect == EvidenceState.VERIFIED && grant?.backend == OutputBackend.CAST -> "CAST · original delivered"
        assessment.bitPerfect == EvidenceState.VERIFIED -> "BIT-PERFECT · verified to ${assessment.scopeReached?.label?.substringAfter("· ") ?: "?"}"
        assessment.bitPerfect == EvidenceState.UNSUPPORTED -> "Processed · " + processing.filter { !it.lossless }.joinToString(", ") { it.description.substringBefore(":").substringBefore("(").trim() }.ifEmpty { "system mixer" }
        else -> "Checking…"
    }

    fun toJson(): String = Json.obj(
        "track" to track,
        "source" to Json.obj("codec" to source.codec, "sample_rate" to source.sampleRate, "bits" to source.bits, "channels" to source.channels,
            "decoder" to source.decoder, "deterministic" to source.deterministic, "cross_platform_deterministic" to source.crossPlatformDeterministic,
            "integrity" to source.integrity, "seek" to source.seek),
        "processing" to processing.map { Json.obj("kind" to (it::class.simpleName ?: "?"), "lossless" to it.lossless, "description" to it.description) },
        "output" to Json.obj("plan" to planMode, "backend" to grant?.backend?.name, "device" to grant?.device, "route" to grant?.route,
            "sharing" to grant?.sharing, "sample_rate" to grant?.sampleRate, "layout" to (grant?.layout ?: layout).label,
            "identity" to grant?.identity?.key, "capabilities" to grant?.capabilities?.mapValues { it.value.name }, "notes" to grant?.notes),
        "transport" to transport,
        "checks" to checks.map { Json.obj("scope" to it.scope.name, "state" to it.state.name, "detail" to it.detail) },
        "assessment" to Json.obj("bit_perfect" to assessment.bitPerfect.name, "scope_reached" to assessment.scopeReached?.name,
            "summary" to assessment.summary, "not_proven" to assessment.notProven),
    ).text

    fun toText(): String = buildString {
        appendLine("Fidelis playback report")
        track?.let { appendLine("Track: $it") }
        appendLine("Source: ${source.label} · decoder ${source.decoder}" + if (source.deterministic) " (deterministic)" else "")
        appendLine("Integrity: ${source.integrity} · seek: ${source.seek}")
        appendLine("Processing: " + if (processing.isEmpty()) "none" else processing.joinToString("; ") { it.description })
        appendLine("Output: $planMode" + (grant?.let { g -> " · ${g.backend.label} · ${g.device ?: "?"}" + (g.route?.let { " · route $it" } ?: "") + (g.sharing?.let { " · $it" } ?: "") + " · ${g.sampleRate} Hz · ${(g.layout ?: layout).label}" } ?: " · ${layout.label}"))
        grant?.capabilities?.forEach { (k, v) -> appendLine("  $k: ${v.label}") }
        grant?.notes?.forEach { appendLine("  $it") }
        if (transport.isNotEmpty()) appendLine("Transport: " + transport.entries.joinToString(", ") { "${it.key} ${it.value}" })
        appendLine("Checks:")
        checks.forEach { appendLine(" ${it.scope.label}: ${it.state.label} · ${it.detail}") }
        appendLine("Assessment: ${assessment.summary}")
        assessment.notProven.forEach { appendLine("  Not proven: $it") }
    }

    companion object {
        /** The PCM path, from the backend's input outwards. File and decode checks are reported beside it. */
        private val ORDER = listOf(VerificationScope.BACKEND_INPUT, VerificationScope.HOST_SUBMISSION, VerificationScope.TRANSFER_COMPLETION)

        /**
         * The single rule for every claim. Bit-perfect needs no lossy transformation anywhere and a
         * verified sample equivalence at the backend's input; the scope reached is the last
         * consecutive verified scope from there (host submission, transfer completion). File and
         * decode integrity are separate facts. DAC reception is never verifiable in software.
         */
        fun assess(processing: List<Transformation>, checks: List<Check>, backend: OutputBackend?): Assessment {
            val notProven = mutableListOf("what the DAC does internally (conversion, its own DSP, the analogue stage)")
            val lossy = processing.filter { !it.lossless }
            var reached: VerificationScope? = null
            for (s in ORDER) {
                val at = checks.filter { it.scope == s }
                if (at.any { it.state == EvidenceState.VERIFIED } && at.none { it.state == EvidenceState.FAILED }) reached = s else break
            }
            val failed = checks.firstOrNull { it.state == EvidenceState.FAILED }
            if (failed != null) return Assessment(EvidenceState.FAILED, reached, "Check failed at ${failed.scope.label}: ${failed.detail}", notProven)
            if (lossy.isNotEmpty()) return Assessment(EvidenceState.UNSUPPORTED, reached, "Processed: " + lossy.joinToString(", ") { it.description }, notProven)
            val pathOk = reached != null
            return when {
                !pathOk -> Assessment(EvidenceState.UNKNOWN, reached, "No transformation planned; the PCM path is not verified yet", notProven)
                backend == OutputBackend.DIRECT_USB && reached == VerificationScope.TRANSFER_COMPLETION ->
                    Assessment(EvidenceState.VERIFIED, reached, "Bit-perfect PCM path verified to USB transfer completion", notProven + "DAC reception (4c)")
                backend == OutputBackend.AAUDIO_EXCLUSIVE || backend == OutputBackend.WASAPI_EXCLUSIVE ->
                    Assessment(EvidenceState.VERIFIED, reached, "Exclusive · bit-perfect to the output backend; unverified beyond it", notProven + "vendor or driver processing after the backend")
                backend == OutputBackend.ANDROID_MIXER || backend == OutputBackend.WASAPI_SHARED ->
                    Assessment(EvidenceState.UNSUPPORTED, reached, "Bit-perfect into the system mixer, which may resample, mix and apply volume", notProven)
                backend == OutputBackend.CAST -> Assessment(EvidenceState.VERIFIED, reached, "Original file delivered", notProven + "the renderer's decoding and output")
                // Direct USB before transfer completion is confirmed: say how far, and what is still open.
                backend == OutputBackend.DIRECT_USB -> Assessment(EvidenceState.VERIFIED, reached, "Bit-perfect PCM path verified to ${reached!!.label}",
                    notProven + "USB transfer completion (4b), not confirmed yet" + "DAC reception (4c)")
                else -> Assessment(EvidenceState.VERIFIED, reached, "Bit-perfect PCM path verified to ${reached!!.label}", notProven)
            }
        }
    }
}

/** A minimal JSON writer (no dependency): maps, lists, strings, numbers, booleans, null. */
object Json {
    /** Already-encoded JSON (only produced by [obj]); plain strings are always quoted. */
    class Raw(val text: String) { override fun toString() = text }

    fun obj(vararg pairs: Pair<String, Any?>): Raw = Raw(pairs.joinToString(",", "{", "}") { (k, v) -> str(k) + ":" + value(v) })

    fun value(v: Any?): String = when (v) {
        null -> "null"
        is Raw -> v.text
        is String -> str(v)
        is Boolean, is Int, is Long -> v.toString()
        is Double -> if (v.isFinite()) v.toString() else "null"
        is Map<*, *> -> v.entries.joinToString(",", "{", "}") { str(it.key.toString()) + ":" + value(it.value) }
        is Iterable<*> -> v.joinToString(",", "[", "]") { value(it) }
        else -> str(v.toString())
    }

    fun str(s: String): String = buildString {
        append('"')
        for (c in s) when (c) {
            '"' -> append("\\\""); '\\' -> append("\\\\"); '\n' -> append("\\n"); '\r' -> append("\\r"); '\t' -> append("\\t")
            else -> if (c < ' ') append("\\u%04x".format(c.code)) else append(c)
        }
        append('"')
    }
}
