package com.fidelis.acq

import java.io.File

enum class Verdict { PASS, FAIL, INCONCLUSIVE, NOT_SUPPORTED }

data class Check(val name: String, val verdict: Verdict, val evidence: String)

data class C1Config(
    val query: TrackQuery,
    val downloadsDir: File,
    val library: File?,
    val journalFile: File,
    val flacExe: String = "flac",
    /** Cancel once this fraction has arrived (if the file is still in flight). */
    val cancelAt: Double = 0.2,
    val searchTimeoutMs: Int = 20_000,
    val queueWaitMs: Long = 10 * 60_000,
    val downloadWaitMs: Long = 30 * 60_000,
    val pollMs: Long = 500,
)

/**
 * C1: search, download, cancel, resume, verify (`flac -t`) and import, through slskd's REST API.
 * Every sub-check is reported separately; the overall verdict is the worst of them.
 */
class C1Test(private val api: SlskdClient, private val cfg: C1Config, private val log: (String) -> Unit = ::println) {
    val checks = mutableListOf<Check>()
    var state = AcqState.Searching; private set
    private fun move(s: AcqState) { log("  state: $state -> $s"); state = s }
    private fun check(name: String, v: Verdict, ev: String) { checks += Check(name, v, ev); log("  [$v] $name: $ev") }

    fun overall(): Verdict = when {
        checks.any { it.verdict == Verdict.FAIL } -> Verdict.FAIL
        checks.isEmpty() || checks.any { it.verdict == Verdict.INCONCLUSIVE } -> Verdict.INCONCLUSIVE
        else -> Verdict.PASS
    }

