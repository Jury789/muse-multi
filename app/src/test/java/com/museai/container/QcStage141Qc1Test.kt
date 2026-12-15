package com.museai.container

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * QC tahap 1 fixes for 1.4.1-bos: bound manual evidence,
 * partial-TUGAS feed gate, canonical text, handoff
 * relevance/truncation, foreground heat bound, honest
 * resume baseline, report line, Muse 1 before Muse 2.
 */
class QcStage141Qc1Test {

    // --- 1. bound manual evidence -----------------------

    @Test
    fun `evidence not spent on old reply during long generating`() {
        val oldHash = DoorKnockLogic.replyHash("TUGAS lama")
        val armed = BossObserverLogic.armManualEvidence(
            existing = null,
            baselineIdentity = "10:aaa",
            baselineCount = 3,
            baselineTextHash = oldHash,
            nowMs = 0L
        )
        // Generating runs >60s over the OLD reply: refresh
        // extends expiry but never re-bases, and the old
        // reply itself never applies.
        val refreshed = BossObserverLogic.armManualEvidence(
            existing = armed,
            baselineIdentity = "10:aaa",
            baselineCount = 3,
            baselineTextHash = oldHash,
            nowMs = 90_000L
        )
        assertEquals(3, refreshed.baselineCount)
        assertFalse(
            BossObserverLogic.manualEvidenceApplies(
                refreshed, "10:aaa", 3, oldHash, 90_000L
            )
        )
        // Identical new reply (same prompt identity, new
        // node) after generating: evidence applies, so it
        // classifies NEW_IDENTICAL instead of REEMIT_OLD.
        assertTrue(
            BossObserverLogic.manualEvidenceApplies(
                refreshed, "10:aaa", 4, oldHash, 120_000L
            )
        )
        val seen = DoorKnockLogic.SeenBossReply(
            maxReplyCount = 3,
            sendSequence = 5L,
            identityHash = "10:aaa"
        )
        assertEquals(
            DoorKnockLogic.BossReplyClass.NEW_IDENTICAL,
            DoorKnockLogic.classifyBossReply(
                seen, replyCount = 4, sendSequence = 5L,
                identityHash = "10:aaa",
                sendEvidence = true
            )
        )
    }

    @Test
    fun `evidence expires and baseline reply clears it`() {
        val oldHash = DoorKnockLogic.replyHash("balasan lama")
        val armed = BossObserverLogic.armManualEvidence(
            null, "10:aaa", 3, oldHash, nowMs = 0L
        )
        // Lazy-load count rise long after generating ended:
        // expired evidence never blesses the cleared reply.
        val afterExpiry =
            BossObserverLogic.EVIDENCE_TTL_AFTER_GENERATING_MS +
                1L
        assertTrue(armed.isExpired(afterExpiry))
        assertFalse(
            BossObserverLogic.manualEvidenceApplies(
                armed, "10:aaa", 5, oldHash, afterExpiry
            )
        )
        // Generating ended, latest reply still baseline:
        // caller clears instead of letting it linger.
        assertTrue(
            BossObserverLogic.isEvidenceBaselineReply(
                armed, "10:aaa", 3, oldHash
            )
        )
        assertFalse(
            BossObserverLogic.isEvidenceBaselineReply(
                armed, "10:aaa", 4, oldHash
            )
        )
        // A different preceding user is after the baseline.
        assertTrue(
            BossObserverLogic.manualEvidenceApplies(
                armed, "12:bbb", 3, oldHash, 60_000L
            )
        )
        // Baseline captured mid-stream: same position,
        // completed text differs.
        val partialHash =
            DoorKnockLogic.replyHash("TUGAS: sebagian")
        val fullHash =
            DoorKnockLogic.replyHash("TUGAS: sebagian lengkap")
        val midStream = BossObserverLogic.armManualEvidence(
            null, "12:bbb", 4, partialHash, nowMs = 0L
        )
        assertTrue(
            BossObserverLogic.manualEvidenceApplies(
                midStream, "12:bbb", 4, fullHash, 60_000L
            )
        )
        // No evidence / unknown baseline never applies.
        assertFalse(
            BossObserverLogic.manualEvidenceApplies(
                null, "12:bbb", 4, fullHash, 60_000L
            )
        )
        val unknown = BossObserverLogic.armManualEvidence(
            null, "", -1, "", nowMs = 0L
        )
        assertFalse(
            BossObserverLogic.manualEvidenceApplies(
                unknown, "", 4, fullHash, 60_000L
            )
        )
    }

