package com.museai.container

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * QC tahap 2 fixes for 1.4.1-bos (builder tahap 3):
 * M1 page-side evidence resurrection after consume/clear,
 * M2 canonical table/link/PRE/hidden-class damage,
 * M3 embedded-code revision handoff + hard 65k bound,
 * M4 idle rest killing suppressed/unknown manual watch,
 * plus minors: quiet on poke/reinstall, poke retry cap,
 * TTL bridge from last-generating, empty-baseline edge,
 * resume fast settle, render paraphrase, light poke heat.
 * JS behaviour is pinned by substring here and exercised
 * with a node fake DOM by the builder (see report).
 */
class QcStage141Qc2Test {

    private fun evidence(
        identity: String = "id-old",
        count: Int = 3,
        hash: String = "10:abc",
        lastGeneratingAtMs: Long = 1_000L
    ) = BossObserverLogic.ManualEvidence(
        baselineIdentity = identity,
        baselineCount = count,
        baselineTextHash = hash,
        armedAtMs = lastGeneratingAtMs,
        lastGeneratingAtMs = lastGeneratingAtMs
    )

    // --- M1: consumed baseline never resurrects ---------

    @Test
    fun `consumed baseline refused on re-adoption`() {
        val ev = evidence()
        val consumed = setOf(
            BossObserverLogic.evidenceBaselineKey(ev)
        )
        assertTrue(
            BossObserverLogic.isConsumedBaseline(ev, consumed)
        )
        // Same baseline rebuilt from snapshot fields (the
        // re-adoption path) has the same key.
        assertEquals(
            BossObserverLogic.evidenceBaselineKey(ev),
            BossObserverLogic.evidenceBaselineKey(
                "id-old", 3, "10:abc"
            )
        )
        // A genuinely new baseline is not consumed.
        assertFalse(
            BossObserverLogic.isConsumedBaseline(
                evidence(identity = "id-new", count = 4),
                consumed
            )
        )
        assertFalse(
            BossObserverLogic.isConsumedBaseline(null, consumed)
        )
    }

    @Test
    fun `clear evidence js clears page copy`() {
        val js = DoorKnockJs.clearBossEvidenceJs()
        assertTrue(js.contains("__geminiBossClearEvidence"))
        assertTrue(
            js.contains("window.__geminiBossEvidence=null")
        )
        // Observer installs the clear hook native calls.
        assertTrue(
            DoorKnockJs.geminiObserverJs()
                .contains("__geminiBossClearEvidence")
        )
    }

    // --- M2: canonical ----------------------------------

    @Test
    fun `canonical js table link pre hidden`() {
        val js = DoorKnockJs.canonicalTextJs()
        // Table cell separator.
        assertTrue(js.contains("tag==='TD'||tag==='TH'"))
        assertTrue(js.contains("push(' | ')"))
        // Anchor href preserved when text differs.
        assertTrue(js.contains("tag==='A'"))
        assertTrue(js.contains("getAttribute('href')"))
        assertTrue(js.contains("atext.trim()!==href"))
        // PRE blank sentinel, restored after collapse.
        assertTrue(js.contains("inPre"))
        assertTrue(js.contains("\\uE000"))
        // Hidden utility classes, exact tokens.
        assertTrue(js.contains("cls[ci]==='hidden'"))
        assertTrue(js.contains("cls[ci]==='sr-only'"))
        assertTrue(js.contains("cls[ci]==='invisible'"))
    }

    @Test
    fun `native canonical keeps pre blank runs`() {
        val code = "line1\n\n\n\nline2"
        assertEquals(
            code, BossCourier.canonicalReplyText(code)
        )
        // Idempotent, so page/native hashes agree.
        assertEquals(
            code,
            BossCourier.canonicalReplyText(
                BossCourier.canonicalReplyText(code)
            )
        )
    }

    // --- M3: embedded code + hard bound -----------------

    private val renderTask = CourierTask(
        "Render saja kode HTML lengkap dari Muse 1 " +
            "menjadi MP4 720x1280.",
        "Muse 2"
    )

    private fun result(
        label: String,
        text: String,
        runId: Long = 7L
    ) = CourierResult(
        task = CourierTask("tugas $label", label),
        resultText = text,
        delivered = true,
        runId = runId
    )

