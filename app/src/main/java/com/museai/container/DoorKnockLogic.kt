package com.museai.container

/**
 * 1.4.0-bos "ketuk pintu" — pure state logic for the
 * event-driven courier wait. No Android, so transitions,
 * watchdog silence decisions and queue de-duplication are
 * unit-testable offline.
 *
 * Live lesson 2026-12-15 (1.3.9-bos, vc13): the foreground
 * service proved a full 11m38s loop with no BACKGROUND
 * cancel, but Muse 2 never replied inside the old wait
 * (300s base deadline, extended only when a single
 * stop-button selector saw generating, 900s hard cap),
 * stayed silent with no permission card, and the panel
 * said "1 tugas revisi" while the queue button showed (2).
 *
 * New model: after a verified send the courier does NOT
 * poll the WebView every 2s. A MutationObserver in the
 * driven page knocks (generating started/stopped, reply
 * changed, reply stable, generic activity) through the JS
 * bridge; a rare watchdog (45s) re-snapshots the page,
 * reinstalls the observer if the page navigated, checks
 * approval cards and applies the silence/hard limits:
 *
 * - Worker: 10 minutes with no movement (and no
 *   generating signal) fails with a specific reason;
 *   a generating signal extends the silence window
 *   because a render can legitimately run quiet, but
 *   the 30 minute hard cap always ends the wait.
 * - Boss/Gemini verdict: 10 minutes silence, 20 minute
 *   hard cap; generating does NOT extend silence there
 *   because a streaming Gemini reply changes its text,
 *   so 10 quiet minutes means it is stuck, not writing.
 *
 * Approval-blocked time shifts every deadline (see
 * [shiftForApproval]) so Ambri's decision time never
 * eats the worker/Gemini budget.
 */
object DoorKnockLogic {

    /** Rare watchdog cadence; knocks carry the fast path. */
    const val WATCHDOG_INTERVAL_MS = 45_000L

    /** Worker: no movement + no generating for this long = fail. */
    const val WORKER_SILENCE_LIMIT_MS = 600_000L

    /** Worker: absolute cap, even while generating/changing. */
    const val WORKER_HARD_LIMIT_MS = 1_800_000L

    /** Boss verdict: no movement for this long = fail. */
    const val BOSS_SILENCE_LIMIT_MS = 600_000L

    /** Boss verdict: absolute cap. */
    const val BOSS_HARD_LIMIT_MS = 1_200_000L

    /** JS reply-quiet window before a REPLY_STABLE knock. */
    const val STABLE_QUIET_MS = 4_000L

    /** Bounded knock log kept for Salin Laporan Tes. */
    const val MAX_KNOCK_LOG_LINES = 60

    enum class KnockKind {
        INSTALLED,
        GENERATING_STARTED,
        GENERATING_STOPPED,
        REPLY_CHANGED,
        REPLY_STABLE,
        ACTIVITY,
        WATCHDOG,
        RENDERER_GONE
    }

    enum class WaitState {
        SENT_NOT_MOVING,
        WORKING,
        REPLY_CHANGING,
        SETTLED,
        SILENT_TOTAL
    }

    /**
     * One knock from the page (or the watchdog). Carries
     * only signals — never chat content. [replyHash] is a
     * short hash + length from JS, used for change
     * detection without moving reply text on every knock.
     */
    data class KnockEvent(
        val kind: KnockKind,
        val generating: Boolean? = null,
        val replyChanged: Boolean = false,
        /** Null = not probed on this knock. */
        val taskVisible: Boolean? = null,
        val replyHash: String = "",
        /**
         * QC1 B1/M3: reply length travels with the knock.
         * Null = not probed (synthetic native events);
         * REPLY_STABLE only settles with a probed length > 0.
         */
        val replyLen: Int? = null,
        /**
         * QC2-1: assistant/model response node count from a
         * watchdog snapshot. Null = not probed (bridge
         * knocks); a rise since install is extra evidence
         * for an empty baseline, taskVisible never is.
         */
        val replyCount: Int? = null
    )

    data class State(
        val startedAtMs: Long,
        val lastMovementAtMs: Long,
        val lastReplyChangeAtMs: Long? = null,
        val waitState: WaitState = WaitState.SENT_NOT_MOVING,
        val generating: Boolean? = null,
        val taskVisible: Boolean? = null,
        val replyChangedEver: Boolean = false,
        val settled: Boolean = false,
        val movementCount: Int = 0,
        /** QC1 M1/M6: a strong generating signal was seen. */
        val generatingSeenEver: Boolean = false,
        val lastReplyHash: String = "",
        val lastReplyLen: Int = 0,
        /** First instant the current reply hash was seen. */
        val hashStableSinceMs: Long? = null,
        /** Highest snapshot replyCount seen; -1 = unknown. */
        val lastReplyCount: Int = -1
    )

    fun initial(nowMs: Long, taskVisible: Boolean? = null): State =
        State(
            startedAtMs = nowMs,
            lastMovementAtMs = nowMs,
            taskVisible = taskVisible
        )

