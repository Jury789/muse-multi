package com.museai.container

/**
 * 1.3.5-bos QC tahap 2 — pure decision logic for send
 * verification, composer-wait early exit and home-rest grace.
 * No Android, so the branches are unit-testable offline.
 */
object CourierLogic {

    /**
     * M1: the send JS returns TYPED_* ONLY after the inserted
     * text was verified in the composer (full normalized match,
     * see GeminiComposerJs / MuseComposerJs) and the send
     * button was clicked / Enter dispatched. That is already
     * proof the text landed, even if the site empties the
     * composer before the first verification poll (150ms) and
     * generating/reply detection misses. TIMEOUT / "" / unknown
     * codes are NOT typed evidence: the JS may never have run.
     */
    fun typedEvidenceFromJsResult(result: String): Boolean =
        result == "TYPED_CLICK_SCHEDULED" || result == "TYPED_NO_BUTTON"

    /** Definitive "nothing was typed/sent" send results. */
    fun isDefinitiveSendFailure(result: String): Boolean = result in setOf(
        "NO_INPUT", "NO_WEBVIEW", "COMPOSER_NOT_EMPTY", "INSERT_FAILED"
    )

    /**
     * Minor 11: host is definitively not a chat page for this
     * profile (login redirect or wrong site), so waiting the
     * full 15s for a composer that cannot appear is wasted.
     * Blank/unknown host is never "wrong" (page may still be
     * loading its first URL).
     */
    fun isWrongHostForComposer(hostPath: String, isBoss: Boolean): Boolean {
        val host = hostPath.substringBefore('/').trim().lowercase()
        if (host.isEmpty() || host == "-") return false
        if (host == "accounts.google.com") return true
        return if (isBoss) {
            host != "gemini.google.com" &&
                !host.endsWith(".gemini.google.com")
        } else {
            host != "muse.ai" && !host.endsWith(".muse.ai")
        }
    }

    /**
     * Early-exit only after the wrong host is consistent across
     * several polls AND stable for a grace period, so a
     * transient redirect hop (SSO bouncing back to the chat, or
     * a recovery loadUrl still navigating away from a result
     * link) does not abort a healthy wait. [stableWrongHostMs]
     * is how long the SAME wrong host+path has been showing
     * with no page load in flight; any URL change or loading
     * state resets it (see [nextWrongHostPolls]).
     */
    fun shouldEarlyExitComposerWait(
        hostPath: String,
        isBoss: Boolean,
        consecutiveWrongHostPolls: Int,
        stableWrongHostMs: Long = Long.MAX_VALUE
    ): Boolean =
        consecutiveWrongHostPolls >= WRONG_HOST_EARLY_EXIT_POLLS &&
            stableWrongHostMs >= WRONG_HOST_STABLE_MS &&
            isWrongHostForComposer(hostPath, isBoss)

    const val WRONG_HOST_EARLY_EXIT_POLLS = 4

    /** Grace before a stable wrong host may abort the wait. */
    const val WRONG_HOST_STABLE_MS = 4_000L

    /**
     * QC tahap 3 minor 2: next consecutive wrong-host poll
     * count. A page load in flight (recovery loadUrl, SSO
     * redirect hop) or a changed host+path resets the count to
     * zero — the page being judged is not the page that will
     * settle, so its host proves nothing yet. Only the same
     * wrong host, not loading, poll after poll, accumulates.
     */
    fun nextWrongHostPolls(
        previousHostPath: String,
        hostPath: String,
        isBoss: Boolean,
        currentPolls: Int,
        pageLoading: Boolean
    ): Int = when {
        pageLoading -> 0
        hostPath != previousHostPath -> 0
        isWrongHostForComposer(hostPath, isBoss) -> currentPolls + 1
        else -> 0
    }

    /**
     * Minor 10: minimum home-rest grace before pausing WebViews.
     * A clearly FAILED run sent nothing that Gemini could reply
     * to, so once generating is clearly false the pages can rest
     * at the first check. A completed/cancelled run may still
     * produce a TUGAS reply that must queue, so it keeps the
     * full grace. Unknown generating state never shortens it.
     */
    fun homeRestMinGraceMs(clearlyFailed: Boolean): Long =
        if (clearlyFailed) 0L else 45_000L

    /**
     * Whether home rest may pause now. [generating] null means
     * unknown: keep waiting, except a clearly-failed run is
     * capped so a dead/unknown page cannot keep the phone warm
     * for the full 10 minutes when nothing was ever sent.
     */
    fun shouldRestHomeWebViews(
        clearlyFailed: Boolean,
        waitedMs: Long,
        generating: Boolean?
    ): Boolean {
        if (waitedMs < homeRestMinGraceMs(clearlyFailed)) return false
        if (generating == false) return true
        if (clearlyFailed && waitedMs >= FAILED_REST_CAP_MS) return true
        return false
    }

