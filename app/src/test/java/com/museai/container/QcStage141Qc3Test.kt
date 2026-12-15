package com.museai.container

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * QC tahap 3 fixes for 1.4.1-bos:
 * B1 boundCut used before declaration in chainedHandoff
 * (warning must still name the right truncation),
 * M-1 hasEmbeddedCode false-positive: a long fenced
 * naskah/storyboard in the template render task silently
 * blocked chaining Muse 1's code from this run, and a
 * small fence hid a large unfenced HTML document,
 * M-2 resume fast-settle fired on a leftover queue / old
 * verdict that already existed when the watch was parked,
 * not on evidence from the interruption.
 */
class QcStage141Qc3Test {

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

    /** Fenced storyboard prose, well over 1200 chars. */
    private val storyboard = (0 until 20)
        .joinToString("\n") { i ->
            "Detik ${i * 3}-${i * 3 + 3}: karakter " +
                "melompat sambil berkata \"halo $i\", " +
                "latar pasar pagi, teks pop muncul, " +
                "kamera mendekat perlahan."
        }

    /** Template render task carrying that storyboard. */
    private val templateRenderTask = CourierTask(
        "Render saja kode HTML lengkap dari Muse 1 " +
            "menjadi MP4 720x1280. Naskah final dan " +
            "storyboard ringkas berikut hanya untuk " +
            "cek sinkron:\n```\n" + storyboard + "\n```",
        "Muse 2"
    )

    private val muse1Html = "<!DOCTYPE html><html><body>" +
        "KODE-MUSE1-RUN-INI" + "x".repeat(2_000) +
        "</body></html>"

    // --- B1: bound before warning -----------------------

    @Test
    fun `chained truncation warning names code cut`() {
        // Over-long Muse 1 code: payload truncation wins
        // the warning, marker rides in the task text.
        val bigHtml = "<!DOCTYPE html><html><body>" +
            "x".repeat(80_000) + "</body></html>"
        val handoff = BossCourier.chainedHandoff(
            CourierTask(
                "Render saja kode HTML lengkap dari " +
                    "Muse 1 menjadi MP4.",
                "Muse 2"
            ),
            listOf(result("Muse 1", bigHtml)),
            currentRunId = 7L
        )
        assertTrue(handoff.chained)
        assertTrue(handoff.truncated)
        assertEquals("CHAINED_TRUNCATED", handoff.reason)
        assertTrue(
            handoff.warning.contains("Kode Muse 1 terpotong")
        )
        assertTrue(handoff.text.contains("KODE TERPOTONG"))
        assertTrue(
            handoff.text.length <=
                BossCourier.MAX_CHAINED_TASK_CHARS
        )
    }

    @Test
    fun `chained extracted warning when code block fits`() {
        // Reply over budget only because of prose around
        // the code block: extracted, not truncated, and
        // the warning says exactly that.
        val reply = "storyboard " + "d".repeat(10_000) +
            "\n```html\n<html>" + "e".repeat(60_000) +
            "</html>\n```"
        val handoff = BossCourier.chainedHandoff(
            CourierTask(
                "Render saja kode HTML lengkap dari " +
                    "Muse 1 menjadi MP4.",
                "Muse 2"
            ),
            listOf(result("Muse 1", reply)),
            currentRunId = 7L
        )
        assertTrue(handoff.chained)
        assertFalse(handoff.truncated)
        assertEquals("CHAINED", handoff.reason)
        assertTrue(
            handoff.warning.contains("hanya blok kodenya")
        )
        assertTrue(
            handoff.text.length <=
                BossCourier.MAX_CHAINED_TASK_CHARS
        )
    }

    // --- M-1: embedded-code false positive --------------

    @Test
    fun `storyboard fence does not block chaining`() {
        assertTrue(
            storyboard.length >=
                BossCourier.EMBEDDED_CODE_MIN_CHARS
        )
        // Prose fence is not embedded code.
        assertFalse(
            BossCourier.hasEmbeddedCode(
                templateRenderTask.taskText
            )
        )
        // Muse 1 source from THIS run: chain still runs.
        val handoff = BossCourier.chainedHandoff(
            templateRenderTask,
            listOf(result("Muse 1", muse1Html)),
            currentRunId = 7L
        )
        assertTrue(handoff.chained)
        assertEquals("CHAINED", handoff.reason)
        assertTrue(handoff.text.contains("KODE-MUSE1-RUN-INI"))
        assertTrue(handoff.text.contains(storyboard))
    }

    @Test
    fun `storyboard fence alone is not embedded code`() {
        // No Muse 1 source this run: storyboard prose
        // must not cancel NO_MUSE1_THIS_RUN.
        val handoff = BossCourier.chainedHandoff(
            templateRenderTask,
            emptyList(),
            currentRunId = 7L
        )
        assertFalse(handoff.chained)
        assertEquals("NO_MUSE1_THIS_RUN", handoff.reason)
        assertTrue(handoff.warning.isNotBlank())
        // A source from another run does not chain either.
        val stale = BossCourier.chainedHandoff(
            templateRenderTask,
            listOf(result("Muse 1", muse1Html, runId = 6L)),
            currentRunId = 7L
        )
        assertEquals("NO_MUSE1_THIS_RUN", stale.reason)
    }