    /**
     * Apply one knock. Movement = generating start/stop,
     * reply change, reply stable, or a watchdog snapshot
     * whose reply hash changed. Generic ACTIVITY (any DOM
     * mutation: clocks, animations, approval cards) does
     * NOT reset the silence clock, or a silent worker page
     * with a blinking cursor would never time out; it only
     * wakes the courier to check approval cards.
     */
    fun onEvent(state: State, event: KnockEvent, nowMs: Long): State {
        val replyChanged = event.replyChanged ||
            event.kind == KnockKind.REPLY_CHANGED
        val movement = replyChanged || event.kind in setOf(
            KnockKind.GENERATING_STARTED,
            KnockKind.GENERATING_STOPPED,
            KnockKind.REPLY_STABLE
        )
        val generating = event.generating ?: state.generating
        val replyChangedEver = state.replyChangedEver || replyChanged
        // QC1 B1: settled is NOT sticky. A later reply
        // change or a new generating phase un-settles it,
        // and REPLY_STABLE only settles when generating is
        // explicitly false (not unknown) with a non-empty
        // reply that actually changed during this wait.
        val settled = when {
            replyChanged ||
                event.kind == KnockKind.GENERATING_STARTED ||
                generating == true -> false
            event.kind == KnockKind.REPLY_STABLE ->
                generating == false &&
                    (event.replyLen ?: 0) > 0 &&
                    replyChangedEver
            else -> state.settled
        }
        val waitState = when {
            settled -> WaitState.SETTLED
            replyChanged -> WaitState.REPLY_CHANGING
            generating == true ||
                event.kind == KnockKind.GENERATING_STARTED ->
                WaitState.WORKING
            state.movementCount > 0 || movement ->
                if (replyChangedEver) {
                    WaitState.REPLY_CHANGING
                } else {
                    WaitState.WORKING
                }
            else -> WaitState.SENT_NOT_MOVING
        }
        return state.copy(
            lastMovementAtMs = if (movement) {
                nowMs
            } else {
                state.lastMovementAtMs
            },
            lastReplyChangeAtMs = if (replyChanged) {
                nowMs
            } else {
                state.lastReplyChangeAtMs
            },
            waitState = waitState,
            generating = generating,
            taskVisible = event.taskVisible ?: state.taskVisible,
            replyChangedEver = replyChangedEver,
            settled = settled,
            movementCount = state.movementCount +
                if (movement) 1 else 0,
            generatingSeenEver = state.generatingSeenEver ||
                generating == true ||
                event.kind == KnockKind.GENERATING_STARTED,
            lastReplyHash = event.replyHash.ifBlank {
                state.lastReplyHash
            },
            lastReplyLen = event.replyLen ?: state.lastReplyLen,
            hashStableSinceMs = when {
                event.replyHash.isBlank() ->
                    state.hashStableSinceMs
                event.replyHash == state.lastReplyHash ->
                    state.hashStableSinceMs ?: nowMs
                else -> nowMs
            },
            lastReplyCount = maxOf(
                state.lastReplyCount, event.replyCount ?: -1
            )
        )
    }

    /**
     * QC1 B1: native confirmation failed — drop settled so
     * the wait goes back to watchdog cadence instead of
     * spinning on a sticky settled flag.
     */
    fun unsettled(state: State): State = state.copy(
        settled = false,
        waitState = when {
            state.generating == true -> WaitState.WORKING
            state.replyChangedEver -> WaitState.REPLY_CHANGING
            else -> WaitState.SENT_NOT_MOVING
        }
    )

    /** Approval-blocked time must not eat the wait budget. */
    fun shiftForApproval(state: State, blockedMs: Long): State {
        if (blockedMs <= 0L) return state
        return state.copy(
            startedAtMs = state.startedAtMs + blockedMs,
            lastMovementAtMs = state.lastMovementAtMs + blockedMs,
            lastReplyChangeAtMs = state.lastReplyChangeAtMs
                ?.plus(blockedMs),
            hashStableSinceMs = state.hashStableSinceMs
                ?.plus(blockedMs)
        )
    }

    enum class Decision {
        CONTINUE,
        SETTLED,
        FAIL_SILENT_TASK_NOT_VISIBLE,
        FAIL_SILENT_TASK_VISIBLE_NOT_WORKED,
        FAIL_SILENT_TOTAL,
        FAIL_REPLY_UNSTABLE,
        FAIL_HARD_TIMEOUT,
        FAIL_CONFIRM_STALE,
        FAIL_CONFIRM_UNREADABLE
    }

