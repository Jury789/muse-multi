package com.museai.container

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * QC tahap 3 fixes for 1.4.0-bos (3 Major + 4 minor):
 * pure-logic + JS-contract regressions. Live DOM/Android
 * behaviour stays UNVERIFIED-LIVE until Ambri's phone
 * proves it; the changed JS also has a fake-DOM node
 * regression run offline during the build (not shipped).
 */
class QcStage140Qc3Test {

    // Major1: identity is the last user-query PRECEDING the
    // reply node (compareDocumentPosition), never the last
    // user message in the document; no preceding user with
    // a following user suppresses the emit.
    @Test
    fun geminiObserverIdentityPrecedingContract() {
        val js = DoorKnockJs.geminiObserverJs()
        assertTrue(js.contains("compareDocumentPosition"))
        assertTrue(js.contains("pos & 2"))
        assertTrue(js.contains("pos & 4"))
        assertTrue(js.contains("preceding = users[ui]"))
        assertTrue(js.contains("followingExists"))
        assertTrue(
            js.contains("if (!preceding && followingExists)")
        )
        // The old last-in-document pick is gone.
        assertFalse(js.contains("users[users.length - 1]"))
        // Emit carries text + count + identity + bound
        // evidence baseline (QC1-1).
        assertTrue(js.contains("onBossReplyFull("))
        assertTrue(js.contains("info.text, info.count, info.identity"))
    }

    // Major2: pre-send count/hash evidence. Fast reply
    // against an empty baseline is a count rise / hash
    // change vs pre-send; empty baseline with pre-send
    // nodes is untrusted (hash-from-empty alone is not
    // evidence, count rise / known-old-hash change is).
    @Test
    fun preSendEvidenceFastReplyAndUntrustedEmpty() {
        val emptyHash = DoorKnockLogic.replyHash("")
        val oldHash = DoorKnockLogic.replyHash("balasan lama")
        val newHash = DoorKnockLogic.replyHash("balasan baru")
        fun evidence(
            generating: Boolean = false,
            baselineEmpty: Boolean = true,
            preHash: String = emptyHash,
            lastHash: String = newHash,
            preCount: Int = 0,
            lastCount: Int = 1
        ) = DoorKnockLogic.preSendExtraEvidence(
            generatingSeenEver = generating,
            baselineEmpty = baselineEmpty,
            preSendReplyHash = preHash,
            lastReplyHash = lastHash,
            preSendReplyCount = preCount,
            lastReplyCount = lastCount
        )
        // Fast reply, trusted empty chat (pre count 0):
        // count rise and hash change both prove it, even
        // though install-vs-last never moved.
        assertTrue(evidence())
        assertTrue(evidence(lastCount = 0))
        // Nothing moved vs pre-send: no evidence.
        assertFalse(
            evidence(lastHash = emptyHash, lastCount = 0)
        )
        // Untrusted empty: baseline "" but pre-send nodes
        // existed. Old reply finally rendering (hash from
        // empty, same count) is NOT evidence.
        assertTrue(
            DoorKnockLogic.emptyBaselineUntrusted("", 2)
        )
        assertFalse(
            DoorKnockLogic.emptyBaselineUntrusted("", 0)
        )
        assertFalse(
            DoorKnockLogic.emptyBaselineUntrusted("lama", 2)
        )
        assertFalse(
            DoorKnockLogic.emptyBaselineUntrusted(null, 2)
        )
        assertFalse(evidence(preCount = 2, lastCount = 2))
        // ...but a new response node is, and so is a hash
        // change away from a known non-empty pre-send reply.
        assertTrue(evidence(preCount = 2, lastCount = 3))
        assertTrue(
            evidence(
                preHash = oldHash, preCount = 2, lastCount = 2
            )
        )
        // Generating seen during the wait still counts.
        assertTrue(
            evidence(
                generating = true, preCount = 2, lastCount = 2,
                lastHash = emptyHash
            )
        )
        // Unknown pre-send snapshot proves nothing alone.
        assertFalse(
            evidence(preHash = "", preCount = -1, lastCount = 5)
        )
        // Hash moving to an empty reply is not evidence.
        assertFalse(
            evidence(
                baselineEmpty = false, preHash = oldHash,
                lastHash = emptyHash, preCount = 2,
                lastCount = 2
            )
        )
        // Confirm gate integration: fast reply accepted
        // against empty baseline only with pre-send proof.
        assertTrue(
            DoorKnockLogic.confirmGate(
                "", "balasan baru", evidence()
            )
        )
        assertFalse(
            DoorKnockLogic.confirmGate(
                "", "balasan lama",
                evidence(preCount = 2, lastCount = 2)
            )
        )
    }

