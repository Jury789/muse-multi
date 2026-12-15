package com.museai.container.ui

import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.OpenInNew
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.Group
import androidx.compose.material.icons.rounded.Hub
import androidx.compose.material.icons.rounded.Memory
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.QueryStats
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Schedule
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import android.os.SystemClock
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.museai.container.ApprovalAction
import com.museai.container.ApprovalLogic
import com.museai.container.BossCourier
import com.museai.container.ProfileWorkStatus
import com.museai.container.TestReport
import java.util.Locale
import kotlinx.coroutines.delay

@Composable
fun AccountSwitcherScreen(
    accounts: List<MuseAccount>,
    // Tahap 1 — Boss: single Gemini slot, shown on top; workers below.
    bossAccount: MuseAccount? = null,
    bossPendingTaskCount: Int = 0,
    bossCompletedTaskCount: Int = 0,
    bossStashedSummaryCount: Int = 0,
    courierRunning: Boolean = false,
    bossPromptInFlight: Boolean = false,
    bossWatchActive: Boolean = false,
    courierUiState: CourierUiState? = null,
    approvalCards: List<ApprovalCardUiState> = emptyList(),
    approvalNotice: String? = null,
    profileWorkStatus: Map<String, ProfileWorkStatus> = emptyMap(),
    onApprovalDecision: (String, ApprovalAction) -> Unit = { _, _ -> },
    onViewApprovalProfile: (String) -> Unit = {},
    onCancelCourier: () -> Unit = {},
    onDismissCourierPanel: () -> Unit = {},
    onViewCourierProfile: () -> Unit = {},
    onBossBusyAction: () -> Unit = {},
    onOpenResultUrl: (String, String?) -> Unit = { _, _ -> },
    onCopyTestReport: () -> Unit = {},
    templateTheme: String = "",
    templateDuration: Int = 15,
    templateCta: String = "Cek keranjang kuning",
    onTemplateInputChanged: (String, Int, String) -> Unit = { _, _, _ -> },
    selectedHomeTab: HomeTab,
    selectedFilter: AccountFilter,
    telemetry: HomeTelemetry,
    dailyActivity: List<DailyActivityPoint>,
    warmAccountIds: Set<String>,
    cookieAccountIds: Set<String>,
    onHomeTabSelected: (HomeTab) -> Unit,
    onFilterSelected: (AccountFilter) -> Unit,
    onRefreshTelemetry: () -> Unit,
    onOpenAccount: (MuseAccount) -> Unit,
    onRunBossCourier: () -> Unit = {},
    onRunBossCourierRerun: () -> Unit = {},
    onClearBossPendingTasks: () -> Unit = {},
    onClearBossCompletedTasks: () -> Unit = {},
    onClearStashedSummary: () -> Unit = {},
    onSendBossInstruction: () -> Unit = {},
    onSendMotionGraphicTemplate: (String, Int, String) -> Unit = { _, _, _ -> },
    onAddAccountClick: () -> Unit,
    onRenameAccount: (MuseAccount, String) -> Unit,
    onResetSession: (MuseAccount) -> Unit,
    onDeleteAccount: (MuseAccount) -> Unit,
    onCloseWarmTab: (MuseAccount) -> Unit,
    onCloseAllWarmTabs: () -> Unit,
    modifier: Modifier = Modifier
) {
    var renamingAccount by remember { mutableStateOf<MuseAccount?>(null) }
    var resettingAccount by remember { mutableStateOf<MuseAccount?>(null) }
    var deletingAccount by remember { mutableStateOf<MuseAccount?>(null) }

    MonitorCanvasBackground(modifier = modifier) {
        Box(modifier = Modifier.fillMaxSize()) {
            Crossfade(
                targetState = selectedHomeTab,
                animationSpec = tween(durationMillis = 150),
                label = "home_tab_crossfade"
            ) { tab ->
                when (tab) {
                    HomeTab.ACCOUNTS -> AccountsPage(
                        accounts = accounts,
                        bossAccount = bossAccount,
                        bossPendingTaskCount = bossPendingTaskCount,
                        bossCompletedTaskCount = bossCompletedTaskCount,
                        bossStashedSummaryCount = bossStashedSummaryCount,
                        courierRunning = courierRunning,
                        bossPromptInFlight = bossPromptInFlight,
                        bossWatchActive = bossWatchActive,
                        courierUiState = courierUiState,
                        approvalCards = approvalCards,
                        approvalNotice = approvalNotice,
                        profileWorkStatus = profileWorkStatus,
                        onApprovalDecision = onApprovalDecision,
                        onViewApprovalProfile = onViewApprovalProfile,
                        onCancelCourier = onCancelCourier,
                        onDismissCourierPanel = onDismissCourierPanel,
                        onViewCourierProfile = onViewCourierProfile,
                        onBossBusyAction = onBossBusyAction,
                        onOpenResultUrl = onOpenResultUrl,
                        onCopyTestReport = onCopyTestReport,
                        templateTheme = templateTheme,
                        templateDuration = templateDuration,
                        templateCta = templateCta,
                        onTemplateInputChanged = onTemplateInputChanged,
                        selectedFilter = selectedFilter,
                        telemetry = telemetry,
                        warmAccountIds = warmAccountIds,
                        cookieAccountIds = cookieAccountIds,
                        onFilterSelected = onFilterSelected,
                        onRefreshTelemetry = onRefreshTelemetry,
                        onOpenAccount = onOpenAccount,
                        onRunBossCourier = onRunBossCourier,
                        onRunBossCourierRerun = onRunBossCourierRerun,
                        onClearBossPendingTasks = onClearBossPendingTasks,
                        onClearBossCompletedTasks = onClearBossCompletedTasks,
                        onClearStashedSummary = onClearStashedSummary,
                        onSendBossInstruction = onSendBossInstruction,
                        onSendMotionGraphicTemplate = onSendMotionGraphicTemplate,
                        onAddAccountClick = onAddAccountClick,
                        onRename = { renamingAccount = it },
                        onReset = { resettingAccount = it },
                        onDelete = { deletingAccount = it }
                    )

                    HomeTab.MONITOR -> MonitorPage(
                        accounts = accounts,
                        telemetry = telemetry,
                        dailyActivity = dailyActivity,
                        onRefreshTelemetry = onRefreshTelemetry
                    )

                    HomeTab.SESSIONS -> SessionsPage(
                        accounts = accounts,
                        telemetry = telemetry,
                        warmAccountIds = warmAccountIds,
                        cookieAccountIds = cookieAccountIds,
                        onRefreshTelemetry = onRefreshTelemetry,
                        onOpenAccount = onOpenAccount,
                        onCloseWarmTab = onCloseWarmTab,
                        onCloseAllWarmTabs = onCloseAllWarmTabs,
                        onResetSession = { resettingAccount = it }
                    )
                }
            }

            // Floating Mobile Bottom Nav Dock + Quick Add FAB (on Akun tab)
            Box(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .background(
                        brush = Brush.verticalGradient(
                            colors = listOf(
                                Color.Transparent,
                                MuseColors.CanvasBg.copy(alpha = 0.88f),
                                MuseColors.CanvasBg
                            )
                        )
                    )
                    .navigationBarsPadding()
                    .padding(horizontal = 14.dp, vertical = 10.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    MobileFloatingNavDock(
                        selectedTab = selectedHomeTab,
                        accountsCount = accounts.count { !it.isBoss },
                        warmCount = warmAccountIds.size,
                        museOnline = telemetry.museOnline,
                        onTabSelected = onHomeTabSelected,
                        modifier = Modifier.weight(1f)
                    )

                    if (selectedHomeTab == HomeTab.ACCOUNTS) {
                        Surface(
                            onClick = onAddAccountClick,
                            shape = CircleShape,
                            color = MuseColors.Yellow,
                            border = BorderStroke(2.dp, MuseColors.Ink),
                            shadowElevation = 4.dp
                        ) {
                            Row(
                                modifier = Modifier
                                    .height(54.dp)
                                    .padding(horizontal = 16.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(5.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.Add,
                                    contentDescription = "Tambah Akun",
                                    tint = MuseColors.Ink,
                                    modifier = Modifier.size(20.dp)
                                )
                                Text(
                                    text = "Tambah",
                                    style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.ExtraBold),
                                    color = MuseColors.Ink,
                                    maxLines = 1
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    renamingAccount?.let { target ->
        RenameAccountDialog(
            account = target,
            onDismiss = { renamingAccount = null },
            onConfirm = { newLabel ->
                onRenameAccount(target, newLabel)
                renamingAccount = null
            }
        )
    }

    resettingAccount?.let { target ->
        ConfirmActionDialog(
            title = "Reset Sesi Akun?",
            message = if (target.isBoss) {
                "Cookie dan penyimpanan lokal untuk \"${target.label}\" akan dibersihkan. Anda perlu login ulang ke gemini.google.com pada profil ini."
            } else {
                "Cookie dan penyimpanan lokal untuk \"${target.label}\" akan dibersihkan. Anda perlu login ulang ke muse.ai pada profil ini."
            },
            confirmLabel = "Reset Sesi",
            isDestructive = true,
            onDismiss = { resettingAccount = null },
            onConfirm = {
                onResetSession(target)
                resettingAccount = null
            }
        )
    }

    deletingAccount?.let { target ->
        ConfirmActionDialog(
            title = "Hapus Profil Akun?",
            message = "Profil \"${target.label}\" beserta seluruh data sesinya akan dihapus permanen dari perangkat ini.",
            confirmLabel = "Hapus",
            isDestructive = true,
            onDismiss = { deletingAccount = null },
            onConfirm = {
                onDeleteAccount(target)
                deletingAccount = null
            }
        )
    }
}

@Composable
private fun AccountsPage(
    accounts: List<MuseAccount>,
    bossAccount: MuseAccount? = null,
    bossPendingTaskCount: Int = 0,
    bossCompletedTaskCount: Int = 0,
    bossStashedSummaryCount: Int = 0,
    courierRunning: Boolean = false,
    bossPromptInFlight: Boolean = false,
    bossWatchActive: Boolean = false,
    courierUiState: CourierUiState? = null,
    approvalCards: List<ApprovalCardUiState> = emptyList(),
    approvalNotice: String? = null,
    profileWorkStatus: Map<String, ProfileWorkStatus> = emptyMap(),
    onApprovalDecision: (String, ApprovalAction) -> Unit = { _, _ -> },
    onViewApprovalProfile: (String) -> Unit = {},
    onCancelCourier: () -> Unit = {},
    onDismissCourierPanel: () -> Unit = {},
    onViewCourierProfile: () -> Unit = {},
    onBossBusyAction: () -> Unit = {},
    onOpenResultUrl: (String, String?) -> Unit = { _, _ -> },
    onCopyTestReport: () -> Unit = {},
    templateTheme: String = "",
    templateDuration: Int = 15,
    templateCta: String = "Cek keranjang kuning",
    onTemplateInputChanged: (String, Int, String) -> Unit = { _, _, _ -> },
    selectedFilter: AccountFilter,
    telemetry: HomeTelemetry,
    warmAccountIds: Set<String>,
    cookieAccountIds: Set<String>,
    onFilterSelected: (AccountFilter) -> Unit,
    onRefreshTelemetry: () -> Unit,
    onOpenAccount: (MuseAccount) -> Unit,
    onRunBossCourier: () -> Unit = {},
    onRunBossCourierRerun: () -> Unit = {},
    onClearBossPendingTasks: () -> Unit = {},
    onClearBossCompletedTasks: () -> Unit = {},
    onClearStashedSummary: () -> Unit = {},
    onSendBossInstruction: () -> Unit = {},
    onSendMotionGraphicTemplate: (String, Int, String) -> Unit = { _, _, _ -> },
    onAddAccountClick: () -> Unit,
    onRename: (MuseAccount) -> Unit,
    onReset: (MuseAccount) -> Unit,
    onDelete: (MuseAccount) -> Unit
) {
    // Tahap 1 — Boss: workers only here; the Boss lives in its own
    // section on top and is never counted as a worker.
    val workers = remember(accounts) { accounts.filter { !it.isBoss } }
    val activeCount = remember(workers) { workers.count { it.status == AccountStatus.ACTIVE } }
    val newCount = remember(workers) { workers.count { it.status == AccountStatus.NEW } }
    val maxOpens = remember(workers) { workers.maxOfOrNull { it.openCount }?.coerceAtLeast(1) ?: 1 }

    var showClearBossQueueDialog by remember { mutableStateOf(false) }
    var showRerunDialog by remember { mutableStateOf(false) }
    var showSendSummaryDialog by remember { mutableStateOf(false) }
    var showClearCompletedDialog by remember { mutableStateOf(false) }
    var showClearStashDialog by remember { mutableStateOf(false) }
    var showMotionTemplateDialog by remember { mutableStateOf(false) }

    val filteredAccounts = remember(workers, selectedFilter) {
        when (selectedFilter) {
            AccountFilter.ALL -> workers
            AccountFilter.ACTIVE -> workers.filter { it.status == AccountStatus.ACTIVE }
            AccountFilter.NEW -> workers.filter { it.status == AccountStatus.NEW }
        }
    }

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .statusBarsPadding(),
        contentPadding = PaddingValues(
            start = 16.dp,
            end = 16.dp,
            top = 12.dp,
            bottom = 112.dp
        ),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item(key = "accounts_header", contentType = "header") {
            MonitorHeaderBlock(
                eyebrow = "MUSE MULTI • CONSOLE",
                title = "Muse Multi",
                subtitle = "Multi-Profile Container • muse.ai",
                telemetry = telemetry,
                onRefresh = onRefreshTelemetry
            )
        }

        // Tahap 1 — Bos (Gemini), 1 akun saja, di atas pekerja.
        // Tahap 2 — tombol kurir: hanya aktif kalau balasan Bos
        // terakhir berisi TUGAS; chat biasa tidak diteruskan.
        bossAccount?.let { boss ->
            item(key = "boss_section", contentType = "boss_section") {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "Bos — Gemini",
                            style = MaterialTheme.typography.titleMedium,
                            color = MuseColors.Ink
                        )
                        Surface(
                            shape = CircleShape,
                            color = MuseColors.SurfaceWhite,
                            border = BorderStroke(1.dp, MuseColors.BorderSubtle)
                        ) {
                            Text(
                                text = "1 akun",
                                style = MaterialTheme.typography.labelMedium,
                                color = MuseColors.TealInk,
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
                            )
                        }
                    }
                    AccountProfileCard(
                        account = boss,
                        workStatus = profileWorkStatus[boss.id]
                            ?: ProfileWorkStatus.IDLE,
                        isWarmInRam = boss.id in warmAccountIds,
                        hasSavedCookie = boss.id in cookieAccountIds,
                        maxOpens = maxOpens,
                        onOpen = { onOpenAccount(boss) },
                        onRename = { onRename(boss) },
                        onReset = { onReset(boss) },
                        onDelete = { onDelete(boss) }
                    )
                    courierUiState?.let { courierState ->
                        CourierMonitorPanel(
                            state = courierState,
                            onViewProfile = onViewCourierProfile,
                            onCancel = onCancelCourier,
                            onDismiss = onDismissCourierPanel,
                            onOpenResultUrl = onOpenResultUrl,
                            onCopyTestReport = onCopyTestReport
                        )
                    }
                    approvalNotice?.let { notice ->
                        Surface(
                            shape = RoundedCornerShape(16.dp),
                            color = MuseColors.TealBg,
                            border = BorderStroke(1.dp, MuseColors.BorderSubtle),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(
                                text = notice,
                                style = MaterialTheme.typography.bodySmall.copy(
                                    fontWeight = FontWeight.Bold
                                ),
                                color = MuseColors.Ink,
                                modifier = Modifier.padding(
                                    horizontal = 14.dp, vertical = 10.dp
                                )
                            )
                        }
                    }
                    approvalCards.forEach { card ->
                        ApprovalCardPanel(
                            card = card,
                            onDecision = { action ->
                                onApprovalDecision(card.accountId, action)
                            },
                            onViewProfile = {
                                onViewApprovalProfile(card.accountId)
                            }
                        )
                    }
                    Surface(
                        onClick = {
                            // Minor 11 (QC tahap 3): run is locked
                            // while a Boss prompt is in flight too,
                            // same as the workspace nav lock — not
                            // only while the courier runs.
                            if (!courierRunning && !bossPromptInFlight && !bossWatchActive &&
                                (bossPendingTaskCount > 0 ||
                                    bossStashedSummaryCount > 0)
                            ) {
                                // 1.3.7: sending a stashed summary
                                // is confirmed first — it is a
                                // leftover, not fresh work.
                                if (bossStashedSummaryCount > 0) {
                                    showSendSummaryDialog = true
                                } else {
                                    onRunBossCourier()
                                }
                            }
                        },
                        // QC3 minor 2: real disabled state for
                        // accessibility (TalkBack), not only a
                        // no-op click guard — while a Boss prompt
                        // or the courier runs, and when there is
                        // nothing to run.
                        enabled = !courierRunning &&
                            !bossPromptInFlight && !bossWatchActive &&
                            (bossPendingTaskCount > 0 ||
                                bossStashedSummaryCount > 0),
                        shape = RoundedCornerShape(16.dp),
                        color = if ((bossPendingTaskCount > 0 || bossStashedSummaryCount > 0) && !courierRunning && !bossPromptInFlight && !bossWatchActive) MuseColors.Yellow else MuseColors.SurfaceWhite,
                        border = BorderStroke(1.dp, MuseColors.BorderSubtle),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 14.dp, vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Text(
                                text = when {
                                    courierRunning -> "Kurir Bos sedang berjalan…"
                                    bossWatchActive -> "Menunggu balasan Gemini…"
                                    bossPromptInFlight -> "Pengiriman ke Gemini sedang berjalan…"
                                    bossPendingTaskCount > 0 ->
                                        "▶ Jalankan tugas Bos ($bossPendingTaskCount)"
                                    bossStashedSummaryCount > 0 ->
                                        "▶ Kirim ringkasan tersimpan ($bossStashedSummaryCount)"
                                    else -> "Belum ada TUGAS dari Bos"
                                },
                                style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.ExtraBold),
                                color = MuseColors.Ink,
                                maxLines = 2
                            )
                        }
                    }
                    if (bossPendingTaskCount > 0 && !courierRunning && !bossPromptInFlight && !bossWatchActive) {
                        Surface(
                            onClick = { showClearBossQueueDialog = true },
                            shape = RoundedCornerShape(16.dp),
                            color = MuseColors.SurfaceWhite,
                            border = BorderStroke(1.dp, MuseColors.BorderSubtle),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 14.dp, vertical = 12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.DeleteOutline,
                                    contentDescription = null,
                                    tint = MuseColors.DangerRed,
                                    modifier = Modifier.size(20.dp)
                                )
                                Text(
                                    text = "Hapus antrean ($bossPendingTaskCount)",
                                    style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.ExtraBold),
                                    color = MuseColors.DangerRed,
                                    maxLines = 1
                                )
                            }
                        }
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Surface(
                            onClick = {
                                if (!courierRunning && !bossPromptInFlight && !bossWatchActive) {
                                    onSendBossInstruction()
                                } else {
                                    onBossBusyAction()
                                }
                            },
                            shape = RoundedCornerShape(16.dp),
                            color = MuseColors.SurfaceWhite,
                            border = BorderStroke(1.dp, MuseColors.BorderSubtle),
                            modifier = Modifier.weight(1f)
                        ) {
                            Text(
                                text = "Kirim instruksi Bos",
                                style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.ExtraBold),
                                color = MuseColors.Ink,
                                maxLines = 2,
                                modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp)
                            )
                        }
                        if (bossCompletedTaskCount > 0) {
                            Surface(
                                onClick = {
                                    if (!courierRunning && !bossPromptInFlight && !bossWatchActive) {
                                        showRerunDialog = true
                                    }
                                },
                                shape = RoundedCornerShape(16.dp),
                                color = MuseColors.SurfaceWhite,
                                border = BorderStroke(1.dp, MuseColors.BorderSubtle),
                                modifier = Modifier.weight(1f)
                            ) {
                                Text(
                                    text = "Jalankan ulang semua ($bossCompletedTaskCount)",
                                    style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.ExtraBold),
                                    color = MuseColors.Ink,
                                    maxLines = 2,
                                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp)
                                )
                            }
                        }
                    }
                    if ((bossCompletedTaskCount > 0 ||
                            bossStashedSummaryCount > 0) &&
                        !courierRunning && !bossPromptInFlight &&
                        !bossWatchActive
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement =
                                Arrangement.spacedBy(8.dp)
                        ) {
                            if (bossCompletedTaskCount > 0) {
                                Surface(
                                    onClick = {
                                        showClearCompletedDialog =
                                            true
                                    },
                                    shape = RoundedCornerShape(16.dp),
                                    color = MuseColors.SurfaceWhite,
                                    border = BorderStroke(
                                        1.dp,
                                        MuseColors.BorderSubtle
                                    ),
                                    modifier = Modifier.weight(1f)
                                ) {
                                    Text(
                                        text = "Bersihkan hasil lama " +
                                            "($bossCompletedTaskCount)",
                                        style = MaterialTheme
                                            .typography.labelLarge
                                            .copy(
                                                fontWeight =
                                                    FontWeight
                                                        .ExtraBold
                                            ),
                                        color = MuseColors.DangerRed,
                                        maxLines = 2,
                                        modifier = Modifier.padding(
                                            horizontal = 14.dp,
                                            vertical = 12.dp
                                        )
                                    )
                                }
                            }
                            if (bossStashedSummaryCount > 0) {
                                Surface(
                                    onClick = {
                                        showClearStashDialog = true
                                    },
                                    shape = RoundedCornerShape(16.dp),
                                    color = MuseColors.SurfaceWhite,
                                    border = BorderStroke(
                                        1.dp,
                                        MuseColors.BorderSubtle
                                    ),
                                    modifier = Modifier.weight(1f)
                                ) {
                                    Text(
                                        text = "Bersihkan ringkasan " +
                                            "($bossStashedSummaryCount)",
                                        style = MaterialTheme
                                            .typography.labelLarge
                                            .copy(
                                                fontWeight =
                                                    FontWeight
                                                        .ExtraBold
                                            ),
                                        color = MuseColors.DangerRed,
                                        maxLines = 2,
                                        modifier = Modifier.padding(
                                            horizontal = 14.dp,
                                            vertical = 12.dp
                                        )
                                    )
                                }
                            }
                        }
                    }
                    Surface(
                        onClick = {
                            if (!courierRunning && !bossPromptInFlight && !bossWatchActive) {
                                showMotionTemplateDialog = true
                            } else {
                                onBossBusyAction()
                            }
                        },
                        shape = RoundedCornerShape(16.dp),
                        color = MuseColors.TealBg,
                        border = BorderStroke(1.dp, MuseColors.BorderSubtle),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            text = "Template Motion Graphic",
                            style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.ExtraBold),
                            color = MuseColors.TealInk,
                            maxLines = 1,
                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp)
                        )
                    }
                    Text(
                        text = "Template menyusun perintah lengkap ke Gemini otomatis. " +
                            "Instruksi Bos hanya dikirim manual lewat tombol di atas.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MuseColors.TextSecondary
                    )
                    // 1.3.5-bos: always findable on home, not only
                    // inside the panel, so Ambri can copy a safe
                    // report instead of sending screenshots.
                    Surface(
                        onClick = onCopyTestReport,
                        shape = RoundedCornerShape(16.dp),
                        color = MuseColors.SurfaceWhite,
                        border = BorderStroke(1.dp, MuseColors.BorderSubtle),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            text = "Salin Laporan Tes",
                            style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.ExtraBold),
                            color = MuseColors.Ink,
                            maxLines = 1,
                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp)
                        )
                    }
                    if (showMotionTemplateDialog) {
                        MotionGraphicTemplateDialog(
                            initialTheme = templateTheme,
                            initialDurationSeconds = templateDuration,
                            initialCallToAction = templateCta,
                            onDismiss = { showMotionTemplateDialog = false },
                            onDraftSaved = { theme, duration, cta ->
                                onTemplateInputChanged(theme, duration, cta)
                            },
                            onConfirm = { theme, duration, cta ->
                                onTemplateInputChanged(theme, duration, cta)
                                showMotionTemplateDialog = false
                                onSendMotionGraphicTemplate(theme, duration, cta)
                            }
                        )
                    }
                    if (showRerunDialog) {
                        ConfirmActionDialog(
                            title = "Jalankan ulang semua?",
                            message = "$bossCompletedTaskCount tugas " +
                                "yang SUDAH selesai akan dikirim " +
                                "lagi ke pekerja" +
                                if (bossPendingTaskCount > 0) {
                                    ", ditambah $bossPendingTaskCount " +
                                        "tugas antrean yang belum jalan"
                                } else {
                                    ""
                                } + ". Ini mengulang kerja dan " +
                                "memakai token/waktu lagi." +
                                if (bossStashedSummaryCount > 0) {
                                    " Ringkasan tersimpan " +
                                        "($bossStashedSummaryCount) " +
                                        "akan dibuang dan diganti " +
                                        "hasil run ini."
                                } else {
                                    ""
                                } + " Kalau ini sisa lama yang " +
                                "tidak dibutuhkan, pakai " +
                                "Bersihkan hasil lama saja.",
                            confirmLabel = "Ya, jalankan ulang",
                            isDestructive = true,
                            onDismiss = { showRerunDialog = false },
                            onConfirm = {
                                showRerunDialog = false
                                onRunBossCourierRerun()
                            }
                        )
                    }
                    if (showSendSummaryDialog) {
                        ConfirmActionDialog(
                            title = "Kirim ringkasan tersimpan?",
                            message = "$bossStashedSummaryCount hasil " +
                                "pekerja lama akan dikirim ke " +
                                "Gemini sebagai ringkasan" +
                                if (bossPendingTaskCount > 0) {
                                    ", bersama menjalankan " +
                                        "$bossPendingTaskCount tugas " +
                                        "antrean"
                                } else {
                                    ""
                                } + ". Gemini " +
                                "bisa membalas REVISI dan membuat " +
                                "tugas baru. Kalau sudah tidak " +
                                "relevan, bersihkan saja tanpa " +
                                "mengirim.",
                            confirmLabel = "Ya, kirim ringkasan",
                            isDestructive = false,
                            onDismiss = {
                                showSendSummaryDialog = false
                            },
                            onConfirm = {
                                showSendSummaryDialog = false
                                onRunBossCourier()
                            }
                        )
                    }
                    if (showClearCompletedDialog) {
                        ConfirmActionDialog(
                            title = "Bersihkan hasil lama?",
                            message = "$bossCompletedTaskCount tugas " +
                                "selesai akan dihapus dari daftar " +
                                "sisa TANPA dijalankan ulang, jadi " +
                                "tidak memakai token. Antrean yang " +
                                "belum jalan tidak ikut terhapus.",
                            confirmLabel = "Bersihkan",
                            isDestructive = true,
                            onDismiss = {
                                showClearCompletedDialog = false
                            },
                            onConfirm = {
                                showClearCompletedDialog = false
                                onClearBossCompletedTasks()
                            }
                        )
                    }
                    if (showClearStashDialog) {
                        ConfirmActionDialog(
                            title = "Bersihkan ringkasan tersimpan?",
                            message = "$bossStashedSummaryCount hasil " +
                                "tersimpan akan dihapus TANPA " +
                                "dikirim ke Gemini. Hasil pekerja " +
                                "di chat mereka tetap ada.",
                            confirmLabel = "Bersihkan",
                            isDestructive = true,
                            onDismiss = {
                                showClearStashDialog = false
                            },
                            onConfirm = {
                                showClearStashDialog = false
                                onClearStashedSummary()
                            }
                        )
                    }
                    if (showClearBossQueueDialog) {
                        ConfirmActionDialog(
                            title = "Hapus antrean Bos?",
                            message = "$bossPendingTaskCount tugas yang belum dijalankan akan " +
                                "dihapus dari antrean dan tidak akan masuk lagi dari " +
                                "balasan Gemini yang sama. Tugas yang sudah selesai " +
                                "tidak ikut terhapus.",
                            confirmLabel = "Hapus antrean",
                            isDestructive = true,
                            onDismiss = { showClearBossQueueDialog = false },
                            onConfirm = {
                                onClearBossPendingTasks()
                                showClearBossQueueDialog = false
                            }
                        )
                    }
                }
            }
        }

        item(key = "filter_section", contentType = "filter_section") {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "Node Profil Akun",
                        style = MaterialTheme.typography.titleMedium,
                        color = MuseColors.Ink
                    )
                    Surface(
                        shape = CircleShape,
                        color = MuseColors.SurfaceWhite,
                        border = BorderStroke(1.dp, MuseColors.BorderSubtle)
                    ) {
                        Text(
                            text = "${filteredAccounts.size}/${workers.size} profil",
                            style = MaterialTheme.typography.labelMedium,
                            color = MuseColors.TealInk,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
                        )
                    }
                }

                DarkPillFilterDock(
                    selectedFilter = selectedFilter,
                    allCount = workers.size,
                    activeCount = activeCount,
                    newCount = newCount,
                    onFilterSelected = onFilterSelected
                )
            }
        }

        if (filteredAccounts.isEmpty()) {
            item(key = "empty_state", contentType = "empty_state") {
                EmptyAccountsCard(
                    isFiltered = selectedFilter != AccountFilter.ALL,
                    onAddClick = onAddAccountClick
                )
            }
        } else {
            items(
                items = filteredAccounts,
                key = { it.id },
                contentType = { "account_card" }
            ) { account ->
                AccountProfileCard(
                    account = account,
                    workStatus = profileWorkStatus[account.id]
                        ?: ProfileWorkStatus.IDLE,
                    isWarmInRam = account.id in warmAccountIds,
                    hasSavedCookie = account.id in cookieAccountIds,
                    maxOpens = maxOpens,
                    onOpen = { onOpenAccount(account) },
                    onRename = { onRename(account) },
                    onReset = { onReset(account) },
                    onDelete = { onDelete(account) }
                )
            }
        }
    }
}

