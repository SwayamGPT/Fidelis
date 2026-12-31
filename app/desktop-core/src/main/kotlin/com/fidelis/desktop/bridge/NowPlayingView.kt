package com.fidelis.desktop.bridge

import com.fidelis.audio.api.pipeline.EvidenceState
import com.fidelis.desktop.player.PlayerUi
import com.fidelis.playback.PlayState

/**
 * Now Playing's readout as the old screen showed it, worked out in the core: source and output, the verdict and its
 * colour, the pipeline checks, the signal path, a streamed track's strip, and casting. Words are the old screen's.
 */
data class NowPlayingView(
    val source: String,
    val device: String,
    /** "24-bit in 32 · 96 kHz" when an output is open. */
    val outputFormat: String?,
    val badge: String,
    /** "verified", "ok", "problem" or "unknown": the badge's colour. */
    val verdict: String,
    val summary: String?,
    val md5Verified: Boolean,
    val dspActive: Boolean,
    val underruns: Long,
    /** Problems (shown in red) or the reasons behind the verdict (at most 3). */
    val notes: List<String>,
    val notesAreProblems: Boolean,
    val pipelineSummary: String?,
    val checks: List<CheckView>,
    val notProven: List<String>,
    val signalPath: List<StageView>,
    val stream: StreamView?,
    val cast: CastView?,
)

/** "verified", "failed" or "other". */
data class CheckView(val mark: String, val text: String, val state: String)
data class StageView(val name: String, val detail: String, val ok: Boolean?)

/** A streamed track: its label and colour state ("error", "warning", "ok"), buffer, details, and what can be done. */
data class StreamView(val label: String, val state: String, val buffered: String?, val note: String?, val info: List<String>, val canRetry: Boolean, val canSave: Boolean)

data class CastView(val renderer: String, val status: String, val delivered: Boolean, val line: String, val note: String, val queue: String?,
                    val playing: Boolean, val hasNext: Boolean, val volume: Int?)

object NowPlayingViews {
    private val R = java.util.Locale.ROOT
    private fun khz(r: Int) = if (r % 1000 == 0) "${r / 1000}" else "%.1f".format(R, r / 1000.0)
    private fun time(ms: Long) = "%d:%02d".format(R, ms / 60000, (ms / 1000) % 60)

    fun of(ui: PlayerUi, hub: com.fidelis.torrent.stream.StreamingHub, cast: com.fidelis.cast.CastState?): NowPlayingView {
        val c = ui.current
        val out = ui.output
        val report = ui.report
        val verdict = when {
            report != null -> when (report.assessment.bitPerfect) { EvidenceState.VERIFIED -> "verified"; EvidenceState.FAILED -> "problem"; else -> "ok" }
            out == null -> "unknown"
            out.showBitPerfectBadge -> "verified"
            out.problems.isNotEmpty() -> "problem"
            else -> "ok"
        }
        val problems = out?.problems.orEmpty()
        val notes = (problems.ifEmpty { out?.reasons?.drop(1).orEmpty() }).take(3)
        return NowPlayingView(
            source = c?.let { if (it.codec == "DSD") it.format else "${it.codec} ${it.format}" } ?: "—",
            device = ui.deviceName ?: "No device",
            outputFormat = out?.output?.let { "${it.sourceBits}-bit in ${it.encoding.containerBits} · ${khz(it.sampleRate)} kHz" },
            badge = ui.badge, verdict = verdict,
            summary = report?.assessment?.summary,
            md5Verified = c?.let { ui.md5[it.key] } == com.fidelis.codec.flac.Md5Status.VERIFIED,
            dspActive = ui.dsp.active,
            underruns = ui.engine?.underrunEvents ?: 0,
            notes = notes, notesAreProblems = problems.isNotEmpty(),
            pipelineSummary = report?.assessment?.summary,
            checks = report?.checks.orEmpty().map { ch ->
                val mark = when (ch.state) { EvidenceState.VERIFIED -> "✓"; EvidenceState.FAILED -> "✗"; EvidenceState.UNKNOWN -> "?"; else -> "~" }
                CheckView(mark, "${ch.scope.label} · ${ch.state.label}: ${ch.detail}", when (ch.state) { EvidenceState.VERIFIED -> "verified"; EvidenceState.FAILED -> "failed"; else -> "other" })
            },
            notProven = report?.assessment?.notProven.orEmpty(),
            signalPath = ui.signalPath.map { StageView(it.name, it.detail, it.ok) },
            stream = stream(ui, hub),
            cast = cast?.let { s ->
                CastView(s.renderer, s.status, s.status.contains("delivered") && !s.status.contains("%"),
                    "${s.transport.lowercase().replace('_', ' ')} · ${time(s.positionMs)}" + if (!s.connected) " · reconnecting" else "",
                    s.note, if (s.count > 1) "Track ${s.index + 1} of ${s.count}: ${s.title}" else null, s.transport == "PLAYING", s.index + 1 < s.count, s.volume)
            },
        )
    }

    private fun stream(ui: PlayerUi, hub: com.fidelis.torrent.stream.StreamingHub): StreamView? {
        val item = ui.queue.getOrNull(ui.index)?.streamed ?: return null
        val label = hub.label(item, ui.state) ?: return null
        val info = hub.streamInfo(item)?.let { si ->
            listOfNotNull(si.rateBytesPerSecond?.let { "Rate: ${"%.0f".format(R, it / 1024.0)} KB/s" },
                si.bufferedSeconds?.let { "Buffered: ${"%.0f".format(R, it)} s ahead" }, "Cache: ${si.cache}", si.integrity?.let { "Integrity: $it" }, si.mode)
        }.orEmpty()
        return StreamView(label,
            when (ui.state) { PlayState.SOURCE_UNAVAILABLE -> "error"; PlayState.RETRY_REQUIRED, PlayState.BUFFERING -> "warning"; else -> "ok" },
            hub.bufferedSeconds(item)?.let { "%.0f s buffered ahead".format(R, it) },
            hub.status(item)?.note?.takeIf { !label.contains(it) }, info,
            ui.state == PlayState.RETRY_REQUIRED || ui.state == PlayState.SOURCE_UNAVAILABLE, hub.soulseekSource(item) != null)
    }
}
