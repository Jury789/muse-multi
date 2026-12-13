package com.museai.container

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 1.3.5-bos QC tahap 2 offline checks: typed-evidence mapping
 * (M1), wrong-host early exit, home-rest grace, renderer
 * recreate bound, token-path sanitisation, worker login
 * wording, sessionExpired report line, and the shared Muse /
 * hardened Gemini finder contracts. No Android, no live sites.
 */
class QcStage2Test {

    @Test
    fun `typed evidence only from verified typed results`() {
        assertTrue(CourierLogic.typedEvidenceFromJsResult("TYPED_CLICK_SCHEDULED"))
        assertTrue(CourierLogic.typedEvidenceFromJsResult("TYPED_NO_BUTTON"))
        // Timeout/empty/unknown never prove the text landed.
        assertFalse(CourierLogic.typedEvidenceFromJsResult("TIMEOUT"))
        assertFalse(CourierLogic.typedEvidenceFromJsResult(""))
        assertFalse(CourierLogic.typedEvidenceFromJsResult("CLICKED"))
        assertFalse(CourierLogic.typedEvidenceFromJsResult("INSERT_FAILED"))
    }

    @Test
    fun `definitive send failures are exact`() {
        assertTrue(CourierLogic.isDefinitiveSendFailure("NO_INPUT"))
        assertTrue(CourierLogic.isDefinitiveSendFailure("NO_WEBVIEW"))
        assertTrue(CourierLogic.isDefinitiveSendFailure("COMPOSER_NOT_EMPTY"))
        assertTrue(CourierLogic.isDefinitiveSendFailure("INSERT_FAILED"))
        assertFalse(CourierLogic.isDefinitiveSendFailure("TYPED_NO_BUTTON"))
        assertFalse(CourierLogic.isDefinitiveSendFailure("TIMEOUT"))
    }

    @Test
    fun `wrong host detection per profile`() {
        assertTrue(CourierLogic.isWrongHostForComposer("accounts.google.com/signin", true))
        assertTrue(CourierLogic.isWrongHostForComposer("accounts.google.com/signin", false))
        assertFalse(CourierLogic.isWrongHostForComposer("gemini.google.com/app", true))
        assertFalse(CourierLogic.isWrongHostForComposer("x.gemini.google.com/app", true))
        assertTrue(CourierLogic.isWrongHostForComposer("muse.ai/chat", true))
        assertFalse(CourierLogic.isWrongHostForComposer("muse.ai/chat", false))
        assertTrue(CourierLogic.isWrongHostForComposer("gemini.google.com/app", false))
        // Unknown/blank host is never wrong (still loading).
        assertFalse(CourierLogic.isWrongHostForComposer("", true))
        assertFalse(CourierLogic.isWrongHostForComposer("-", false))
    }

    @Test
    fun `early exit needs consistent wrong host polls`() {
        assertFalse(
            CourierLogic.shouldEarlyExitComposerWait("accounts.google.com/x", true, 1)
        )
        assertFalse(
            CourierLogic.shouldEarlyExitComposerWait(
                "accounts.google.com/x", true,
                CourierLogic.WRONG_HOST_EARLY_EXIT_POLLS - 1
            )
        )
        assertTrue(
            CourierLogic.shouldEarlyExitComposerWait(
                "accounts.google.com/x", true,
                CourierLogic.WRONG_HOST_EARLY_EXIT_POLLS
            )
        )
        assertFalse(
            CourierLogic.shouldEarlyExitComposerWait(
                "gemini.google.com/app", true, 99
            )
        )
    }

    @Test
    fun `home rest grace short only for clearly failed`() {
        assertEquals(0L, CourierLogic.homeRestMinGraceMs(clearlyFailed = true))
        assertEquals(45_000L, CourierLogic.homeRestMinGraceMs(clearlyFailed = false))
        // Failed + clearly not generating: rest at first check.
        assertTrue(CourierLogic.shouldRestHomeWebViews(true, 15_000L, false))
        // Completed keeps grace even if not generating yet.
        assertFalse(CourierLogic.shouldRestHomeWebViews(false, 15_000L, false))
        assertTrue(CourierLogic.shouldRestHomeWebViews(false, 45_000L, false))
        // Generating or unknown never rests a completed run.
        assertFalse(CourierLogic.shouldRestHomeWebViews(false, 600_000L, true))
        assertFalse(CourierLogic.shouldRestHomeWebViews(false, 600_000L, null))
        // Failed + unknown is capped, not 10 minutes of heat.
        assertFalse(CourierLogic.shouldRestHomeWebViews(true, 60_000L, null))
        assertTrue(
            CourierLogic.shouldRestHomeWebViews(
                true, CourierLogic.FAILED_REST_CAP_MS, null
            )
        )
    }

    @Test
    fun `renderer recreation is bounded`() {
        assertTrue(CourierLogic.shouldRecreateRenderer(0))
        assertTrue(CourierLogic.shouldRecreateRenderer(1))
        assertFalse(CourierLogic.shouldRecreateRenderer(2))
        assertFalse(CourierLogic.shouldRecreateRenderer(10))
    }