    /**
     * Watchdog verdict. [generatingExtendsSilence] is true
     * for workers (quiet render with a stop/activity
     * signal is still work, capped by the hard limit) and
     * false for the Boss verdict (a writing Gemini changes
     * its reply text, so quiet + generating = stuck).
     */
    fun decide(
        state: State,
        nowMs: Long,
        silenceLimitMs: Long,
        hardLimitMs: Long,
        generatingExtendsSilence: Boolean
    ): Decision {
        val elapsedMs = nowMs - state.startedAtMs
        val silenceMs = nowMs - state.lastMovementAtMs
        // Hard cap outranks settled: a stable knock whose
        // native confirmation keeps failing (identical
        // baseline text, generating stuck on) must still
        // end instead of looping on watchdog confirms.
        if (elapsedMs >= hardLimitMs) {
            val lastChangeAtMs = state.lastReplyChangeAtMs
            val stillChanging = state.replyChangedEver &&
                lastChangeAtMs != null &&
                nowMs - lastChangeAtMs < silenceLimitMs
            return if (stillChanging) {
                Decision.FAIL_REPLY_UNSTABLE
            } else {
                Decision.FAIL_HARD_TIMEOUT
            }
        }
        if (state.settled) return Decision.SETTLED
        if (silenceMs < silenceLimitMs) return Decision.CONTINUE
        if (state.generating == true && generatingExtendsSilence) {
            return Decision.CONTINUE
        }
        return when {
            state.replyChangedEver -> Decision.FAIL_REPLY_UNSTABLE
            state.taskVisible == false ->
                Decision.FAIL_SILENT_TASK_NOT_VISIBLE
            state.taskVisible == true && state.movementCount == 0 ->
                Decision.FAIL_SILENT_TASK_VISIBLE_NOT_WORKED
            else -> Decision.FAIL_SILENT_TOTAL
        }
    }

    /** Milliseconds until [decide] could next change its mind. */
    fun msUntilDecision(
        state: State,
        nowMs: Long,
        silenceLimitMs: Long,
        hardLimitMs: Long,
        generatingExtendsSilence: Boolean
    ): Long {
        val hardInMs = state.startedAtMs + hardLimitMs - nowMs
        // QC1 B1: a settled wait has no silence deadline
        // left to decide — only the hard cap can change
        // the verdict. Returning 0 here made both loops
        // wake every 250ms and re-run the watchdog /
        // native confirmation until the hard cap.
        if (state.settled) return hardInMs.coerceAtLeast(0L)
        val silenceInMs = if (state.generating == true &&
            generatingExtendsSilence
        ) {
            Long.MAX_VALUE
        } else {
            state.lastMovementAtMs + silenceLimitMs - nowMs
        }
        return minOf(hardInMs, silenceInMs).coerceAtLeast(0L)
    }

    fun stateLabel(waitState: WaitState): String = when (waitState) {
        WaitState.SENT_NOT_MOVING -> "terkirim, belum bergerak"
        WaitState.WORKING -> "sedang bekerja"
        WaitState.REPLY_CHANGING -> "balasan berubah"
        WaitState.SETTLED -> "balasan stabil"
        WaitState.SILENT_TOTAL -> "diam total"
    }

    /**
     * Honest panel line while waiting for a knock. The
     * percent stays the fixed stage milestone; only the
     * last-movement clock moves, and only on real movement.
     */
    fun panelMessage(
        label: String,
        state: State,
        lastMovementClock: String
    ): String =
        "Menunggu ketukan $label… terakhir bergerak " +
            "$lastMovementClock (${stateLabel(state.waitState)}). " +
            "Boleh pantau dari halaman utama."

    /** Specific failure wording; never a generic timeout. */
    fun failureMessage(decision: Decision, label: String): String =
        when (decision) {
            Decision.FAIL_SILENT_TASK_NOT_VISIBLE ->
                "Probe teks tugas tidak ditemukan di halaman " +
                    "chat $label pada pemeriksaan terakhir " +
                    "(bisa jadi chat belum termuat, tergulir, " +
                    "atau tugas memang belum terkirim) dan " +
                    "tidak ada gerakan 10 menit — cek chat " +
                    "$label sebelum menjalankan lagi."
            Decision.FAIL_SILENT_TASK_VISIBLE_NOT_WORKED ->
                "Tugas terlihat di chat $label tapi tidak " +
                    "dikerjakan (tidak ada tanda bekerja/" +
                    "balasan 10 menit, tanpa kartu izin; probe " +
                    "teks bisa cocok dengan pesan lama yang " +
                    "sama) — cek chat $label sebelum " +
                    "menjalankan lagi."
            Decision.FAIL_SILENT_TOTAL ->
                "$label diam total 10 menit setelah tugas " +
                    "terkirim (tanpa tanda bekerja/balasan/" +
                    "kartu izin) — cek chat $label sebelum " +
                    "menjalankan lagi."
            Decision.FAIL_REPLY_UNSTABLE ->
                "Balasan $label berubah tapi tak stabil " +
                    "sampai batas tunggu — cek chat $label " +
                    "untuk hasil akhirnya sebelum menjalankan lagi."
            Decision.FAIL_HARD_TIMEOUT ->
                "$label melewati batas tunggu maksimum " +
                    "kurir — cek chat $label untuk hasil " +
                    "akhirnya sebelum menjalankan lagi."
            Decision.FAIL_CONFIRM_STALE ->
                "Balasan $label stabil tapi berulang kali " +
                    "sama dengan balasan sebelum tugas (atau " +
                    "kosong) saat dikonfirmasi — jawaban baru " +
                    "tidak terbukti. Cek chat $label sebelum " +
                    "menjalankan lagi."
            Decision.FAIL_CONFIRM_UNREADABLE ->
                "Balasan $label terlihat stabil tapi " +
                    "berulang kali tidak bisa dibaca untuk " +
                    "konfirmasi — cek chat $label untuk hasil " +
                    "akhirnya sebelum menjalankan lagi."
            Decision.CONTINUE, Decision.SETTLED -> ""
        }