    // --- 2. partial TUGAS feed gate ---------------------

    @Test
    fun `partial tugas never feeds while generating`() {
        // Pause mid-stream after TUGAS 1, generating still
        // detected, text stable a full minute: no feed.
        assertFalse(
            BossObserverLogic.shouldFeedSnapshot(
                replyTextBlank = false,
                alreadyFedHash = false,
                stableMs = 60_000L,
                generating = true,
                hasTaskOrVerdict = true
            )
        )
        // Probe false negative (generating=false) during
        // the pause: task text needs 30s stable, casual
        // text only 15s.
        assertFalse(
            BossObserverLogic.shouldFeedSnapshot(
                false, false, 29_000L,
                generating = false,
                hasTaskOrVerdict = true
            )
        )
        assertTrue(
            BossObserverLogic.shouldFeedSnapshot(
                false, false, 30_000L,
                generating = false,
                hasTaskOrVerdict = true
            )
        )
        // Page JS: task/verdict emit needs 12s quiet.
        val js = DoorKnockJs.geminiObserverJs()
        assertTrue(js.contains("hasTaskOrVerdict ? 12000 : 4000"))
    }

    // --- 3. canonical text ------------------------------

    @Test
    fun `canonical text one extraction every path`() {
        // Native mild canonical: trailing spaces, nbsp
        // and CRLF normalise; code indent kept. QC2 M2:
        // blank runs are NOT collapsed native-side (the
        // page walker collapses non-PRE blanks; a 3+
        // run here is PRE code blanks).
        val messy = "TUGAS: buat\u00A0kode  \r\n\r\n\r\n" +
            "    indentasi kode   \n| UNTUK: Muse 1\n\n"
        val canonical = BossCourier.canonicalReplyText(messy)
        assertEquals(
            "TUGAS: buat kode\n\n\n    indentasi kode\n" +
                "| UNTUK: Muse 1",
            canonical
        )
        assertEquals(
            BossCourier.replyFingerprint(canonical, 0),
            BossCourier.replyFingerprint(
                BossCourier.canonicalReplyText(canonical), 0
            )
        )
        // Every JS reply path uses dkCanonicalText; none
        // reads reply text via innerText/textContent.
        val paths = listOf(
            DoorKnockJs.geminiObserverJs(),
            DoorKnockJs.bossReplySnapshotJs(),
            DoorKnockJs.snapshotJs("\"dk-1\"", true, "\"x\""),
            DoorKnockJs.preSendSnapshotJs(true),
            MuseComposerJs.replyJs()
        )
        paths.forEach { js ->
            assertFalse(js.contains("__CANONICAL__"))
            assertFalse(js.contains("__PROBE__"))
            assertFalse(js.contains("__SHARED__"))
            assertTrue(js.contains("dkCanonicalText"))
            assertFalse(js.contains("last.innerText"))
            assertFalse(js.contains("last.textContent"))
            assertFalse(js.contains("preceding.innerText"))
            assertFalse(js.contains("preceding.textContent"))
        }
        assertTrue(
            DoorKnockJs.canonicalTextJs()
                .contains("function dkCanonicalText")
        )
    }

    // --- 4. handoff relevance + truncation --------------

    private val renderTask = CourierTask(
        "Ambil kode HTML lengkap dari Muse 1, " +
            "HANYA me-render 720x1280.",
        "Muse 2"
    )

    private fun result(
        label: String,
        text: String,
        runId: Long,
        ambiguous: Boolean = false,
        delivered: Boolean = true
    ) = CourierResult(
        task = CourierTask("tugas $label", label),
        resultText = text,
        delivered = delivered,
        ambiguousSend = ambiguous,
        runId = runId
    )