    const val FAILED_REST_CAP_MS = 120_000L

    /**
     * M3: bounded renderer recreation. A driven WebView whose
     * renderer dies may be recreated at most this many times per
     * run; beyond that the stage must fail honestly instead of
     * looping recreate -> crash -> recreate.
     */
    const val MAX_RENDERER_RECREATES_PER_RUN = 2

    fun shouldRecreateRenderer(recreatesSoFar: Int): Boolean =
        recreatesSoFar < MAX_RENDERER_RECREATES_PER_RUN

    // --------------------------------------------------------------
    // QC tahap 3 M3-1/M3-2 — renderer epoch / delivered-ambiguous.
    //
    // Every profile has a monotonic renderer epoch in
    // MuseWebViewManager, bumped the moment its WebView is
    // destroyed (renderer gone, evict, close). Send verification
    // and the worker-reply wait snapshot the epoch when they
    // start; any change means the page that produced the
    // evidence (typed text, empty composer, reply) is gone and
    // a recreated page must never be used to conclude "sent"
    // or "not delivered".
    // --------------------------------------------------------------

    /** True when the profile's WebView was replaced mid-stage. */
    fun rendererEpochChanged(startEpoch: Int, currentEpoch: Int): Boolean =
        startEpoch != currentEpoch

    /**
     * Final send-verification verdict. An epoch change during
     * verification invalidates ALL evidence gathered from the
     * dead page (typed-confirmed, composer-empty, generating,
     * reply): the recreated page's empty composer proves
     * nothing about the old page, so the result is
     * UNKNOWN_SEND_RESULT — ambiguous, never SENT, and callers
     * treat ambiguous as possibly-delivered (no duplicate
     * re-send). Without an epoch change: blank composer +
     * typed evidence is SENT, text still sitting there is
     * TYPED_NOT_SENT, anything else is unknown.
     */
    /**
     * QC3 M-2: abort verdict during send verification.
     * An epoch change (page died/recreated) outranks a
     * cancel/background abort: the typed text may already
     * have been submitted by the dead page, so the result
     * is UNKNOWN_SEND_RESULT (ambiguous, never re-sent),
     * not TYPED_NOT_SENT (which callers may retry/manual-
     * send, risking a duplicate). Only with the epoch
     * unchanged is a cancel/background abort definitively
     * TYPED_NOT_SENT. Null = keep verifying.
     */
    fun verificationAbortResult(
        epochChanged: Boolean,
        cancelledOrBackground: Boolean
    ): String? = when {
        epochChanged -> "UNKNOWN_SEND_RESULT"
        cancelledOrBackground -> "TYPED_NOT_SENT"
        else -> null
    }

    fun verifiedSendResult(
        epochChanged: Boolean,
        typedConfirmed: Boolean,
        finalComposerBlank: Boolean?
    ): String = when {
        epochChanged -> "UNKNOWN_SEND_RESULT"
        finalComposerBlank == true && typedConfirmed -> "SENT"
        finalComposerBlank == false -> "TYPED_NOT_SENT"
        else -> "UNKNOWN_SEND_RESULT"
    }

    /**
     * M3-1: a renderer death AFTER a verified send ends the
     * reply wait as delivered-ambiguous: the task reached the
     * worker, so it is recorded delivered and never re-queued
     * for a duplicate send, even though the reply is lost.
     * Death before the send (epoch already changed when the
     * wait snapshot was taken) does not count here — the
     * recreated page is a legitimate pre-send recovery.
     */
    fun rendererDiedAfterSend(
        epochAtWaitStart: Int,
        currentEpoch: Int,
        replyBlank: Boolean
    ): Boolean =
        replyBlank && rendererEpochChanged(epochAtWaitStart, currentEpoch)

    /**
     * Minor 1: home-rest grace is fast only for a CLEARLY
     * failed run — final stage FAILED and nothing ambiguous
     * may have been sent. An ambiguous send (UNKNOWN/TIMEOUT)
     * may still produce a Gemini TUGAS reply that must queue,
     * so it keeps the full grace like a completed run.
     */
    fun clearlyFailedForRest(
        finalStageIsFailed: Boolean,
        ambiguousSend: Boolean
    ): Boolean = finalStageIsFailed && !ambiguousSend

    // --------------------------------------------------------------
    // 1.3.7-bos — honest stage progress, QC verdict, stop reason.
    // --------------------------------------------------------------