    fun failureCode(decision: Decision): String = when (decision) {
        Decision.FAIL_SILENT_TASK_NOT_VISIBLE ->
            "SILENT_TASK_NOT_VISIBLE"
        Decision.FAIL_SILENT_TASK_VISIBLE_NOT_WORKED ->
            "SILENT_TASK_VISIBLE_NOT_WORKED"
        Decision.FAIL_SILENT_TOTAL -> "SILENT_TOTAL"
        Decision.FAIL_REPLY_UNSTABLE -> "REPLY_UNSTABLE"
        Decision.FAIL_HARD_TIMEOUT -> "HARD_TIMEOUT"
        Decision.FAIL_CONFIRM_STALE -> "CONFIRM_STALE"
        Decision.FAIL_CONFIRM_UNREADABLE -> "CONFIRM_UNREADABLE"
        Decision.CONTINUE -> ""
        Decision.SETTLED -> "SETTLED"
    }

    // ----------------------------------------------------------
    // QC1 B1/M1/M2 — native confirmation rules (pure).
    // ----------------------------------------------------------

    enum class ConfirmFailure {
        GENERATING,
        CHANGED_DURING_CONFIRM,
        SAME_AS_BASELINE,
        EMPTY_REPLY,
        READ_FAILED,
        /** QC2-4: generating probe answered unknown (null). */
        GENERATING_UNKNOWN,
        BASELINE_UNKNOWN,
        EPOCH_CHANGED
    }

    /**
     * Repeated native-confirmation failure ends the wait
     * with a specific reason instead of retrying tightly:
     * stale/empty confirmations must repeat at least 3x
     * spanning 3 minutes, unreadable at least 4x spanning
     * 2 minutes (attempts are watchdog/stable spaced).
     * Generating/changed/unknown-baseline never count —
     * those are a live reply or a seed retry, not failure.
     */
    fun confirmFailureDecision(
        reason: ConfirmFailure,
        consecutiveFailures: Int,
        spanMs: Long
    ): Decision? = when (reason) {
        ConfirmFailure.SAME_AS_BASELINE,
        ConfirmFailure.EMPTY_REPLY ->
            if (consecutiveFailures >= 3 && spanMs >= 180_000L) {
                Decision.FAIL_CONFIRM_STALE
            } else {
                null
            }
        ConfirmFailure.READ_FAILED,
        ConfirmFailure.GENERATING_UNKNOWN ->
            if (consecutiveFailures >= 4 && spanMs >= 120_000L) {
                Decision.FAIL_CONFIRM_UNREADABLE
            } else {
                null
            }
        else -> null
    }

    /**
     * May a natively-read [text] be accepted as the new
     * reply? [baseline] null = seed read timed out: still
     * unknown, never accept (retry the seed instead of
     * treating it as an empty chat). Empty trusted
     * baseline needs [extraEvidence] because an
     * erroneously-empty baseline read would otherwise
     * accept the old reply. QC2-1: taskVisible is NOT
     * evidence — the probe can match an identical older
     * task already in chat before this send.
     */
    fun confirmGate(
        baseline: String?,
        text: String,
        extraEvidence: Boolean
    ): Boolean = when {
        baseline == null -> false
        text.isBlank() -> false
        baseline.isEmpty() -> extraEvidence
        else -> text != baseline
    }

    /**
     * QC2-1: the ONLY extra evidence that may accept a
     * reply against an empty baseline: a generating signal
     * was seen during this wait, the reply hash moved
     * since observer install, or the response-node count
     * rose since install. Task-visible is deliberately
     * not a parameter. Unknown install hash/count (blank /
     * negative) proves nothing — a first non-blank hash or
     * count could be the old reply finally rendering.
     */
    fun extraEvidence(
        generatingSeenEver: Boolean,
        installReplyHash: String,
        lastReplyHash: String,
        installReplyCount: Int,
        lastReplyCount: Int
    ): Boolean = generatingSeenEver ||
        (installReplyHash.isNotBlank() &&
            lastReplyHash.isNotBlank() &&
            lastReplyHash != installReplyHash) ||
        (installReplyCount >= 0 &&
            lastReplyCount > installReplyCount)

    /**
     * QC3 Major2: an empty baseline text is only a trusted
     * empty chat when the PRE-SEND snapshot also saw zero
     * response nodes. Pre-send count > 0 with an empty
     * baseline means the baseline read missed an existing
     * reply — the empty text itself proves nothing.
     */
    fun emptyBaselineUntrusted(
        baseline: String?,
        preSendReplyCount: Int
    ): Boolean = baseline != null && baseline.isEmpty() &&
        preSendReplyCount > 0