@Composable
private fun MobileFloatingNavDock(
    selectedTab: HomeTab,
    accountsCount: Int,
    warmCount: Int,
    museOnline: Boolean?,
    onTabSelected: (HomeTab) -> Unit,
    modifier: Modifier = Modifier
) {
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(30.dp),
        color = MuseColors.Ink,
        shadowElevation = 6.dp
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(5.dp),
            horizontalArrangement = Arrangement.spacedBy(3.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            HomeTab.entries.forEach { tab ->
                val selected = tab == selectedTab
                val (icon, badgeText) = when (tab) {
                    HomeTab.ACCOUNTS -> Icons.Rounded.Group to "$accountsCount"
                    HomeTab.MONITOR -> Icons.Rounded.QueryStats to when (museOnline) {
                        true -> "OK"
                        false -> "!"
                        null -> null
                    }
                    HomeTab.SESSIONS -> Icons.Rounded.Memory to if (warmCount > 0) "$warmCount" else null
                }

                MobileNavDockItem(
                    label = tab.label,
                    icon = icon,
                    badge = badgeText,
                    selected = selected,
                    onClick = { onTabSelected(tab) },
                    modifier = Modifier.weight(1f)
                )
            }
        }
    }
}

@Composable
private fun MobileNavDockItem(
    label: String,
    icon: ImageVector,
    badge: String?,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val contentColor = if (selected) MuseColors.Ink else Color(0xFFCFCBB8)
    Box(
        modifier = modifier
            .height(48.dp)
            .clip(RoundedCornerShape(24.dp))
            .background(if (selected) MuseColors.CanvasBg else Color.Transparent)
            .clickable(onClick = onClick)
            .padding(horizontal = 4.dp, vertical = 4.dp),
        contentAlignment = Alignment.Center
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(2.dp)
        ) {
            Box(contentAlignment = Alignment.TopEnd) {
                Icon(
                    imageVector = icon,
                    contentDescription = label,
                    tint = contentColor,
                    modifier = Modifier.size(18.dp)
                )
                if (badge != null) {
                    Box(
                        modifier = Modifier
                            .offset(x = 10.dp, y = (-4).dp)
                            .clip(CircleShape)
                            .background(MuseColors.Yellow)
                            .padding(horizontal = 4.dp, vertical = 1.dp)
                    ) {
                        Text(
                            text = badge,
                            style = MaterialTheme.typography.labelMedium.copy(
                                fontSize = 8.sp,
                                lineHeight = 9.sp,
                                fontWeight = FontWeight.ExtraBold
                            ),
                            color = MuseColors.Ink,
                            maxLines = 1
                        )
                    }
                }
            }
            Text(
                text = label,
                style = MaterialTheme.typography.labelMedium.copy(
                    fontSize = 10.sp,
                    fontWeight = if (selected) FontWeight.ExtraBold else FontWeight.Bold
                ),
                color = contentColor,
                maxLines = 1
            )
        }
    }
}