    // Major2 JS contract: pre-send snapshot installs no
    // observer and reports hostOk so wrong-host count 0 is
    // never read as an empty chat.
    @Test
    fun preSendSnapshotJsContract() {
        val js = DoorKnockJs.preSendSnapshotJs(isBoss = false)
        assertTrue(js.contains("dkSnapshot(false)"))
        assertTrue(js.contains("hostOk:"))
        assertFalse(js.contains("return dkInstall()"))
        val snapshot = DoorKnockJs.snapshotJs(
            tokenJson = "\"dk-1\"", isBoss = false,
            probeJson = "\"tugas\""
        )
        assertTrue(snapshot.contains("hostOk:"))
        assertTrue(snapshot.contains("replyCount:nodes.length"))
    }

    // Major3: legacy 1.3.9 dismissed fingerprint (bare
    // hash, no "@identity") still blocks the reply; a new
    // reply (different text or higher count) still queues.
    @Test
    fun dismissedLegacyFingerprintStillBlocks() {
        val reply = "TUGAS: Riset | UNTUK: Muse 1"
        val legacyDismissed = listOf(
            BossCourier.replyFingerprint(reply, replyCount = 3)
        )
        // New form with identity suffix, same text+count.
        assertFalse(
            BossCourier.shouldQueueReply(
                BossCourier.replyFingerprint(reply, 3) +
                    "@10:aaa",
                legacyDismissed
            )
        )
        // New form without identity (selector miss).
        assertFalse(
            BossCourier.shouldQueueReply(
                BossCourier.replyFingerprint(reply, 3) + "@",
                legacyDismissed
            )
        )
        // Genuinely new identical reply at a higher count.
        assertTrue(
            BossCourier.shouldQueueReply(
                BossCourier.replyFingerprint(reply, 4) +
                    "@10:aaa",
                legacyDismissed
            )
        )
        // Different text queues; current-form dismissal
        // still blocks exactly.
        assertTrue(
            BossCourier.shouldQueueReply(
                BossCourier.replyFingerprint(
                    "TUGAS: Lain | UNTUK: Muse 2", 3
                ) + "@10:aaa",
                legacyDismissed
            )
        )
        val currentDismissed = listOf(
            BossCourier.replyFingerprint(reply, 3) + "@10:aaa"
        )
        assertFalse(
            BossCourier.shouldQueueReply(
                BossCourier.replyFingerprint(reply, 3) +
                    "@10:aaa",
                currentDismissed
            )
        )
    }

    // Minor1: identical prompt sent again — same identity
    // + count rise + new Boss send is NEW_IDENTICAL; any
    // missing proof stays REEMIT_OLD.
    @Test
    fun identicalPromptNewIdentical() {
        val seen = DoorKnockLogic.SeenBossReply(
            maxReplyCount = 4, sendSequence = 3L,
            identityHash = "20:sum1"
        )
        assertEquals(
            DoorKnockLogic.BossReplyClass.NEW_IDENTICAL,
            DoorKnockLogic.classifyBossReply(
                seen, replyCount = 5, sendSequence = 4L,
                identityHash = "20:sum1"
            )
        )
        // No new send: lazy-history re-emit.
        assertEquals(
            DoorKnockLogic.BossReplyClass.REEMIT_OLD,
            DoorKnockLogic.classifyBossReply(
                seen, replyCount = 5, sendSequence = 3L,
                identityHash = "20:sum1"
            )
        )
        // No count rise: same reply re-emitted after send.
        assertEquals(
            DoorKnockLogic.BossReplyClass.REEMIT_OLD,
            DoorKnockLogic.classifyBossReply(
                seen, replyCount = 4, sendSequence = 4L,
                identityHash = "20:sum1"
            )
        )
        // Unknown seen count: rise unprovable.
        assertEquals(
            DoorKnockLogic.BossReplyClass.REEMIT_OLD,
            DoorKnockLogic.classifyBossReply(
                seen.copy(maxReplyCount = -1),
                replyCount = 5, sendSequence = 4L,
                identityHash = "20:sum1"
            )
        )
    }