    @Test
    fun `embedded html still cancels no muse1`() {
        // Legitimate REVISI shape, no source this run.
        val revision = CourierTask(
            "Revisi render: render saja kode HTML " +
                "lengkap dari Muse 1 berikut ini " +
                "menjadi MP4.\n```html\n" + muse1Html +
                "\n```",
            "Muse 2"
        )
        assertTrue(BossCourier.hasEmbeddedCode(revision.taskText))
        val handoff = BossCourier.chainedHandoff(
            revision, emptyList(), currentRunId = 7L
        )
        assertEquals("EMBEDDED_CODE", handoff.reason)
        assertFalse(handoff.chained)
        assertEquals("", handoff.warning)
        // Fenced JS code (no HTML) also counts as code.
        val js = (0 until 30).joinToString("\n") { i ->
            "const v$i = document.getElementById('c$i');\n" +
                "function f$i() { return v$i; }"
        }
        assertTrue(
            BossCourier.hasEmbeddedCode(
                "kode:\n```js\n" + js + "\n```"
            )
        )
    }

    @Test
    fun `small fence does not hide unfenced html`() {
        // Example fence < 1200 in front of a large
        // unfenced HTML document: still embedded code.
        val task = CourierTask(
            "Render saja kode HTML lengkap dari Muse 1 " +
                "menjadi MP4. Contoh kecil:\n```js\n" +
                "y".repeat(200) + "\n```\nKode lengkapnya:\n" +
                muse1Html,
            "Muse 2"
        )
        assertTrue(BossCourier.hasEmbeddedCode(task.taskText))
        val handoff = BossCourier.chainedHandoff(
            task, emptyList(), currentRunId = 7L
        )
        assertEquals("EMBEDDED_CODE", handoff.reason)
        assertTrue(handoff.text.contains("KODE-MUSE1-RUN-INI"))
    }

    // --- M-2: resume fast-settle vs park baseline -------

    private fun baseline(
        pending: Int,
        verdictAtMs: Long
    ) = BossObserverLogic.watchBaseline(pending, verdictAtMs)

    @Test
    fun `leftover queue at park does not fast settle`() {
        // Queue 2 already existed when parked, still 2 at
        // resume: not interruption evidence, keep watching.
        assertNull(
            BossObserverLogic.resumePreExistingSettleMessage(
                resumeEvidence = true,
                qcPhase = false,
                pendingCount = 2,
                verdict = null,
                baseline = baseline(2, 0L),
                verdictAtMs = 0L
            )
        )
        // Queue grew during the interruption: settle.
        val grew = BossObserverLogic
            .resumePreExistingSettleMessage(
                resumeEvidence = true,
                qcPhase = false,
                pendingCount = 3,
                verdict = null,
                baseline = baseline(2, 0L),
                verdictAtMs = 0L
            )
        assertTrue(grew!!.contains("3"))
        assertTrue(grew.contains("bertambah"))
        // Queue shrank (cleared/run meanwhile): no settle.
        assertNull(
            BossObserverLogic.resumePreExistingSettleMessage(
                resumeEvidence = true,
                qcPhase = false,
                pendingCount = 1,
                verdict = null,
                baseline = baseline(2, 0L),
                verdictAtMs = 0L
            )
        )
    }

    @Test
    fun `old verdict at park does not fast settle`() {
        // Same verdict stamp as at park time: old verdict.
        assertNull(
            BossObserverLogic.resumePreExistingSettleMessage(
                resumeEvidence = true,
                qcPhase = true,
                pendingCount = 0,
                verdict = "LOLOS",
                baseline = baseline(0, 100_000L),
                verdictAtMs = 100_000L
            )
        )
        // Verdict stamped during the interruption: settle.
        val fresh = BossObserverLogic
            .resumePreExistingSettleMessage(
                resumeEvidence = true,
                qcPhase = true,
                pendingCount = 0,
                verdict = "LOLOS",
                baseline = baseline(0, 100_000L),
                verdictAtMs = 200_000L
            )
        assertTrue(fresh!!.contains("LOLOS"))
        // Changed verdict alone never settles a non-QC
        // resume, and a fresh watch never fast-settles.
        assertNull(
            BossObserverLogic.resumePreExistingSettleMessage(
                resumeEvidence = true,
                qcPhase = false,
                pendingCount = 0,
                verdict = "LOLOS",
                baseline = baseline(0, 100_000L),
                verdictAtMs = 200_000L
            )
        )
        assertNull(
            BossObserverLogic.resumePreExistingSettleMessage(
                resumeEvidence = false,
                qcPhase = true,
                pendingCount = 5,
                verdict = "LOLOS",
                baseline = baseline(0, 0L),
                verdictAtMs = 200_000L
            )
        )
    }
}
