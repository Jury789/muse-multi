package com.museai.container

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * QC tahap 4 (fokus akhir) fixes for 1.4.0-bos:
 * 1 Major (re-emit poisons sendSequence) + 2 minor
 * (fatal confirm vs landed evidence, Boss watchdog hash
 * vs silence clock). Pure-logic regressions; live
 * DOM/Android behaviour stays UNVERIFIED-LIVE until
 * Ambri's phone proves it.
 */
class QcStage140Qc4Test {

    // Major: emit -> identical resend -> old reply
    // re-emits -> new identical reply must still be
    // NEW_IDENTICAL. The re-emit must not advance the
    // seen sendSequence (count still updates), including
    // the record kept as lastVerdictReplySeen.
    @Test
    fun reemitAfterResendDoesNotPoisonSendSequence() {
        val identity = "20:sum1"
        // 1. Emit: first reply seen at send 3, count 4.
        assertEquals(
            DoorKnockLogic.BossReplyClass.NEW,
            DoorKnockLogic.classifyBossReply(
                seen = null, replyCount = 4,
                sendSequence = 3L, identityHash = identity
            )
        )
        var seen = DoorKnockLogic.updatedSeenBossReply(
            seen = null, replyCount = 4, sendSequence = 3L,
            identityHash = identity,
            replyClass = DoorKnockLogic.BossReplyClass.NEW
        )
        assertEquals(4, seen.maxReplyCount)
        assertEquals(3L, seen.sendSequence)
        // The verdict record mirrors the same update.
        var lastVerdictSeen = seen

        // 2. Identical prompt resent: send sequence is
        // now 4, but no new reply has landed yet.
        val sendSequence = 4L

        // 3. Old reply re-emits (same count/identity):
        // REEMIT_OLD, and recording it must keep
        // sendSequence at 3 — not advance it to 4.
        val reemitClass = DoorKnockLogic.classifyBossReply(
            seen = seen, replyCount = 4,
            sendSequence = sendSequence,
            identityHash = identity
        )
        assertEquals(
            DoorKnockLogic.BossReplyClass.REEMIT_OLD,
            reemitClass
        )
        seen = DoorKnockLogic.updatedSeenBossReply(
            seen = seen, replyCount = 4,
            sendSequence = sendSequence,
            identityHash = identity,
            replyClass = reemitClass
        )
        assertEquals(4, seen.maxReplyCount)
        assertEquals(3L, seen.sendSequence)
        // lastVerdictReplySeen gets the same record.
        lastVerdictSeen = seen
        assertEquals(3L, lastVerdictSeen.sendSequence)

        // 4. New identical reply lands: count rises to 5
        // after the new send — NEW_IDENTICAL against both
        // the processed record and the verdict record.
        assertEquals(
            DoorKnockLogic.BossReplyClass.NEW_IDENTICAL,
            DoorKnockLogic.classifyBossReply(
                seen = seen, replyCount = 5,
                sendSequence = sendSequence,
                identityHash = identity
            )
        )
        assertEquals(
            DoorKnockLogic.BossReplyClass.NEW_IDENTICAL,
            DoorKnockLogic.classifyBossReply(
                seen = lastVerdictSeen, replyCount = 5,
                sendSequence = sendSequence,
                identityHash = identity
            )
        )
        // Recording the new reply advances the epoch.
        val afterNew = DoorKnockLogic.updatedSeenBossReply(
            seen = seen, replyCount = 5,
            sendSequence = sendSequence,
            identityHash = identity,
            replyClass =
                DoorKnockLogic.BossReplyClass.NEW_IDENTICAL
        )
        assertEquals(5, afterNew.maxReplyCount)
        assertEquals(4L, afterNew.sendSequence)
    }