@Composable
internal fun MonitorHeaderBlock(
    eyebrow: String,
    title: String,
    subtitle: String,
    telemetry: HomeTelemetry,
    onRefresh: () -> Unit
) {
    // Heat fix (1.3.2-bos): the LIVE dot used to pulse forever via
    // an infinite transition, keeping the home screen recomposing
    // and redrawing non-stop. Static dot, same look at rest.
    val pulseAlpha = 1f

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 4.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = eyebrow,
                style = MaterialTheme.typography.labelMedium.copy(
                    letterSpacing = 0.7.sp,
                    fontWeight = FontWeight.ExtraBold
                ),
                color = MuseColors.TextSecondary
            )
            Surface(
                shape = CircleShape,
                color = MuseColors.YellowSoft
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .size(6.dp)
                            .graphicsLayer { alpha = pulseAlpha }
                            .clip(CircleShape)
                            .background(MuseColors.TealDeep)
                    )
                    Text(
                        text = if (telemetry.isProbing) "SYNC..." else "LIVE • ${telemetry.lastUpdatedText}",
                        style = MaterialTheme.typography.labelMedium,
                        color = MuseColors.YellowInk,
                        maxLines = 1
                    )
                }
            }
        }

        Surface(
            shape = RoundedCornerShape(28.dp),
            color = MuseColors.Teal,
            modifier = Modifier.fillMaxWidth()
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(28.dp))
            ) {
                Box(
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .offset(x = 34.dp, y = (-42).dp)
                        .size(125.dp)
                        .clip(CircleShape)
                        .background(MuseColors.Yellow)
                )
                Box(
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .offset(x = (-74).dp, y = 56.dp)
                        .size(104.dp)
                        .clip(CircleShape)
                        .background(MuseColors.Pink)
                )

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 18.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Surface(
                        shape = RoundedCornerShape(16.dp),
                        color = MuseColors.CanvasBg,
                        modifier = Modifier.size(46.dp)
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(
                                imageVector = Icons.Rounded.Hub,
                                contentDescription = null,
                                tint = MuseColors.Teal,
                                modifier = Modifier.size(24.dp)
                            )
                        }
                    }

                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(3.dp)
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Text(
                                text = title,
                                style = MaterialTheme.typography.headlineSmall,
                                color = Color.White,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )

                            val (statusBg, statusTextColor, statusText) = when {
                                telemetry.isProbing -> Triple(MuseColors.YellowSoft, MuseColors.YellowInk, "Uji")
                                telemetry.museOnline == true -> Triple(MuseColors.TealBg, MuseColors.TealInk, "Online")
                                telemetry.museOnline == false -> Triple(MuseColors.PinkSoft, MuseColors.PinkDeep, "Offline")
                                else -> Triple(MuseColors.SurfaceSand, MuseColors.Ink, "Siap")
                            }
                            Surface(
                                shape = CircleShape,
                                color = statusBg
                            ) {
                                Text(
                                    text = statusText,
                                    style = MaterialTheme.typography.labelMedium,
                                    color = statusTextColor,
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
                                )
                            }
                        }

                        Text(
                            text = subtitle,
                            style = MaterialTheme.typography.bodySmall,
                            color = Color(0xFFE3F3EE),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }

                    Surface(
                        onClick = onRefresh,
                        shape = CircleShape,
                        color = MuseColors.Yellow,
                        border = BorderStroke(2.dp, MuseColors.Ink)
                    ) {
                        Box(
                            modifier = Modifier.size(40.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Refresh,
                                contentDescription = "Segarkan telemetri",
                                tint = MuseColors.Ink,
                                modifier = Modifier.size(20.dp)
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun DarkPillFilterDock(
    selectedFilter: AccountFilter,
    allCount: Int,
    activeCount: Int,
    newCount: Int,
    onFilterSelected: (AccountFilter) -> Unit
) {
    Surface(
        shape = CircleShape,
        color = MuseColors.Ink,
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(5.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            AccountFilter.entries.forEach { filter ->
                val selected = filter == selectedFilter
                val count = when (filter) {
                    AccountFilter.ALL -> allCount
                    AccountFilter.ACTIVE -> activeCount
                    AccountFilter.NEW -> newCount
                }

                Box(
                    modifier = Modifier
                        .weight(1f)
                        .height(38.dp)
                        .clip(CircleShape)
                        .background(if (selected) MuseColors.CanvasBg else Color.Transparent)
                        .clickable { onFilterSelected(filter) },
                    contentAlignment = Alignment.Center
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp)
                    ) {
                        Text(
                            text = filter.label,
                            style = MaterialTheme.typography.labelLarge.copy(
                                fontWeight = if (selected) FontWeight.ExtraBold else FontWeight.SemiBold
                            ),
                            color = if (selected) MuseColors.Ink else Color(0xFFE8E4D2),
                            maxLines = 1
                        )
                        Surface(
                            shape = CircleShape,
                            color = if (selected) MuseColors.Yellow else Color.White.copy(alpha = 0.16f)
                        ) {
                            Text(
                                text = "$count",
                                style = MaterialTheme.typography.labelMedium.copy(fontSize = 10.sp),
                                color = if (selected) MuseColors.Ink else Color(0xFFF4F0DE),
                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                            )
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AccountProfileCard(
    account: MuseAccount,
    workStatus: ProfileWorkStatus = ProfileWorkStatus.IDLE,
    isWarmInRam: Boolean,
    hasSavedCookie: Boolean,
    maxOpens: Int,
    onOpen: () -> Unit,
    onRename: () -> Unit,
    onReset: () -> Unit,
    onDelete: () -> Unit
) {
    var menuExpanded by remember { mutableStateOf(false) }
    val usageRatio = (account.openCount.toFloat() / maxOpens.coerceAtLeast(1)).coerceIn(0.06f, 1f)

    BentoCard(
        onClick = onOpen,
        shape = RoundedCornerShape(24.dp),
        containerColor = MuseColors.SurfaceWhite,
        borderColor = if (isWarmInRam) account.accentColor else MuseColors.BorderSubtle,
        borderWidth = if (isWarmInRam) 1.5.dp else 1.dp,
        shadowElevation = 0.dp,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 15.dp, end = 6.dp, top = 14.dp, bottom = 10.dp),
                verticalAlignment = Alignment.Top,
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Box(contentAlignment = Alignment.TopEnd) {
                    Box(
                        modifier = Modifier
                            .size(48.dp)
                            .clip(RoundedCornerShape(16.dp))
                            .background(account.accentColor.copy(alpha = 0.16f))
                            .border(
                                width = 1.5.dp,
                                color = account.accentColor.copy(alpha = 0.55f),
                                shape = RoundedCornerShape(16.dp)
                            ),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = account.initials,
                            style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.ExtraBold),
                            color = account.accentColor
                        )
                    }
                    if (isWarmInRam) {
                        Box(
                            modifier = Modifier
                                .size(13.dp)
                                .clip(CircleShape)
                                .background(MuseColors.SurfaceWhite)
                                .padding(2.dp)
                                .clip(CircleShape)
                                .background(MuseColors.Teal)
                        )
                    }
                }

                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Text(
                        text = account.label,
                        style = MaterialTheme.typography.titleMedium.copy(
                            fontSize = 17.sp,
                            fontWeight = FontWeight.ExtraBold
                        ),
                        color = MuseColors.Ink,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )

                    account.detectedName?.takeIf { it.isNotBlank() }?.let { detected ->
                        Text(
                            text = "Terdeteksi: $detected",
                            style = MaterialTheme.typography.bodySmall.copy(fontSize = 11.sp),
                            color = MuseColors.TealInk,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }

                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(5.dp)
                    ) {
                        WorkStatusPill(status = workStatus)
                        StatusBadge(status = account.status)

                        if (account.unreadCount > 0) {
                            CompactTagPill(
                                text = "✉ ${account.unreadCount} pesan",
                                bg = MuseColors.PinkBg,
                                fg = MuseColors.PinkDeep
                            )
                        }

                        if (account.pendingApprovalsCount > 0) {
                            CompactTagPill(
                                text = "${account.pendingApprovalsCount} approval",
                                bg = MuseColors.YellowBg,
                                fg = MuseColors.YellowInk
                            )
                        }

                        VmStatePill(
                            vmState = account.vmState,
                            sessionExpired = account.sessionExpired
                        )

                        if (hasSavedCookie) {
                            CompactTagPill(
                                text = "Cookie Tersimpan",
                                bg = MuseColors.LavenderBg,
                                fg = MuseColors.LavenderDeep
                            )
                        }

                        if (isWarmInRam) {
                            CompactTagPill(
                                text = "RAM Aktif",
                                bg = MuseColors.TealSoft,
                                fg = MuseColors.TealInk
                            )
                        }
                    }
                }

                Box {
                    IconButton(onClick = { menuExpanded = true }) {
                        Icon(
                            imageVector = Icons.Rounded.MoreVert,
                            contentDescription = "Opsi akun ${account.label}",
                            tint = MuseColors.TextSecondary
                        )
                    }

                    DropdownMenu(
                        expanded = menuExpanded,
                        onDismissRequest = { menuExpanded = false },
                        containerColor = MuseColors.SurfaceWhite
                    ) {
                        DropdownMenuItem(
                            text = { Text("Ubah Nama", color = MuseColors.Ink) },
                            leadingIcon = {
                                Icon(
                                    imageVector = Icons.Rounded.Edit,
                                    contentDescription = null,
                                    tint = MuseColors.TextSecondary
                                )
                            },
                            onClick = {
                                menuExpanded = false
                                onRename()
                            }
                        )
                        DropdownMenuItem(
                            text = { Text("Reset Sesi", color = MuseColors.OrangeInk) },
                            leadingIcon = {
                                Icon(
                                    imageVector = Icons.Rounded.Refresh,
                                    contentDescription = null,
                                    tint = MuseColors.OrangeInk
                                )
                            },
                            onClick = {
                                menuExpanded = false
                                onReset()
                            }
                        )
                        // Boss: no "Hapus Akun" item at all — the single
                        // Boss slot cannot be deleted, so do not offer
                        // a confirm dialog that then refuses.
                        if (!account.isBoss) {
                            DropdownMenuItem(
                                text = { Text("Hapus Akun", color = MuseColors.DangerRed) },
                                leadingIcon = {
                                    Icon(
                                        imageVector = Icons.Rounded.DeleteOutline,
                                        contentDescription = null,
                                        tint = MuseColors.DangerRed
                                    )
                                },
                                onClick = {
                                    menuExpanded = false
                                    onDelete()
                                }
                            )
                        }
                    }
                }
            }

            account.usageQuota?.let { quota ->
                AccountUsageQuotaSection(
                    quota = quota,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp)
                        .padding(bottom = 8.dp)
                )
            }

            Surface(
                shape = RoundedCornerShape(16.dp),
                color = MuseColors.CanvasBg.copy(alpha = 0.65f),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp)
                    .padding(bottom = 12.dp)
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 9.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(3.dp)
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Text(
                                text = "${account.openCount}x dibuka",
                                style = MaterialTheme.typography.labelMedium,
                                color = MuseColors.Ink,
                                maxLines = 1
                            )
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(3.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.Schedule,
                                    contentDescription = null,
                                    tint = MuseColors.TextMuted,
                                    modifier = Modifier.size(13.dp)
                                )
                                Text(
                                    text = formatCompactDuration(account.totalSessionSeconds),
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MuseColors.TextSecondary,
                                    maxLines = 1
                                )
                            }
                        }

                        Text(
                            text = if (account.isBoss) {
                                "gemini.google.com • ${account.lastOpenedText}"
                            } else if (account.usageQuota == null) {
                                "muse.ai • ${account.lastOpenedText} • Buka akun utk auto-sync"
                            } else {
                                "muse.ai • ${account.lastOpenedText}"
                            },
                            style = MaterialTheme.typography.bodySmall.copy(fontSize = 11.sp),
                            color = MuseColors.TextMuted,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }

                    Surface(
                        onClick = onOpen,
                        shape = CircleShape,
                        color = if (isWarmInRam) MuseColors.Yellow else MuseColors.Teal,
                        border = if (isWarmInRam) BorderStroke(1.5.dp, MuseColors.Ink) else null
                    ) {
                        Row(
                            modifier = Modifier
                                .height(36.dp)
                                .padding(horizontal = 14.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(5.dp)
                        ) {
                            Text(
                                text = "Buka",
                                style = MaterialTheme.typography.labelLarge,
                                color = if (isWarmInRam) MuseColors.Ink else Color.White,
                                maxLines = 1
                            )
                            Icon(
                                imageVector = Icons.AutoMirrored.Rounded.OpenInNew,
                                contentDescription = "Buka ${account.label}",
                                tint = if (isWarmInRam) MuseColors.Ink else Color.White,
                                modifier = Modifier.size(15.dp)
                            )
                        }
                    }
                }
            }

            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(4.dp)
                    .background(MuseColors.SurfaceSand)
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth(if (account.openCount > 0) usageRatio else 0f)
                        .fillMaxHeight()
                        .background(account.accentColor)
                )
            }
        }
    }
}

