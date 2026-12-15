package com.museai.container

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * QC tahap 1 fixes for 1.4.0-bos (B1, M1-M7 + minors):
 * pure-logic regressions. Live DOM/Android behaviour
 * stays UNVERIFIED-LIVE until Ambri's phone proves it.
 */
class QcStage140FixTest {

    private fun event(
        kind: DoorKnockLogic.KnockKind,
        generating: Boolean? = null,
        replyChanged: Boolean = false,
        taskVisible: Boolean? = null,
        replyHash: String = "",
        replyLen: Int? = null
    ) = DoorKnockLogic.KnockEvent(
        kind = kind,
        generating = generating,
        replyChanged = replyChanged,
        taskVisible = taskVisible,
        replyHash = replyHash,
        replyLen = replyLen
    )

    private fun settledState(): DoorKnockLogic.State {
        var state = DoorKnockLogic.initial(nowMs = 0L)
        state = DoorKnockLogic.onEvent(
            state,
            event(
                DoorKnockLogic.KnockKind.REPLY_CHANGED,
                generating = true, replyChanged = true,
                replyHash = "10:abc", replyLen = 10
            ),
            nowMs = 10_000L
        )
        state = DoorKnockLogic.onEvent(
            state,
            event(
                DoorKnockLogic.KnockKind.REPLY_STABLE,
                generating = false,
                replyHash = "10:abc", replyLen = 10
            ),
            nowMs = 14_000L
        )
        assertTrue(state.settled)
        return state
    }

    // B1: settled msUntilDecision goes to the hard cap,
    // not 0 (which spun the watchdog every 250ms).
    @Test
    fun settledMsUntilDecisionIsHardCapNotZero() {
        val state = settledState()
        val silence = DoorKnockLogic.WORKER_SILENCE_LIMIT_MS
        val hard = DoorKnockLogic.WORKER_HARD_LIMIT_MS
        // Long past the silence limit: still settled, and
        // the next decision is only at the hard cap.
        val now = silence + 120_000L
        assertEquals(
            DoorKnockLogic.Decision.SETTLED,
            DoorKnockLogic.decide(state, now, silence, hard, true)
        )
        assertEquals(
            hard - now,
            DoorKnockLogic.msUntilDecision(
                state, now, silence, hard, true
            )
        )
        assertTrue(
            DoorKnockLogic.msUntilDecision(
                state, now, silence, hard, true
            ) > 250L
        )
    }

    // B1: settled is not sticky; REPLY_STABLE needs
    // generating == false and replyLen > 0.
    @Test
    fun settledClearsOnChangeAndNeedsLenAndNotGenerating() {
        var state = settledState()
        state = DoorKnockLogic.onEvent(
            state,
            event(
                DoorKnockLogic.KnockKind.REPLY_CHANGED,
                generating = true, replyChanged = true,
                replyHash = "12:def", replyLen = 12
            ),
            nowMs = 20_000L
        )
        assertFalse(state.settled)

        // Unknown generating never settles.
        var unknown = DoorKnockLogic.initial(nowMs = 0L)
        unknown = DoorKnockLogic.onEvent(
            unknown,
            event(
                DoorKnockLogic.KnockKind.REPLY_CHANGED,
                replyChanged = true, replyLen = 5,
                replyHash = "5:a"
            ),
            nowMs = 1_000L
        )
        unknown = DoorKnockLogic.onEvent(
            unknown,
            event(
                DoorKnockLogic.KnockKind.REPLY_STABLE,
                generating = null, replyLen = 5,
                replyHash = "5:a"
            ),
            nowMs = 5_000L
        )
        assertFalse(unknown.settled)
        // Empty reply never settles.
        unknown = DoorKnockLogic.onEvent(
            unknown,
            event(
                DoorKnockLogic.KnockKind.REPLY_STABLE,
                generating = false, replyLen = 0,
                replyHash = "0:1505"
            ),
            nowMs = 9_000L
        )
        assertFalse(unknown.settled)
        // Unsettled helper drops settled after a failed
        // native confirmation.
        assertFalse(DoorKnockLogic.unsettled(settledState()).settled)
    }

