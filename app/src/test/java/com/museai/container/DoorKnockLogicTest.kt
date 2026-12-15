package com.museai.container

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 1.4.0-bos "ketuk pintu": knock transitions, watchdog
 * silence decisions, queue de-duplication (panel 1 vs
 * button 2 root cause), JS observer contract and the
 * knock section of Salin Laporan Tes.
 */
class DoorKnockLogicTest {

    private fun event(
        kind: DoorKnockLogic.KnockKind,
        generating: Boolean? = null,
        replyChanged: Boolean = false,
        taskVisible: Boolean? = null,
        replyLen: Int? = null
    ) = DoorKnockLogic.KnockEvent(
        kind = kind,
        generating = generating,
        replyChanged = replyChanged,
        taskVisible = taskVisible,
        replyLen = replyLen
    )

    @Test
    fun knockTransitionsTrackMovementAndSettle() {
        var state = DoorKnockLogic.initial(nowMs = 0L)
        assertEquals(
            DoorKnockLogic.WaitState.SENT_NOT_MOVING,
            state.waitState
        )
        state = DoorKnockLogic.onEvent(
            state,
            event(
                DoorKnockLogic.KnockKind.GENERATING_STARTED,
                generating = true
            ),
            nowMs = 5_000L
        )
        assertEquals(
            DoorKnockLogic.WaitState.WORKING, state.waitState
        )
        assertEquals(5_000L, state.lastMovementAtMs)
        state = DoorKnockLogic.onEvent(
            state,
            event(
                DoorKnockLogic.KnockKind.REPLY_CHANGED,
                generating = true,
                replyChanged = true
            ),
            nowMs = 20_000L
        )
        assertEquals(
            DoorKnockLogic.WaitState.REPLY_CHANGING,
            state.waitState
        )
        assertTrue(state.replyChangedEver)
        state = DoorKnockLogic.onEvent(
            state,
            event(
                DoorKnockLogic.KnockKind.REPLY_STABLE,
                generating = false,
                replyLen = 120
            ),
            nowMs = 24_000L
        )
        assertTrue(state.settled)
        assertEquals(
            DoorKnockLogic.Decision.SETTLED,
            DoorKnockLogic.decide(
                state, nowMs = 999_999L,
                silenceLimitMs =
                    DoorKnockLogic.WORKER_SILENCE_LIMIT_MS,
                hardLimitMs =
                    DoorKnockLogic.WORKER_HARD_LIMIT_MS,
                generatingExtendsSilence = true
            )
        )
    }

    @Test
    fun genericActivityDoesNotResetSilenceClock() {
        var state = DoorKnockLogic.initial(nowMs = 0L)
        state = DoorKnockLogic.onEvent(
            state,
            event(DoorKnockLogic.KnockKind.ACTIVITY),
            nowMs = 500_000L
        )
        assertEquals(0L, state.lastMovementAtMs)
        assertEquals(0, state.movementCount)
    }