@Composable
private fun AccountUsageQuotaSection(
    quota: MuseUsageQuota,
    modifier: Modifier = Modifier
) {
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(16.dp),
        color = MuseColors.TealBg.copy(alpha = 0.55f),
        border = BorderStroke(1.dp, MuseColors.BorderSubtle)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Text(
                        text = "Kuota Token",
                        style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.ExtraBold),
                        color = MuseColors.TealInk
                    )
                    if (quota.planName.isNotEmpty()) {
                        CompactTagPill(
                            text = quota.planName,
                            bg = MuseColors.YellowSoft,
                            fg = MuseColors.YellowInk
                        )
                    }
                }
                if (quota.syncedAtText.isNotEmpty()) {
                    Text(
                        text = "Sync ${quota.syncedAtText}",
                        style = MaterialTheme.typography.labelMedium.copy(fontSize = 10.sp),
                        color = MuseColors.TextMuted,
                        maxLines = 1
                    )
                }
            }

            quota.weeklyUsedPercent?.let { weeklyPct ->
                val barColor = when {
                    weeklyPct >= 90 -> MuseColors.DangerRed
                    weeklyPct >= 70 -> MuseColors.Yellow
                    else -> MuseColors.Teal
                }
                val rightLabel = buildString {
                    append("$weeklyPct% used")
                    if (quota.weeklyResetText.isNotEmpty()) {
                        append(" • Reset ${quota.weeklyResetText}")
                    }
                }
                QuotaBarRow(
                    title = "Weekly",
                    valueText = rightLabel,
                    percent = weeklyPct,
                    barColor = barColor
                )
            }

            if (quota.additionalUsedPercent != null || quota.additionalLeftText.isNotEmpty()) {
                val extraPct = quota.additionalUsedPercent ?: 0
                val rightLabel = buildString {
                    if (quota.additionalUsedPercent != null) {
                        append("${quota.additionalUsedPercent}% used")
                    }
                    if (quota.additionalLeftText.isNotEmpty()) {
                        if (isNotEmpty()) append(" • ")
                        append(quota.additionalLeftText)
                    }
                }
                val title = if (quota.additionalPermanent) "Additional • Permanen" else "Additional"
                QuotaBarRow(
                    title = title,
                    valueText = rightLabel,
                    percent = extraPct,
                    barColor = MuseColors.LavenderDeep
                )
            }
        }
    }
}

