package com.museai.container

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 1.3.5-bos offline checks: report sanitisation/format,
 * composer failure wording, and the Gemini selector set.
 * No Android, no WebView, no live Gemini.
 */
class TestReportTest {

    @Test
    fun `sanitizeUrl keeps host and path only`() {
        assertEquals(
            "gemini.google.com/app/abc",
            TestReport.sanitizeUrl(
                "https://gemini.google.com/app/abc?token=SECRET#frag"
            )
        )
        assertEquals(
            "example.com/file.mp4",
            TestReport.sanitizeUrl(
                "https://user:pass@example.com:8443/file.mp4?sig=SECRET"
            )
        )
        assertEquals("-", TestReport.sanitizeUrl(null))
        assertEquals("-", TestReport.sanitizeUrl(""))
        assertEquals("-", TestReport.sanitizeUrl("javascript:alert(1)"))
        assertEquals("-", TestReport.sanitizeUrl("gemini.google.com/app"))
        assertFalse(
            TestReport.sanitizeUrl(
                "https://gemini.google.com/app?auth=SECRET"
            ).contains("SECRET")
        )
    }

    @Test
    fun `report contains required fields and no query secrets`() {
        val report = TestReport.format(
            versionName = "1.3.5-bos",
            timeText = "2026-12-13 16:00:00 WIB",
            sessions = listOf(
                "Bos — Gemini: Sesi Aktif, hangat, cookie tersimpan",
                "Muse 1: Sesi Aktif, hangat, cookie tersimpan",
                "Muse 2: Sesi Aktif, tidak hangat, cookie tersimpan"
            ),
            queueCount = 2,
            completedCount = 1,
            stashedSummaryCount = 0,
            panelStage = "Kurir gagal",
            panelMessage = "Kotak chat Gemini tidak terdeteksi.",
            panelDurationSeconds = 16,
            panelRunning = false,
            lastError = "Kotak chat Gemini tidak terdeteksi.",
            resultLinks = listOf(
                "https://cdn.example.com/hasil.mp4?token=SECRET"
            ),
            diagnostic = ComposerDiagnostic(
                profileLabel = "Bos — Gemini",
                hostPath = "gemini.google.com/app",
                readyState = "complete",
                visibility = "visible",
                composerFound = false,
                attempts = 9,
                jsAnswered = true,
                attached = true,
                webViewWidth = 1080,
                webViewHeight = 2400,
                viewportWidth = 412,
                viewportHeight = 915
            )
        )
        assertTrue(report.contains("Versi: 1.3.5-bos"))
        assertTrue(report.contains("Bos — Gemini: Sesi Aktif"))
        assertTrue(report.contains("Muse 1: Sesi Aktif"))
        assertTrue(report.contains("Muse 2: Sesi Aktif"))
        assertTrue(report.contains("Antrean tugas Bos: 2"))
        assertTrue(report.contains("Tahap: Kurir gagal"))
        assertTrue(report.contains("Durasi: 16 detik"))
        assertTrue(report.contains("Error terakhir:"))
        assertTrue(report.contains("cdn.example.com/hasil.mp4"))
        assertTrue(report.contains("Composer terdeteksi: tidak"))
        assertTrue(report.contains("Percobaan terakhir: 9 kali"))
        assertTrue(report.contains("gemini.google.com/app"))
        assertFalse(report.contains("SECRET"))
        assertFalse(report.contains("token="))
    }

