package com.museai.container

/**
 * 1.4.1-bos — always-on Boss (Gemini) reply observer logic.
 *
 * Root cause of the manual-command bug (live 2026-12-16):
 * the page-side Gemini observer existed, but nothing kept
 * the Boss WebView awake for a command Ambri typed by hand.
 * The reply watch / keep-awake / foreground service only
 * started for app-sent template/instruction/summary sends,
 * so returning home (or backgrounding, or opening another
 * profile) paused the Boss page + global JS timers and the
 * observer's debounced emit never fired. The JS observer
 * also had dead ends: its busy-retry gave up after 40
 * attempts (a >10-minute Gemini hang exhausts that), the
 * identity-suppression path returned without rescheduling,
 * and attribute-only generating changes were not observed.
 *
 * Fix shape: while the Boss profile is warm, a native
 * observer loop (Boss only, debounced) pokes/reinstalls
 * the page observer and reads a reply snapshot; a reply is
 * fed to the one queue/verdict handler only after its text
 * is stable, so streaming/partial text never queues.
 * Manual and template replies take the exact same handler
 * path; de-duplication (processed hashes, dismissed
 * fingerprints, preceding-user identity) decides fresh vs
 * re-emit, so an old/cleared reply at app start never
 * re-queues. Pure Kotlin, unit-tested offline.
 *
 * QC tahap 1 fixes in this file:
 * 1. Manual generating evidence is BOUND to the reply
 *    baseline (identity/count/text hash) seen when
 *    generating started and expires; it is only consumed
 *    by a reply that is provably after that baseline, so
 *    a >60s generating phase over the OLD reply can no
 *    longer spend the evidence on the old text (identical
 *    new reply then classified REEMIT_OLD), and stale
 *    evidence can no longer re-queue a cleared reply when
 *    lazy history raises its node count.
 * 2. The native snapshot never feeds while generating is
 *    detected (except a very long stable task/verdict —
 *    a stuck probe), and a task/verdict needs a longer
 *    stable window than casual text, so a mid-stream
 *    pause after TUGAS 1 cannot queue a partial reply.
 * 5. Foreground heat bound: the tick backs off while the
 *    page is stable and the observer rests after a long
 *    idle stretch at home (manual scope is preserved by
 *    re-ensuring on resume / Boss open / return home).
 * 6. Resume-watch baseline is the queue/verdict state at
 *    watch start, never zeroed to make old evidence look
 *    fresh.
 */
object BossObserverLogic {

    /** Native observer tick while the Boss page moves. */
    const val TICK_MS = 15_000L

    /**
     * Background bound: after onPause the observer keeps
     * watching under the foreground service for at most
     * this long, then rests everything. A reply that lands
     * later is caught up on resume from the page snapshot
     * (the reply persists in the chat), never lost.
     */
    const val BACKGROUND_WATCH_CAP_MS = 15 * 60_000L

    // ------------------------------------------------------
    // QC1-2: snapshot feed gate (stable DURATION, not tick
    // count — the tick backs off when idle, QC1-5, so a
    // tick count no longer means a fixed quiet window).
    // ------------------------------------------------------

    /** Casual text, generating clearly off. */
    const val FEED_STABLE_MS_NOT_GENERATING = 15_000L

    /**
     * Task/verdict text, generating clearly off: longer,
     * because a generating-probe false negative during a
     * mid-stream pause must not queue TUGAS 1 alone.
     */
    const val FEED_STABLE_MS_TASK_NOT_GENERATING = 30_000L

    /** Casual text, generating probe unknown. */
    const val FEED_STABLE_MS_UNKNOWN = 60_000L

    /** Task/verdict text, generating probe unknown. */
    const val FEED_STABLE_MS_TASK_UNKNOWN = 120_000L

    /**
     * Generating detected: never feed, except this very
     * strong finished proof — task/verdict text unchanged
     * for five minutes is a stuck probe, not a stream
     * (a real stream that pauses that long mid-reply is
     * the accepted residual risk, named in the report).
     */
    const val FEED_STABLE_MS_GENERATING_STRONG = 300_000L

