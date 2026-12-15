package com.museai.container.ui

import androidx.compose.runtime.Immutable
import androidx.compose.ui.graphics.Color
import com.museai.container.ApprovalAction

enum class AccountStatus(val label: String) {
    ACTIVE("Sesi Aktif"),
    NEW("Baru")
}

enum class AccountFilter(val label: String) {
    ALL("Semua"),
    ACTIVE("Aktif"),
    NEW("Baru")
}

enum class HomeTab(val label: String) {
    ACCOUNTS("Akun"),
    MONITOR("Monitor"),
    SESSIONS("Sesi")
}

enum class AccentPreset(
    val id: String,
    val label: String,
    val color: Color
) {
    TEAL("mint", "Teal", Color(0xFF2A7566)),
    YELLOW("amber", "Yellow", Color(0xFFF6B531)),
    PINK("coral", "Pink", Color(0xFFF4768B)),
    LAVENDER("lavender", "Violet", Color(0xFF4F49C4)),
    ORANGE("emerald", "Orange", Color(0xFFF59A5B)),
    CYAN("cyan", "Sky", Color(0xFF0284C7));

    companion object {
        fun fromId(id: String): AccentPreset =
            entries.firstOrNull { it.id == id } ?: TEAL
    }
}

@Immutable
data class MuseUsageQuota(
    val planName: String = "",
    val weeklyUsedPercent: Int? = null,
    val weeklyResetText: String = "",
    val additionalUsedPercent: Int? = null,
    val additionalLeftText: String = "",
    val additionalPermanent: Boolean = false,
    val syncedAtEpochMs: Long = 0L,
    val syncedAtText: String = ""
)

@Immutable
data class MuseAccount(
    val id: String,
    val label: String,
    val status: AccountStatus = AccountStatus.NEW,
    val accentId: String = AccentPreset.TEAL.id,
    val lastOpenedText: String = "Belum dibuka",
    val targetUrl: String = MUSE_BASE_URL,
    val openCount: Int = 0,
    val totalSessionSeconds: Long = 0L,
    val lastOpenedEpochMs: Long = 0L,
    val usageQuota: MuseUsageQuota? = null,
    val detectedName: String? = null,
    val vmState: String? = null,
    val vmName: String? = null,
    val sessionExpired: Boolean = false,
    val unreadCount: Int = 0,
    val pendingApprovalsCount: Int = 0,
    val scheduledTasks: List<String> = emptyList(),
    /**
     * Tahap 1 — Boss (Gemini). True only for the single Boss slot
     * (id = BOSS_PROFILE_ID, targetUrl = GEMINI_BASE_URL).
     * A Boss account is a normal MuseAccount for storage/UI purposes,
     * but its WebView loads gemini.google.com and uses the Gemini
     * observer / sendPrompt instead of the Muse ones. Workers keep
     * isBoss = false and are unchanged.
     */
    val isBoss: Boolean = false
) {
    val accentColor: Color
        get() = AccentPreset.fromId(accentId).color

    val initials: String
        get() = label
            .trim()
            .split(" ")
            .filter { it.isNotBlank() && it.first().isLetter() }
            .take(2)
            .joinToString("") { it.first().uppercase() }
            .ifEmpty { "M" }

    companion object {
        const val MUSE_BASE_URL = "https://muse.ai"

        // Tahap 1 — Boss (Gemini only; Claude/ChatGPT deferred: each site
        // has its own input/send-button layout, learn one first).
        const val GEMINI_BASE_URL = "https://gemini.google.com/app"
        const val BOSS_PROFILE_ID = "boss_gemini"

        /**
         * Boss preset instruction. Sent to Gemini only manually
         * ("Kirim instruksi Bos") so Gemini acts as manager, not worker: it must
         * divide tasks instead of answering directly, and answer only
         * in the TUGAS format the courier parses.
         */
        const val BOSS_PRESET_INSTRUCTION =
            "Kamu bos. Jangan kerjakan sendiri. Bagi tugas ke Muse 1 dan Muse 2, " +
                "jawab hanya dengan format TUGAS. " +
                "Contoh: TUGAS: [isi tugas] | UNTUK: [Muse 1 / Muse 2]"
    }
}

