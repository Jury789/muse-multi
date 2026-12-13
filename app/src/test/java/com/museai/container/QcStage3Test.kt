package com.museai.container

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 1.3.5-bos QC tahap 3 offline checks: renderer epoch /
 * delivered-ambiguous decisions (M3-1/M3-2), wrong-host
 * stability + loading reset (minor 2), fast grace only for
 * clearly-failed (minor 1), extended token sanitisation
 * (minor 7), Muse reply/generating host guard (minor 6), and
 * finder clipping / insert-verification contracts (minor
 * 4/5). No Android, no live sites.
 */
class QcStage3Test {

    @Test
    fun `epoch change invalidates send evidence`() {
        assertFalse(CourierLogic.rendererEpochChanged(3, 3))
        assertTrue(CourierLogic.rendererEpochChanged(3, 4))
        // Recreated page: typed evidence + empty composer must
        // NOT prove SENT after an epoch change (M3-2).
        assertEquals(
            "UNKNOWN_SEND_RESULT",
            CourierLogic.verifiedSendResult(
                epochChanged = true,
                typedConfirmed = true,
                finalComposerBlank = true
            )
        )
        assertEquals(
            "UNKNOWN_SEND_RESULT",
            CourierLogic.verifiedSendResult(true, false, false)
        )
        // Same epoch: the old proof rules stand.
        assertEquals(
            "SENT",
            CourierLogic.verifiedSendResult(false, true, true)
        )
        assertEquals(
            "TYPED_NOT_SENT",
            CourierLogic.verifiedSendResult(false, true, false)
        )
        assertEquals(
            "UNKNOWN_SEND_RESULT",
            CourierLogic.verifiedSendResult(false, false, true)
        )
        assertEquals(
            "UNKNOWN_SEND_RESULT",
            CourierLogic.verifiedSendResult(false, true, null)
        )
    }

    @Test
    fun `renderer death after send is delivered ambiguous`() {
        // First death during the wait (epoch moved once):
        // delivered-ambiguous, never re-queued (M3-1).
        assertTrue(CourierLogic.rendererDiedAfterSend(0, 1, replyBlank = true))
        assertTrue(CourierLogic.rendererDiedAfterSend(5, 7, replyBlank = true))
        // No death during the wait: blank reply is just blank.
        assertFalse(CourierLogic.rendererDiedAfterSend(2, 2, replyBlank = true))
        // A real reply wins even if the renderer died after it.
        assertFalse(CourierLogic.rendererDiedAfterSend(0, 1, replyBlank = false))
    }

    @Test
    fun `fast grace only for clearly failed non ambiguous`() {
        assertTrue(CourierLogic.clearlyFailedForRest(true, ambiguousSend = false))
        // Ambiguous send may still produce a TUGAS reply.
        assertFalse(CourierLogic.clearlyFailedForRest(true, ambiguousSend = true))
        assertFalse(CourierLogic.clearlyFailedForRest(false, ambiguousSend = false))
        assertFalse(CourierLogic.clearlyFailedForRest(false, ambiguousSend = true))
    }

    @Test
    fun `wrong host polls reset on loading or url change`() {
        val login = "accounts.google.com/signin"
        // Same wrong host, not loading: accumulates.
        assertEquals(
            3,
            CourierLogic.nextWrongHostPolls(login, login, true, 2, false)
        )
        // Recovery load / SSO hop in flight: resets.
        assertEquals(
            0,
            CourierLogic.nextWrongHostPolls(login, login, true, 3, true)
        )
        // URL changed (redirect hop): resets.
        assertEquals(
            0,
            CourierLogic.nextWrongHostPolls(
                "example.com/hasil", login, true, 3, false
            )
        )
        // Right host: resets.
        assertEquals(
            0,
            CourierLogic.nextWrongHostPolls(
                "gemini.google.com/app", "gemini.google.com/app",
                true, 3, false
            )
        )
    }

    @Test
    fun `early exit needs stable wrong host grace`() {
        val login = "accounts.google.com/signin"
        // Enough polls but not yet stable for the grace period
        // (recovery load just settled / SSO may still bounce).
        assertFalse(
            CourierLogic.shouldEarlyExitComposerWait(
                login, true,
                CourierLogic.WRONG_HOST_EARLY_EXIT_POLLS,
                stableWrongHostMs = CourierLogic.WRONG_HOST_STABLE_MS - 1
            )
        )
        assertTrue(
            CourierLogic.shouldEarlyExitComposerWait(
                login, true,
                CourierLogic.WRONG_HOST_EARLY_EXIT_POLLS,
                stableWrongHostMs = CourierLogic.WRONG_HOST_STABLE_MS
            )
        )
    }