    /**
     * Whether the native snapshot may be fed to the queue/
     * verdict handler now. [stableMs] is how long the
     * reply text hash has been unchanged. A hash already
     * fed is never fed again; the handler's own dedupe is
     * the second line.
     */
    fun shouldFeedSnapshot(
        replyTextBlank: Boolean,
        alreadyFedHash: Boolean,
        stableMs: Long,
        generating: Boolean?,
        hasTaskOrVerdict: Boolean
    ): Boolean {
        if (replyTextBlank || alreadyFedHash) return false
        return when (generating) {
            true -> hasTaskOrVerdict &&
                stableMs >= FEED_STABLE_MS_GENERATING_STRONG
            false -> stableMs >= if (hasTaskOrVerdict) {
                FEED_STABLE_MS_TASK_NOT_GENERATING
            } else {
                FEED_STABLE_MS_NOT_GENERATING
            }
            null -> stableMs >= if (hasTaskOrVerdict) {
                FEED_STABLE_MS_TASK_UNKNOWN
            } else {
                FEED_STABLE_MS_UNKNOWN
            }
        }
    }

    /**
     * Background observer watch may continue only inside
     * the cap. Foreground is bounded by the idle rest
     * below instead.
     */
    fun backgroundWatchMayContinue(
        backgroundElapsedMs: Long
    ): Boolean = backgroundElapsedMs < BACKGROUND_WATCH_CAP_MS

    // ------------------------------------------------------
    // QC1-5: foreground idle bound. While nothing moves
    // (no generating, no reply change, no watch/courier,
    // Ambri not looking at the Boss profile) the tick
    // backs off and then the observer rests for real:
    // Boss page + global timers pause, the alpha-0 host
    // leaves home. Manual scope is NOT killed: opening
    // the Boss profile, resuming the app, or returning
    // home re-ensures the observer, and a reply that
    // landed while rested is caught up from the snapshot
    // then (it persists in the chat).
    // ------------------------------------------------------

    /** Stable this long at home: observer rests. */
    const val FOREGROUND_IDLE_REST_MS = 10 * 60_000L

    /**
     * Tick delay for the next loop pass given how long the
     * page has been stable and whether anything is active
     * (generating / watch / courier / Boss on screen).
     * Active work always ticks at [TICK_MS] so a manual
     * reply is never delayed by the backoff.
     */
    fun observerTickMs(stableMs: Long, active: Boolean): Long =
        when {
            active -> TICK_MS
            stableMs >= 5 * 60_000L -> 60_000L
            stableMs >= 2 * 60_000L -> 30_000L
            else -> TICK_MS
        }

    /**
     * Foreground idle rest decision. Never rests while
     * work is active, while Ambri is looking at the Boss
     * profile (pausing the visible page), or in the
     * background (the background cap owns that path).
     */
    fun shouldRestForegroundIdle(
        stableMs: Long,
        active: Boolean,
        bossOnScreen: Boolean,
        activityResumed: Boolean
    ): Boolean = activityResumed && !active &&
        !bossOnScreen &&
        stableMs >= FOREGROUND_IDLE_REST_MS

    /**
     * QC2 M4: a snapshot that could not be read cleanly
     * (suppressed position, unknown generating probe, no
     * snapshot at all, wrong host) is ACTIVITY, never idle
     * proof. The old loop only updated lastActivity on a
     * clean snapshot, so a manual reply generating behind
     * a suppressed/unknown snapshot rested the Boss page
     * mid-generation after 10 minutes. Only a clean
     * not-generating snapshot may let the idle clock run.
     */
    fun snapshotCountsAsActivity(
        snapshotReadable: Boolean,
        suppressed: Boolean,
        generating: Boolean?
    ): Boolean = !snapshotReadable || suppressed ||
        generating != false

    // ------------------------------------------------------
    // QC1-1: bound manual generating evidence.
    //
    // The evidence records the reply that was latest when
    // generating started (identity = preceding-user hash,
    // count = model-response nodes, textHash = canonical
    // reply fingerprint). It applies ONLY to a reply that
    // is provably after that baseline:
    // - a different known preceding-user identity, or
    // - a higher node count, or
    // - same identity/count but different text (the
    //   baseline was captured mid-stream as a partial of
    //   this very reply; the feed gate never feeds while
    //   generating, so this cannot spend evidence on the
    //   old reply during the generating phase).
    // It expires [EVIDENCE_TTL_AFTER_GENERATING_MS] after
    // generating was last seen, so it can never stick and
    // later bless a lazy-load re-emit of a cleared reply.
    // ------------------------------------------------------

