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
}