    @Test
    fun `handoff only muse1 same run real reply`() {
        val code = "<html>kode run ini</html>"
        // Stash from an older run never chains.
        val stashOnly = BossCourier.chainedHandoff(
            renderTask,
            listOf(result("Muse 1", "<html>lama</html>", 1L)),
            currentRunId = 2L
        )
        assertFalse(stashOnly.chained)
        assertEquals("NO_MUSE1_THIS_RUN", stashOnly.reason)
        assertFalse(stashOnly.text.contains("lama"))
        // Muse 2's own earlier result never attaches.
        val muse2Only = BossCourier.chainedHandoff(
            renderTask,
            listOf(result("Muse 2", "hasil render", 2L)),
            currentRunId = 2L
        )
        assertFalse(muse2Only.chained)
        // Ambiguous-send note never chains as code.
        val ambiguous = BossCourier.chainedHandoff(
            renderTask,
            listOf(
                result(
                    "Muse 1",
                    "mungkin sudah terkirim, cek chat",
                    2L, ambiguous = true
                )
            ),
            currentRunId = 2L
        )
        assertFalse(ambiguous.chained)
        // Revision flow: latest Muse 1 result of this run
        // wins over an earlier Muse 1 and a Muse 2 result.
        val revision = BossCourier.chainedHandoff(
            renderTask,
            listOf(
                result("Muse 1", "<html>versi1</html>", 2L),
                result("Muse 2", "render gagal", 2L),
                result("Muse 1", code, 2L)
            ),
            currentRunId = 2L
        )
        assertTrue(revision.chained)
        assertTrue(revision.text.contains(code))
        assertFalse(revision.text.contains("versi1"))
        assertFalse(revision.text.contains("render gagal"))
        // A Muse 1 revision task itself gets no handoff.
        val muse1Revision = BossCourier.chainedHandoff(
            CourierTask(
                "Perbaiki kode HTML lengkap dari Muse 1",
                "Muse 1"
            ),
            listOf(result("Muse 2", "hasil muse2", 2L)),
            currentRunId = 2L
        )
        assertFalse(muse1Revision.chained)
        assertFalse(muse1Revision.text.contains("hasil muse2"))
    }

    @Test
    fun `handoff truncation explicit and total bounded`() {
        val hugeCode = "<html>" + "x".repeat(90_000) + "</html>"
        val truncated = BossCourier.chainedHandoff(
            renderTask,
            listOf(result("Muse 1", hugeCode, 2L)),
            currentRunId = 2L
        )
        assertTrue(truncated.chained)
        assertTrue(truncated.truncated)
        assertEquals("CHAINED_TRUNCATED", truncated.reason)
        assertTrue(truncated.text.contains("KODE TERPOTONG"))
        assertTrue(truncated.warning.isNotBlank())
        assertTrue(
            truncated.text.length <=
                BossCourier.MAX_CHAINED_TASK_CHARS
        )
        // Warning reaches Gemini in the summary.
        val summary = BossCourier.buildSummary(
            listOf(result("Muse 2", "kode terpotong", 2L)),
            listOf(truncated.warning)
        )
        assertTrue(summary.contains("CATATAN KURIR"))
        assertTrue(summary.contains("terpotong"))
        // Over-long reply with a fenced code block shrinks
        // to the code instead of a silent head+tail cut.
        val fenced = "Storyboard panjang. " +
            "y".repeat(70_000) +
            "\n```html\n<html>inti</html>\n```"
        val extracted = BossCourier.chainedHandoff(
            renderTask,
            listOf(result("Muse 1", fenced, 2L)),
            currentRunId = 2L
        )
        assertTrue(extracted.chained)
        assertFalse(extracted.truncated)
        assertTrue(extracted.text.contains("<html>inti</html>"))
        assertTrue(extracted.warning.isNotBlank())
        assertTrue(
            extracted.text.length <=
                BossCourier.MAX_CHAINED_TASK_CHARS
        )
    }

    @Test
    fun `muse1 ordered before muse2 render`() {
        val muse1 = CourierTask("storyboard+kode", "Muse 1")
        val other = CourierTask("hitung pacing", "Muse 2")
        val ordered = BossCourier.orderTasksForHandoff(
            listOf(renderTask, other, muse1)
        )
        assertEquals(
            listOf(muse1, other, renderTask), ordered
        )
        // No render handoff pair: Gemini order untouched.
        val plain = listOf(other, muse1)
        assertEquals(
            plain, BossCourier.orderTasksForHandoff(plain)
        )
        // Render task queued before Muse 1 in the same run
        // still chains after ordering (results accumulate
        // in run order).
        val chained = BossCourier.chainedHandoff(
            ordered.last(),
            listOf(result("Muse 1", "<html>k</html>", 3L)),
            currentRunId = 3L
        )
        assertTrue(chained.chained)
    }

