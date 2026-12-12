package com.museai.container

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Offline parser checks for BossCourier (no Android, no WebView).
 * Reproducible with: ./gradlew testDebugUnitTest
 * (these are the "verified offline" cases in the build note).
 */
class BossCourierTest {

    @Test
    fun `plain TUGAS lines parse in order`() {
        val tasks = BossCourier.parseTasks(
            "TUGAS: Hitung pacing 4000 pohon | UNTUK: Muse 1\n" +
                "TUGAS: Hitung biaya upgrade | UNTUK: Muse 2"
        )
        assertEquals(2, tasks.size)
        assertEquals("Hitung pacing 4000 pohon", tasks[0].taskText)
        assertEquals("Muse 1", tasks[0].targetLabel)
        assertEquals("Muse 2", tasks[1].targetLabel)
    }

    @Test
    fun `casual chat parses to zero tasks`() {
        assertTrue(BossCourier.parseTasks("Halo, apa kabar?").isEmpty())
        assertTrue(BossCourier.parseTasks("").isEmpty())
    }

    @Test
    fun `bullet prefix and UNTUK without pipe are accepted`() {
        val tasks = BossCourier.parseTasks(
            "- TUGAS: Buat stickman lompat\n  UNTUK: Muse 1\n" +
                "• TUGAS: Buat background UNTUK: Muse 2"
        )
        assertEquals(2, tasks.size)
        assertEquals("Buat stickman lompat", tasks[0].taskText)
        assertEquals("Muse 1", tasks[0].targetLabel)
        assertEquals("Buat background", tasks[1].taskText)
        assertEquals("Muse 2", tasks[1].targetLabel)
    }

    @Test
    fun `multi-line task text continues until next TUGAS`() {
        val tasks = BossCourier.parseTasks(
            "TUGAS: Hitung pacing\n" +
                "untuk 4000, 5000 dan 6961 pohon\n" +
                "| UNTUK: Muse 1\n" +
                "TUGAS: Cek biaya | UNTUK: Muse 2"
        )
        assertEquals(2, tasks.size)
        assertEquals("Hitung pacing untuk 4000, 5000 dan 6961 pohon", tasks[0].taskText)
    }

    @Test
    fun `worker labels with trailing punctuation and parentheses resolve`() {
        assertEquals("Muse 1", BossCourier.resolveWorker(
            CourierTask("x", "Muse 1."), listOf("Muse 1", "Muse 2")
        ))
        assertEquals("Muse 1", BossCourier.resolveWorker(
            CourierTask("x", "Muse 1 (bagian riset)"), listOf("Muse 1", "Muse 2")
        ))
        assertEquals("Muse 2", BossCourier.resolveWorker(
            CourierTask("x", "muse2"), listOf("Muse 1", "Muse 2")
        ))
        assertEquals(null, BossCourier.resolveWorker(
            CourierTask("x", "Muse 9"), listOf("Muse 1", "Muse 2")
        ))
    }

    @Test
    fun `task keys differ when only the parenthetical remark differs`() {
        // QC round 2 N5: "(4000 pohon)" vs "(5000 pohon)" are
        // different tasks — the key must NOT strip (...) from text.
        val a = CourierTask("Hitung pacing (4000 pohon)", "Muse 1")
        val b = CourierTask("Hitung pacing (5000 pohon)", "Muse 1")
        assertTrue(BossCourier.taskKey(a) != BossCourier.taskKey(b))
    }

    @Test
    fun `UNTUK without a colon is accepted after a pipe`() {
        // Colon-less UNTUK only after '|' — on its own line it
        // would be indistinguishable from an Indonesian
        // continuation line starting with "untuk".
        val tasks = BossCourier.parseTasks(
            "TUGAS: Hitung pacing | UNTUK Muse 1\n" +
                "TUGAS: Cek biaya | UNTUK Muse 2"
        )
        assertEquals(2, tasks.size)
        assertEquals("Muse 1", tasks[0].targetLabel)
        assertEquals("Muse 2", tasks[1].targetLabel)
    }