    @Test
    fun `report handles empty panel and diagnostic`() {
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
            diagnostic = null
        )
        assertTrue(report.contains("belum ada panel"))
        assertTrue(report.contains("belum ada percobaan composer"))
        assertTrue(report.contains("Error terakhir: -"))
    }

    @Test
    fun `failure message names login redirect and unsent state`() {
        val message = TestReport.composerFailureMessage(
            "Bos — Gemini", isBoss = true,
            diagnostic = ComposerDiagnostic(
                profileLabel = "Bos — Gemini",
                hostPath = "accounts.google.com/signin",
                readyState = "complete",
                composerFound = false,
                attempts = 9,
                jsAnswered = true
            )
        )
        assertTrue(message.contains("login Google"))
        assertTrue(message.contains("belum terkirim"))
    }

    @Test
    fun `failure message names wrong host and unsent state`() {
        val message = TestReport.composerFailureMessage(
            "Bos — Gemini", isBoss = true,
            diagnostic = ComposerDiagnostic(
                profileLabel = "Bos — Gemini",
                hostPath = "example.com/page",
                readyState = "complete",
                composerFound = false,
                attempts = 9,
                jsAnswered = true
            )
        )
        assertTrue(message.contains("example.com/page"))
        assertTrue(message.contains("bukan halaman"))
        assertTrue(message.contains("belum terkirim"))
    }

    @Test
    fun `failure message covers loading not-detected and js silent`() {
        val loading = TestReport.composerFailureMessage(
            "Bos — Gemini", isBoss = true,
            diagnostic = ComposerDiagnostic(
                profileLabel = "Bos — Gemini",
                hostPath = "gemini.google.com/app",
                readyState = "loading",
                composerFound = false,
                attempts = 9,
                jsAnswered = true
            )
        )
        assertTrue(loading.contains("masih memuat"))
        assertTrue(loading.contains("belum terkirim"))

        val notFound = TestReport.composerFailureMessage(
            "Bos — Gemini", isBoss = true,
            diagnostic = ComposerDiagnostic(
                profileLabel = "Bos — Gemini",
                hostPath = "gemini.google.com/app",
                readyState = "complete",
                composerFound = false,
                attempts = 9,
                jsAnswered = true
            )
        )
        assertTrue(notFound.contains("tidak terdeteksi"))
        assertTrue(notFound.contains("Salin Laporan Tes"))
        assertTrue(notFound.contains("belum terkirim"))

        val silent = TestReport.composerFailureMessage(
            "Bos — Gemini", isBoss = true,
            diagnostic = ComposerDiagnostic(
                profileLabel = "Bos — Gemini",
                hostPath = "gemini.google.com/app",
                composerFound = null,
                attempts = 3,
                jsAnswered = false
            )
        )
        assertTrue(silent.contains("tidak menjawab"))
        assertTrue(silent.contains("belum terkirim"))
    }

    @Test
    fun `gemini selectors cover rich-textarea id and en labels`() {
        val selectors = GeminiComposerJs.SELECTORS.joinToString(" ")
        assertTrue(selectors.contains("rich-textarea"))
        assertTrue(selectors.contains("ql-editor"))
        assertTrue(selectors.contains("contenteditable"))
        assertTrue(selectors.contains("role=\"textbox\""))
        assertTrue(selectors.contains("textarea"))
        assertTrue(selectors.contains("Enter a prompt for Gemini"))
        assertTrue(selectors.contains("Masukkan perintah untuk Gemini"))
        assertTrue(selectors.contains("perintah"))
        // No search-box selector may sneak in.
        assertFalse(selectors.contains("search", ignoreCase = true))
        assertFalse(selectors.contains("type=\"search\""))
    }

    @Test
    fun `finder js rejects hidden and search elements`() {
        val js = GeminiComposerJs.finderJs()
        GeminiComposerJs.SELECTORS.forEach { selector ->
            assertTrue("finder missing $selector", js.contains(selector))
        }
        assertTrue(js.contains("getBoundingClientRect"))
        assertTrue(js.contains("visibility"))
        assertTrue(js.contains("aria-hidden"))
        assertTrue(js.contains("telusuri"))
        assertTrue(js.contains("findGeminiComposer"))
        assertTrue(js.contains("findGeminiSendButton"))
        assertFalse(js.contains("__SELECTORS__"))
        assertFalse(js.contains("__SEND_SELECTORS__"))
    }

    @Test
    fun `ready text send click share one finder and host guard`() {
        val ready = GeminiComposerJs.readyJs()
        val text = GeminiComposerJs.textJs()
        val send = GeminiComposerJs.sendJs("\"halo\"")
        val click = GeminiComposerJs.clickSendJs()
        listOf(ready, text, send, click).forEach { js ->
            assertTrue(js.contains("findGeminiComposer()"))
            assertTrue(js.contains("gemini.google.com"))
            assertFalse(js.contains("__FINDER__"))
            assertFalse(js.contains("__HOST_GUARD__"))
        }
        assertTrue(send.contains("\"halo\""))
        assertFalse(send.contains("__PROMPT_JSON__"))
        assertTrue(send.contains("INSERT_FAILED"))
        assertTrue(send.contains("COMPOSER_NOT_EMPTY"))
    }

    @Test
    fun `diagnostics js reports only safe fields`() {
        val js = GeminiComposerJs.diagnosticsJs()
        assertTrue(js.contains("location.hostname"))
        assertTrue(js.contains("location.pathname"))
        assertTrue(js.contains("readyState"))
        assertTrue(js.contains("composerFound"))
        // Pathname only: never the full href or query string.
        assertFalse(js.contains("location.href"))
        assertFalse(js.contains("location.search"))
    }
}