    /** Evidence lifetime after generating was last seen. */
    const val EVIDENCE_TTL_AFTER_GENERATING_MS = 20 * 60_000L

    data class ManualEvidence(
        val baselineIdentity: String,
        val baselineCount: Int,
        val baselineTextHash: String,
        val armedAtMs: Long,
        val lastGeneratingAtMs: Long
    ) {
        val expiresAtMs: Long =
            lastGeneratingAtMs + EVIDENCE_TTL_AFTER_GENERATING_MS

        fun isExpired(nowMs: Long): Boolean = nowMs > expiresAtMs
    }

    /**
     * Arm (or refresh) evidence on a generating sighting.
     * An unexpired existing evidence is only refreshed —
     * never re-based onto the streaming partial, or the
     * finished reply would match its own baseline and the
     * evidence could never apply. An expired one is
     * replaced by the new baseline.
     */
    fun armManualEvidence(
        existing: ManualEvidence?,
        baselineIdentity: String,
        baselineCount: Int,
        baselineTextHash: String,
        nowMs: Long
    ): ManualEvidence =
        if (existing != null && !existing.isExpired(nowMs)) {
            existing.copy(lastGeneratingAtMs = nowMs)
        } else {
            ManualEvidence(
                baselineIdentity = baselineIdentity,
                baselineCount = baselineCount,
                baselineTextHash = baselineTextHash,
                armedAtMs = nowMs,
                lastGeneratingAtMs = nowMs
            )
        }

    /**
     * True only when [evidence] is live and the reply
     * (identity/count/textHash) is provably after the
     * baseline the evidence was armed on. The old reply
     * itself — same identity, same count, same text —
     * never applies, however long generating ran over it.
     */
    fun manualEvidenceApplies(
        evidence: ManualEvidence?,
        identityHash: String,
        replyCount: Int,
        replyTextHash: String,
        nowMs: Long
    ): Boolean {
        if (evidence == null || evidence.isExpired(nowMs)) {
            return false
        }
        if (emptyBaselineApplies(
                evidence, replyCount, replyTextHash
            )
        ) {
            return true
        }
        if (evidence.baselineIdentity.isNotBlank() &&
            identityHash.isNotBlank() &&
            identityHash != evidence.baselineIdentity
        ) {
            return true
        }
        if (evidence.baselineCount >= 0 &&
            replyCount > evidence.baselineCount
        ) {
            return true
        }
        // Baseline captured mid-stream: same position, but
        // the text has since completed/changed.
        return replyTextHash.isNotBlank() &&
            evidence.baselineTextHash.isNotBlank() &&
            replyTextHash != evidence.baselineTextHash &&
            (identityHash.isBlank() ||
                evidence.baselineIdentity.isBlank() ||
                identityHash == evidence.baselineIdentity) &&
            replyCount >= evidence.baselineCount
    }

    /**
     * True when a snapshot is exactly the evidence
     * baseline reply (same identity/count/text). When
     * generating has ended and the latest reply is still
     * the baseline, the generation produced no new reply
     * node: the caller clears the evidence instead of
     * letting it linger until expiry.
     */
    fun isEvidenceBaselineReply(
        evidence: ManualEvidence?,
        identityHash: String,
        replyCount: Int,
        replyTextHash: String
    ): Boolean = evidence != null &&
        replyTextHash.isNotBlank() &&
        replyTextHash == evidence.baselineTextHash &&
        replyCount == evidence.baselineCount &&
        (identityHash.isBlank() ||
            evidence.baselineIdentity.isBlank() ||
            identityHash == evidence.baselineIdentity)