@Composable
private fun QuotaBarRow(
    title: String,
    valueText: String,
    percent: Int,
    barColor: Color
) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.labelMedium.copy(fontSize = 11.sp),
                color = MuseColors.Ink,
                maxLines = 1
            )
            Text(
                text = valueText,
                style = MaterialTheme.typography.labelMedium.copy(fontSize = 11.sp),
                color = MuseColors.TextSecondary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(6.dp)
                .clip(CircleShape)
                .background(MuseColors.SurfaceWhite)
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth((percent.coerceIn(0, 100) / 100f).coerceAtLeast(if (percent > 0) 0.03f else 0f))
                    .fillMaxHeight()
                    .clip(CircleShape)
                    .background(barColor)
            )
        }
    }
}

@Composable
private fun StatusBadge(status: AccountStatus) {
    val (bg, fg, dot) = when (status) {
        AccountStatus.ACTIVE -> Triple(MuseColors.TealBg, MuseColors.TealInk, MuseColors.Teal)
        AccountStatus.NEW -> Triple(MuseColors.YellowBg, MuseColors.YellowInk, MuseColors.Yellow)
    }
    Surface(
        shape = CircleShape,
        color = bg
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(6.dp)
                    .clip(CircleShape)
                    .background(dot)
            )
            Text(
                text = status.label,
                style = MaterialTheme.typography.labelMedium,
                color = fg,
                maxLines = 1,
                softWrap = false
            )
        }
    }
}

