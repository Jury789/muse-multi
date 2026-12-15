package com.museai.container

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 1.3.7-bos — honest stage progress, QC verdict parsing,
 * courier stop reason, Boss-reply watch settling.
 */
class QcStage137Test {

    @Test
    fun `progress milestones match Ambri stages`() {
        assertEquals(
            10,
            CourierLogic.progressPercent(
                "SENDING_BOSS_PROMPT", null, false, 0
            )
        )
        assertEquals(
            30,
            CourierLogic.progressPercent(
                "WAITING_BOSS_REPLY", null, false, 10
            )
        )
        assertEquals(
            40,
            CourierLogic.progressPercent(
                "QUEUE_READY", null, false, 30
            )
        )
        assertEquals(
            60,
            CourierLogic.progressPercent(
                "WAITING_WORKER", "Muse 1", false, 40
            )
        )
        assertEquals(
            85,
            CourierLogic.progressPercent(
                "WAITING_WORKER", "Muse 2", false, 60
            )
        )
        assertEquals(
            95,
            CourierLogic.progressPercent(
                "SENDING_SUMMARY", null, true, 85
            )
        )
        assertEquals(
            95,
            CourierLogic.progressPercent(
                "WAITING_BOSS_REPLY", null, true, 85
            )
        )
        assertEquals(
            100,
            CourierLogic.progressPercent(
                "COMPLETED", null, true, 95
            )
        )
    }

    @Test
    fun `failed and cancelled keep last milestone`() {
        assertEquals(
            60,
            CourierLogic.progressPercent(
                "FAILED", "Muse 1", false, 60
            )
        )
        assertEquals(
            85,
            CourierLogic.progressPercent(
                "CANCELLED", "Muse 2", false, 85
            )
        )
    }

    @Test
    fun `verdict only counts at line start`() {
        assertEquals(
            "LOLOS",
            CourierLogic.parseQcVerdict(
                "LOLOS\nhttps://example.com/video.mp4"
            )
        )
        assertEquals(
            "REVISI",
            CourierLogic.parseQcVerdict(
                "**REVISI**\nTUGAS: perbaiki | UNTUK: Muse 2"
            )
        )
        // The word inside a task line must not fake a verdict.
        assertNull(
            CourierLogic.parseQcVerdict(
                "TUGAS: revisi animasi kipas | UNTUK: Muse 2"
            )
        )
        assertNull(
            CourierLogic.parseQcVerdict(
                "Hasilnya hampir lolos, sedikit lagi."
            )
        )
    }

    @Test
    fun `stop reason is never silent`() {
        assertEquals(
            "BACKGROUND",
            CourierLogic.courierStopReason(
                background = true,
                cancelRequested = false,
                approvalBlocked = false,
                exceptionName = null
            )
        )
        assertEquals(
            "USER_CANCEL",
            CourierLogic.courierStopReason(
                background = false,
                cancelRequested = true,
                approvalBlocked = false,
                exceptionName = null
            )
        )
        assertEquals(
            "APPROVAL_BLOCKED",
            CourierLogic.courierStopReason(
                background = false,
                cancelRequested = false,
                approvalBlocked = true,
                exceptionName = null
            )
        )
        assertEquals(
            "EXCEPTION:IllegalStateException",
            CourierLogic.courierStopReason(
                background = false,
                cancelRequested = false,
                approvalBlocked = false,
                exceptionName = "IllegalStateException"
            )
        )
        assertTrue(
            CourierLogic.courierStopExplanation("BACKGROUND")
                .isNotBlank()
        )
    }

    @Test
    fun `boss watch settles on verdict or queue evidence`() {
        // Identical reply text, but fresh verdict: must finish.
        assertTrue(
            CourierLogic.bossWatchSettled(
                replyChanged = false,
                verdictFresh = true,
                newPending = 0,
                stableReplyPolls = 3,
                notGeneratingPolls = 2
            )
        )
        assertTrue(
            CourierLogic.bossWatchSettled(
                replyChanged = false,
                verdictFresh = false,
                newPending = 2,
                stableReplyPolls = 3,
                notGeneratingPolls = 2
            )
        )
        assertFalse(
            CourierLogic.bossWatchSettled(
                replyChanged = true,
                verdictFresh = false,
                newPending = 0,
                stableReplyPolls = 2,
                notGeneratingPolls = 2
            )
        )
        assertFalse(
            CourierLogic.bossWatchSettled(
                replyChanged = false,
                verdictFresh = false,
                newPending = 0,
                stableReplyPolls = 9,
                notGeneratingPolls = 9
            )
        )
    }

}