    /**
     * QC3 Major2: extra evidence compared against the
     * PRE-SEND reply count/hash, not the post-send observer
     * install. A fast reply that finished before install
     * already sits in the install snapshot, so install-vs-
     * last never moves and an empty baseline false-timed-
     * out. Against pre-send, that same reply is a count
     * rise / hash change. When the empty baseline is
     * untrusted (pre-send count > 0, see
     * [emptyBaselineUntrusted]) and the pre-send hash was
     * the empty-text hash, a hash change alone is NOT
     * evidence — the missed old reply finally rendering
     * looks exactly like that; only a count rise (a new
     * response node), a hash change away from a known
     * non-empty pre-send reply, or a generating signal
     * counts. Unknown pre-send count/hash (negative /
     * blank: snapshot timed out or wrong host) proves
     * nothing by itself. Task-visible is still never
     * evidence (QC2-1).
     */
    fun preSendExtraEvidence(
        generatingSeenEver: Boolean,
        baselineEmpty: Boolean,
        preSendReplyHash: String,
        lastReplyHash: String,
        preSendReplyCount: Int,
        lastReplyCount: Int
    ): Boolean {
        if (generatingSeenEver) return true
        if (preSendReplyCount >= 0 &&
            lastReplyCount > preSendReplyCount
        ) {
            return true
        }
        if (preSendReplyHash.isBlank() ||
            lastReplyHash.isBlank() ||
            lastReplyHash == preSendReplyHash
        ) {
            return false
        }
        // Hash moved. It must move TO a non-empty reply,
        // and — for an untrusted empty baseline — FROM a
        // known non-empty pre-send reply (or from a
        // trusted zero-node empty chat).
        val preLen = preSendReplyHash.substringBefore(':')
            .toIntOrNull() ?: -1
        val lastLen = lastReplyHash.substringBefore(':')
            .toIntOrNull() ?: -1
        if (lastLen <= 0) return false
        if (!baselineEmpty) return true
        return preLen > 0 || preSendReplyCount == 0
    }

    /**
     * QC3 Minor3: bounded backoff for the JS stable/busy
     * timers. A generating signal stuck on/unknown used to
     * reschedule a full snapshot every 4s without limit.
     * Retries now back off 4s -> 8s -> 16s -> 30s (cap)
     * and stop after [STABLE_RETRY_MAX_ATTEMPTS] attempts
     * (~19 minutes, inside the Boss hard cap); a reply
     * change / generating=false resets the counter in JS
     * (a bare DOM mutation does not), and the native 45s
     * watchdog remains the safety net
     * after the JS timer stops. The JS in DoorKnockJs
     * mirrors this formula exactly; unit tests pin both.
     */
    const val STABLE_RETRY_MAX_ATTEMPTS = 40

    /** Delay before retry [attempt] (0-based), null = stop. */
    fun stableRetryDelayMs(attempt: Int): Long? =
        if (attempt < 0 ||
            attempt >= STABLE_RETRY_MAX_ATTEMPTS
        ) {
            null
        } else {
            minOf(30_000L, 4_000L shl minOf(attempt, 3))
        }

    /**
     * QC4 minor: a fresh verdict (QC phase) or newly queued
     * tasks are evidence the Boss reply already landed.
     * That evidence outranks a confirm failure: the watch
     * must settle on it instead of ending in the fatal
     * confirm decision while the verdict/queue sits on
     * home.
     */
    fun bossEvidenceLanded(
        qcPhase: Boolean,
        verdictFresh: Boolean,
        newPending: Int
    ): Boolean = newPending > 0 ||
        (qcPhase && verdictFresh)

    /**
     * QC3 Minor2: a Boss-watch watchdog pass that could
     * not read the reply or the generating state is a
     * confirm failure, counted toward the same fatal
     * decision as a failed REPLY_STABLE knock confirm —
     * previously only stable-knock failures counted, so a
     * page whose stable knock never arrives (generating
     * probe stuck unknown) looped to the hard cap. A
     * watchdog whose reply hash just changed is progress,
     * not failure, even while generating is unknown.
     * QC4 minor: a watchdog pass after verdict/queue
     * evidence landed is not a failure either, however
     * unreadable the page has become since.
     */
    fun bossWatchdogConfirmFailure(
        replyReadable: Boolean,
        generating: Boolean?,
        replyHashChanged: Boolean,
        evidenceLanded: Boolean = false
    ): Boolean = !evidenceLanded && !replyHashChanged &&
        (!replyReadable || generating == null)

    /**
     * QC4 minor: the Boss watchdog snapshot carries the
     * reply hash; a change from the last known hash is a
     * reply change and must feed the silence clock via
     * the snapshot knock event. Previously the Boss
     * snapshot always claimed replyChanged=false, so a
     * reply that only moved between watchdog snapshots
     * (observer knock missed) still starved the silence
     * clock. A blank hash on either side proves nothing
     * (first snapshot seeds, selector miss stays quiet).
     */
    fun watchdogReplyChanged(
        previousReplyHash: String,
        snapshotReplyHash: String
    ): Boolean = previousReplyHash.isNotBlank() &&
        snapshotReplyHash.isNotBlank() &&
        snapshotReplyHash != previousReplyHash

    /**
     * QC1 M1: a fast reply that finished before the
     * observer was installed never knocks REPLY_CHANGED.
     * The watchdog may still confirm it when generating
     * is explicitly false, the reply hash has been stable
     * for the quiet window, the reply is non-empty, and
     * it provably differs from a trusted baseline (empty
     * baseline needs extra evidence, as in [confirmGate]).
     */
    fun watchdogCanConfirm(
        state: State,
        baselineTrusted: Boolean,
        baselineEmpty: Boolean,
        hashDiffersFromBaseline: Boolean,
        extraEvidence: Boolean,
        nowMs: Long
    ): Boolean {
        if (!baselineTrusted) return false
        if (state.generating != false) return false
        if (state.lastReplyLen <= 0) return false
        val stableSince = state.hashStableSinceMs ?: return false
        if (nowMs - stableSince < STABLE_QUIET_MS) return false
        return if (baselineEmpty) {
            extraEvidence
        } else {
            hashDiffersFromBaseline
        }
    }

