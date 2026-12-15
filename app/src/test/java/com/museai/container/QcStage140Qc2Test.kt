package com.museai.container

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * QC tahap 2 fixes for 1.4.0-bos (4 Major + minors):
 * pure-logic regressions. Live DOM/Android behaviour
 * stays UNVERIFIED-LIVE until Ambri's phone proves it;
 * the generating JS also has a fake-DOM node regression
 * run offline during the build (not shipped).
 */
class QcStage140Qc2Test {

    // QC2-1: extraEvidence composition. taskVisible is
    // not a parameter at all — only generating seen, hash
    // moved since install, or replyCount rose since
    // install. Unknown install hash/count proves nothing.
    @Test
    fun extraEvidenceCompositionExcludesTaskVisible() {
        fun evidence(
            generating: Boolean = false,
            installHash: String = "5:old",
            lastHash: String = "5:old",
            installCount: Int = 2,
            lastCount: Int = 2
        ) = DoorKnockLogic.extraEvidence(
            generatingSeenEver = generating,
            installReplyHash = installHash,
            lastReplyHash = lastHash,
            installReplyCount = installCount,
            lastReplyCount = lastCount
        )
        // Nothing moved: no evidence (a visible identical
        // older task must not accept the old reply).
        assertFalse(evidence())
        // Each single signal is enough.
        assertTrue(evidence(generating = true))
        assertTrue(evidence(lastHash = "9:new"))
        assertTrue(evidence(lastCount = 3))
        // Count drop / same count: not evidence.
        assertFalse(evidence(lastCount = 1))
        // Unknown install hash: first hash seen could be
        // the old reply rendering — not evidence.
        assertFalse(evidence(installHash = "", lastHash = "9:new"))
        assertFalse(evidence(lastHash = ""))
        // Unknown install count: a first count is not a rise.
        assertFalse(evidence(installCount = -1, lastCount = 5))
        // Empty-baseline gate follows the composition.
        assertFalse(
            DoorKnockLogic.confirmGate("", "balasan lama", evidence())
        )
        assertTrue(
            DoorKnockLogic.confirmGate(
                "", "balasan baru", evidence(lastCount = 3)
            )
        )
    }

    // QC2-1: snapshot replyCount lands in state (max),
    // bridge knocks without a count never lower it.
    @Test
    fun replyCountTrackedInState() {
        var state = DoorKnockLogic.initial(nowMs = 0L)
        assertEquals(-1, state.lastReplyCount)
        state = DoorKnockLogic.onEvent(
            state,
            DoorKnockLogic.KnockEvent(
                kind = DoorKnockLogic.KnockKind.INSTALLED,
                generating = false, replyCount = 2
            ),
            nowMs = 1_000L
        )
        assertEquals(2, state.lastReplyCount)
        state = DoorKnockLogic.onEvent(
            state,
            DoorKnockLogic.KnockEvent(
                kind = DoorKnockLogic.KnockKind.ACTIVITY,
                generating = false
            ),
            nowMs = 2_000L
        )
        assertEquals(2, state.lastReplyCount)
        state = DoorKnockLogic.onEvent(
            state,
            DoorKnockLogic.KnockEvent(
                kind = DoorKnockLogic.KnockKind.WATCHDOG,
                generating = false, replyCount = 3
            ),
            nowMs = 3_000L
        )
        assertEquals(3, state.lastReplyCount)
    }