    // Minor2: Boss watchdog unreadable passes are confirm
    // failures (same fatal counter as stable-knock
    // failures); hash progress or readable+known is not.
    @Test
    fun bossWatchdogConfirmFailureRule() {
        assertTrue(
            DoorKnockLogic.bossWatchdogConfirmFailure(
                replyReadable = false, generating = false,
                replyHashChanged = false
            )
        )
        assertTrue(
            DoorKnockLogic.bossWatchdogConfirmFailure(
                replyReadable = true, generating = null,
                replyHashChanged = false
            )
        )
        assertFalse(
            DoorKnockLogic.bossWatchdogConfirmFailure(
                replyReadable = true, generating = null,
                replyHashChanged = true
            )
        )
        assertFalse(
            DoorKnockLogic.bossWatchdogConfirmFailure(
                replyReadable = true, generating = true,
                replyHashChanged = false
            )
        )
        assertFalse(
            DoorKnockLogic.bossWatchdogConfirmFailure(
                replyReadable = true, generating = false,
                replyHashChanged = false
            )
        )
        // Four watchdog failures spanning 2 minutes reach
        // the same fatal decision as stable-knock failures.
        assertEquals(
            DoorKnockLogic.Decision.FAIL_CONFIRM_UNREADABLE,
            DoorKnockLogic.confirmFailureDecision(
                DoorKnockLogic.ConfirmFailure.READ_FAILED,
                consecutiveFailures = 4, spanMs = 135_000L
            )
        )
    }

    // Minor3: stable/busy JS timers back off and stop;
    // pure formula and both JS templates agree.
    @Test
    fun stableRetryBoundedBackoff() {
        assertEquals(4_000L, DoorKnockLogic.stableRetryDelayMs(0))
        assertEquals(8_000L, DoorKnockLogic.stableRetryDelayMs(1))
        assertEquals(16_000L, DoorKnockLogic.stableRetryDelayMs(2))
        assertEquals(30_000L, DoorKnockLogic.stableRetryDelayMs(3))
        assertEquals(30_000L, DoorKnockLogic.stableRetryDelayMs(39))
        assertNull(DoorKnockLogic.stableRetryDelayMs(40))
        assertNull(DoorKnockLogic.stableRetryDelayMs(-1))
        assertEquals(
            40, DoorKnockLogic.STABLE_RETRY_MAX_ATTEMPTS
        )
        val install = DoorKnockJs.installJs(
            tokenJson = "\"dk-1\"", isBoss = false,
            probeJson = "\"tugas\""
        )
        assertTrue(install.contains("attempt>=40"))
        assertTrue(
            install.contains(
                "4000*Math.pow(2,Math.min(attempt,3))"
            )
        )
        assertTrue(install.contains("Math.min(30000,"))
        // Reply change resets the stable retry counter.
        assertTrue(install.contains("scheduleStable(s.replyHash,0)"))
        val observer = DoorKnockJs.geminiObserverJs()
        assertTrue(observer.contains("busyRetries >= 40"))
        assertTrue(
            observer.contains(
                "4000 * Math.pow(2, Math.min(busyRetries, 3))"
            )
        )
        assertTrue(observer.contains("scheduleBusyRetry()"))
    }

    // Minor4: mergePending alreadyProcessedReply is
    // reachable for a plain NEW classification whose hash
    // is still processed (call site only removes the hash
    // for NEW_IDENTICAL, which then queues normally).
    @Test
    fun mergePendingAlreadyProcessedReachable() {
        val task = CourierTask("perbaiki render", "Muse 2")
        val blocked = DoorKnockLogic.mergePending(
            pending = emptyList(),
            completed = emptyList(),
            parsed = listOf(task),
            isRevisionReply = true,
            replyTextHash = "hash-revisi",
            processedReplyTextHashes = setOf("hash-revisi")
        )
        assertTrue(blocked.alreadyProcessedReply)
        assertEquals(0, blocked.freshCount)
        assertEquals(1, blocked.dedupedCount)
        // NEW_IDENTICAL call-site form: hash removed, the
        // identical revision queues again.
        val fresh = DoorKnockLogic.mergePending(
            pending = emptyList(),
            completed = listOf(task),
            parsed = listOf(task),
            isRevisionReply = true,
            replyTextHash = "hash-revisi",
            processedReplyTextHashes =
                setOf("hash-revisi") - "hash-revisi"
        )
        assertFalse(fresh.alreadyProcessedReply)
        assertEquals(1, fresh.freshCount)
    }
}