    /**
     * QC1 M2: GENERATING_STOPPED alone never confirms —
     * a mid-stream pause also stops the indicator. The
     * reply must stay quiet (no change) for the full
     * stable window after the stop and after the last
     * change, whichever is later.
     */
    fun stoppedConfirmAtMs(
        stoppedAtMs: Long,
        lastReplyChangeAtMs: Long?
    ): Long = maxOf(
        stoppedAtMs,
        lastReplyChangeAtMs ?: stoppedAtMs
    ) + STABLE_QUIET_MS

    fun stoppedConfirmDue(
        stoppedAtMs: Long,
        lastReplyChangeAtMs: Long?,
        nowMs: Long
    ): Boolean =
        nowMs >= stoppedConfirmAtMs(stoppedAtMs, lastReplyChangeAtMs)

    /**
     * Reply hash identical to DoorKnockJs dkHash: length
     * plus djb2 over a head+tail sample (heat: hashing a
     * whole long reply on every mutation is wasteful;
     * streaming appends move the tail and the length).
     */
    fun replyHash(text: String): String {
        val sample = if (text.length > 2_304) {
            text.take(256) + "\n" + text.takeLast(2_048)
        } else {
            text
        }
        var hash = 5381L
        for (ch in sample) {
            hash = ((hash shl 5) + hash + ch.code) and
                0xFFFF_FFFFL
        }
        return text.length.toString() + ":" +
            hash.toString(16)
    }

    // ----------------------------------------------------------
    // QC1 M4/minor — wake routing + cleanup identity.
    // ----------------------------------------------------------

    /**
     * A page knock is accepted only for the exact wait
     * token that registered the wake. An empty token from
     * the page is never accepted; renderer-gone uses its
     * own internal path, not an empty-token knock.
     */
    fun wakeAccepts(
        registeredToken: String,
        incomingToken: String
    ): Boolean = registeredToken.isNotEmpty() &&
        incomingToken.isNotEmpty() &&
        registeredToken == incomingToken

    /**
     * Shared watch state (active flag, driven set, FGS)
     * is only torn down by the current generation; a
     * cancelled/superseded watch still cleans up its own
     * observer/wake/channel by token identity.
     */
    fun shouldCleanupShared(
        generation: Int,
        currentGeneration: Int
    ): Boolean = generation == currentGeneration

    // ----------------------------------------------------------
    // QC1 M7 / QC2-2 — Boss reply de-duplication identity.
    //
    // A replyCount rise alone is NOT a new reply: lazy
    // history loading and fallback-selector switches raise
    // the model-response node count for the SAME old reply,
    // which used to classify a verdict REEMIT as fresh,
    // refresh its timestamp and re-queue its revision task.
    // Identity is now the preceding user message: the
    // observer hashes the last user-query text, and an
    // identical reply text is only NEW_IDENTICAL when that
    // identity is known on both sides and differs (a new
    // prompt produced it). When identity is unknown (user
    // selector missed), a count rise counts only with proof
    // of a new Boss send since the reply was seen
    // ([SeenBossReply.sendSequence] < current send
    // sequence, incremented on every verified/ambiguous
    // Boss prompt or summary send). QC3 Minor1: the SAME
    // identity can still be a genuinely new reply when the
    // identical prompt was sent again — identity hash
    // equal, but the response-node count rose AND a new
    // Boss send happened since the reply was seen; that is
    // NEW_IDENTICAL, not a re-emit. Same identity without
    // both proofs, or a count rise with neither, is the
    // old reply re-emitted — its verdict timestamp must
    // never refresh. The old unused watch-epoch field is
    // gone; sendSequence is the epoch that is actually used.
    // ----------------------------------------------------------

    data class SeenBossReply(
        /** Highest replyCount seen; -1 = restored, unknown. */
        val maxReplyCount: Int = -1,
        /** Boss send sequence when last processed. */
        val sendSequence: Long = 0L,
        /** Hash of preceding user message; "" = unknown. */
        val identityHash: String = ""
    )

    enum class BossReplyClass {
        NEW,
        NEW_IDENTICAL,
        REEMIT_OLD
    }