    @Test
    fun `sanitizeUrl redacts token path segments only`() {
        val token = "a1b2c3d4e5f6a7b8c9d0e1f2a3b4c5d6"
        val sanitized = TestReport.sanitizeUrl(
            "https://cdn.example.com/files/$token/hasil.mp4?sig=SECRET"
        )
        assertEquals(
            "cdn.example.com/files/[disembunyikan]/hasil.mp4", sanitized
        )
        assertFalse(sanitized.contains(token))
        // Useful short path and file names stay readable.
        assertEquals(
            "gemini.google.com/app/abc123",
            TestReport.sanitizeUrl("https://gemini.google.com/app/abc123")
        )
        assertEquals(
            "example.com/video-motion-graphic-final.mp4",
            TestReport.sanitizeUrl(
                "https://example.com/video-motion-graphic-final.mp4"
            )
        )
        assertTrue(TestReport.isTokenLikeSegment(token))
        assertFalse(TestReport.isTokenLikeSegment("hasil.mp4"))
        assertFalse(TestReport.isTokenLikeSegment("app"))
    }

    @Test
    fun `worker login wording names worker not gemini`() {
        val message = TestReport.composerFailureMessage(
            "Muse 1", isBoss = false,
            diagnostic = ComposerDiagnostic(
                profileLabel = "Muse 1",
                hostPath = "accounts.google.com/signin",
                readyState = "complete",
                composerFound = false,
                attempts = 4,
                jsAnswered = true
            )
        )
        assertTrue(message.contains("Muse 1 teralihkan"))
        assertFalse(message.contains("Gemini teralihkan"))
        assertTrue(message.contains("belum terkirim"))
    }

    @Test
    fun `worker wrong host and renderer gone wording`() {
        val wrongHost = TestReport.composerFailureMessage(
            "Muse 2", isBoss = false,
            diagnostic = ComposerDiagnostic(
                profileLabel = "Muse 2",
                hostPath = "example.com/page",
                readyState = "complete",
                composerFound = false,
                attempts = 4,
                jsAnswered = true
            )
        )
        assertTrue(wrongHost.contains("Muse 2 sedang membuka"))
        assertTrue(wrongHost.contains("bukan halaman chat Muse"))

        val renderer = TestReport.composerFailureMessage(
            "Bos — Gemini", isBoss = true, diagnostic = null,
            rendererGone = true
        )
        assertTrue(renderer.contains("renderer"))
        assertTrue(renderer.contains("belum terkirim"))
    }

    @Test
    fun `session line shows expired only when active`() {
        val expired = TestReport.sessionLine(
            "Muse 1", "Sesi Aktif", warm = true,
            hasCookie = true, sessionExpired = true
        )
        assertTrue(expired.contains("Muse 1: Sesi Aktif, hangat"))
        assertTrue(expired.contains("sessionExpired"))
        val normal = TestReport.sessionLine(
            "Muse 1", "Sesi Aktif", warm = false,
            hasCookie = false, sessionExpired = false
        )
        assertFalse(normal.contains("sessionExpired"))
        assertTrue(normal.contains("tidak hangat"))
    }

    @Test
    fun `report shows diagnostic age when given`() {
        val report = TestReport.format(
            versionName = "1.3.5-bos",
            timeText = "2026-12-13 16:00:00 WIB",
            sessions = emptyList(),
            queueCount = 0,
            completedCount = 0,
            stashedSummaryCount = 0,
            panelStage = null,
            panelMessage = null,
            panelDurationSeconds = null,
            panelRunning = false,
            lastError = null,
            resultLinks = emptyList(),
            diagnostic = ComposerDiagnostic(profileLabel = "Bos — Gemini"),
            diagnosticAgeSeconds = 42
        )
        assertTrue(report.contains("dicatat 42 detik lalu"))
    }

    @Test
    fun `muse finder shared and rejects hidden search readonly`() {
        val finder = MuseComposerJs.finderJs()
        MuseComposerJs.SELECTORS.forEach { selector ->
            assertTrue("finder missing $selector", finder.contains(selector))
        }
        assertTrue(finder.contains("findMuseComposer"))
        assertTrue(finder.contains("aria-readonly"))
        assertTrue(finder.contains("readOnly"))
        assertTrue(finder.contains("telusuri"))
        assertTrue(finder.contains("getBoundingClientRect"))
        assertFalse(finder.contains("__SELECTORS__"))
        listOf(
            MuseComposerJs.readyJs(), MuseComposerJs.textJs(),
            MuseComposerJs.sendJs("\"halo\""), MuseComposerJs.clickSendJs()
        ).forEach { js ->
            assertTrue(js.contains("findMuseComposer()"))
            assertTrue(js.contains("muse.ai"))
            assertFalse(js.contains("__FINDER__"))
            assertFalse(js.contains("__HOST_GUARD__"))
        }
        val send = MuseComposerJs.sendJs("\"halo\"")
        assertTrue(send.contains("insertVerified"))
        assertTrue(send.contains("INSERT_FAILED"))
        assertFalse(send.contains("__PROMPT_JSON__"))
        val diagnostics = MuseComposerJs.diagnosticsJs()
        assertFalse(diagnostics.contains("location.href"))
        assertFalse(diagnostics.contains("location.search"))
    }

    @Test
    fun `gemini finder rejects readonly and verifies full insert`() {
        val finder = GeminiComposerJs.finderJs()
        assertTrue(finder.contains("aria-readonly"))
        assertTrue(finder.contains("isEditable"))
        assertTrue(finder.contains("isVisibleChain"))
        assertTrue(finder.contains("insertVerified"))
        val send = GeminiComposerJs.sendJs("\"halo\"")
        assertTrue(send.contains("insertVerified(ed,"))
        assertTrue(send.contains("INSERT_FAILED"))
    }
}