    // B1: repeated native-confirm failure ends specific,
    // spaced — never on the first failure.
    @Test
    fun confirmFailureDecisionNeedsRepeatsAndSpan() {
        assertNull(
            DoorKnockLogic.confirmFailureDecision(
                DoorKnockLogic.ConfirmFailure.SAME_AS_BASELINE,
                consecutiveFailures = 1, spanMs = 0L
            )
        )
        assertNull(
            DoorKnockLogic.confirmFailureDecision(
                DoorKnockLogic.ConfirmFailure.SAME_AS_BASELINE,
                consecutiveFailures = 3, spanMs = 60_000L
            )
        )
        assertEquals(
            DoorKnockLogic.Decision.FAIL_CONFIRM_STALE,
            DoorKnockLogic.confirmFailureDecision(
                DoorKnockLogic.ConfirmFailure.EMPTY_REPLY,
                consecutiveFailures = 3, spanMs = 180_000L
            )
        )
        assertEquals(
            DoorKnockLogic.Decision.FAIL_CONFIRM_UNREADABLE,
            DoorKnockLogic.confirmFailureDecision(
                DoorKnockLogic.ConfirmFailure.READ_FAILED,
                consecutiveFailures = 4, spanMs = 120_000L
            )
        )
        // Live-reply / unknown-baseline reasons never fail.
        assertNull(
            DoorKnockLogic.confirmFailureDecision(
                DoorKnockLogic.ConfirmFailure.GENERATING,
                consecutiveFailures = 99, spanMs = 999_999L
            )
        )
        assertNull(
            DoorKnockLogic.confirmFailureDecision(
                DoorKnockLogic.ConfirmFailure.BASELINE_UNKNOWN,
                consecutiveFailures = 99, spanMs = 999_999L
            )
        )
        assertTrue(
            DoorKnockLogic.failureMessage(
                DoorKnockLogic.Decision.FAIL_CONFIRM_STALE,
                "Muse 2"
            ).contains("sama dengan balasan sebelum tugas")
        )
    }

    // M1: confirm gate — unknown baseline never accepts,
    // empty baseline needs extra evidence.
    @Test
    fun confirmGateBaselineRules() {
        assertFalse(
            DoorKnockLogic.confirmGate(null, "baru", true)
        )
        assertFalse(
            DoorKnockLogic.confirmGate("", "baru", false)
        )
        assertTrue(
            DoorKnockLogic.confirmGate("", "baru", true)
        )
        assertFalse(
            DoorKnockLogic.confirmGate("lama", "lama", true)
        )
        assertTrue(
            DoorKnockLogic.confirmGate("lama", "baru", false)
        )
        assertFalse(
            DoorKnockLogic.confirmGate("lama", "  ", true)
        )
    }

    // M1: watchdog confirms a fast reply that finished
    // before the observer existed.
    @Test
    fun watchdogConfirmsFastReplyWithoutKnockChange() {
        var state = DoorKnockLogic.initial(nowMs = 0L)
        // Install snapshot already shows the finished reply.
        state = DoorKnockLogic.onEvent(
            state,
            event(
                DoorKnockLogic.KnockKind.INSTALLED,
                generating = false, taskVisible = true,
                replyHash = DoorKnockLogic.replyHash("jawaban"),
                replyLen = 7
            ),
            nowMs = 1_000L
        )
        assertFalse(state.replyChangedEver)
        // Too soon: hash not stable for the quiet window.
        assertFalse(
            DoorKnockLogic.watchdogCanConfirm(
                state = state, baselineTrusted = true,
                baselineEmpty = false,
                hashDiffersFromBaseline = true,
                extraEvidence = true, nowMs = 3_000L
            )
        )
        // Stable + differs from trusted baseline: confirm.
        assertTrue(
            DoorKnockLogic.watchdogCanConfirm(
                state = state, baselineTrusted = true,
                baselineEmpty = false,
                hashDiffersFromBaseline = true,
                extraEvidence = false, nowMs = 6_000L
            )
        )
        // Same as baseline: never.
        assertFalse(
            DoorKnockLogic.watchdogCanConfirm(
                state = state, baselineTrusted = true,
                baselineEmpty = false,
                hashDiffersFromBaseline = false,
                extraEvidence = true, nowMs = 6_000L
            )
        )
        // Unknown baseline (seed timeout): never.
        assertFalse(
            DoorKnockLogic.watchdogCanConfirm(
                state = state, baselineTrusted = false,
                baselineEmpty = false,
                hashDiffersFromBaseline = true,
                extraEvidence = true, nowMs = 6_000L
            )
        )
        // Empty baseline needs extra evidence.
        assertFalse(
            DoorKnockLogic.watchdogCanConfirm(
                state = state, baselineTrusted = true,
                baselineEmpty = true,
                hashDiffersFromBaseline = true,
                extraEvidence = false, nowMs = 6_000L
            )
        )
        assertTrue(
            DoorKnockLogic.watchdogCanConfirm(
                state = state, baselineTrusted = true,
                baselineEmpty = true,
                hashDiffersFromBaseline = true,
                extraEvidence = true, nowMs = 6_000L
            )
        )
    }

