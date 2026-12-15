package com.museai.container

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 1.4.1-bos: always-on Boss observer (manual commands),
 * anti-premature template watch settle, DITAHAN verdict,
 * fair-division Motion Graphic template + courier handoff.
 */
class BossObserver141Test {

    // --- manual vs template detection -------------------

    @Test
    fun `identical manual resend queues with send evidence`() {
        val seen = DoorKnockLogic.SeenBossReply(
            maxReplyCount = 3,
            sendSequence = 5L,
            identityHash = "42:abc"
        )
        // Same prompt hash + same TUGAS text, new node,
        // no app send (manual typing): without evidence it
        // is a re-emit, with generating evidence it is a
        // genuinely new identical reply.
        assertEquals(
            DoorKnockLogic.BossReplyClass.REEMIT_OLD,
            DoorKnockLogic.classifyBossReply(
                seen, replyCount = 4, sendSequence = 5L,
                identityHash = "42:abc",
                sendEvidence = false
            )
        )
        assertEquals(
            DoorKnockLogic.BossReplyClass.NEW_IDENTICAL,
            DoorKnockLogic.classifyBossReply(
                seen, replyCount = 4, sendSequence = 5L,
                identityHash = "42:abc",
                sendEvidence = true
            )
        )
        // Template path unchanged: app send sequence rise
        // alone still proves the identical reply is new.
        assertEquals(
            DoorKnockLogic.BossReplyClass.NEW_IDENTICAL,
            DoorKnockLogic.classifyBossReply(
                seen, replyCount = 4, sendSequence = 6L,
                identityHash = "42:abc"
            )
        )
        // A different manual prompt is new regardless.
        assertEquals(
            DoorKnockLogic.BossReplyClass.NEW_IDENTICAL,
            DoorKnockLogic.classifyBossReply(
                seen, replyCount = 4, sendSequence = 5L,
                identityHash = "99:xyz"
            )
        )
    }

    @Test
    fun `cleared reply fingerprint blocks requeue but new identical queues`() {
        val text = "TUGAS: Pasang HyperFrames | UNTUK: Muse 2"
        val cleared = BossCourier.replyFingerprint(text, 3) +
            "@42:abc"
        // Same reply re-emitted at app start (same count):
        // dismissed, never re-queues.
        assertFalse(
            BossCourier.shouldQueueReply(
                cleared, listOf(cleared)
            )
        )
        // Genuinely new identical reply sits at a higher
        // node count: different fingerprint, queues.
        val fresh = BossCourier.replyFingerprint(text, 4) +
            "@42:abc"
        assertTrue(
            BossCourier.shouldQueueReply(
                fresh, listOf(cleared)
            )
        )
    }

    @Test
    fun `snapshot feed waits for stable text`() {
        // QC1-2: generating detected never feeds a task
        // reply, however stable, short of the 5-minute
        // stuck-probe proof.
        assertFalse(
            BossObserverLogic.shouldFeedSnapshot(
                replyTextBlank = false,
                alreadyFedHash = false,
                stableMs = 60_000L,
                generating = true,
                hasTaskOrVerdict = true
            )
        )
        assertTrue(
            BossObserverLogic.shouldFeedSnapshot(
                replyTextBlank = false,
                alreadyFedHash = false,
                stableMs = BossObserverLogic
                    .FEED_STABLE_MS_GENERATING_STRONG,
                generating = true,
                hasTaskOrVerdict = true
            )
        )
        // Finished task reply: longer stable window than
        // casual text (probe false-negative mitigation).
        assertFalse(
            BossObserverLogic.shouldFeedSnapshot(
                replyTextBlank = false,
                alreadyFedHash = false,
                stableMs = 15_000L,
                generating = false,
                hasTaskOrVerdict = true
            )
        )
        assertTrue(
            BossObserverLogic.shouldFeedSnapshot(
                replyTextBlank = false,
                alreadyFedHash = false,
                stableMs = 30_000L,
                generating = false,
                hasTaskOrVerdict = true
            )
        )
        assertTrue(
            BossObserverLogic.shouldFeedSnapshot(
                replyTextBlank = false,
                alreadyFedHash = false,
                stableMs = 15_000L,
                generating = false,
                hasTaskOrVerdict = false
            )
        )
        // Unknown probe: task text waits longest.
        assertFalse(
            BossObserverLogic.shouldFeedSnapshot(
                replyTextBlank = false,
                alreadyFedHash = false,
                stableMs = 60_000L,
                generating = null,
                hasTaskOrVerdict = true
            )
        )
        assertTrue(
            BossObserverLogic.shouldFeedSnapshot(
                replyTextBlank = false,
                alreadyFedHash = false,
                stableMs = 120_000L,
                generating = null,
                hasTaskOrVerdict = true
            )
        )
        // Already fed hash / blank never re-feeds.
        assertFalse(
            BossObserverLogic.shouldFeedSnapshot(
                replyTextBlank = false,
                alreadyFedHash = true,
                stableMs = 900_000L,
                generating = false,
                hasTaskOrVerdict = true
            )
        )
        // Background watch is bounded, then rests.
        assertTrue(
            BossObserverLogic.backgroundWatchMayContinue(
                60_000L
            )
        )
        assertFalse(
            BossObserverLogic.backgroundWatchMayContinue(
                BossObserverLogic.BACKGROUND_WATCH_CAP_MS
            )
        )
    }