@Composable
private fun VmStatePill(
    vmState: String?,
    sessionExpired: Boolean
) {
    if (sessionExpired) {
        Surface(shape = CircleShape, color = MuseColors.DangerRed.copy(alpha = 0.14f)) {
            Row(
                modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp)
            ) {
                Box(
                    modifier = Modifier
                        .size(6.dp)
                        .clip(CircleShape)
                        .background(MuseColors.DangerRed)
                )
                Text(
                    text = "Sesi Kedaluwarsa",
                    style = MaterialTheme.typography.labelMedium,
                    color = MuseColors.DangerInk,
                    maxLines = 1,
                    softWrap = false
                )
            }
        }
        return
    }

    val state = vmState?.trim()?.lowercase().orEmpty()
    if (state.isEmpty()) return

    val (bg, fg, dot) = when (state) {
        "live", "running", "active" -> Triple(MuseColors.TealBg, MuseColors.TealInk, MuseColors.Teal)
        "sleeping", "sleep", "idle", "paused" -> Triple(MuseColors.SurfaceSand, MuseColors.Ink, MuseColors.TextMuted)
        "error", "failed", "dead" -> Triple(MuseColors.DangerRed.copy(alpha = 0.14f), MuseColors.DangerInk, MuseColors.DangerRed)
        else -> Triple(MuseColors.YellowBg, MuseColors.YellowInk, MuseColors.Yellow)
    }

    Surface(shape = CircleShape, color = bg) {
        Row(
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(6.dp)
                    .clip(CircleShape)
                    .background(dot)
            )
            Text(
                text = "VM $state",
                style = MaterialTheme.typography.labelMedium,
                color = fg,
                maxLines = 1,
                softWrap = false
            )
        }
    }
}

@Composable
private fun CompactTagPill(
    text: String,
    bg: Color,
    fg: Color
) {
    Surface(
        shape = CircleShape,
        color = bg
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelMedium,
            color = fg,
            maxLines = 1,
            softWrap = false,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
        )
    }
}

@Composable
private fun EmptyAccountsCard(
    isFiltered: Boolean,
    onAddClick: () -> Unit
) {
    BentoCard(
        modifier = Modifier.fillMaxWidth(),
        containerColor = MuseColors.SurfaceWhite,
        borderColor = MuseColors.BorderSubtle,
        shadowElevation = 0.dp
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 24.dp, vertical = 28.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(
                text = if (isFiltered) "Tidak ada profil pada filter ini" else "Belum ada akun Muse AI",
                style = MaterialTheme.typography.titleMedium,
                color = MuseColors.Ink,
                textAlign = TextAlign.Center
            )
            Text(
                text = if (isFiltered) {
                    "Coba pilih filter Semua atau tambahkan profil baru."
                } else {
                    "Tambahkan profil pertama untuk mulai login ke muse.ai dengan sesi terisolasi."
                },
                style = MaterialTheme.typography.bodySmall,
                color = MuseColors.TextSecondary,
                textAlign = TextAlign.Center
            )
            if (!isFiltered) {
                Spacer(modifier = Modifier.height(6.dp))
                TextButton(onClick = onAddClick) {
                    Text(
                        text = "+ Tambah Profil Pertama",
                        color = MuseColors.Teal,
                        fontWeight = FontWeight.Bold
                    )
                }
            }
        }
    }
}

@Composable
private fun RenameAccountDialog(
    account: MuseAccount,
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit
) {
    var text by remember(account.id) { mutableStateOf(account.label) }
    val trimmed = text.trim()

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = MuseColors.SurfaceWhite,
        title = {
            Text(
                text = "Ubah Nama Profil",
                style = MaterialTheme.typography.titleMedium,
                color = MuseColors.Ink
            )
        },
        text = {
            OutlinedTextField(
                value = text,
                onValueChange = { if (it.length <= 32) text = it },
                singleLine = true,
                label = { Text("Label Akun") },
                colors = OutlinedTextFieldDefaults.colors(
                    focusedBorderColor = MuseColors.Teal,
                    unfocusedBorderColor = MuseColors.BorderStrong,
                    focusedTextColor = MuseColors.Ink,
                    unfocusedTextColor = MuseColors.Ink,
                    focusedLabelColor = MuseColors.Teal,
                    unfocusedLabelColor = MuseColors.TextSecondary,
                    cursorColor = MuseColors.Teal
                ),
                modifier = Modifier.fillMaxWidth()
            )
        },
        confirmButton = {
            TextButton(
                onClick = { onConfirm(trimmed) },
                enabled = trimmed.isNotEmpty()
            ) {
                Text("Simpan", color = MuseColors.Teal, fontWeight = FontWeight.Bold)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Batal", color = MuseColors.TextSecondary)
            }
        }
    )
}


/**
 * Template Motion Graphic form: Ambri fills theme/product,
 * duration and final CTA text; the app composes the full Gemini
 * command (BossTemplates.motionGraphicPrompt) so he never has to
 * write the long prompt by hand.
 */
@Composable
private fun MotionGraphicTemplateDialog(
    initialTheme: String,
    initialDurationSeconds: Int,
    initialCallToAction: String,
    onDraftSaved: (theme: String, durationSeconds: Int, callToAction: String) -> Unit,
    onDismiss: () -> Unit,
    onConfirm: (theme: String, durationSeconds: Int, callToAction: String) -> Unit
) {
    var theme by remember { mutableStateOf(initialTheme) }
    var durationSeconds by remember { mutableStateOf(initialDurationSeconds) }
    var callToAction by remember { mutableStateOf(initialCallToAction) }
    var errorText by remember { mutableStateOf<String?>(null) }

    val fieldColors = OutlinedTextFieldDefaults.colors(
        focusedBorderColor = MuseColors.Teal,
        unfocusedBorderColor = MuseColors.BorderStrong,
        focusedTextColor = MuseColors.Ink,
        unfocusedTextColor = MuseColors.Ink,
        focusedLabelColor = MuseColors.Teal,
        unfocusedLabelColor = MuseColors.TextSecondary,
        cursorColor = MuseColors.Teal
    )

    AlertDialog(
        onDismissRequest = {
            onDraftSaved(theme, durationSeconds, callToAction)
            onDismiss()
        },
        containerColor = MuseColors.SurfaceWhite,
        title = {
            Text(
                text = "Template Motion Graphic",
                style = MaterialTheme.typography.titleMedium,
                color = MuseColors.Ink
            )
        },
        text = {
            Column(
                verticalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.verticalScroll(rememberScrollState())
            ) {
                Text(
                    text = "Gemini membuat naskah + desain karakter, lalu " +
                        "membagi tugas ke Muse 1 dan Muse 2.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MuseColors.TextSecondary
                )
                OutlinedTextField(
                    value = theme,
                    onValueChange = {
                        if (it.length <= 80) theme = it
                        errorText = null
                    },
                    singleLine = true,
                    label = { Text("Tema / produk") },
                    isError = errorText != null && theme.isBlank(),
                    placeholder = { Text("botol minum 1 liter") },
                    colors = fieldColors,
                    modifier = Modifier.fillMaxWidth()
                )
                Text(
                    text = "Durasi",
                    style = MaterialTheme.typography.labelLarge,
                    color = MuseColors.Ink
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf(10, 15, 20, 30).forEach { seconds ->
                        val selected = durationSeconds == seconds
                        Surface(
                            onClick = { durationSeconds = seconds },
                            shape = RoundedCornerShape(12.dp),
                            color = if (selected) MuseColors.Yellow else MuseColors.SurfaceWhite,
                            border = BorderStroke(1.dp, MuseColors.BorderSubtle),
                            modifier = Modifier.weight(1f)
                        ) {
                            Text(
                                text = "${seconds}d",
                                style = MaterialTheme.typography.labelLarge.copy(
                                    fontWeight = FontWeight.ExtraBold
                                ),
                                color = MuseColors.Ink,
                                textAlign = TextAlign.Center,
                                maxLines = 1,
                                modifier = Modifier.padding(vertical = 8.dp)
                            )
                        }
                    }
                }
                OutlinedTextField(
                    value = callToAction,
                    onValueChange = {
                        if (it.length <= 60) callToAction = it
                        errorText = null
                    },
                    singleLine = true,
                    label = { Text("Teks akhir / CTA") },
                    isError = errorText != null && callToAction.isBlank(),
                    colors = fieldColors,
                    modifier = Modifier.fillMaxWidth()
                )
                errorText?.let { error ->
                    Text(
                        text = error,
                        style = MaterialTheme.typography.bodySmall,
                        color = MuseColors.DangerRed
                    )
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    when {
                        theme.isBlank() ->
                            errorText = "Tema/produk belum diisi."
                        callToAction.isBlank() ->
                            errorText = "Teks akhir/CTA belum diisi."
                        else -> onConfirm(
                            theme.trim(), durationSeconds, callToAction.trim()
                        )
                    }
                }
            ) {
                Text("Kirim ke Bos", color = MuseColors.Teal, fontWeight = FontWeight.Bold)
            }
        },
        dismissButton = {
            TextButton(
                onClick = {
                    onDraftSaved(theme, durationSeconds, callToAction)
                    onDismiss()
                }
            ) {
                Text("Batal", color = MuseColors.TextSecondary)
            }
        }
    )
}