    @Test
    fun watchdogSilenceReasonsAreSpecific() {
        val silence = DoorKnockLogic.WORKER_SILENCE_LIMIT_MS
        val hard = DoorKnockLogic.WORKER_HARD_LIMIT_MS
        // Task visible in chat, never worked.
        var state = DoorKnockLogic.initial(
            nowMs = 0L, taskVisible = true
        )
        assertEquals(
            DoorKnockLogic.Decision
                .FAIL_SILENT_TASK_VISIBLE_NOT_WORKED,
            DoorKnockLogic.decide(
                state, silence, silence, hard, true
            )
        )
        assertTrue(
            DoorKnockLogic.failureMessage(
                DoorKnockLogic.Decision
                    .FAIL_SILENT_TASK_VISIBLE_NOT_WORKED,
                "Muse 2"
            ).contains("terlihat di chat Muse 2 tapi tidak")
        )
        // Task not visible in chat.
        state = DoorKnockLogic.initial(
            nowMs = 0L, taskVisible = false
        )
        assertEquals(
            DoorKnockLogic.Decision
                .FAIL_SILENT_TASK_NOT_VISIBLE,
            DoorKnockLogic.decide(
                state, silence, silence, hard, true
            )
        )
        // Reply changed but never stabilised, generating off.
        state = DoorKnockLogic.onEvent(
            DoorKnockLogic.initial(0L),
            event(
                DoorKnockLogic.KnockKind.REPLY_CHANGED,
                generating = false,
                replyChanged = true
            ),
            nowMs = 10_000L
        )
        assertEquals(
            DoorKnockLogic.Decision.FAIL_REPLY_UNSTABLE,
            DoorKnockLogic.decide(
                state, 10_000L + silence, silence, hard, true
            )
        )
        // Before the silence limit: keep waiting.
        assertEquals(
            DoorKnockLogic.Decision.CONTINUE,
            DoorKnockLogic.decide(
                state, 10_000L + silence - 1L,
                silence, hard, true
            )
        )
    }

    @Test
    fun generatingExtendsWorkerSilenceButNotHardCap() {
        var state = DoorKnockLogic.onEvent(
            DoorKnockLogic.initial(0L),
            event(
                DoorKnockLogic.KnockKind.GENERATING_STARTED,
                generating = true
            ),
            nowMs = 1_000L
        )
        // Quiet render: generating signal, no reply change
        // for over 10 minutes -> worker keeps waiting.
        assertEquals(
            DoorKnockLogic.Decision.CONTINUE,
            DoorKnockLogic.decide(
                state,
                nowMs = 1_000L +
                    DoorKnockLogic.WORKER_SILENCE_LIMIT_MS + 1L,
                silenceLimitMs =
                    DoorKnockLogic.WORKER_SILENCE_LIMIT_MS,
                hardLimitMs =
                    DoorKnockLogic.WORKER_HARD_LIMIT_MS,
                generatingExtendsSilence = true
            )
        )
        // Boss verdict: generating does NOT extend silence.
        assertEquals(
            DoorKnockLogic.Decision.FAIL_SILENT_TOTAL,
            DoorKnockLogic.decide(
                state,
                nowMs = 1_000L +
                    DoorKnockLogic.BOSS_SILENCE_LIMIT_MS,
                silenceLimitMs =
                    DoorKnockLogic.BOSS_SILENCE_LIMIT_MS,
                hardLimitMs =
                    DoorKnockLogic.BOSS_HARD_LIMIT_MS,
                generatingExtendsSilence = false
            )
        )
        // Hard cap always ends the worker wait.
        assertEquals(
            DoorKnockLogic.Decision.FAIL_HARD_TIMEOUT,
            DoorKnockLogic.decide(
                state,
                nowMs =
                    DoorKnockLogic.WORKER_HARD_LIMIT_MS,
                silenceLimitMs =
                    DoorKnockLogic.WORKER_SILENCE_LIMIT_MS,
                hardLimitMs =
                    DoorKnockLogic.WORKER_HARD_LIMIT_MS,
                generatingExtendsSilence = true
            )
        )
        // Still-changing reply at the hard cap: unstable.
        state = DoorKnockLogic.onEvent(
            state,
            event(
                DoorKnockLogic.KnockKind.REPLY_CHANGED,
                generating = true,
                replyChanged = true
            ),
            nowMs = DoorKnockLogic.WORKER_HARD_LIMIT_MS -
                1_000L
        )
        assertEquals(
            DoorKnockLogic.Decision.FAIL_REPLY_UNSTABLE,
            DoorKnockLogic.decide(
                state,
                nowMs =
                    DoorKnockLogic.WORKER_HARD_LIMIT_MS,
                silenceLimitMs =
                    DoorKnockLogic.WORKER_SILENCE_LIMIT_MS,
                hardLimitMs =
                    DoorKnockLogic.WORKER_HARD_LIMIT_MS,
                generatingExtendsSilence = true
            )
        )
    }