    // M2: GENERATING_STOPPED needs >=4s total quiet.
    @Test
    fun stoppedConfirmNeedsFullQuietWindow() {
        assertFalse(
            DoorKnockLogic.stoppedConfirmDue(
                stoppedAtMs = 10_000L,
                lastReplyChangeAtMs = 9_000L,
                nowMs = 11_200L
            )
        )
        assertFalse(
            DoorKnockLogic.stoppedConfirmDue(
                stoppedAtMs = 10_000L,
                lastReplyChangeAtMs = 12_000L,
                nowMs = 14_000L
            )
        )
        assertTrue(
            DoorKnockLogic.stoppedConfirmDue(
                stoppedAtMs = 10_000L,
                lastReplyChangeAtMs = 12_000L,
                nowMs = 16_000L
            )
        )
    }

    // M4 + token minor: wake identity, shared cleanup.
    @Test
    fun wakeAcceptsOnlyExactNonEmptyToken() {
        assertTrue(DoorKnockLogic.wakeAccepts("dk-1", "dk-1"))
        assertFalse(DoorKnockLogic.wakeAccepts("dk-1", ""))
        assertFalse(DoorKnockLogic.wakeAccepts("", ""))
        assertFalse(DoorKnockLogic.wakeAccepts("dk-1", "dk-2"))
        assertTrue(DoorKnockLogic.shouldCleanupShared(3, 3))
        assertFalse(DoorKnockLogic.shouldCleanupShared(3, 4))
    }

    // M7/QC2-2: verdict-only re-emit never fresh; count
    // rise alone (lazy history) is old; identical text is
    // fresh only with a different preceding-user identity
    // or a new Boss send since it was seen.
    @Test
    fun bossReplyClassifyReemitVsNewIdentical() {
        val seen = DoorKnockLogic.SeenBossReply(
            maxReplyCount = 4, sendSequence = 1L,
            identityHash = "10:aaa"
        )
        assertEquals(
            DoorKnockLogic.BossReplyClass.NEW,
            DoorKnockLogic.classifyBossReply(
                null, 4, 1L, "10:aaa"
            )
        )
        // Re-emit, same identity/count: old.
        assertEquals(
            DoorKnockLogic.BossReplyClass.REEMIT_OLD,
            DoorKnockLogic.classifyBossReply(
                seen, 4, 1L, "10:aaa"
            )
        )
        // Lazy history raises the count, same identity,
        // no new Boss send: still old (QC2-2). QC3 Minor1
        // supersedes the old "even after a new send" case:
        // same identity + count rise + new send is now
        // NEW_IDENTICAL (identical prompt sent again),
        // pinned in QcStage140Qc3Test.
        assertEquals(
            DoorKnockLogic.BossReplyClass.REEMIT_OLD,
            DoorKnockLogic.classifyBossReply(
                seen, 9, 1L, "10:aaa"
            )
        )
        // Lazy history shrinks the count: old, not fresh.
        assertEquals(
            DoorKnockLogic.BossReplyClass.REEMIT_OLD,
            DoorKnockLogic.classifyBossReply(
                seen, 3, 2L, "10:aaa"
            )
        )
        // New identical reply: different preceding user.
        assertEquals(
            DoorKnockLogic.BossReplyClass.NEW_IDENTICAL,
            DoorKnockLogic.classifyBossReply(
                seen, 5, 2L, "12:bbb"
            )
        )
        // Identity unknown: count rise needs send proof.
        val noIdentity = seen.copy(identityHash = "")
        assertEquals(
            DoorKnockLogic.BossReplyClass.REEMIT_OLD,
            DoorKnockLogic.classifyBossReply(
                noIdentity, 5, 1L, ""
            )
        )
        assertEquals(
            DoorKnockLogic.BossReplyClass.NEW_IDENTICAL,
            DoorKnockLogic.classifyBossReply(
                noIdentity, 5, 2L, ""
            )
        )
        // Restored legacy hash (unknown count/send/
        // identity): first re-emit is old and records.
        val legacy = DoorKnockLogic.SeenBossReply()
        assertEquals(
            DoorKnockLogic.BossReplyClass.REEMIT_OLD,
            DoorKnockLogic.classifyBossReply(
                legacy, 7, 1L, ""
            )
        )
        val updated = DoorKnockLogic.updatedSeenBossReply(
            legacy, replyCount = 7, sendSequence = 1L,
            identityHash = "10:aaa"
        )
        assertEquals(7, updated.maxReplyCount)
        assertEquals(
            DoorKnockLogic.BossReplyClass.REEMIT_OLD,
            DoorKnockLogic.classifyBossReply(
                updated, 8, 1L, "10:aaa"
            )
        )
        // Persisted round-trip + legacy decode.
        val encoded = DoorKnockLogic.encodeSeenBossReply(
            "abc123", updated
        )
        assertEquals("abc123@7@1@10:aaa", encoded)
        assertEquals(
            "abc123" to updated,
            DoorKnockLogic.decodeSeenBossReply(encoded)
        )
        assertEquals(
            "abc123" to DoorKnockLogic.SeenBossReply(7, 0L, ""),
            DoorKnockLogic.decodeSeenBossReply("abc123@7")
        )
        assertEquals(
            "abc123" to DoorKnockLogic.SeenBossReply(),
            DoorKnockLogic.decodeSeenBossReply("abc123")
        )
        assertNull(DoorKnockLogic.decodeSeenBossReply("  "))
    }