/**
 * 1.3.4-bos — courier monitor panel on the home screen. Ambri
 * can leave the driven profile, watch the stage per task here,
 * jump back in with "Lihat profil", or cancel safely. A finished
 * / failed / cancelled run stays visible until dismissed.
 */
@Composable
private fun CourierMonitorPanel(
    state: CourierUiState,
    onViewProfile: () -> Unit,
    onCancel: () -> Unit,
    onDismiss: () -> Unit,
    onOpenResultUrl: (String, String?) -> Unit = { _, _ -> },
    onCopyTestReport: () -> Unit = {}
) {
    var showCancelDialog by remember { mutableStateOf(false) }
    var nowElapsedMs by remember(state.startedAtElapsedMs) {
        mutableLongStateOf(SystemClock.elapsedRealtime())
    }
    LaunchedEffect(state.running, state.startedAtElapsedMs) {
        while (state.running) {
            nowElapsedMs = SystemClock.elapsedRealtime()
            delay(1000L)
        }
    }
    val endElapsedMs = state.finishedAtElapsedMs ?: nowElapsedMs
    val durationText = BossCourier.formatDuration(
        (endElapsedMs - state.startedAtElapsedMs) / 1000L
    )
    val panelColor = when (state.stage) {
        CourierStage.COMPLETED -> MuseColors.TealBg
        CourierStage.FAILED, CourierStage.CANCELLED -> MuseColors.PinkBg
        else -> MuseColors.YellowBg
    }

    Surface(
        shape = RoundedCornerShape(16.dp),
        color = panelColor,
        border = BorderStroke(1.dp, MuseColors.BorderSubtle),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "Kurir Bos",
                    style = MaterialTheme.typography.titleSmall.copy(
                        fontWeight = FontWeight.ExtraBold
                    ),
                    color = MuseColors.Ink,
                    maxLines = 1
                )
                Text(
                    text = durationText,
                    style = MaterialTheme.typography.labelMedium,
                    color = MuseColors.TextSecondary,
                    maxLines = 1
                )
            }
            Text(
                text = state.stage.label,
                style = MaterialTheme.typography.labelLarge.copy(
                    fontWeight = FontWeight.ExtraBold
                ),
                color = MuseColors.Ink
            )
            // 1.3.7-bos honest stage progress (milestones only).
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "Progres tahap: " +
                        "${state.progressPercent}%",
                    style = MaterialTheme.typography.labelLarge.copy(
                        fontWeight = FontWeight.ExtraBold
                    ),
                    color = MuseColors.Ink
                )
                Text(
                    text = state.progressLabel,
                    style = MaterialTheme.typography.labelMedium,
                    color = MuseColors.TextSecondary,
                    maxLines = 1
                )
            }
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(8.dp)
                    .clip(RoundedCornerShape(4.dp))
                    .background(MuseColors.SurfaceWhite)
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth(
                            state.progressPercent
                                .coerceIn(0, 100) / 100f
                        )
                        .height(8.dp)
                        .clip(RoundedCornerShape(4.dp))
                        .background(MuseColors.TealInk)
                )
            }
            if (state.message.isNotBlank()) {
                Text(
                    text = state.message,
                    style = MaterialTheme.typography.bodySmall,
                    color = MuseColors.TextSecondary
                )
            }
            state.tasks.forEach { task ->
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = when (task.status) {
                            CourierTaskStatus.QUEUED -> "○"
                            CourierTaskStatus.RUNNING -> "◐"
                            CourierTaskStatus.DONE -> "✓"
                            CourierTaskStatus.FAILED -> "✕"
                            CourierTaskStatus.CANCELLED -> "–"
                        },
                        style = MaterialTheme.typography.labelLarge.copy(
                            fontWeight = FontWeight.ExtraBold
                        ),
                        color = when (task.status) {
                            CourierTaskStatus.DONE -> MuseColors.TealInk
                            CourierTaskStatus.FAILED,
                            CourierTaskStatus.CANCELLED -> MuseColors.DangerRed
                            else -> MuseColors.Ink
                        }
                    )
                    Text(
                        text = buildString {
                            append(task.workerLabel)
                            append(" — ")
                            append(task.status.label)
                            if (task.detail.isNotBlank()) {
                                append(" • ")
                                append(task.detail)
                            }
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MuseColors.TextPrimary,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                }
            }
            state.resultLinks.forEach { link ->
                val url = link.url
                Surface(
                    onClick = { onOpenResultUrl(url, link.accountId) },
                    shape = RoundedCornerShape(12.dp),
                    color = MuseColors.Yellow,
                    border = BorderStroke(1.dp, MuseColors.BorderSubtle),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        // Minor 7 (QC tahap 3): display the same
                        // sanitised host+path as Salin Laporan
                        // Tes — never a raw token-bearing URL.
                        // The click still opens the real link.
                        text = "⬇ Buka/Unduh hasil — " +
                            TestReport.sanitizeUrl(url).take(48),
                        style = MaterialTheme.typography.labelLarge.copy(
                            fontWeight = FontWeight.ExtraBold
                        ),
                        color = MuseColors.Ink,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(
                            horizontal = 12.dp, vertical = 10.dp
                        )
                    )
                }
            }
            Surface(
                onClick = onCopyTestReport,
                shape = RoundedCornerShape(12.dp),
                color = MuseColors.SurfaceWhite,
                border = BorderStroke(1.dp, MuseColors.BorderSubtle),
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(
                    text = "Salin Laporan Tes",
                    style = MaterialTheme.typography.labelLarge.copy(
                        fontWeight = FontWeight.ExtraBold
                    ),
                    color = MuseColors.Ink,
                    maxLines = 1,
                    modifier = Modifier.padding(
                        horizontal = 12.dp, vertical = 10.dp
                    )
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                if (state.activeAccountId != null) {
                    Surface(
                        onClick = onViewProfile,
                        shape = RoundedCornerShape(12.dp),
                        color = MuseColors.SurfaceWhite,
                        border = BorderStroke(1.dp, MuseColors.BorderSubtle),
                        modifier = Modifier.weight(1f)
                    ) {
                        Text(
                            text = "Lihat profil" +
                                (state.activeAccountLabel?.let { " ($it)" } ?: ""),
                            style = MaterialTheme.typography.labelLarge.copy(
                                fontWeight = FontWeight.ExtraBold
                            ),
                            color = MuseColors.Ink,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.padding(
                                horizontal = 12.dp, vertical = 10.dp
                            )
                        )
                    }
                }
                if (state.running && state.canCancel) {
                    Surface(
                        onClick = { showCancelDialog = true },
                        shape = RoundedCornerShape(12.dp),
                        color = MuseColors.SurfaceWhite,
                        border = BorderStroke(1.dp, MuseColors.BorderSubtle),
                        modifier = Modifier.weight(1f)
                    ) {
                        Text(
                            text = when {
                                state.stage ==
                                    CourierStage.WAITING_BOSS_REPLY ->
                                    "Berhenti memantau"
                                state.tasks.isEmpty() ->
                                    "Batalkan pengiriman"
                                else -> "Batalkan kurir"
                            },
                            style = MaterialTheme.typography.labelLarge.copy(
                                fontWeight = FontWeight.ExtraBold
                            ),
                            color = MuseColors.DangerRed,
                            maxLines = 1,
                            modifier = Modifier.padding(
                                horizontal = 12.dp, vertical = 10.dp
                            )
                        )
                    }
                }
                if (!state.running) {
                    Surface(
                        onClick = onDismiss,
                        shape = RoundedCornerShape(12.dp),
                        color = MuseColors.SurfaceWhite,
                        border = BorderStroke(1.dp, MuseColors.BorderSubtle),
                        modifier = Modifier.weight(1f)
                    ) {
                        Text(
                            text = "Tutup panel",
                            style = MaterialTheme.typography.labelLarge.copy(
                                fontWeight = FontWeight.ExtraBold
                            ),
                            color = MuseColors.Ink,
                            maxLines = 1,
                            modifier = Modifier.padding(
                                horizontal = 12.dp, vertical = 10.dp
                            )
                        )
                    }
                }
            }
        }
    }

    if (showCancelDialog) {
        ConfirmActionDialog(
            title = when {
                state.stage == CourierStage.WAITING_BOSS_REPLY ->
                    "Berhenti memantau balasan?"
                state.tasks.isEmpty() -> "Batalkan pengiriman?"
                else -> "Batalkan kurir?"
            },
            message = when {
                state.stage == CourierStage.WAITING_BOSS_REPLY ->
                    "Perintah/ringkasan sudah terkirim; yang " +
                        "dihentikan hanya pemantauan balasannya. " +
                        "Antrean tetap bisa muncul saat profil " +
                        "Bos dibuka."
                state.tasks.isEmpty() ->
                    "Perintah ke Gemini dibatalkan di titik aman berikutnya. " +
                        "Bila sudah terkirim, panel akan menyatakannya."
                else ->
                "Tugas yang belum selesai tetap tersimpan di antrean. " +
                    "Hasil yang sudah selesai akan dikirim ke Gemini dulu " +
                    "supaya tidak diulang."
            },
            confirmLabel = when {
                state.stage == CourierStage.WAITING_BOSS_REPLY ->
                    "Berhenti memantau"
                state.tasks.isEmpty() -> "Batalkan pengiriman"
                else -> "Batalkan kurir"
            },
            isDestructive = true,
            onDismiss = { showCancelDialog = false },
            onConfirm = {
                showCancelDialog = false
                onCancel()
            }
        )
    }
}