    @Test
    fun approvalTimeShiftsEveryDeadline() {
        val state = DoorKnockLogic.initial(nowMs = 100_000L)
        val shifted = DoorKnockLogic.shiftForApproval(
            state, blockedMs = 300_000L
        )
        assertEquals(400_000L, shifted.startedAtMs)
        assertEquals(400_000L, shifted.lastMovementAtMs)
        assertEquals(
            DoorKnockLogic.Decision.CONTINUE,
            DoorKnockLogic.decide(
                shifted,
                nowMs = 100_000L +
                    DoorKnockLogic.WORKER_SILENCE_LIMIT_MS,
                silenceLimitMs =
                    DoorKnockLogic.WORKER_SILENCE_LIMIT_MS,
                hardLimitMs =
                    DoorKnockLogic.WORKER_HARD_LIMIT_MS,
                generatingExtendsSilence = true
            )
        )
    }

    @Test
    fun panelMessageNamesWorkerAndLastMovement() {
        val state = DoorKnockLogic.initial(nowMs = 0L)
        val message = DoorKnockLogic.panelMessage(
            label = "Muse 2",
            state = state,
            lastMovementClock = "21:38:04"
        )
        assertTrue(
            message.startsWith(
                "Menunggu ketukan Muse 2… " +
                    "terakhir bergerak 21:38:04"
            )
        )
    }

    @Test
    fun queueMergeDedupesRepeatEmitWithChangedNodeCount() {
        val revision = CourierTask("perbaiki render", "Muse 2")
        val first = DoorKnockLogic.mergePending(
            pending = emptyList(),
            completed = listOf(revision),
            parsed = listOf(revision),
            isRevisionReply = true,
            replyTextHash = "hash-revisi",
            processedReplyTextHashes = emptySet()
        )
        // Revision bypasses completed once: queued.
        assertEquals(1, first.freshCount)
        assertEquals(1, first.pending.size)
        // Observer re-emits same reply text (node count
        // changed, so the old fingerprint differed):
        // processed text hash blocks a second queueing,
        // even after the task completed again.
        val reEmit = DoorKnockLogic.mergePending(
            pending = emptyList(),
            completed = listOf(revision),
            parsed = listOf(revision, revision),
            isRevisionReply = true,
            replyTextHash = "hash-revisi",
            processedReplyTextHashes = setOf("hash-revisi")
        )
        assertTrue(reEmit.alreadyProcessedReply)
        assertEquals(0, reEmit.freshCount)
        assertEquals(0, reEmit.pending.size)
        // Identical task already pending: deduped, total
        // stays the single source of truth.
        val alreadyPending = DoorKnockLogic.mergePending(
            pending = listOf(revision),
            completed = emptyList(),
            parsed = listOf(revision),
            isRevisionReply = true,
            replyTextHash = "hash-lain",
            processedReplyTextHashes = emptySet()
        )
        assertEquals(0, alreadyPending.freshCount)
        assertEquals(1, alreadyPending.pending.size)
        // Non-revision repeat of a completed task: blocked.
        val completedRepeat = DoorKnockLogic.mergePending(
            pending = emptyList(),
            completed = listOf(revision),
            parsed = listOf(revision),
            isRevisionReply = false,
            replyTextHash = "hash-baru",
            processedReplyTextHashes = emptySet()
        )
        assertEquals(0, completedRepeat.freshCount)
    }

    @Test
    fun queuePanelMessageTotalMatchesButtonCount() {
        // Live root cause: baseline pending 1 (failed
        // Muse 2) + 1 fresh revision = total 2. Panel must
        // headline 2, the same number as the button.
        val message = DoorKnockLogic.queuePanelMessage(
            freshCount = 1,
            totalPending = 2,
            revision = true
        )
        assertTrue(message.contains("total antrean 2 tugas"))
        assertTrue(message.contains("Jalankan tugas Bos (2)"))
        assertFalse(message.contains("Jalankan tugas Bos (1)"))
        val deduped = DoorKnockLogic.queuePanelMessage(
            freshCount = 0,
            totalPending = 1,
            revision = true
        )
        assertTrue(deduped.contains("total antrean 1 tugas"))
        assertTrue(deduped.contains("Jalankan tugas Bos (1)"))
    }