    fun run(): Verdict {
        // 0. slskd reachable and logged in to the Soulseek network.
        val app = try { api.application() } catch (e: Exception) {
            check("slskd reachable", Verdict.FAIL, "${e.javaClass.simpleName}: ${e.message}"); return overall()
        }
        if (!app.server.isLoggedIn) {
            check("slskd logged in", Verdict.INCONCLUSIVE, "server state '${app.server.state}' (not logged in to Soulseek)"); return overall()
        }
        check("slskd reachable", Verdict.PASS, "version ${app.version?.full ?: app.version?.current ?: "?"}, server ${app.server.state}")

        // 1. Search.
        val started = api.startSearch(cfg.query.searchText, cfg.searchTimeoutMs)
        val deadline = System.currentTimeMillis() + cfg.searchTimeoutMs + 15_000
        var s = started
        while (!s.isComplete && System.currentTimeMillis() < deadline) { Thread.sleep(cfg.pollMs); s = api.search(started.id) }
        val responses = api.searchResponses(started.id)
        runCatching { api.deleteSearch(started.id) }
        val ranked = Ranking.rank(responses, cfg.query)
        check("search", if (s.isComplete) Verdict.PASS else Verdict.FAIL,
            "'${cfg.query.searchText}': state=${s.state} responses=${responses.size} files=${responses.sumOf { it.files.size }} " +
                "flacCandidates=${ranked.candidates.size} rejected=${ranked.rejected.size}")
        if (ranked.candidates.isEmpty()) {
            move(AcqState.NotFound)
            check("candidates", Verdict.INCONCLUSIVE, "no FLAC candidate passed the hard checks; try another query")
            return overall()
        }
        move(AcqState.CandidatesFound)
        ranked.candidates.take(5).forEachIndexed { i, c ->
            log("   #${i + 1} %.1f %s %s (%d MB, %s/%s, slot=%s q=%d) %s".format(c.score, c.username, c.file.filename,
                c.file.size / 1_000_000, c.file.bitDepth ?: "?", c.file.sampleRate ?: "?", c.hasFreeUploadSlot, c.queueLength,
                if (c.manualReview.isEmpty()) "" else "REVIEW: ${c.manualReview}"))
        }
        // Cancel/resume needs a transfer that lasts a while: among the top 5 (no manual-review
        // flags), prefer a free slot, then the largest file.
        val pick = ranked.candidates.take(5).filter { it.manualReview.isEmpty() }
            .sortedWith(compareByDescending<Candidate> { it.hasFreeUploadSlot }.thenByDescending { it.file.size })
            .firstOrNull() ?: ranked.candidates.first()
        log("  picked ${pick.username}: ${pick.file.filename}")
        val importId = importIdFor(cfg.query, pick.username, pick.file.filename)

        // 2. Download until cancelAt, then 3. cancel.
        move(AcqState.Downloading)
        api.enqueue(pick.username, listOf(EnqueueFile(pick.file.filename, pick.file.size)))
        var t = waitFor(pick, cfg.queueWaitMs) { it.isCompleted || it.bytesTransferred >= pick.file.size * cfg.cancelAt }
        if (t == null || (t.isCompleted && !t.succeeded)) {
            check("download started", Verdict.INCONCLUSIVE, "transfer did not progress: ${t?.state ?: "no record"} ${t?.exception ?: ""}")
            t?.let { if (!it.isCompleted) runCatching { api.cancel(it.username, it.id) } }
            move(AcqState.Failed); return overall()
        }
        check("download started", Verdict.PASS, "${t.state} ${t.bytesTransferred}/${t.size} bytes, %.0f KB/s".format(t.averageSpeed / 1024))
        if (t.isCompleted) {
            check("cancel", Verdict.INCONCLUSIVE, "file finished before it could be cancelled (pick a larger file)")
        } else {
            val before = t.bytesTransferred
            api.cancel(t.username, t.id)
            val c = waitFor(pick, 30_000) { it.isCompleted }
            if (c != null && c.state.contains("Cancelled")) check("cancel", Verdict.PASS, "state=${c.state} at $before bytes")
            else check("cancel", Verdict.FAIL, "after cancel: ${c?.state ?: "no record"}")

            // 4. Resume: enqueue the same file again.
            api.enqueue(pick.username, listOf(EnqueueFile(pick.file.filename, pick.file.size)))
            val r = waitFor(pick, cfg.queueWaitMs + cfg.downloadWaitMs, newerThan = c?.id) { it.isCompleted }
            if (r == null || !r.succeeded) {
                check("resume", Verdict.FAIL, "re-enqueued transfer ended as ${r?.state ?: "no record"} ${r?.exception ?: ""}")
                move(AcqState.Failed); return overall()
            }
            check("resume", Verdict.PASS, if (r.startOffset > 0) "resumed from offset ${r.startOffset} (of $before already received)"
            else "completed, but restarted from 0 (slskd did not resume the partial file)")
            t = r
        }

        // 5. Verify.
        move(AcqState.Verifying)
        val local = localPathFor(cfg.downloadsDir, pick.file.filename)
        if (!local.isFile) {
            check("file on disk", Verdict.FAIL, "expected ${local.absolutePath} (set --downloads to slskd's downloads directory)")
            return overall()
        }
        if (local.length() != pick.file.size) check("file size", Verdict.FAIL, "${local.length()} != advertised ${pick.file.size}")
        val (ok, detail) = FlacTools.test(local, cfg.flacExe)
        val info = FlacTools.streamInfo(local)
        check("flac -t", if (ok) Verdict.PASS else Verdict.FAIL,
            "$detail; ${info?.let { "${it.bitsPerSample}bit/${it.sampleRate}Hz/${it.channels}ch %.1fs md5=${it.md5}".format(it.durationSec) } ?: "no STREAMINFO"}")
        val journal = ImportJournal(cfg.journalFile)
        journal.record(importId, JournalStep.Downloaded, mapOf("path" to local.name, "user" to pick.username))
        if (!ok) { move(AcqState.Rejected); return overall() }
        val sha = FlacTools.sha256(local)
        val verification = AudioVerification(true, detail, pick.breakdown["identity"]!! / 65.0, suspiciousTranscode = null)
        journal.record(importId, JournalStep.Verified, mapOf("sha256" to sha, "identityConfidence" to "%.2f".format(verification.identityConfidence)))

        // 6. Import (optional): verify-then-promote into the library.
        if (cfg.library != null) {
            move(AcqState.MetadataMatching)
            journal.record(importId, JournalStep.Metadata, mapOf("artist" to cfg.query.artist, "title" to cfg.query.title))
            move(AcqState.Importing)
            val dest = destinationFor(cfg.library, cfg.query)
            promote(local, dest)
            val same = FlacTools.sha256(dest) == sha
            journal.record(importId, JournalStep.Promoted, mapOf("dest" to dest.absolutePath))
            journal.record(importId, JournalStep.Complete)
            check("import", if (same) Verdict.PASS else Verdict.FAIL, "${dest.absolutePath} sha256 ${if (same) "matches" else "MISMATCH"}")
        }
        move(AcqState.Available)
        return overall()
    }

    /** Polls slskd's transfer list for this file until [done] or timeout. */
    private fun waitFor(c: Candidate, timeoutMs: Long, newerThan: String? = null, done: (Transfer) -> Boolean): Transfer? {
        val end = System.currentTimeMillis() + timeoutMs
        var last: Transfer? = null
        var lastLog = 0L
        while (System.currentTimeMillis() < end) {
            val t = api.findTransfer(c.username, c.file.filename)?.takeIf { newerThan == null || it.id != newerThan }
            if (t != null) {
                last = t
                if (done(t)) return t
                if (System.currentTimeMillis() - lastLog > 5000) {
                    lastLog = System.currentTimeMillis()
                    log("    ${t.state} %.1f%%${t.placeInQueue?.let { " queue #$it" } ?: ""}".format(t.percentComplete))
                }
            }
            Thread.sleep(cfg.pollMs)
        }
        return last?.takeIf(done)
    }
}