/**
 * 1.3.6-bos — approval/permission card mirrored from a worker
 * WebView onto the home panel. Shows the card's full text
 * (expandable, never truncated away), the site, and the same
 * three decisions with their original labels. "Selalu
 * izinkan" asks once more, naming the site, so a permanent
 * grant is never a stray tap. Decisions are forwarded to the
 * real button in the profile; nothing is auto-approved.
 */
@Composable
private fun ApprovalCardPanel(
    card: ApprovalCardUiState,
    onDecision: (ApprovalAction) -> Unit,
    onViewProfile: () -> Unit
) {
    var expanded by remember(card.fingerprint) { mutableStateOf(false) }
    var showAlwaysDialog by remember(card.fingerprint) {
        mutableStateOf(false)
    }
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = MuseColors.PinkBg,
        border = BorderStroke(1.5.dp, MuseColors.DangerRed),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Text(
                text = "⚠ ${card.accountLabel} butuh izin",
                style = MaterialTheme.typography.titleSmall.copy(
                    fontWeight = FontWeight.ExtraBold
                ),
                color = MuseColors.Ink
            )
            if (card.site.isNotBlank()) {
                Text(
                    text = "Situs: ${card.site}",
                    style = MaterialTheme.typography.labelLarge.copy(
                        fontWeight = FontWeight.ExtraBold
                    ),
                    color = MuseColors.DangerRed
                )
            }
            Text(
                text = card.body,
                style = MaterialTheme.typography.bodySmall,
                color = MuseColors.TextPrimary,
                maxLines = if (expanded) Int.MAX_VALUE else 5,
                overflow = TextOverflow.Ellipsis
            )
            if (card.body.length > 120 ||
                card.body.count { it == '\n' } > 4
            ) {
                Text(
                    text = if (expanded) "Tutup rincian" else "Lihat rincian lengkap",
                    style = MaterialTheme.typography.labelLarge.copy(
                        fontWeight = FontWeight.ExtraBold
                    ),
                    color = MuseColors.TealInk,
                    modifier = Modifier.clickable { expanded = !expanded }
                )
            }
            if (card.actionInFlight) {
                Text(
                    text = "Memproses keputusan…",
                    style = MaterialTheme.typography.bodySmall.copy(
                        fontWeight = FontWeight.Bold
                    ),
                    color = MuseColors.Ink
                )
            }
            // Only actions the real card offers — never invent
            // a permanent-allow button the card did not show.
            listOf(
                ApprovalAction.ONCE,
                ApprovalAction.ALWAYS,
                ApprovalAction.DENY
            ).filter { it in card.buttonLabels }.forEach { action ->
                val label = card.buttonLabels[action]
                    ?: ApprovalLogic.canonicalLabel(action)
                Surface(
                    onClick = {
                        if (!card.actionInFlight) {
                            if (action == ApprovalAction.ALWAYS) {
                                showAlwaysDialog = true
                            } else {
                                onDecision(action)
                            }
                        }
                    },
                    enabled = !card.actionInFlight,
                    shape = RoundedCornerShape(12.dp),
                    color = when (action) {
                        ApprovalAction.ONCE -> MuseColors.Yellow
                        ApprovalAction.ALWAYS -> MuseColors.SurfaceWhite
                        ApprovalAction.DENY -> MuseColors.SurfaceWhite
                    },
                    border = BorderStroke(1.dp, MuseColors.BorderSubtle),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = label,
                        style = MaterialTheme.typography.labelLarge.copy(
                            fontWeight = FontWeight.ExtraBold
                        ),
                        color = if (action == ApprovalAction.DENY) {
                            MuseColors.DangerRed
                        } else {
                            MuseColors.Ink
                        },
                        maxLines = 2,
                        modifier = Modifier.padding(
                            horizontal = 12.dp, vertical = 10.dp
                        )
                    )
                }
            }
            Surface(
                onClick = onViewProfile,
                shape = RoundedCornerShape(12.dp),
                color = MuseColors.SurfaceWhite,
                border = BorderStroke(1.dp, MuseColors.BorderSubtle),
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(
                    text = "Lihat profil (${card.accountLabel})",
                    style = MaterialTheme.typography.labelLarge.copy(
                        fontWeight = FontWeight.ExtraBold
                    ),
                    color = MuseColors.Ink,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(
                        horizontal = 12.dp, vertical = 10.dp
                    )
                )
            }
        }
    }
    if (showAlwaysDialog) {
        ConfirmActionDialog(
            title = "Selalu izinkan situs ini?",
            message = buildString {
                append("Mulai sekarang ")
                append(card.accountLabel)
                append(" boleh membagikan informasi ke ")
                append(card.site.ifBlank { "situs pada kartu izin ini" })
                append(" tanpa bertanya lagi, termasuk subdomainnya. ")
                append("Keputusan ini permanen sampai diubah di pengaturan Muse.")
            },
            confirmLabel = card.buttonLabels[ApprovalAction.ALWAYS]
                ?: ApprovalLogic.canonicalLabel(ApprovalAction.ALWAYS),
            isDestructive = false,
            onDismiss = { showAlwaysDialog = false },
            onConfirm = {
                showAlwaysDialog = false
                onDecision(ApprovalAction.ALWAYS)
            }
        )
    }
}

/** 1.3.6-bos — clear per-profile work status on the home card. */
@Composable
private fun WorkStatusPill(status: ProfileWorkStatus) {
    val (bg, fg, dot) = when (status) {
        ProfileWorkStatus.WORKING ->
            Triple(MuseColors.YellowBg, MuseColors.YellowInk, "◐")
        ProfileWorkStatus.WAITING_APPROVAL ->
            Triple(MuseColors.PinkBg, MuseColors.DangerRed, "⚠")
        ProfileWorkStatus.DONE ->
            Triple(MuseColors.TealBg, MuseColors.TealInk, "✓")
        ProfileWorkStatus.IDLE ->
            Triple(MuseColors.CanvasBg, MuseColors.TextSecondary, "○")
    }
    CompactTagPill(text = "$dot ${status.label}", bg = bg, fg = fg)
}

@Composable
private fun ConfirmActionDialog(
    title: String,
    message: String,
    confirmLabel: String,
    isDestructive: Boolean,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = MuseColors.SurfaceWhite,
        title = {
            Text(
                text = title,
                style = MaterialTheme.typography.titleMedium,
                color = MuseColors.Ink
            )
        },
        text = {
            Text(
                text = message,
                style = MaterialTheme.typography.bodyMedium,
                color = MuseColors.TextSecondary
            )
        },
        confirmButton = {
            TextButton(onClick = onConfirm) {
                Text(
                    text = confirmLabel,
                    color = if (isDestructive) MuseColors.DangerRed else MuseColors.Teal,
                    fontWeight = FontWeight.Bold
                )
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Batal", color = MuseColors.TextSecondary)
            }
        }
    )
}

internal fun formatCompactDuration(totalSeconds: Long): String {
    if (totalSeconds <= 0L) return "0m"
    val hours = totalSeconds / 3600L
    val minutes = (totalSeconds % 3600L) / 60L
    val seconds = totalSeconds % 60L
    return when {
        hours > 0L -> "${hours}j ${minutes}m"
        minutes > 0L -> "${minutes}m"
        else -> "${seconds}d"
    }
}

internal fun formatBytes(bytes: Long): String {
    if (bytes <= 0L) return "0 KB"
    val kb = bytes / 1024.0
    val mb = kb / 1024.0
    val gb = mb / 1024.0
    return when {
        gb >= 1.0 -> String.format(Locale.US, "%.2f GB", gb)
        mb >= 1.0 -> String.format(Locale.US, "%.1f MB", mb)
        else -> String.format(Locale.US, "%.0f KB", kb)
    }
}