    @Test
    fun `revision with embedded html not rejected`() {
        val html = "<!DOCTYPE html><html><body>" +
            "x".repeat(3_000) + "</body></html>"
        val revision = CourierTask(
            "Revisi render: render saja kode HTML " +
                "lengkap dari Muse 1 berikut ini " +
                "menjadi MP4.\n```html\n" + html + "\n```",
            "Muse 2"
        )
        assertTrue(BossCourier.hasEmbeddedCode(revision.taskText))
        // No Muse 1 result this run: still legitimate.
        val handoff = BossCourier.chainedHandoff(
            revision, emptyList(), currentRunId = 7L
        )
        assertEquals("EMBEDDED_CODE", handoff.reason)
        assertFalse(handoff.chained)
        assertEquals("", handoff.warning)
        assertTrue(handoff.text.contains(html))
        assertTrue(
            handoff.text.length <=
                BossCourier.MAX_CHAINED_TASK_CHARS
        )
        // A short example snippet is NOT embedded code.
        assertFalse(
            BossCourier.hasEmbeddedCode(
                "contoh:\n```js\n" + "y".repeat(200) + "\n```"
            )
        )
    }

    @Test
    fun `every handoff edge bounded 65k`() {
        val max = BossCourier.MAX_CHAINED_TASK_CHARS
        // Plain 70k task.
        val plain = BossCourier.chainedHandoff(
            CourierTask("a".repeat(70_000), "Muse 1"),
            emptyList(), currentRunId = 7L
        )
        assertTrue(plain.text.length <= max)
        assertTrue(plain.truncated)
        assertTrue(plain.text.contains("TERPOTONG"))
        assertTrue(plain.warning.isNotBlank())
        // Render task 70k, no Muse 1 (warning note edge).
        val noMuse1 = BossCourier.chainedHandoff(
            CourierTask(
                "Render saja kode dari Muse 1 " +
                    "b".repeat(70_000),
                "Muse 2"
            ),
            emptyList(), currentRunId = 7L
        )
        assertEquals("NO_MUSE1_THIS_RUN", noMuse1.reason)
        assertTrue(noMuse1.text.length <= max)
        // Embedded code over the bound.
        val embedded = BossCourier.chainedHandoff(
            CourierTask(
                "Render saja kode HTML lengkap dari " +
                    "Muse 1:\n```html\n<html>" +
                    "c".repeat(80_000) + "</html>\n```",
                "Muse 2"
            ),
            emptyList(), currentRunId = 7L
        )
        assertEquals(
            "EMBEDDED_CODE_TRUNCATED", embedded.reason
        )
        assertTrue(embedded.text.length <= max)
        assertTrue(embedded.text.contains("TERPOTONG"))
        // Chained payload + extract note edge: reply just
        // over budget with a code block that fills it.
        val reply = "storyboard " + "d".repeat(5_000) +
            "\n```html\n<html>" + "e".repeat(64_000) +
            "</html>\n```"
        val chained = BossCourier.chainedHandoff(
            renderTask,
            listOf(result("Muse 1", reply)),
            currentRunId = 7L
        )
        assertTrue(chained.chained)
        assertTrue(chained.text.length <= max)
    }

    @Test
    fun `render paraphrase muse2 only`() {
        val paraphrases = listOf(
            "Renderkan kode HTML dari Muse 1 jadi MP4",
            "Jadikan MP4 kode dari Muse 1 ya",
            "Ekspor MP4 dari kode Muse 1",
            "Merender html Muse 1 menjadi video",
            "Render animasi dari hasil Muse 1, kode " +
                "html-nya pakai persis"
        )
        paraphrases.forEach { text ->
            assertTrue(
                text,
                BossCourier.isRenderHandoffTask(
                    CourierTask(text, "Muse 2")
                )
            )
            // Same wording to Muse 1 never chains.
            assertFalse(
                text,
                BossCourier.isRenderHandoffTask(
                    CourierTask(text, "Muse 1")
                )
            )
        }
        // Ordinary Muse 2 task, no Muse 1 code ref.
        assertFalse(
            BossCourier.isRenderHandoffTask(
                CourierTask(
                    "Render video promosi dari naskah ini",
                    "Muse 2"
                )
            )
        )
    }

    // --- M4: suppressed/unknown is activity -------------

    @Test
    fun `suppressed unknown snapshot never idle`() {
        assertTrue(
            BossObserverLogic.snapshotCountsAsActivity(
                snapshotReadable = false,
                suppressed = false,
                generating = false
            )
        )
        assertTrue(
            BossObserverLogic.snapshotCountsAsActivity(
                snapshotReadable = true,
                suppressed = true,
                generating = false
            )
        )
        assertTrue(
            BossObserverLogic.snapshotCountsAsActivity(
                snapshotReadable = true,
                suppressed = false,
                generating = null
            )
        )
        assertTrue(
            BossObserverLogic.snapshotCountsAsActivity(
                snapshotReadable = true,
                suppressed = false,
                generating = true
            )
        )
        // Only clean not-generating lets idle run.
        assertFalse(
            BossObserverLogic.snapshotCountsAsActivity(
                snapshotReadable = true,
                suppressed = false,
                generating = false
            )
        )
    }

    // --- minors -----------------------------------------