    /**
     * QC2 M1: identity of one evidence baseline, for the
     * consumed-baseline set. Page-side evidence used to
     * survive native consumption/clear (only a page emit
     * removed it), so the native loop re-adopted the same
     * baseline and a lazy-load count rise re-queued a
     * cleared reply. Native now clears the page copy AND
     * remembers the consumed baseline here; adoption and
     * application both refuse a consumed baseline even if
     * a page copy resurfaces (clear raced a reload).
     */
    fun evidenceBaselineKey(
        baselineIdentity: String,
        baselineCount: Int,
        baselineTextHash: String
    ): String = baselineIdentity + "|" + baselineCount +
        "|" + baselineTextHash

    fun evidenceBaselineKey(
        evidence: ManualEvidence
    ): String = evidenceBaselineKey(
        evidence.baselineIdentity,
        evidence.baselineCount,
        evidence.baselineTextHash
    )

    /** True when this baseline was already consumed/cleared. */
    fun isConsumedBaseline(
        evidence: ManualEvidence?,
        consumedBaselineKeys: Set<String>
    ): Boolean = evidence != null &&
        evidenceBaselineKey(evidence) in consumedBaselineKeys

    /** Cap for the consumed-baseline memory (oldest evicted). */
    const val MAX_CONSUMED_BASELINES = 20

    /**
     * QC2 minor: evidence armed on an EMPTY baseline (first
     * reply in a fresh chat: no identity, count 0, blank
     * hash) must still apply to that first reply. The old
     * applies-check needed a known identity/count/hash
     * edge, so an empty-baseline first reply never got
     * manual evidence. Edge: baseline count 0 (or unknown
     * -1) with blank identity+hash, reply count >= 1 with
     * real text. A blank reply never applies.
     */
    fun emptyBaselineApplies(
        evidence: ManualEvidence,
        replyCount: Int,
        replyTextHash: String
    ): Boolean = evidence.baselineIdentity.isBlank() &&
        evidence.baselineTextHash.isBlank() &&
        evidence.baselineCount <= 0 &&
        replyCount >= 1 &&
        replyTextHash.isNotBlank()

    /**
     * QC2 minor: bridge page evidence expiry to native
     * elapsed time from the page's last-generating stamp,
     * not from "now". The snapshot reports how long the
     * page evidence still has (expiresInMs, page clock);
     * lastGenerating = now + expiresIn - TTL. Deriving it
     * any other way (e.g. arming at now) silently extends
     * the TTL by however long ago generating really ended.
     * Returns null when the page evidence is already dead.
     */
    fun bridgedLastGeneratingAtMs(
        nowMs: Long,
        evidenceExpiresInMs: Long
    ): Long? = if (evidenceExpiresInMs <= 0L) {
        null
    } else {
        nowMs + evidenceExpiresInMs -
            EVIDENCE_TTL_AFTER_GENERATING_MS
    }

    // ------------------------------------------------------
    // QC1-6: honest resume-watch baseline.
    // ------------------------------------------------------

    data class WatchBaseline(
        val pendingCount: Int,
        val verdictAtMs: Long
    )

    /**
     * Baseline for a Boss-reply watch, fresh or resumed:
     * exactly the queue/verdict state when the watch
     * starts. Zeroing it on resume (the old code) made a
     * pre-existing queue settle as a fresh 40% and an old
     * verdict settle as fresh QC. Evidence that landed
     * before the interruption is already on home; the
     * resumed watch only settles on genuinely new
     * evidence after this baseline, or ends honestly via
     * the no-queue/timeout paths naming the total queue.
     */
    fun watchBaseline(
        pendingCount: Int,
        verdictAtMs: Long
    ): WatchBaseline = WatchBaseline(
        pendingCount = pendingCount.coerceAtLeast(0),
        verdictAtMs = verdictAtMs.coerceAtLeast(0L)
    )

    /** Fresh pending tasks since [baseline] (never < 0). */
    fun freshPendingSince(
        baseline: WatchBaseline,
        pendingCount: Int
    ): Int = (pendingCount - baseline.pendingCount)
        .coerceAtLeast(0)

    /** True only for a verdict stamped after [baseline]. */
    fun verdictFreshSince(
        baseline: WatchBaseline,
        verdictAtMs: Long
    ): Boolean = verdictAtMs > baseline.verdictAtMs