    // Major, count side: a re-emit still records a
    // lazy-history count rise; only the send epoch is
    // held. Identity-unknown variant of the sequence
    // also stays NEW_IDENTICAL.
    @Test
    fun reemitUpdatesCountButNotSendSequence() {
        val seen = DoorKnockLogic.SeenBossReply(
            maxReplyCount = 4, sendSequence = 3L,
            identityHash = "20:sum1"
        )
        val updated = DoorKnockLogic.updatedSeenBossReply(
            seen = seen, replyCount = 6, sendSequence = 9L,
            identityHash = "20:sum1",
            replyClass =
                DoorKnockLogic.BossReplyClass.REEMIT_OLD
        )
        assertEquals(6, updated.maxReplyCount)
        assertEquals(3L, updated.sendSequence)

        // Unknown identity: emit at send 3, resend (4),
        // old re-emit recorded, new identical at count 5.
        var unknown = DoorKnockLogic.updatedSeenBossReply(
            seen = null, replyCount = 4, sendSequence = 3L,
            identityHash = "",
            replyClass = DoorKnockLogic.BossReplyClass.NEW
        )
        assertEquals(
            DoorKnockLogic.BossReplyClass.REEMIT_OLD,
            DoorKnockLogic.classifyBossReply(
                unknown, replyCount = 4, sendSequence = 4L,
                identityHash = ""
            )
        )
        unknown = DoorKnockLogic.updatedSeenBossReply(
            seen = unknown, replyCount = 4,
            sendSequence = 4L, identityHash = "",
            replyClass =
                DoorKnockLogic.BossReplyClass.REEMIT_OLD
        )
        assertEquals(3L, unknown.sendSequence)
        assertEquals(
            DoorKnockLogic.BossReplyClass.NEW_IDENTICAL,
            DoorKnockLogic.classifyBossReply(
                unknown, replyCount = 5, sendSequence = 4L,
                identityHash = ""
            )
        )
    }

    // Minor: landed verdict/queue evidence outranks a
    // confirm failure — a watchdog pass after evidence
    // landed never counts toward the fatal decision.
    @Test
    fun landedEvidenceBeatsConfirmFailure() {
        // Evidence definition: fresh verdict only counts
        // in the QC phase; new queue counts in both.
        assertTrue(
            DoorKnockLogic.bossEvidenceLanded(
                qcPhase = true, verdictFresh = true,
                newPending = 0
            )
        )
        assertTrue(
            DoorKnockLogic.bossEvidenceLanded(
                qcPhase = true, verdictFresh = false,
                newPending = 1
            )
        )
        assertTrue(
            DoorKnockLogic.bossEvidenceLanded(
                qcPhase = false, verdictFresh = false,
                newPending = 2
            )
        )
        assertFalse(
            DoorKnockLogic.bossEvidenceLanded(
                qcPhase = false, verdictFresh = true,
                newPending = 0
            )
        )
        assertFalse(
            DoorKnockLogic.bossEvidenceLanded(
                qcPhase = true, verdictFresh = false,
                newPending = 0
            )
        )
        // Unreadable watchdog after evidence landed: not
        // a confirm failure, however dead the page is.
        assertFalse(
            DoorKnockLogic.bossWatchdogConfirmFailure(
                replyReadable = false, generating = null,
                replyHashChanged = false,
                evidenceLanded = true
            )
        )
        assertFalse(
            DoorKnockLogic.bossWatchdogConfirmFailure(
                replyReadable = true, generating = null,
                replyHashChanged = false,
                evidenceLanded = true
            )
        )
        // Without landed evidence the QC3 rule is intact.
        assertTrue(
            DoorKnockLogic.bossWatchdogConfirmFailure(
                replyReadable = false, generating = null,
                replyHashChanged = false,
                evidenceLanded = false
            )
        )
        assertTrue(
            DoorKnockLogic.bossWatchdogConfirmFailure(
                replyReadable = false, generating = null,
                replyHashChanged = false
            )
        )
        // Settlement: landed verdict/queue settles even
        // with zero native stable/not-generating polls
        // (page unreadable after the reply landed), so
        // settlement runs before any fatal decision.
        assertTrue(
            CourierLogic.bossWatchSettled(
                replyChanged = false, verdictFresh = true,
                newPending = 0, stableReplyPolls = 0,
                notGeneratingPolls = 0
            )
        )
        assertTrue(
            CourierLogic.bossWatchSettled(
                replyChanged = false, verdictFresh = false,
                newPending = 1, stableReplyPolls = 0,
                notGeneratingPolls = 0
            )
        )
        // A mere text change still needs the native
        // stable/not-generating proof.
        assertFalse(
            CourierLogic.bossWatchSettled(
                replyChanged = true, verdictFresh = false,
                newPending = 0, stableReplyPolls = 0,
                notGeneratingPolls = 0
            )
        )
        assertTrue(
            CourierLogic.bossWatchSettled(
                replyChanged = true, verdictFresh = false,
                newPending = 0, stableReplyPolls = 3,
                notGeneratingPolls = 2
            )
        )
    }