    @Test
    fun `poke quiet cap and light heat`() {
        val observer = DoorKnockJs.geminiObserverJs()
        // Mutation time persisted across reinstall.
        assertTrue(
            observer.contains("__geminiBossLastMutationAt")
        )
        // Poke does not reset retry caps.
        val poke = observer.substringAfter(
            "window.__geminiBossPoke = function()"
        )
        assertFalse(poke.contains("unknownRetries = 0"))
        assertFalse(poke.contains("suppressionRetries = 0"))
        assertTrue(
            poke.contains("MAX_UNKNOWN_RETRIES")
        )
        // Light poke: tiny, no observer body, explicit
        // reinstall signal for the caller.
        val light = DoorKnockJs.bossObserverPokeJs()
        assertTrue(light.length < 500)
        assertTrue(light.contains("NEED_INSTALL"))
        assertTrue(light.contains("POKED"))
        assertFalse(light.contains("dkCanonicalText"))
    }

    @Test
    fun `ttl bridge from last generating not now`() {
        val ttl =
            BossObserverLogic.EVIDENCE_TTL_AFTER_GENERATING_MS
        // Page evidence has 5m left of a 20m TTL: last
        // generating was 15m ago, not now.
        val bridged = BossObserverLogic
            .bridgedLastGeneratingAtMs(
                nowMs = 1_000_000L,
                evidenceExpiresInMs = 5 * 60_000L
            )
        assertEquals(1_000_000L + 5 * 60_000L - ttl, bridged)
        assertNull(
            BossObserverLogic.bridgedLastGeneratingAtMs(
                nowMs = 1_000_000L, evidenceExpiresInMs = 0L
            )
        )
        // Snapshot reports the generating age for bridging.
        assertTrue(
            DoorKnockJs.bossReplySnapshotJs()
                .contains("evidenceGeneratingAgeMs")
        )
        assertTrue(
            DoorKnockJs.geminiObserverJs()
                .contains("lastGeneratingAt")
        )
    }

    @Test
    fun `empty baseline first reply applies`() {
        val empty = evidence(identity = "", count = 0, hash = "")
        assertTrue(
            BossObserverLogic.manualEvidenceApplies(
                empty,
                identityHash = "id-first",
                replyCount = 1,
                replyTextHash = "42:beef",
                nowMs = 2_000L
            )
        )
        // Blank reply never applies.
        assertFalse(
            BossObserverLogic.manualEvidenceApplies(
                empty,
                identityHash = "",
                replyCount = 0,
                replyTextHash = "",
                nowMs = 2_000L
            )
        )
        // Page side mirrors the edge.
        assertTrue(
            DoorKnockJs.geminiObserverJs()
                .contains("ev.count <= 0")
        )
    }

    @Test
    fun `resume settle names pre-existing evidence`() {
        // QC3 M-2: baseline is the park-time state; the
        // cases below changed from it during the
        // interruption (parked with empty queue/no verdict).
        val parkedEmpty = BossObserverLogic.watchBaseline(
            pendingCount = 0, verdictAtMs = 0L
        )
        // Fresh watch never fast-settles.
        assertNull(
            BossObserverLogic
                .resumePreExistingSettleMessage(
                    resumeEvidence = false,
                    qcPhase = false,
                    pendingCount = 2,
                    verdict = null,
                    baseline = parkedEmpty,
                    verdictAtMs = 0L
                )
        )
        // Resumed, queue landed meanwhile: honest wording.
        val queue = BossObserverLogic
            .resumePreExistingSettleMessage(
                resumeEvidence = true,
                qcPhase = false,
                pendingCount = 2,
                verdict = null,
                baseline = parkedEmpty,
                verdictAtMs = 0L
            )
        assertTrue(queue!!.contains("sudah ada"))
        assertTrue(queue.contains("2"))
        // Resumed QC, verdict landed meanwhile.
        val verdict = BossObserverLogic
            .resumePreExistingSettleMessage(
                resumeEvidence = true,
                qcPhase = true,
                pendingCount = 0,
                verdict = "LOLOS",
                baseline = parkedEmpty,
                verdictAtMs = 5_000L
            )
        assertTrue(verdict!!.contains("LOLOS"))
        assertTrue(verdict.contains("terputus"))
        // Resumed but nothing landed: keep watching.
        assertNull(
            BossObserverLogic
                .resumePreExistingSettleMessage(
                    resumeEvidence = true,
                    qcPhase = true,
                    pendingCount = 0,
                    verdict = null,
                    baseline = parkedEmpty,
                    verdictAtMs = 0L
                )
        )
        // Verdict does not settle a non-QC resume alone.
        assertNull(
            BossObserverLogic
                .resumePreExistingSettleMessage(
                    resumeEvidence = true,
                    qcPhase = false,
                    pendingCount = 0,
                    verdict = "LOLOS",
                    baseline = parkedEmpty,
                    verdictAtMs = 5_000L
                )
        )
    }
}