/** 1.3.4-bos — courier monitor panel state (home screen). */
enum class CourierStage(val label: String) {
    PREPARING("Menyiapkan kurir"),
    SENDING_TO_WORKER("Mengirim tugas"),
    WAITING_WORKER("Menunggu balasan pekerja"),
    WAITING_APPROVAL("Menunggu izin"),
    SENDING_SUMMARY("Mengirim ringkasan ke Gemini"),
    SENDING_BOSS_PROMPT("Mengirim perintah ke Gemini"),
    WAITING_BOSS_REPLY("Menunggu balasan Gemini"),
    QUEUE_READY("Antrean tugas siap"),
    BOSS_REPLY_DONE("Balasan Gemini selesai"),
    CANCELLING("Membatalkan kurir"),
    COMPLETED("Kurir selesai"),
    FAILED("Kurir gagal"),
    CANCELLED("Kurir dibatalkan")
}

enum class CourierTaskStatus(val label: String) {
    QUEUED("Antre"),
    RUNNING("Berjalan"),
    DONE("Selesai"),
    FAILED("Gagal"),
    CANCELLED("Dibatalkan")
}

@Immutable
data class CourierTaskUiState(
    val workerLabel: String,
    val status: CourierTaskStatus = CourierTaskStatus.QUEUED,
    val detail: String = ""
)

@Immutable
data class CourierResultLink(
    val url: String,
    /** Worker profile the link came from, for session cookies. */
    val accountId: String? = null
)

@Immutable
data class CourierUiState(
    val stage: CourierStage,
    val message: String,
    val tasks: List<CourierTaskUiState> = emptyList(),
    val startedAtElapsedMs: Long,
    val finishedAtElapsedMs: Long? = null,
    val activeAccountId: String? = null,
    val activeAccountLabel: String? = null,
    val running: Boolean = true,
    val canCancel: Boolean = true,
    /** Result links extracted from worker replies (MP4 first). */
    val resultLinks: List<CourierResultLink> = emptyList(),
    /** 1.3.7-bos honest stage progress (10/30/40/60/85/95/100). */
    val progressPercent: Int = 0,
    val progressLabel: String = ""
)

/**
 * 1.3.6-bos — an approval/permission card detected in a
 * profile's WebView, mirrored on the home panel. [buttonLabels]
 * keeps the card's original wording per action; [fingerprint]
 * guards the forwarded click against a changed card.
 */
@Immutable
data class ApprovalCardUiState(
    val accountId: String,
    val accountLabel: String,
    val title: String,
    val body: String,
    val site: String,
    val buttonLabels: Map<ApprovalAction, String>,
    val fingerprint: String,
    val actionInFlight: Boolean = false
)

@Immutable
data class DailyActivityPoint(
    val dayLabel: String,
    val count: Int
)

@Immutable
data class HomeTelemetry(
    val appHeapUsedMb: Int = 0,
    val appHeapMaxMb: Int = 1,
    val deviceRamUsedGb: Float = 0f,
    val deviceRamTotalGb: Float = 0f,
    val deviceRamPercent: Int = 0,
    val profileStorageBytes: Long = 0L,
    val deviceFreeGb: Float = 0f,
    val webViewVersion: String = "-",
    val multiProfileSupported: Boolean = true,
    val warmWebViewCount: Int = 0,
    val cookieProfileCount: Int = 0,
    val museOnline: Boolean? = null,
    val museLatencyMs: Long? = null,
    val museHttpStatus: Int? = null,
    val isProbing: Boolean = false,
    val lastUpdatedText: String = "-"
)