    @Test
    fun `task keys dedupe identical tasks`() {
        val a = CourierTask("Hitung pacing", "Muse 1")
        val b = CourierTask("Hitung pacing", "Muse 1 (bagian riset)")
        assertEquals(BossCourier.taskKey(a), BossCourier.taskKey(b))
    }

    @Test
    fun `reply fingerprint ignores case and whitespace runs`() {
        val a = BossCourier.replyFingerprint(
            "TUGAS: Riset pasar | UNTUK: Muse 1\nTUGAS: Buat timeline | UNTUK: Muse 2"
        )
        val b = BossCourier.replyFingerprint(
            "  tugas:   riset   pasar | untuk: muse 1   tugas: buat timeline | untuk: muse 2  "
        )
        assertEquals(a, b)
        assertEquals(64, a.length)
    }

    @Test
    fun `dismissed reply never queues again but a new reply does`() {
        val clearedReply =
            "TUGAS: Riset pasar | UNTUK: Muse 1\nTUGAS: Buat timeline | UNTUK: Muse 2"
        val dismissed = listOf(BossCourier.replyFingerprint(clearedReply))

        // Same pre-existing reply re-emitted after a restart.
        assertFalse(
            BossCourier.shouldQueueReply(
                BossCourier.replyFingerprint(clearedReply), dismissed
            )
        )

        // A genuinely new reply republishing the identical task
        // text has a different fingerprint and queues normally.
        val newReply = "Siap, ini pembagian barunya.\n" +
            "TUGAS: Riset pasar | UNTUK: Muse 1"
        assertTrue(
            BossCourier.shouldQueueReply(
                BossCourier.replyFingerprint(newReply), dismissed
            )
        )
        assertEquals(
            BossCourier.taskKey(BossCourier.parseTasks(clearedReply)[0]),
            BossCourier.taskKey(BossCourier.parseTasks(newReply)[0])
        )
    }

    @Test
    fun `identical new reply at a higher reply count queues again`() {
        // QC M2: Gemini re-issuing the exact same TUGAS-only reply
        // later in the same chat must not be blocked forever; its
        // response-node count is higher than the cleared reply's.
        val reply =
            "TUGAS: Riset pasar | UNTUK: Muse 1\nTUGAS: Buat timeline | UNTUK: Muse 2"
        val dismissed = listOf(BossCourier.replyFingerprint(reply, replyCount = 3))
        assertFalse(
            BossCourier.shouldQueueReply(
                BossCourier.replyFingerprint(reply, replyCount = 3), dismissed
            )
        )
        assertTrue(
            BossCourier.shouldQueueReply(
                BossCourier.replyFingerprint(reply, replyCount = 4), dismissed
            )
        )
    }

    @Test
    fun `mergeDismissedFingerprints dedupes and caps oldest first`() {
        val existing = (1..50).map { "fp$it" }
        val merged = BossCourier.mergeDismissedFingerprints(
            existing = existing,
            newlyDismissed = listOf("fp50", "fp51", "fp52")
        )
        assertEquals(BossCourier.MAX_DISMISSED_REPLY_FINGERPRINTS, merged.size)
        assertEquals("fp3", merged.first())
        assertEquals("fp52", merged.last())
        assertEquals(merged.distinct(), merged)
        assertEquals(
            listOf("fp1"),
            BossCourier.mergeDismissedFingerprints(
                existing = listOf("", "fp1"),
                newlyDismissed = listOf(" ", "fp1")
            )
        )
        // Re-dismissing refreshes recency: fp1 moves to the end
        // instead of being the first evicted at the cap.
        val refreshed = BossCourier.mergeDismissedFingerprints(
            existing = existing,
            newlyDismissed = listOf("fp1")
        )
        assertEquals("fp2", refreshed.first())
        assertEquals("fp1", refreshed.last())
        assertEquals(50, refreshed.size)
    }

    @Test
    fun `buildSummary truncates long replies internally`() {
        val longReply = "x".repeat(5000)
        val summary = BossCourier.buildSummary(
            listOf(CourierResult(CourierTask("t", "Muse 1"), longReply, true))
        )
        assertTrue(summary.length < 5000)
        assertTrue(summary.contains("dipotong"))
    }
}