    @Test
    fun `gemini observer js has no dead ends and pokes`() {
        val js = DoorKnockJs.geminiObserverJs()
        // QC1-5: truly-generating retry has no attempt cap
        // (long Gemini hang), unknown/suppression retries
        // are bounded and unknown never arms evidence.
        assertFalse(js.contains("busyRetries >= 40"))
        assertTrue(js.contains("MAX_UNKNOWN_RETRIES"))
        assertTrue(js.contains("MAX_SUPPRESSION_RETRIES"))
        assertTrue(js.contains("scheduleBusyRetry(gen === true)"))
        assertFalse(js.contains("sawGenerating"))
        // QC1-1: bound evidence baseline in the emit.
        assertTrue(js.contains("__geminiBossEvidence"))
        assertTrue(js.contains("evidenceApplies(info)"))
        // Attribute-only generating changes re-arm emit.
        assertTrue(js.contains("attributes: true"))
        // Native poke.
        assertTrue(js.contains("__geminiBossPoke"))
        assertTrue(
            DoorKnockJs.bossObserverPokeJs()
                .contains("__geminiBossPoke")
        )
        val snapshot = DoorKnockJs.bossReplySnapshotJs()
        assertTrue(snapshot.contains("hostOk"))
        assertTrue(snapshot.contains("gemini.google.com"))
        assertTrue(snapshot.contains("suppressed"))
    }

    // --- template watch anti-premature ------------------

    @Test
    fun `watch never settles no-queue at 12 seconds`() {
        // Live 1.4.0 regression shape.
        assertFalse(
            CourierLogic.bossWatchNoQueueSettled(
                elapsedMs = 12_000L,
                replyChangedFromBaseline = true,
                stableReplyPolls = 3,
                notGeneratingPolls = 2,
                verdictFresh = false,
                newPending = 0
            )
        )
        // Proven changed + stable + not generating past
        // the minimum age: honest settle.
        assertTrue(
            CourierLogic.bossWatchNoQueueSettled(
                elapsedMs = 65_000L,
                replyChangedFromBaseline = true,
                stableReplyPolls = 3,
                notGeneratingPolls = 2,
                verdictFresh = false,
                newPending = 0
            )
        )
        // Queue evidence settles via bossWatchSettled,
        // never via the no-queue path.
        assertFalse(
            CourierLogic.bossWatchNoQueueSettled(
                elapsedMs = 65_000L,
                replyChangedFromBaseline = true,
                stableReplyPolls = 3,
                notGeneratingPolls = 2,
                verdictFresh = false,
                newPending = 2
            )
        )
        assertTrue(
            CourierLogic.bossWatchSettled(
                replyChanged = false,
                verdictFresh = false,
                newPending = 2,
                stableReplyPolls = 0,
                notGeneratingPolls = 0
            )
        )
        // No change at all needs the longer bound.
        assertFalse(
            CourierLogic.bossWatchNoQueueSettled(
                elapsedMs = 90_000L,
                replyChangedFromBaseline = false,
                stableReplyPolls = 0,
                notGeneratingPolls = 2,
                verdictFresh = false,
                newPending = 0
            )
        )
        assertTrue(
            CourierLogic.bossWatchNoQueueSettled(
                elapsedMs = 125_000L,
                replyChangedFromBaseline = false,
                stableReplyPolls = 0,
                notGeneratingPolls = 2,
                verdictFresh = false,
                newPending = 0
            )
        )
    }

    // --- DITAHAN verdict --------------------------------