    /**
     * Stage progress Ambri asked for: fixed milestones, never a
     * fake smooth percent. 10 template/prompt sent, 30 Gemini
     * writing, 40 queue ready, 60 Muse 1, 85 Muse 2 render,
     * 95 Gemini QC, 100 LOLOS/done. Failed/cancelled keep the
     * last honest milestone instead of jumping to 100.
     */
    fun progressPercent(
        stageName: String,
        activeWorkerLabel: String?,
        qcPhase: Boolean,
        previousPercent: Int
    ): Int = when (stageName) {
        "PREPARING" -> previousPercent
        "SENDING_BOSS_PROMPT" -> 10
        "WAITING_BOSS_REPLY" -> if (qcPhase) 95 else 30
        "QUEUE_READY" -> 40
        "BOSS_REPLY_DONE" -> if (qcPhase) 95 else 40
        "SENDING_TO_WORKER", "WAITING_WORKER" ->
            if (isSecondWorker(activeWorkerLabel)) 85 else 60
        // Approval pause keeps the milestone already reached;
        // it must not jump 40->60 or fall 95->60.
        "WAITING_APPROVAL" -> previousPercent
        "SENDING_SUMMARY" -> 95
        "COMPLETED" -> 100
        "CANCELLING", "FAILED", "CANCELLED" -> previousPercent
        else -> previousPercent
    }

    fun progressLabel(percent: Int): String = when (percent) {
        10 -> "Perintah terkirim ke Gemini"
        30 -> "Gemini menulis tugas"
        40 -> "Antrean tugas siap"
        60 -> "Muse 1 bekerja"
        85 -> "Muse 2 render / bekerja"
        95 -> "QC Gemini"
        100 -> "Selesai / LOLOS"
        else -> "Tahap kurir"
    }

    fun isSecondWorker(label: String?): Boolean {
        val clean = label.orEmpty().lowercase()
            .replace(Regex("\\s+"), "")
        return clean == "muse2"
    }

    /**
     * QC verdict from a Gemini reply. Only a verdict token at
     * the START of a line counts (optional bullet/bold/heading),
     * so the word "revisi" inside a TUGAS line or mid-sentence
     * never fakes a REVISI verdict. Returns "LOLOS", "REVISI",
     * "DITAHAN" (1.4.1: Gemini held the loop, live
     * 2026-12-15 "STATUS: DITAHAN" was not detected) or null.
     */
    fun parseQcVerdict(replyText: String): String? {
        for (rawLine in replyText.lineSequence()) {
            val upper = verdictLineUpper(rawLine)
            for (verdict in listOf("LOLOS", "REVISI", "DITAHAN")) {
                if (upper == verdict ||
                    upper.startsWith("$verdict ") ||
                    upper.startsWith("$verdict:") ||
                    upper.startsWith("$verdict.") ||
                    upper.startsWith("$verdict!") ||
                    upper.startsWith("$verdict,") ||
                    upper.startsWith("$verdict—") ||
                    upper.startsWith("$verdict-")
                ) return verdict
            }
        }
        return null
    }

    /** Normalised verdict-line head shared by parse/reason. */
    private fun verdictLineUpper(rawLine: String): String {
        val line = rawLine.trim()
            .trimStart('#', '-', '*', '>', ' ', '\t')
            .replace("**", "")
            .trim()
        // "Verdict: LOLOS" / "STATUS: DITAHAN" / "1. REVISI".
        return line.uppercase()
            .replace(Regex("^VERDICT\\s*:\\s*"), "")
            .replace(Regex("^STATUS\\s*:\\s*"), "")
            .replace(Regex("^QC\\s*:\\s*"), "")
            .replace(Regex("^[0-9]+[.)]\\s*"), "")
    }

    /**
     * Short reason beside a verdict: text after the token on
     * the same line, else the next non-blank line. URLs are
     * stripped and length capped — the reason reaches the
     * panel and Salin Laporan Tes, which never carry links
     * or chat dumps.
     */
    fun parseVerdictReason(
        replyText: String,
        verdict: String
    ): String {
        val lines = replyText.lines()
        for ((index, rawLine) in lines.withIndex()) {
            val upper = verdictLineUpper(rawLine)
            if (upper != verdict &&
                !upper.startsWith("$verdict ") &&
                !upper.startsWith("$verdict:") &&
                !upper.startsWith("$verdict.") &&
                !upper.startsWith("$verdict!") &&
                !upper.startsWith("$verdict,") &&
                !upper.startsWith("$verdict—") &&
                !upper.startsWith("$verdict-")
            ) {
                continue
            }
            val cleanLine = rawLine.trim()
                .trimStart('#', '-', '*', '>', ' ', '\t')
                .replace("**", "")
                .trim()
                .replace(
                    Regex("(?i)^(verdict|status|qc)\\s*:\\s*"),
                    ""
                )
                .replace(Regex("^[0-9]+[.)]\\s*"), "")
            val sameLine = cleanLine
                .substring(verdict.length.coerceAtMost(
                    cleanLine.length
                ))
                .trim()
                .trimStart(':', '.', '!', ',', '—', '-', ' ')
                .trim()
            val candidate = sameLine.ifBlank {
                lines.drop(index + 1)
                    .firstOrNull { it.isNotBlank() }
                    ?.trim()
                    ?.trimStart('#', '-', '*', '>', ' ', '\t')
                    ?.replace("**", "")
                    ?.trim()
                    .orEmpty()
            }
            // A following TUGAS/verdict line is not a reason.
            if (candidate.uppercase().startsWith("TUGAS") ||
                parseQcVerdict(candidate) != null
            ) {
                return ""
            }
            return candidate
                .replace(Regex("https?://\\S+"), "")
                .replace(Regex("\\s+"), " ")
                .trim()
                .take(160)
        }
        return ""
    }