    fun classifyBossReply(
        seen: SeenBossReply?,
        replyCount: Int,
        sendSequence: Long,
        identityHash: String = "",
        // 1.4.1-bos: a send the app did not make itself —
        // Ambri typed the command in the Gemini chat by
        // hand and the observer saw Gemini generating (or
        // the native loop saw it) before this reply. That
        // is the manual equivalent of a sendSequence rise:
        // without it, an identical manual re-send (same
        // prompt hash, same TUGAS text, higher node count)
        // classified REEMIT_OLD forever and never queued.
        sendEvidence: Boolean = false
    ): BossReplyClass = when {
        seen == null -> BossReplyClass.NEW
        // Stable position identity: a different preceding
        // user message means a genuinely new reply, even
        // with identical text and any node count.
        seen.identityHash.isNotBlank() &&
            identityHash.isNotBlank() ->
            when {
                identityHash != seen.identityHash ->
                    BossReplyClass.NEW_IDENTICAL
                // QC3 Minor1: identical prompt sent again.
                // Same preceding-user hash, but a new
                // response node after a new Boss send is a
                // new reply with identical text.
                seen.maxReplyCount >= 0 &&
                    replyCount > seen.maxReplyCount &&
                    (sendSequence > seen.sendSequence ||
                        sendEvidence) ->
                    BossReplyClass.NEW_IDENTICAL
                else -> BossReplyClass.REEMIT_OLD
            }
        // Identity unknown on a side: count rise is fresh
        // only with a new Boss send since it was seen.
        seen.maxReplyCount >= 0 &&
            replyCount > seen.maxReplyCount &&
            (sendSequence > seen.sendSequence ||
                sendEvidence) ->
            BossReplyClass.NEW_IDENTICAL
        else -> BossReplyClass.REEMIT_OLD
    }

    /**
     * QC4 Major: a REEMIT_OLD must not advance the seen
     * sendSequence. Sequence: reply emitted at send N,
     * identical prompt resent (send N+1), the OLD reply
     * re-emits before the new one lands — recording
     * N+1 there poisoned the epoch, so the genuinely new
     * identical reply (count rise, same identity, send
     * N+1) no longer proved a new send and classified
     * REEMIT_OLD. The count still updates on a re-emit
     * (lazy-history node rises are recorded), only the
     * send epoch stays where the reply was first seen.
     * The same updated record feeds lastVerdictReplySeen,
     * so the verdict record is protected too.
     */
    fun updatedSeenBossReply(
        seen: SeenBossReply?,
        replyCount: Int,
        sendSequence: Long,
        identityHash: String = "",
        replyClass: BossReplyClass = BossReplyClass.NEW
    ): SeenBossReply = SeenBossReply(
        maxReplyCount = maxOf(
            seen?.maxReplyCount ?: -1, replyCount
        ),
        sendSequence = if (
            replyClass == BossReplyClass.REEMIT_OLD
        ) {
            seen?.sendSequence ?: 0L
        } else {
            maxOf(seen?.sendSequence ?: 0L, sendSequence)
        },
        // A known identity is never erased by a later
        // selector miss; a new known identity replaces it
        // (that reply is the latest processed position).
        identityHash = identityHash.ifBlank {
            seen?.identityHash ?: ""
        }
    )

    /**
     * Persisted form "hash@count@sendSeq@identity";
     * legacy "hash@count" and bare hash still decode
     * (unknown send/identity = re-emit-safe defaults).
     * Identity is a "len:hex" hash, never chat text, and
     * contains no '@'.
     */
    fun encodeSeenBossReply(
        hash: String,
        seen: SeenBossReply
    ): String = if (seen.maxReplyCount >= 0 ||
        seen.sendSequence > 0L ||
        seen.identityHash.isNotBlank()
    ) {
        hash + "@" + seen.maxReplyCount + "@" +
            seen.sendSequence + "@" + seen.identityHash
    } else {
        hash
    }

    fun decodeSeenBossReply(
        line: String
    ): Pair<String, SeenBossReply>? {
        val trimmed = line.trim()
        if (trimmed.isBlank()) return null
        val parts = trimmed.split("@")
        if (parts.size < 2 || parts[0].isBlank()) {
            return trimmed to SeenBossReply()
        }
        val count = parts[1].toIntOrNull()
            ?: return trimmed to SeenBossReply()
        return parts[0] to SeenBossReply(
            maxReplyCount = count,
            sendSequence = parts.getOrNull(2)
                ?.toLongOrNull() ?: 0L,
            identityHash = parts.getOrNull(3) ?: ""
        )
    }

    /**
     * Bounded courier log that evicts routine stage lines
     * before FGS/failure/verdict lines, so the lines that
     * diagnose a background death are not pushed out by
     * panel chatter (QC1 minor: log FGS evict).
     */
    fun boundedCourierLog(
        lines: List<String>,
        maxLines: Int = 40
    ): List<String> {
        if (lines.size <= maxLines) return lines
        val result = lines.toMutableList()
        fun priority(line: String): Boolean =
            line.contains("FGS_") ||
                line.contains("FAIL") ||
                line.contains("CANCEL") ||
                line.contains("QC_VERDICT") ||
                line.contains("RENDERER") ||
                line.contains("APPROVAL_")
        while (result.size > maxLines) {
            val evict = result.indexOfFirst { !priority(it) }
            result.removeAt(if (evict >= 0) evict else 0)
        }
        return result
    }