    // --- 5. foreground heat bound -----------------------

    @Test
    fun `foreground observer backs off and rests idle`() {
        // Active work always ticks fast.
        assertEquals(
            BossObserverLogic.TICK_MS,
            BossObserverLogic.observerTickMs(
                stableMs = 900_000L, active = true
            )
        )
        assertEquals(
            15_000L,
            BossObserverLogic.observerTickMs(0L, false)
        )
        assertEquals(
            30_000L,
            BossObserverLogic.observerTickMs(180_000L, false)
        )
        assertEquals(
            60_000L,
            BossObserverLogic.observerTickMs(360_000L, false)
        )
        // Idle rest only at home, nothing active, resumed.
        assertTrue(
            BossObserverLogic.shouldRestForegroundIdle(
                stableMs =
                    BossObserverLogic.FOREGROUND_IDLE_REST_MS,
                active = false,
                bossOnScreen = false,
                activityResumed = true
            )
        )
        assertFalse(
            BossObserverLogic.shouldRestForegroundIdle(
                stableMs =
                    BossObserverLogic.FOREGROUND_IDLE_REST_MS,
                active = true,
                bossOnScreen = false,
                activityResumed = true
            )
        )
        assertFalse(
            BossObserverLogic.shouldRestForegroundIdle(
                stableMs =
                    BossObserverLogic.FOREGROUND_IDLE_REST_MS,
                active = false,
                bossOnScreen = true,
                activityResumed = true
            )
        )
        assertFalse(
            BossObserverLogic.shouldRestForegroundIdle(
                stableMs =
                    BossObserverLogic.FOREGROUND_IDLE_REST_MS,
                active = false,
                bossOnScreen = false,
                activityResumed = false
            )
        )
        // JS: unknown/suppression bounded, generating
        // retry patient, evidence only from real generating.
        val js = DoorKnockJs.geminiObserverJs()
        assertTrue(js.contains("MAX_UNKNOWN_RETRIES = 12"))
        assertTrue(js.contains("MAX_SUPPRESSION_RETRIES = 12"))
        assertTrue(js.contains("Math.min(60000"))
        assertTrue(js.contains("armEvidence()"))
    }

    // --- 6. honest resume baseline ----------------------

    @Test
    fun `resume baseline never zeroes old evidence`() {
        val baseline = BossObserverLogic.watchBaseline(
            pendingCount = 2, verdictAtMs = 100_000L
        )
        // Same queue/verdict at resume: nothing fresh, so
        // no fake 40% / fresh verdict settle.
        assertEquals(
            0,
            BossObserverLogic.freshPendingSince(baseline, 2)
        )
        assertFalse(
            BossObserverLogic.verdictFreshSince(
                baseline, 100_000L
            )
        )
        // Genuinely new evidence after resume counts.
        assertEquals(
            1,
            BossObserverLogic.freshPendingSince(baseline, 3)
        )
        assertTrue(
            BossObserverLogic.verdictFreshSince(
                baseline, 100_001L
            )
        )
        // Queue shrink is never fresh work.
        assertEquals(
            0,
            BossObserverLogic.freshPendingSince(baseline, 1)
        )
    }

    // --- minor: report line whole -----------------------

    @Test
    fun `observer report line whole in every branch`() {
        assertEquals(
            "Observer Bos: aktif, profil Bos hangat, " +
                "pantau background tidak, Gemini " +
                "tidak menulis",
            BossObserverLogic.observerReportLine(
                active = true, bossWarm = true,
                backgroundWatch = false,
                generating = false
            )
        )
        assertEquals(
            "Observer Bos: tidak aktif, profil Bos " +
                "tidak hangat, pantau background ya, " +
                "Gemini sedang menulis",
            BossObserverLogic.observerReportLine(
                active = false, bossWarm = false,
                backgroundWatch = true,
                generating = true
            )
        )
        assertTrue(
            BossObserverLogic.observerReportLine(
                active = true, bossWarm = false,
                backgroundWatch = true,
                generating = null
            ).endsWith("status tidak terbaca")
        )
    }
}
