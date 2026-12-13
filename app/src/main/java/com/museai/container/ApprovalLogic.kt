package com.museai.container

/**
 * 1.3.6-bos — pure logic for Muse approval/permission cards
 * (live 2026-12-14: "Izinkan Ember membagikan informasi kepada
 * googlechromelabs.github.io?" with Izinkan sekali / Selalu
 * izinkan situs ini / Tolak blocked the courier revision send).
 * No Android dependencies; unit-tested. The DOM detection that
 * feeds this lives in ApprovalJs and is UNVERIFIED-LIVE until
 * Ambri tests it on his phone.
 */
enum class ApprovalAction {
    ONCE, ALWAYS, DENY
}

data class ApprovalCardData(
    val title: String,
    val body: String,
    val site: String,
    /** Original button label per action, as shown on the card. */
    val buttonLabels: Map<ApprovalAction, String>,
    val fingerprint: String
)

enum class ProfileWorkStatus(val label: String) {
    IDLE("Diam / siap"),
    WORKING("Sedang bekerja…"),
    WAITING_APPROVAL("Menunggu izin"),
    DONE("Selesai")
}

object ApprovalLogic {

    fun normalizeLabel(raw: String): String = raw
        .trim()
        .trimStart { !it.isLetterOrDigit() }
        .lowercase()
        .replace(Regex("\\s+"), " ")
        .trim()
        .trim('.', '!', ':', ';')

    /**
     * Classify one button label (Indonesian / English). ALWAYS is
     * checked before ONCE because "selalu izinkan" also contains
     * "izinkan"; DENY variants containing "izinkan" ("jangan
     * izinkan") are checked before the generic approve words.
     * Generic approve/share/verify buttons map to ONCE (the
     * one-time decision); the panel still shows the original
     * label, so Ambri sees exactly what the card offered.
     */
    fun classifyButtonLabel(raw: String): ApprovalAction? {
        val label = normalizeLabel(raw)
        if (label.isEmpty() || label.length > 60) return null
        if (label.contains("selalu izinkan") ||
            label.contains("always allow") ||
            label.contains("selalu setujui") ||
            label.contains("always approve") ||
            label.contains("izinkan selalu")
        ) {
            return ApprovalAction.ALWAYS
        }
        if (label == "tolak" || label == "deny" || label == "reject" ||
            label.startsWith("tolak ") || label.startsWith("deny ") ||
            label.startsWith("reject ") ||
            label.contains("jangan izinkan") ||
            label.contains("tidak izinkan") ||
            label.contains("do not allow") ||
            label.contains("don't allow") ||
            label == "batal" || label == "cancel" ||
            label == "batalkan" || label.startsWith("batalkan ")
        ) {
            return ApprovalAction.DENY
        }
        if (label.contains("izinkan sekali") ||
            label.contains("allow once") ||
            label.contains("izinkan kali ini") ||
            label.contains("allow this time") ||
            label == "izinkan" || label == "allow" ||
            label.startsWith("izinkan akses") ||
            label.startsWith("allow access") ||
            label == "setujui" || label == "approve" ||
            label.startsWith("approve access") ||
            label == "bagikan" || label == "share" ||
            label == "verifikasi" || label == "verify" ||
            label == "ya, izinkan" || label == "yes, allow"
        ) {
            return ApprovalAction.ONCE
        }
        return null
    }

    private val DOMAIN_REGEX = Regex(
        "(?i)\\b(?:[a-z0-9-]+\\.)+(?:com|net|org|io|ai|dev|app|co|id|me|site|online|xyz|github\\.io)\\b"
    )

    /**
     * The site the card asks about, anchored on the permission
     * sentence ("membagikan informasi kepada X" / "share
     * information with X"). A lone domain is used as-is;
     * several domains with no anchor are ambiguous and return
     * "" so the ALWAYS dialog never names the wrong site.
     */
    fun extractSite(text: String): String {
        val lower = text.lowercase()
        fun external(domain: String): Boolean =
            domain != "muse.ai" && !domain.endsWith(".muse.ai") &&
                domain != "gemini.google.com" &&
                !domain.endsWith(".gemini.google.com")
        val anchored = Regex(
            "(?:membagikan informasi kepada|" +
                "share information with|sharing information with|" +
                "membagikan kepada|share with)\\s+" +
                "((?:[a-z0-9-]+\\.)+(?:com|net|org|io|ai|dev|app|co|id|me|site|online|xyz))"
        ).find(lower)?.groupValues?.getOrNull(1)
        if (anchored != null) {
            return if (external(anchored)) anchored else ""
        }
        val domains = DOMAIN_REGEX.findAll(lower)
            .map { it.value }
            .filter { external(it) }
            .distinct()
            .toList()
        return if (domains.size == 1) domains.first() else ""
    }