    @Test
    fun `sanitize redacts extended token shapes`() {
        // key=value in path, short total length.
        assertTrue(TestReport.isTokenLikeSegment("sig=abc12345"))
        assertEquals(
            "cdn.example.com/[disembunyikan]/hasil.mp4",
            TestReport.sanitizeUrl(
                "https://cdn.example.com/sig=abc12345/hasil.mp4"
            )
        )
        // JWT shape.
        assertTrue(
            TestReport.isTokenLikeSegment(
                "eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxIn0.signaturepart"
            )
        )
        // Percent-encoded blob.
        assertTrue(
            TestReport.isTokenLikeSegment("abc%2Fdef%2Fghi123456")
        )
        // Base64 with padding / plus.
        assertTrue(
            TestReport.isTokenLikeSegment("aGVsbG8rd29ybGRoZWxsbw==")
        )
        // Long pure-digit id.
        assertTrue(TestReport.isTokenLikeSegment("1234567890123456"))
        // 20-39 mixed alphanumeric.
        assertTrue(TestReport.isTokenLikeSegment("a1b2c3d4e5f6a7b8c9d0"))
        // Readable slugs / file names stay visible.
        assertFalse(TestReport.isTokenLikeSegment("video-motion-graphic-final"))
        assertFalse(
            TestReport.isTokenLikeSegment(
                "video-motion-graphic-final-versi-terbaru-sekali"
            )
        )
        assertFalse(TestReport.isTokenLikeSegment("hasil.mp4"))
        assertFalse(TestReport.isTokenLikeSegment("app"))
        assertEquals(
            "gemini.google.com/app/abc123",
            TestReport.sanitizeUrl("https://gemini.google.com/app/abc123")
        )
    }

    @Test
    fun `muse reply and generating are host guarded`() {
        val reply = MuseComposerJs.replyJs()
        assertTrue(reply.contains("muse.ai"))
        assertTrue(reply.contains("Assistant message"))
        assertFalse(reply.contains("__HOST_GUARD__"))
        val generating = MuseComposerJs.generatingJs()
        assertTrue(generating.contains("muse.ai"))
        assertTrue(generating.contains("hatch-composer-stop-button"))
        assertFalse(generating.contains("__HOST_GUARD__"))
    }

    @Test
    fun `finders clip-check ancestors and clear failed insert`() {
        listOf(GeminiComposerJs.finderJs(), MuseComposerJs.finderJs())
            .forEach { finder ->
                // Minor 5: ancestor overflow + clip-path inset.
                assertTrue(finder.contains("overflowX"))
                assertTrue(finder.contains("clipPath"))
                assertTrue(finder.contains("inset"))
                // Minor 4: markdown-stripped equality + interior
                // windows, tightened length tolerance.
                assertTrue(finder.contains("stripMarkdownMarkers"))
                assertTrue(finder.contains("0.25"))
                assertTrue(finder.contains("0.005"))
                // Minor 3: clear only our partial insert.
                assertTrue(finder.contains("clearFailedInsert"))
            }
        assertTrue(
            GeminiComposerJs.sendJs("\"halo\"")
                .contains("clearFailedInsert(ed)")
        )
        assertTrue(
            MuseComposerJs.sendJs("\"halo\"")
                .contains("clearFailedInsert(ed)")
        )
    }

    @Test
    fun `qc3 epoch outranks cancel or background abort`() {
        // M-2: died/recreated + cancel/background is ambiguous,
        // never definitively not-sent (duplicate risk).
        assertEquals(
            "UNKNOWN_SEND_RESULT",
            CourierLogic.verificationAbortResult(
                epochChanged = true, cancelledOrBackground = true
            )
        )
        assertEquals(
            "UNKNOWN_SEND_RESULT",
            CourierLogic.verificationAbortResult(true, false)
        )
        // Epoch unchanged: cancel/background stays definitive.
        assertEquals(
            "TYPED_NOT_SENT",
            CourierLogic.verificationAbortResult(false, true)
        )
        assertTrue(
            CourierLogic.verificationAbortResult(false, false) == null
        )
    }

    @Test
    fun `qc3 send button band and prompt literal preserved`() {
        // M-1: overlap OR bottom-alignment, far button rejected
        // (behaviour proven in fake-DOM node check).
        listOf(GeminiComposerJs.finderJs(), MuseComposerJs.finderJs())
            .forEach { finder ->
                assertTrue(finder.contains("vOverlap"))
                assertTrue(finder.contains("bottomDiff>120"))
                // Minor 5: calc clip-path + clear fallback.
                assertTrue(finder.contains("calc"))
                assertTrue(finder.contains("el.textContent=''"))
            }
        // Minor 1: prompt literally containing the placeholder
        // must survive substitution untouched.
        val prompt = "\"__SEND_SELECTORS__ __PROMPT_JSON__\""
        val send = GeminiComposerJs.sendJs(prompt)
        assertTrue(send.contains("__SEND_SELECTORS__ __PROMPT_JSON__"))
    }
}