    /**
     * QC2 minor + QC3 M-2: resumed-watch fast settle.
     * Evidence that landed DURING the interruption is
     * already on home; the resumed watch must say so and
     * finish quickly instead of sitting out the 120s
     * no-reply bound looking stuck. But a verdict/queue
     * that already existed when the watch was PARKED is
     * not a result of the interruption — the old code
     * fast-settled on any pre-existing queue/verdict, so
     * a leftover queue from an older run killed the
     * resumed watch before it ever watched for the new
     * reply. Fast-settle therefore only fires when the
     * state CHANGED from [baseline] (the pending count /
     * verdict stamp captured when the watch was parked):
     * pending grew, or a verdict was stamped after the
     * baseline. A queue that shrank (cleared/run during
     * the interruption) is not reply evidence and never
     * settles. A verdict counts only in the QC phase; a
     * queue counts in either phase.
     */
    fun resumePreExistingSettleMessage(
        resumeEvidence: Boolean,
        qcPhase: Boolean,
        pendingCount: Int,
        verdict: String?,
        baseline: WatchBaseline,
        verdictAtMs: Long
    ): String? {
        if (!resumeEvidence) return null
        val queue = pendingCount.coerceAtLeast(0)
        val verdictChanged = qcPhase &&
            !verdict.isNullOrBlank() &&
            verdictFreshSince(baseline, verdictAtMs)
        if (verdictChanged) {
            return "Verdict QC Gemini ($verdict) masuk " +
                "selama pemantauan terputus" +
                if (queue > 0) {
                    " — total antrean $queue tugas sudah " +
                        "ada di beranda."
                } else {
                    " — tidak ada antrean tersisa."
                }
        }
        if (freshPendingSince(baseline, queue) > 0) {
            return "Antrean bertambah jadi $queue tugas " +
                "selama pemantauan terputus — sudah ada " +
                "di beranda, tap Jalankan tugas Bos " +
                "($queue)."
        }
        return null
    }

    /** Outcome of one handled Boss reply, for panel/report. */
    enum class Outcome {
        QUEUED,
        VERDICT,
        REEMIT,
        DISMISSED,
        CASUAL,
        DUPLICATE_KEY
    }

    /**
     * DITAHAN panel wording: verdict + sanitised reason +
     * queue remaining, one source for panel and report.
     */
    fun ditahanPanelMessage(
        reason: String,
        totalPending: Int
    ): String {
        val cleanReason = reason.trim()
        val queue = totalPending.coerceAtLeast(0)
        return buildString {
            append("Gemini QC: DITAHAN")
            if (cleanReason.isNotBlank()) {
                append(" — ")
                append(cleanReason)
                if (!cleanReason.endsWith(".")) append(".")
            } else {
                append(".")
            }
            append(
                if (queue > 0) {
                    " Antrean tersisa $queue tugas di beranda."
                } else {
                    " Tidak ada antrean tersisa."
                }
            )
        }
    }

    /** One safe verdict line for Salin Laporan Tes. */
    fun verdictReportLine(
        verdict: String?,
        reason: String,
        totalPending: Int
    ): String {
        if (verdict.isNullOrBlank()) {
            return "Verdict Gemini terakhir: (belum ada)"
        }
        val cleanReason = reason.trim()
        return "Verdict Gemini terakhir: $verdict" +
            (if (cleanReason.isNotBlank()) {
                " — $cleanReason"
            } else {
                ""
            }) + " (antrean tersisa " +
            "${totalPending.coerceAtLeast(0)})"
    }

    /**
     * One safe observer-state line for Salin Laporan Tes.
     * QC1 minor: buildString — the old `+ if/else +`
     * chain truncated the line after "aktif" because the
     * else branch swallowed the rest of the concatenation.
     */
    fun observerReportLine(
        active: Boolean,
        bossWarm: Boolean,
        backgroundWatch: Boolean,
        generating: Boolean?
    ): String = buildString {
        append("Observer Bos: ")
        append(if (active) "aktif" else "tidak aktif")
        append(", profil Bos ")
        append(if (bossWarm) "hangat" else "tidak hangat")
        append(", pantau background ")
        append(if (backgroundWatch) "ya" else "tidak")
        append(", Gemini ")
        append(
            when (generating) {
                true -> "sedang menulis"
                false -> "tidak menulis"
                null -> "status tidak terbaca"
            }
        )
    }
}