    // Minors: freshCount clamp, log priority eviction,
    // reply hash sample stability.
    @Test
    fun minorsClampLogAndHash() {
        val message = DoorKnockLogic.queuePanelMessage(
            freshCount = -2, totalPending = 1, revision = true
        )
        assertFalse(message.contains("-2"))
        assertTrue(message.contains("total antrean 1 tugas"))

        val lines = listOf("FGS_START") +
            (1..50).map { "+${it}s STAGE WAITING" } +
            listOf("QC_VERDICT LOLOS")
        val bounded = DoorKnockLogic.boundedCourierLog(lines, 40)
        assertEquals(40, bounded.size)
        assertTrue(bounded.contains("FGS_START"))
        assertTrue(bounded.contains("QC_VERDICT LOLOS"))

        // Hash: length prefix, deterministic, tail-sensitive.
        val long = "a".repeat(5_000)
        assertEquals(
            DoorKnockLogic.replyHash(long),
            DoorKnockLogic.replyHash(long)
        )
        assertTrue(
            DoorKnockLogic.replyHash(long).startsWith("5000:")
        )
        assertFalse(
            DoorKnockLogic.replyHash(long) ==
                DoorKnockLogic.replyHash(long + "b")
        )
        assertEquals("0:1505", DoorKnockLogic.replyHash(""))
    }

    // M3/M5/M6 JS contract: stable host guard + len,
    // narrow generating, ancestor visibility, heat debounce.
    @Test
    fun doorKnockJsNarrowedAndGuarded() {
        val install = DoorKnockJs.installJs(
            tokenJson = "\"dk-1\"", isBoss = false,
            probeJson = "\"tugas\""
        )
        // Stable timer re-checks host, generating, length.
        assertTrue(install.contains("s.generating!==0"))
        assertTrue(install.contains("s.replyLen<=0"))
        // Ancestor visibility + viewport.
        assertTrue(install.contains("parentElement"))
        assertTrue(install.contains("innerWidth"))
        assertTrue(install.contains("aria-hidden"))
        assertTrue(install.contains("overflow"))
        // Token-boundary specific signals, anchored status.
        assertTrue(install.contains("dkHasToken"))
        assertTrue(install.contains("dkInChatContext"))
        assertTrue(install.contains("hatch-composer-stop-button"))
        // No generic substring class/testid proof selectors
        // as sole evidence: candidates are token-checked.
        assertFalse(
            install.contains(
                "'[data-testid*=\"stop\" i]',\n            '[aria-busy"
            )
        )
        // Heat: 1.2s debounce, no class attribute churn,
        // sampled hash.
        assertTrue(install.contains("Math.min(1200"))
        assertFalse(install.contains("'class'"))
        assertTrue(install.contains("slice(-2048)"))
        // Probe embeddable for the Gemini queue observer.
        val probe = DoorKnockJs.generatingProbeJs(isBoss = true)
        assertTrue(probe.contains("function dkGenerating()"))
        assertTrue(probe.contains("gemini.google.com"))
        assertFalse(probe.contains("__HOST_GUARD__"))
        val boss = DoorKnockJs.snapshotJs(
            tokenJson = "\"dk-2\"", isBoss = true,
            probeJson = "\"\""
        )
        assertFalse(boss.contains("__PROBE__"))
        assertFalse(install.contains("__PROBE__"))
    }
}