    // ----------------------------------------------------------
    // Queue: one source of truth.
    //
    // Root cause of panel "1 tugas revisi" vs button "(2)"
    // (live 2026-12-15): the watch panel printed
    // newPending = pending.size - baselinePending, where
    // baselinePending was the queue size when the QC watch
    // started. A failed Muse 2 task stays pending across
    // the summary, so baseline was 1, Gemini's one revision
    // task made pending 2, newPending printed 1, and the
    // button (pending.size) printed 2. Both numbers were
    // "true" but from different sources. Fix: panel text
    // always carries the TOTAL pending count (the same
    // number the button and the run use), with the fresh
    // count only as extra detail.
    //
    // De-duplication: the Gemini observer can re-emit the
    // same reply with a different model-response node
    // count (lazy-loaded history, SPA re-render), which
    // changes the count-bearing fingerprint and used to
    // re-parse the reply. A revision reply bypasses the
    // completed-task guard, so a re-emit could queue the
    // same revision task twice. [mergePending] therefore
    // also keys on the reply TEXT hash (count-free):
    // a reply whose text was already processed never
    // queues again on a re-emit, whatever count the
    // observer reports. QC2-2: a genuinely new reply
    // with identical text is classified NEW_IDENTICAL by
    // preceding-user identity (or count rise + new Boss
    // send) before this merge and is passed without its
    // hash in the processed set. QC3 Minor4: ONLY a
    // NEW_IDENTICAL classification may remove the hash at
    // the call site — removing it unconditionally made
    // this guard dead code (alreadyProcessedReply could
    // never be true, e.g. for a processed reply whose seen
    // record was evicted from the 50-entry map but whose
    // text hash is still in the processed set).
    // ----------------------------------------------------------

    data class QueueMergeResult(
        val pending: List<CourierTask>,
        val freshCount: Int,
        val dedupedCount: Int,
        val alreadyProcessedReply: Boolean
    )

    fun mergePending(
        pending: List<CourierTask>,
        completed: List<CourierTask>,
        parsed: List<CourierTask>,
        isRevisionReply: Boolean,
        replyTextHash: String,
        processedReplyTextHashes: Set<String>
    ): QueueMergeResult {
        if (parsed.isEmpty()) {
            return QueueMergeResult(pending, 0, 0, false)
        }
        if (replyTextHash.isNotBlank() &&
            replyTextHash in processedReplyTextHashes
        ) {
            return QueueMergeResult(
                pending = pending,
                freshCount = 0,
                dedupedCount = parsed.size,
                alreadyProcessedReply = true
            )
        }
        val pendingKeys = pending.map { BossCourier.taskKey(it) }.toSet()
        val completedKeys = completed
            .map { BossCourier.taskKey(it) }.toSet()
        val fresh = parsed
            .distinctBy { BossCourier.taskKey(it) }
            .filter { task ->
                val key = BossCourier.taskKey(task)
                key !in pendingKeys &&
                    (isRevisionReply || key !in completedKeys)
            }
        return QueueMergeResult(
            pending = pending + fresh,
            freshCount = fresh.size,
            dedupedCount = parsed.size - fresh.size,
            alreadyProcessedReply = false
        )
    }

    /**
     * Panel queue wording with the total as the headline
     * number, so panel count = button count = pending list
     * size, always. [freshCount] is detail, never the total.
     */
    fun queuePanelMessage(
        freshCount: Int,
        totalPending: Int,
        revision: Boolean
    ): String {
        // QC1 minor: a delta can go negative when the
        // queue shrinks during a watch; never print it.
        val fresh = freshCount.coerceAtLeast(0)
        val total = totalPending.coerceAtLeast(0)
        return queuePanelMessageClamped(fresh, total, revision)
    }

    private fun queuePanelMessageClamped(
        freshCount: Int,
        totalPending: Int,
        revision: Boolean
    ): String = when {
        totalPending <= 0 && revision ->
            "Gemini QC: REVISI, tapi belum ada tugas revisi " +
                "baru yang terdeteksi (total antrean 0). " +
                "Cek chat Gemini."
        totalPending <= 0 ->
            "Belum ada TUGAS yang terdeteksi (total antrean 0). " +
                "Cek chat Gemini / format TUGAS-nya."
        revision && freshCount > 0 ->
            "Gemini QC: REVISI — $freshCount tugas revisi baru, " +
                "total antrean $totalPending tugas — tap " +
                "Jalankan tugas Bos ($totalPending)."
        revision ->
            "Gemini QC: REVISI — tugas revisinya sama dengan " +
                "antrean yang sudah ada, total antrean " +
                "$totalPending tugas — tap Jalankan tugas " +
                "Bos ($totalPending)."
        freshCount > 0 ->
            "Antrean siap: $freshCount tugas baru, total " +
                "antrean $totalPending tugas dari Gemini — " +
                "tap Jalankan tugas Bos ($totalPending)."
        else ->
            "Total antrean $totalPending tugas dari Gemini " +
                "sudah ada di beranda — tap Jalankan tugas " +
                "Bos ($totalPending)."
    }

    /**
     * One safe knock-log line: clock, profile label, event
     * kind, wait state. Never chat content or credentials.
     */
    fun knockLogLine(
        clock: String,
        profileLabel: String,
        kind: KnockKind,
        waitState: WaitState
    ): String {
        fun clean(value: String): String =
            value.replace(Regex("\\s+"), " ").trim().take(40)
        return "${clean(clock)} ${clean(profileLabel)} " +
            "${kind.name} ${waitState.name}"
    }

    fun boundedKnockLog(lines: List<String>): List<String> =
        lines.takeLast(MAX_KNOCK_LOG_LINES)
}