    @Test
    fun knockLogIsBoundedAndSignalOnly() {
        val lines = (1..100).map { index ->
            DoorKnockLogic.knockLogLine(
                clock = "21:00:0$index",
                profileLabel = "Muse 2",
                kind = DoorKnockLogic.KnockKind.REPLY_CHANGED,
                waitState =
                    DoorKnockLogic.WaitState.REPLY_CHANGING
            )
        }
        val bounded = DoorKnockLogic.boundedKnockLog(lines)
        assertEquals(
            DoorKnockLogic.MAX_KNOCK_LOG_LINES, bounded.size
        )
        assertTrue(bounded.first().contains("Muse 2"))
        assertTrue(bounded.first().contains("REPLY_CHANGED"))
    }

    @Test
    fun doorKnockJsContract() {
        val install = DoorKnockJs.installJs(
            tokenJson = "\"dk-1\"",
            isBoss = false,
            probeJson = "\"tugas render\""
        )
        // Real MutationObserver -> bridge, debounce, stable
        // quiet window, host guard, token cleanup.
        assertTrue(install.contains("new MutationObserver"))
        assertTrue(install.contains("onDoorKnock"))
        assertTrue(install.contains("GENERATING_STARTED"))
        assertTrue(install.contains("REPLY_CHANGED"))
        assertTrue(install.contains("REPLY_STABLE"))
        assertTrue(install.contains("muse.ai"))
        assertTrue(install.contains("disconnect"))
        assertTrue(install.contains("4000"))
        // Multi-signal generating, ID + EN.
        assertTrue(install.contains("berhenti"))
        assertTrue(install.contains("hentikan"))
        assertTrue(install.contains("aria-busy"))
        assertTrue(install.contains("progressbar"))
        assertTrue(install.contains("streaming"))
        val boss = DoorKnockJs.snapshotJs(
            tokenJson = "\"dk-2\"",
            isBoss = true,
            probeJson = "\"\""
        )
        assertTrue(boss.contains("gemini.google.com"))
        assertTrue(boss.contains("model-response"))
        assertTrue(boss.contains("taskVisible"))
        val remove = DoorKnockJs.removeJs("\"dk-1\"")
        assertTrue(remove.contains("STALE"))
        assertTrue(remove.contains("disconnect"))
        // No unresolved placeholders leak into the page.
        assertFalse(install.contains("__TOKEN_JSON__"))
        assertFalse(install.contains("__HOST_GUARD__"))
        assertFalse(boss.contains("__IS_BOSS__"))
    }

    @Test
    fun testReportCarriesKnockLogAndFgsLines() {
        val report = TestReport.format(
            versionName = "1.4.0-bos",
            timeText = "2026-12-15 21:50:00 WIB",
            sessions = emptyList(),
            queueCount = 2,
            completedCount = 0,
            stashedSummaryCount = 0,
            panelStage = "Menunggu balasan pekerja",
            panelMessage = "Menunggu ketukan Muse 2",
            panelDurationSeconds = 60L,
            panelRunning = true,
            lastError = null,
            resultLinks = emptyList(),
            diagnostic = null,
            courierLogLines = listOf("FGS_START"),
            doorKnockLogLines = listOf(
                "21:38:04 Muse 2 REPLY_CHANGED REPLY_CHANGING"
            )
        )
        assertTrue(report.contains("Log ketukan pintu"))
        assertTrue(report.contains("REPLY_CHANGED"))
        assertTrue(report.contains("FGS_START"))
        assertTrue(report.contains("Antrean tugas Bos: 2"))
    }
}