    /**
     * A real approval card offers a deny path plus a one-time or
     * always allow path, AND its text is permission context:
     * explicit izin/allow wording, or sharing information with
     * a named site. A plain "Bagikan hasil? [Bagikan][Batal]"
     * or "Verifikasi identitas [Verifikasi][Batal]" dialog is
     * NOT an approval card (QC tahap 1 false positive).
     */
    fun isApprovalCard(text: String, actions: Set<ApprovalAction>): Boolean {
        if (ApprovalAction.DENY !in actions) return false
        if (ApprovalAction.ONCE !in actions &&
            ApprovalAction.ALWAYS !in actions
        ) {
            return false
        }
        val lower = text.lowercase()
        // QC2 Major 5: a free keyword anywhere in an ancestor
        // ("izin lokasi tidak diperlukan") is not permission
        // context. Require a phrase that binds the buttons to
        // a permission decision, or an explicit ALWAYS offer
        // with izin/allow wording.
        val permissionContext =
            lower.contains("membagikan informasi kepada") ||
                lower.contains("share information with") ||
                lower.contains("sharing information with") ||
                lower.contains("meminta izin") ||
                lower.contains("permission to") ||
                lower.contains("izin untuk mengakses") ||
                lower.contains("allow access to") ||
                lower.contains("izinkan") &&
                    lower.contains("membagikan") ||
                (ApprovalAction.ALWAYS in actions &&
                    (lower.contains("izin") ||
                        lower.contains("allow")))
        if (!permissionContext) return false
        return true
    }

    fun normalizeComposerProbe(text: String): String {
        val normalized = text
            .replace("\u200B", "").replace("\uFEFF", "")
            .replace('\u2018', '\'').replace('\u2019', '\'')
            .replace('\u201C', '"').replace('\u201D', '"')
            .replace("\u2014", "--").replace("\u2013", "-")
            .replace(Regex("\\s+"), " ").trim()
        return normalized
            .replace(Regex("[*_`#>\u2022\u00B7]"), "")
            .replace(Regex("\\s+"), " ").trim()
    }

    fun normalizeCardText(text: String): String = text
        .lowercase()
        .replace(Regex("\\s+"), " ")
        .trim()

    /**
     * djb2 over the normalised card text. ApprovalJs computes the
     * identical value in the page (UTF-16 code units both sides),
     * so a click can refuse when the card changed since it was
     * shown on the home panel.
     */
    fun fingerprint(cardText: String): String {
        val normalized = normalizeCardText(cardText)
        var hash = 5381L
        for (ch in normalized) {
            hash = ((hash shl 5) + hash + ch.code) and 0xFFFFFFFFL
        }
        return hash.toString(16)
    }

    fun sameCard(expectedFingerprint: String, currentCardText: String): Boolean =
        expectedFingerprint.isNotEmpty() &&
            expectedFingerprint == fingerprint(currentCardText)

    /** Canonical Indonesian label when the card label is unknown. */
    fun canonicalLabel(action: ApprovalAction): String = when (action) {
        ApprovalAction.ONCE -> "Izinkan sekali"
        ApprovalAction.ALWAYS -> "Selalu izinkan situs ini"
        ApprovalAction.DENY -> "Tolak"
    }

    /**
     * Home work-status resolution. Approval outranks generating
     * (a worker blocked on permission is not progressing);
     * courier-driven or generating means working; a recent
     * finish stays visible briefly; everything else is idle.
     * Unknown generating (null) never invents "working" on its
     * own — the courier stage is the evidence then.
     */
    fun resolveWorkStatus(
        hasApprovalCard: Boolean,
        generating: Boolean?,
        courierActiveOnProfile: Boolean,
        finishedRecently: Boolean
    ): ProfileWorkStatus = when {
        hasApprovalCard -> ProfileWorkStatus.WAITING_APPROVAL
        courierActiveOnProfile || generating == true ->
            ProfileWorkStatus.WORKING
        finishedRecently -> ProfileWorkStatus.DONE
        else -> ProfileWorkStatus.IDLE
    }
}