    /**
     * Why a courier run stopped, as a stable code for the panel
     * and Salin Laporan Tes. 1.3.7: a run must never cancel
     * silently again (kipas-mini, 2026-12-14: courier cancelled,
     * no permission card, Muse 2 idle, no recorded cause).
     */
    fun courierStopReason(
        background: Boolean,
        cancelRequested: Boolean,
        approvalBlocked: Boolean,
        exceptionName: String?
    ): String = when {
        background -> "BACKGROUND"
        cancelRequested -> "USER_CANCEL"
        approvalBlocked -> "APPROVAL_BLOCKED"
        !exceptionName.isNullOrBlank() -> "EXCEPTION:$exceptionName"
        else -> "UNKNOWN_INTERRUPT"
    }

    fun courierStopExplanation(reason: String): String = when {
        reason == "BACKGROUND" ->
            "Aplikasi masuk background, jadi kurir dijeda."
        reason == "USER_CANCEL" ->
            "Kurir dibatalkan dari panel."
        reason == "APPROVAL_BLOCKED" ->
            "Kurir dijeda karena kartu izin belum diputuskan."
        reason.startsWith("EXCEPTION:") ->
            "Kurir berhenti karena error internal " +
                "(${reason.removePrefix("EXCEPTION:")})."
        else ->
            "Kurir terputus tanpa sebab yang tercatat — " +
                "salin laporan tes untuk diagnosis."
    }

    /**
     * Whether the Boss reply is settled enough to act on.
     * A fresh QC verdict or newly queued tasks settle on
     * their own (QC4 minor): both only land via the
     * Gemini observer emit, which is already gated on
     * generating=false plus 4s of DOM quiet, so the
     * landed evidence is itself the stable/not-generating
     * proof. Requiring native stable/not-generating polls
     * on top let a fatal confirm decision (page unreadable
     * after the reply landed) beat a verdict/queue already
     * on home. A mere text change from baseline still
     * needs stable polls and generating clearly off.
     */
    fun bossWatchSettled(
        replyChanged: Boolean,
        verdictFresh: Boolean,
        newPending: Int,
        stableReplyPolls: Int,
        notGeneratingPolls: Int
    ): Boolean =
        verdictFresh || newPending > 0 ||
            (replyChanged && stableReplyPolls >= 3 &&
                notGeneratingPolls >= 2)

    /**
     * 1.4.1-bos — when the Boss watch may declare "reply
     * finished, no TUGAS/verdict" WITHOUT queue/verdict
     * evidence. Live 1.4.0: the panel said that at 12s while
     * Gemini was still writing (an early REPLY_STABLE knock
     * on partial/old text plus a generating-probe miss
     * granted full stable credit), the watch ended, and the
     * queue only appeared after opening the Boss profile.
     * Now: a changed reply must be proven against the
     * watch-start baseline, stable, not generating, AND at
     * least [BOSS_NO_QUEUE_MIN_ELAPSED_MS] old; no change at
     * all needs the longer bound. Evidence (queue/verdict)
     * still settles immediately via [bossWatchSettled].
     */
    fun bossWatchNoQueueSettled(
        elapsedMs: Long,
        replyChangedFromBaseline: Boolean,
        stableReplyPolls: Int,
        notGeneratingPolls: Int,
        verdictFresh: Boolean,
        newPending: Int
    ): Boolean {
        if (verdictFresh || newPending > 0) return false
        if (replyChangedFromBaseline) {
            return elapsedMs >= BOSS_NO_QUEUE_MIN_ELAPSED_MS &&
                stableReplyPolls >= 3 &&
                notGeneratingPolls >= 2
        }
        return elapsedMs >= BOSS_NO_REPLY_MIN_ELAPSED_MS &&
            notGeneratingPolls >= 2
    }

    /** Min watch age before "finished, no TUGAS" is honest. */
    const val BOSS_NO_QUEUE_MIN_ELAPSED_MS = 60_000L

    /** Min watch age before "no reply detected" is honest. */
    const val BOSS_NO_REPLY_MIN_ELAPSED_MS = 120_000L
}