    @Test
    fun `ditahan verdict parses with reason`() {
        assertEquals(
            "DITAHAN",
            CourierLogic.parseQcVerdict(
                "STATUS: DITAHAN\nMuse 2 diam, tunggu dulu."
            )
        )
        assertEquals(
            "DITAHAN",
            CourierLogic.parseQcVerdict(
                "**DITAHAN** — render belum selesai"
            )
        )
        // Mid-sentence mention never fakes a verdict.
        assertNull(
            CourierLogic.parseQcVerdict(
                "TUGAS: jangan ditahan, langsung render " +
                    "| UNTUK: Muse 2"
            )
        )
        assertEquals(
            "Muse 2 diam, tunggu dulu.",
            CourierLogic.parseVerdictReason(
                "STATUS: DITAHAN\nMuse 2 diam, tunggu dulu.",
                "DITAHAN"
            )
        )
        assertEquals(
            "render belum selesai",
            CourierLogic.parseVerdictReason(
                "DITAHAN — render belum selesai " +
                    "https://example.com/x?token=abc",
                "DITAHAN"
            )
        )
        val panel = BossObserverLogic.ditahanPanelMessage(
            "Muse 2 diam", totalPending = 1
        )
        assertTrue(panel.contains("Gemini QC: DITAHAN"))
        assertTrue(panel.contains("Muse 2 diam"))
        assertTrue(panel.contains("Antrean tersisa 1"))
        val report = TestReport.format(
            versionName = "1.4.1-bos",
            timeText = "2026-12-16 00:40:00 WIB",
            sessions = emptyList(),
            queueCount = 1,
            completedCount = 0,
            stashedSummaryCount = 0,
            panelStage = "Balasan Gemini selesai",
            panelMessage = panel,
            panelDurationSeconds = 60,
            panelRunning = false,
            lastError = null,
            resultLinks = emptyList(),
            diagnostic = null,
            verdictLine = BossObserverLogic
                .verdictReportLine("DITAHAN", "Muse 2 diam", 1),
            observerLine = BossObserverLogic
                .observerReportLine(
                    active = true, bossWarm = true,
                    backgroundWatch = false,
                    generating = false
                )
        )
        assertTrue(report.contains("Verdict Gemini terakhir: DITAHAN"))
        assertTrue(report.contains("antrean tersisa 1"))
        assertTrue(report.contains("Observer Bos: aktif"))
    }

    // --- fair-division template + handoff ---------------

    @Test
    fun `template fair division muse1 codes muse2 renders`() {
        val prompt = BossTemplates.motionGraphicPrompt(
            "kipas mini", 15, "Cek keranjang kuning"
        )
        assertTrue(prompt.contains("PEMBAGIAN ADIL"))
        assertTrue(prompt.contains("Muse 1 membuat storyboard"))
        assertTrue(
            prompt.contains("ngoding animasi HTML lengkap")
        )
        assertTrue(prompt.contains("KODE HTML LENGKAP"))
        assertTrue(prompt.contains("Muse 2 HANYA me-render"))
        assertTrue(prompt.contains("720x1280 24fps"))
        assertTrue(prompt.contains("HyperFrames sudah terpasang"))
        assertTrue(prompt.contains("ffmpeg"))
        assertTrue(
            prompt.contains("link unduhan video di baris pertama")
        )
        assertTrue(prompt.contains("PAKET QC"))
        assertTrue(prompt.contains("wajib tulis kata LOLOS"))
        assertTrue(prompt.contains("jawab REVISI"))
        // Install rule: only when installing is the task.
        assertTrue(
            prompt.contains(
                "hanya boleh memasang HyperFrames bila " +
                    "isi tugasnya memang memasang HyperFrames"
            )
        )
        assertTrue(
            prompt.contains("tugas render TIDAK memasang apa pun")
        )
        assertTrue(
            prompt.contains("DILARANG membuka situs eksternal")
        )
    }

    @Test
    fun `courier chains muse1 code into muse2 render task`() {
        val code = "<html>createCharacter()</html>"
        val prior = listOf(
            CourierResult(
                task = CourierTask("storyboard+kode", "Muse 1"),
                resultText = "Storyboard...\n$code",
                delivered = true
            )
        )
        val renderTask = CourierTask(
            "Ambil kode HTML lengkap dari balasan Muse 1, " +
                "HANYA me-render 720x1280.",
            "Muse 2"
        )
        val chained = BossCourier.chainedTaskText(
            renderTask, prior
        )
        assertTrue(chained.contains(code))
        assertTrue(chained.contains("jangan ngoding ulang"))
        // Ordinary tasks are never bloated with handoffs.
        val plain = CourierTask("Hitung pacing", "Muse 2")
        assertEquals(
            "Hitung pacing",
            BossCourier.chainedTaskText(plain, prior)
        )
        // No prior result: explicit courier note appended,
        // Muse 2 reports honestly instead of coding its own.
        val noPrior = BossCourier.chainedHandoff(
            renderTask, emptyList()
        )
        assertFalse(noPrior.chained)
        assertEquals("NO_MUSE1_THIS_RUN", noPrior.reason)
        assertTrue(noPrior.text.contains("CATATAN KURIR"))
        assertTrue(noPrior.warning.isNotBlank())
    }
}