    // Minor: Boss watchdog snapshot hash change feeds
    // the silence clock (snapshot replyChanged), so a
    // reply moving only between snapshots is not silent.
    @Test
    fun bossWatchdogHashChangeFeedsSilenceClock() {
        // Hash comparison rule: only a known-to-known
        // change counts; first/blank hashes seed quietly.
        assertTrue(
            DoorKnockLogic.watchdogReplyChanged(
                "10:aaa", "12:bbb"
            )
        )
        assertFalse(
            DoorKnockLogic.watchdogReplyChanged(
                "10:aaa", "10:aaa"
            )
        )
        assertFalse(
            DoorKnockLogic.watchdogReplyChanged("", "12:bbb")
        )
        assertFalse(
            DoorKnockLogic.watchdogReplyChanged("10:aaa", "")
        )
        assertFalse(
            DoorKnockLogic.watchdogReplyChanged("", "")
        )

        // Silence clock: installed snapshot seeds hash A
        // at t=0; watchdog at 9m sees hash B. With the
        // snapshot replyChanged wired from the hash, the
        // movement clock moves to 9m and the Boss silence
        // decision at 10m is still CONTINUE.
        var state = DoorKnockLogic.initial(0L)
        state = DoorKnockLogic.onEvent(
            state,
            DoorKnockLogic.KnockEvent(
                kind = DoorKnockLogic.KnockKind.INSTALLED,
                generating = false, replyChanged = false,
                replyHash = "10:aaa", replyLen = 10
            ),
            nowMs = 0L
        )
        val watchdogAtMs = 9L * 60_000L
        state = DoorKnockLogic.onEvent(
            state,
            DoorKnockLogic.KnockEvent(
                kind = DoorKnockLogic.KnockKind.WATCHDOG,
                generating = null,
                replyChanged = DoorKnockLogic
                    .watchdogReplyChanged(
                        state.lastReplyHash, "12:bbb"
                    ),
                replyHash = "12:bbb", replyLen = 12
            ),
            nowMs = watchdogAtMs
        )
        assertEquals(watchdogAtMs, state.lastMovementAtMs)
        assertEquals(watchdogAtMs, state.lastReplyChangeAtMs)
        assertTrue(state.replyChangedEver)
        assertEquals(
            DoorKnockLogic.Decision.CONTINUE,
            DoorKnockLogic.decide(
                state = state,
                nowMs = DoorKnockLogic.BOSS_SILENCE_LIMIT_MS,
                silenceLimitMs =
                    DoorKnockLogic.BOSS_SILENCE_LIMIT_MS,
                hardLimitMs =
                    DoorKnockLogic.BOSS_HARD_LIMIT_MS,
                generatingExtendsSilence = false
            )
        )
        // Same-hash watchdog does not move the clock.
        val quiet = DoorKnockLogic.onEvent(
            state,
            DoorKnockLogic.KnockEvent(
                kind = DoorKnockLogic.KnockKind.WATCHDOG,
                generating = null,
                replyChanged = DoorKnockLogic
                    .watchdogReplyChanged(
                        state.lastReplyHash, "12:bbb"
                    ),
                replyHash = "12:bbb", replyLen = 12
            ),
            nowMs = watchdogAtMs + 45_000L
        )
        assertEquals(watchdogAtMs, quiet.lastMovementAtMs)
    }
}