    // QC2-2: eviction of the 50-entry processed set must
    // not resurrect the last verdict as NEW — it still
    // classifies against the separately kept record.
    @Test
    fun evictedVerdictStillReemit() {
        val verdictSeen = DoorKnockLogic.SeenBossReply(
            maxReplyCount = 4, sendSequence = 3L,
            identityHash = "20:sum1"
        )
        // Simulate the processed map after eviction: the
        // verdict hash is gone, only the separate record
        // remains (MainActivity keeps it persisted).
        val processedAfterEviction =
            emptyMap<String, DoorKnockLogic.SeenBossReply>()
        val seenBefore = processedAfterEviction["verdictHash"]
            ?: verdictSeen
        // QC3 Minor1: same identity + count rise + NEW
        // send is NEW_IDENTICAL (identical prompt again),
        // so the evicted-verdict re-emit case is pinned
        // without a new send here; the new-send variant is
        // pinned in QcStage140Qc3Test.
        assertEquals(
            DoorKnockLogic.BossReplyClass.REEMIT_OLD,
            DoorKnockLogic.classifyBossReply(
                seen = seenBefore,
                replyCount = 11,
                sendSequence = 3L,
                identityHash = "20:sum1"
            )
        )
        // A genuinely new identical verdict (new summary
        // identity) is still fresh after eviction.
        assertEquals(
            DoorKnockLogic.BossReplyClass.NEW_IDENTICAL,
            DoorKnockLogic.classifyBossReply(
                seen = seenBefore,
                replyCount = 12,
                sendSequence = 4L,
                identityHash = "22:sum2"
            )
        )
        // Seen update never erases a known identity on a
        // selector miss, and send sequence never rewinds.
        val updated = DoorKnockLogic.updatedSeenBossReply(
            seen = verdictSeen, replyCount = 11,
            sendSequence = 2L, identityHash = ""
        )
        assertEquals("20:sum1", updated.identityHash)
        assertEquals(3L, updated.sendSequence)
        assertEquals(11, updated.maxReplyCount)
    }

    // QC2-4: generating-unknown confirm failures count
    // toward the unreadable fatal decision, spaced.
    @Test
    fun generatingUnknownConfirmFailureDecision() {
        assertNull(
            DoorKnockLogic.confirmFailureDecision(
                DoorKnockLogic.ConfirmFailure.GENERATING_UNKNOWN,
                consecutiveFailures = 1, spanMs = 0L
            )
        )
        assertNull(
            DoorKnockLogic.confirmFailureDecision(
                DoorKnockLogic.ConfirmFailure.GENERATING_UNKNOWN,
                consecutiveFailures = 4, spanMs = 60_000L
            )
        )
        assertEquals(
            DoorKnockLogic.Decision.FAIL_CONFIRM_UNREADABLE,
            DoorKnockLogic.confirmFailureDecision(
                DoorKnockLogic.ConfirmFailure.GENERATING_UNKNOWN,
                consecutiveFailures = 4, spanMs = 120_000L
            )
        )
    }

    // QC2-3 JS contract: no bare cancel/batalkan proof,
    // aria-busy never on main, exact stop viewport-exempt,
    // ancestor walk uncapped, snapshot carries replyCount
    // and scans textContent tail (heat).
    @Test
    fun generatingJsQc2Contract() {
        val js = DoorKnockJs.snapshotJs(
            tokenJson = "\"dk-9\"", isBoss = false,
            probeJson = "\"tugas\""
        )
        // Bare stop only; cancel words need a generation
        // suffix, and every button label needs composer
        // context.
        assertTrue(js.contains("bareStop"))
        assertTrue(js.contains("dkNearComposer(el)"))
        assertFalse(js.contains("batalkan|cancel)(\\s+"))
        assertTrue(js.contains("batalkan|cancel)\\s+"))
        // aria-busy: composer/response container, not main.
        assertTrue(js.contains("function dkBusyContext"))
        assertTrue(js.contains("tag==='MAIN'"))
        // Exact stop testid: viewport-exempt visibility.
        assertTrue(js.contains("dkVisible(exact[e],true)"))
        assertTrue(js.contains("allowOffViewport"))
        // Ancestor walk has no depth cap.
        assertFalse(js.contains("depth<16"))
        assertFalse(js.contains("depth++"))
        // Snapshot: replyCount + light task probe.
        assertTrue(js.contains("replyCount:nodes.length"))
        assertTrue(js.contains("textContent"))
        assertTrue(js.contains("slice(-200000)"))
        assertFalse(js.contains("document.body.innerText"))
    }
}
