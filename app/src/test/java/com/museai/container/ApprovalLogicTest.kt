package com.museai.container

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ApprovalLogicTest {

    @Test
    fun `live Indonesian permission buttons classify`() {
        assertEquals(
            ApprovalAction.ONCE,
            ApprovalLogic.classifyButtonLabel("Izinkan sekali")
        )
        assertEquals(
            ApprovalAction.ALWAYS,
            ApprovalLogic.classifyButtonLabel("Selalu izinkan situs ini")
        )
        assertEquals(
            ApprovalAction.DENY,
            ApprovalLogic.classifyButtonLabel("Tolak")
        )
    }

    @Test
    fun `english and share verify variants classify`() {
        assertEquals(
            ApprovalAction.ONCE,
            ApprovalLogic.classifyButtonLabel("Allow once")
        )
        assertEquals(
            ApprovalAction.ALWAYS,
            ApprovalLogic.classifyButtonLabel("Always allow this site")
        )
        assertEquals(
            ApprovalAction.DENY,
            ApprovalLogic.classifyButtonLabel("Deny")
        )
        assertEquals(
            ApprovalAction.ONCE,
            ApprovalLogic.classifyButtonLabel("Bagikan")
        )
        assertEquals(
            ApprovalAction.DENY,
            ApprovalLogic.classifyButtonLabel("Batal")
        )
        assertEquals(
            ApprovalAction.DENY,
            ApprovalLogic.classifyButtonLabel("Jangan izinkan")
        )
    }

    @Test
    fun `ordinary chat buttons do not classify`() {
        assertNull(ApprovalLogic.classifyButtonLabel("Kirim pesan"))
        assertNull(ApprovalLogic.classifyButtonLabel("Putar Ulang"))
        assertNull(ApprovalLogic.classifyButtonLabel("Unduh Video"))
        assertNull(ApprovalLogic.classifyButtonLabel(""))
    }

    @Test
    fun `approval card needs deny plus allow and permission text`() {
        val live = "Izinkan Ember membagikan informasi kepada " +
            "googlechromelabs.github.io? \"Selalu izinkan\" mencakup " +
            "googlechromelabs.github.io dan seluruh subdomainnya."
        assertTrue(
            ApprovalLogic.isApprovalCard(
                live,
                setOf(
                    ApprovalAction.ONCE,
                    ApprovalAction.ALWAYS,
                    ApprovalAction.DENY
                )
            )
        )
        // Share button on a finished result, no deny pair.
        assertFalse(
            ApprovalLogic.isApprovalCard(
                "Animasi selesai",
                setOf(ApprovalAction.ONCE)
            )
        )
        // Deny + allow but unrelated text and no site.
        assertFalse(
            ApprovalLogic.isApprovalCard(
                "Pilih warna latar untuk adegan berikutnya",
                setOf(ApprovalAction.ONCE, ApprovalAction.DENY)
            )
        )
        // QC1 false positives: share/verify dialogs.
        assertFalse(
            ApprovalLogic.isApprovalCard(
                "Bagikan hasil ini ke teman? Bagikan Batal",
                setOf(ApprovalAction.ONCE, ApprovalAction.DENY)
            )
        )
        assertFalse(
            ApprovalLogic.isApprovalCard(
                "Verifikasi identitas untuk melanjutkan. " +
                    "Verifikasi Batal",
                setOf(ApprovalAction.ONCE, ApprovalAction.DENY)
            )
        )
        assertFalse(
            ApprovalLogic.isApprovalCard(
                "Bagikan hasil? Izin lokasi tidak diperlukan. " +
                    "Bagikan Batal",
                setOf(ApprovalAction.ONCE, ApprovalAction.DENY)
            )
        )
        assertEquals(
            ApprovalAction.DENY,
            ApprovalLogic.classifyButtonLabel("✓ Batalkan")
        )
    }

    @Test
    fun `site extraction skips muse and gemini hosts`() {
        assertEquals(
            "googlechromelabs.github.io",
            ApprovalLogic.extractSite(
                "muse.ai meminta izin membagikan informasi " +
                    "kepada googlechromelabs.github.io"
            )
        )
        assertEquals("", ApprovalLogic.extractSite("tidak ada situs"))
        // Permission sentence wins over an earlier domain;
        // several domains with no sentence are ambiguous.
        assertEquals(
            "target-site.io",
            ApprovalLogic.extractSite(
                "Bantuan di support.example.com. Izinkan Ember " +
                    "membagikan informasi kepada target-site.io?"
            )
        )
        assertEquals(
            "",
            ApprovalLogic.extractSite(
                "support.example.com dan target-site.io disebut"
            )
        )
    }

    @Test
    fun `fingerprint is stable and change sensitive`() {
        val card = "Izinkan Ember membagikan informasi kepada " +
            "googlechromelabs.github.io?"
        val fp = ApprovalLogic.fingerprint(card)
        assertTrue(ApprovalLogic.sameCard(fp, card))
        assertTrue(
            ApprovalLogic.sameCard(
                fp,
                "  izinkan   ember membagikan informasi kepada " +
                    "googlechromelabs.github.io? "
            )
        )
        assertFalse(
            ApprovalLogic.sameCard(
                fp,
                "Izinkan Ember membagikan informasi kepada " +
                    "example.com?"
            )
        )
        assertFalse(ApprovalLogic.sameCard("", card))
    }

    @Test
    fun `work status resolution priority`() {
        assertEquals(
            ProfileWorkStatus.WAITING_APPROVAL,
            ApprovalLogic.resolveWorkStatus(
                hasApprovalCard = true, generating = true,
                courierActiveOnProfile = true,
                finishedRecently = true
            )
        )
        assertEquals(
            ProfileWorkStatus.WORKING,
            ApprovalLogic.resolveWorkStatus(
                hasApprovalCard = false, generating = true,
                courierActiveOnProfile = false,
                finishedRecently = true
            )
        )
        assertEquals(
            ProfileWorkStatus.WORKING,
            ApprovalLogic.resolveWorkStatus(
                hasApprovalCard = false, generating = null,
                courierActiveOnProfile = true,
                finishedRecently = false
            )
        )
        assertEquals(
            ProfileWorkStatus.DONE,
            ApprovalLogic.resolveWorkStatus(
                hasApprovalCard = false, generating = false,
                courierActiveOnProfile = false,
                finishedRecently = true
            )
        )
        assertEquals(
            ProfileWorkStatus.IDLE,
            ApprovalLogic.resolveWorkStatus(
                hasApprovalCard = false, generating = null,
                courierActiveOnProfile = false,
                finishedRecently = false
            )
        )
    }

    @Test
    fun `template forbids external sites and permission requests`() {
        val prompt = BossTemplates.motionGraphicPrompt(
            "botol minum 1 liter", 15, "Cek keranjang kuning"
        )
        assertTrue(prompt.contains("DILARANG membuka situs eksternal"))
        assertTrue(
            prompt.contains("DILARANG meminta izin membagikan informasi")
        )
        assertTrue(prompt.contains("di komputer Muse sendiri"))
        assertTrue(prompt.contains("jangan memuat library dari CDN"))
        // 1.3.4 obligations survive the tightening.
        assertTrue(prompt.contains("file video MP4 rasio 9:16"))
        assertTrue(prompt.contains("PAKET QC"))
        assertTrue(prompt.contains("LOLOS"))
        assertTrue(prompt.contains("REVISI"))
    }

    @Test
    fun `composer probe normalizes markdown and smart quotes`() {
        assertEquals(
            ApprovalLogic.normalizeComposerProbe(
                "Tugas bold dan kode \"kutip\""
            ),
            ApprovalLogic.normalizeComposerProbe(
                "Tugas **bold** dan `kode` \u201Ckutip\u201D"
            )
        )
        assertEquals(
            "",
            ApprovalLogic.extractSite(
                "membagikan informasi kepada muse.ai, " +
                    "lihat example.com"
            )
        )
    }
}
