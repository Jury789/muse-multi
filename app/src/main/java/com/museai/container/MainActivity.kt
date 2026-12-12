package com.museai.container

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.view.Display
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.view.WindowCompat
import androidx.lifecycle.lifecycleScope
import com.museai.container.ui.AccountFilter
import com.museai.container.ui.AccountStatus
import com.museai.container.ui.AccountSwitcherScreen
import com.museai.container.ui.AddAccountSheet
import com.museai.container.ui.DailyActivityPoint
import com.museai.container.ui.HomeTab
import com.museai.container.ui.HomeTelemetry
import com.museai.container.ui.MuseAccount
import com.museai.container.ui.MuseUsageQuota
import com.museai.container.ui.MuseVaultTheme
import com.museai.container.ui.WebViewWorkspaceScreen
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume

// "Hapus antrean" persistence: fingerprints of Boss replies whose
// queued tasks Ambri cleared, so the observer re-emitting the same
// pre-existing Gemini reply after a restart cannot re-queue them.
private const val BOSS_COURIER_PREFS = "boss_courier"
private const val KEY_DISMISSED_BOSS_REPLIES = "dismissed_reply_fingerprints"

class MainActivity : ComponentActivity() {
    private lateinit var accountRepository: AccountRepository
    private lateinit var telemetryCollector: TelemetryCollector
    private val webViewManager = MuseWebViewManager()

    private var pendingFileCallback: ValueCallback<Array<Uri>>? = null

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { _ -> }

    private val fileChooserLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val callback = pendingFileCallback
        pendingFileCallback = null
        if (callback == null) return@registerForActivityResult

        val data = result.data
        val uris = parseFileChooserResult(result.resultCode, data)
        callback.onReceiveValue(uris)
    }

    private var accounts by mutableStateOf<List<MuseAccount>>(emptyList())
    private var selectedHomeTab by mutableStateOf(HomeTab.ACCOUNTS)
    private var selectedFilter by mutableStateOf(AccountFilter.ALL)
    private var activeAccountId by mutableStateOf<String?>(null)
    private var showAddSheet by mutableStateOf(false)
    private var telemetry by mutableStateOf(HomeTelemetry())
    private var dailyActivity by mutableStateOf<List<DailyActivityPoint>>(emptyList())
    private var cookieAccountIds by mutableStateOf<Set<String>>(emptySet())
    private var warmAccountIds by mutableStateOf<Set<String>>(emptySet())
    private var webViewRenderEpoch by mutableIntStateOf(0)
    private var sessionStartElapsedMs: Long = 0L

    // Tahap 1+2 — Boss (Gemini) + courier. The courier is a guided
    // foreground run, not a background service: the container pauses
    // WebViews that are not on screen, and only MAX_WARM_WEBVIEWS = 3
    // stay warm (Boss + 2 workers fits exactly). Each worker is opened
    // in the foreground in turn, so Ambri watches it work and can
    // intervene; the run then returns to the Boss and sends the summary.
    private var bossLastReplyKey by mutableStateOf("")
    private var bossPendingTasks by mutableStateOf<List<CourierTask>>(emptyList())
    // Tasks already run in a completed (summary-sent) courier run.
    // A new Gemini reply repeating one of these is NOT re-run unless
    // Ambri explicitly taps "Jalankan ulang semua".
    private var bossCompletedTasks by mutableStateOf<List<CourierTask>>(emptyList())
    // Fingerprints of the Boss replies that contributed the tasks
    // currently pending. "Hapus antrean" persists these as dismissed
    // so the same replies cannot re-queue after a restart. A reply
    // counts as a source when any of its tasks is pending, including
    // a repeat reply whose tasks were de-duplicated away.
    private val bossPendingReplyFingerprints = linkedSetOf<String>()
    // Persisted dismissed reply fingerprints (oldest first, capped
    // in BossCourier.mergeDismissedFingerprints).
    private var dismissedBossReplyFingerprints: List<String> = emptyList()
    private var courierJob: Job? = null
    private var courierRunning by mutableStateOf(false)
    private var bossInstructionInFlight by mutableStateOf(false)
    private var bossInstructionJob: Job? = null
    private var templateTheme by mutableStateOf("")
    private var templateDuration by mutableIntStateOf(15)
    private var templateCta by mutableStateOf("Cek keranjang kuning")
    private var isAppForeground = true

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        capRefreshRateAt60()
        configureSystemBars(isHome = true)

        accountRepository = AccountRepository(this)
        dismissedBossReplyFingerprints = loadDismissedBossReplyFingerprints()
        telemetryCollector = TelemetryCollector(this)
        accounts = accountRepository.loadAccounts()
        dailyActivity = accountRepository.loadRecentDailyActivity()
        MuseNotificationHelper.ensureChannels(this)
        requestNotificationPermissionIfNeeded()
        handleNotificationIntent(intent)

        if (!webViewManager.isMultiProfileSupported) {
            Toast.makeText(
                this,
                "WebView perangkat tidak mendukung Multi-Profile terisolasi.",
                Toast.LENGTH_LONG
            ).show()
        }

        setContent {
            MuseVaultTheme {
                val activeAccount = accounts.firstOrNull { it.id == activeAccountId }

                LaunchedEffect(activeAccountId, selectedHomeTab) {
                    configureSystemBars(isHome = activeAccountId == null)
                    if (activeAccountId == null) {
                        val isTelemetryTab = selectedHomeTab != HomeTab.ACCOUNTS
                        refreshTelemetry(probeNetwork = telemetry.museOnline == null, checkCookies = true)
                        if (isTelemetryTab) {
                            while (activeAccountId == null && selectedHomeTab != HomeTab.ACCOUNTS) {
                                // 15s, not 5s: telemetry is a
                                // glanceable status, and polling
                                // it 12x/minute keeps the CPU
                                // (and the phone) warm for nothing.
                                delay(15000L)
                                refreshTelemetry(probeNetwork = false, checkCookies = false)
                            }
                        }
                    }
                }

                if (activeAccount == null) {
                    AccountSwitcherScreen(
                        accounts = accounts,
                        bossAccount = accounts.firstOrNull { it.isBoss },
                        bossPendingTaskCount = bossPendingTasks.size,
                        bossCompletedTaskCount = bossCompletedTasks.size,
                        courierRunning = courierRunning,
                        bossPromptInFlight = bossInstructionInFlight,
                        templateTheme = templateTheme,
                        templateDuration = templateDuration,
                        templateCta = templateCta,
                        onTemplateInputChanged = { theme, duration, cta ->
                            templateTheme = theme
                            templateDuration = duration
                            templateCta = cta
                        },
                        selectedHomeTab = selectedHomeTab,
                        selectedFilter = selectedFilter,
                        telemetry = telemetry,
                        dailyActivity = dailyActivity,
                        warmAccountIds = warmAccountIds,
                        cookieAccountIds = cookieAccountIds,
                        onHomeTabSelected = { selectedHomeTab = it },
                        onFilterSelected = { selectedFilter = it },
                        onRefreshTelemetry = { refreshTelemetry(probeNetwork = true, checkCookies = true) },
                        onOpenAccount = { target -> if (!bossBusyToast()) openAccount(target) },
                        onRunBossCourier = { startBossCourierRun(rerunCompleted = false) },
                        onRunBossCourierRerun = { startBossCourierRun(rerunCompleted = true) },
                        onClearBossPendingTasks = { clearBossPendingTasks() },
                        onSendBossInstruction = { sendBossInstruction() },
                        onSendMotionGraphicTemplate = { theme, duration, cta ->
                            sendMotionGraphicTemplate(theme, duration, cta)
                        },
                        onAddAccountClick = { if (!bossBusyToast()) showAddSheet = true },
                        onRenameAccount = { target, newLabel -> renameAccount(target, newLabel) },
                        onResetSession = { target -> if (!bossBusyToast()) resetAccountSession(target) },
                        onDeleteAccount = { target -> if (!bossBusyToast()) deleteAccount(target) },
                        onCloseWarmTab = { target -> if (!bossBusyToast()) closeWarmTab(target) },
                        onCloseAllWarmTabs = { if (!bossBusyToast()) closeAllWarmTabs() }
                    )

                    if (showAddSheet) {
                        AddAccountSheet(
                            suggestedLabel = accountRepository.nextSuggestedLabel(accounts),
                            onDismiss = { showAddSheet = false },
                            onCreateAndOpen = { label, accentId ->
                                showAddSheet = false
                                createAndOpenAccount(label, accentId)
                            }
                        )
                    }
                } else {
                    WebViewWorkspaceScreen(
                        activeAccount = activeAccount,
                        allAccounts = accounts,
                        renderEpoch = webViewRenderEpoch,
                        webViewFactory = { context, account, onProgressChanged ->
                            webViewManager.setAccountEventCallbacks(
                                accountId = account.id,
                                onIdentityDetected = { name ->
                                    updateAccountField(account.id) { it.copy(detectedName = name) }
                                },
                                onSessionStatus = { vmState, vmName, expired ->
                                    updateAccountField(account.id) {
                                        it.copy(
                                            vmState = vmState ?: it.vmState,
                                            vmName = vmName ?: it.vmName,
                                            sessionExpired = expired
                                        )
                                    }
                                },
                                onIncomingMessage = { preview ->
                                    val isForegroundAccount = activeAccountId == account.id
                                    if (!isForegroundAccount) {
                                        updateAccountField(account.id) { it.copy(unreadCount = it.unreadCount + 1) }
                                        val label = accounts.firstOrNull { it.id == account.id }?.label ?: account.label
                                        MuseNotificationHelper.showIncomingMessage(this@MainActivity, account.id, label, preview)
                                    }
                                },
                                onApprovalsUpdated = { count ->
                                    updateAccountField(account.id) { it.copy(pendingApprovalsCount = count) }
                                },
                                onScheduledTasksUpdated = { tasks ->
                                    updateAccountField(account.id) { it.copy(scheduledTasks = tasks) }
                                },
                                onBossReplyFull = { fullText, replyCount ->
                                    // Tahap 2 — Boss only. Accumulate the
                                    // TUGAS lines in the reply; never
                                    // replace the pending list (a casual
                                    // reply parses to zero tasks and must
                                    // not wipe tasks already waiting), and
                                    // never re-queue a task that already
                                    // ran in a completed run.
                                    if (account.isBoss) {
                                        val replyKey = BossCourier.replyFingerprint(
                                            fullText, replyCount
                                        )
                                        if (replyKey != bossLastReplyKey) {
                                            bossLastReplyKey = replyKey
                                            // "Hapus antrean": a reply
                                            // Ambri already cleared
                                            // never queues again, even
                                            // when the observer
                                            // re-emits it after a
                                            // restart. A new reply has
                                            // a new fingerprint and
                                            // queues normally.
                                            val fingerprint = replyKey
                                            if (BossCourier.shouldQueueReply(
                                                    fingerprint,
                                                    dismissedBossReplyFingerprints
                                                )
                                            ) {
                                                val parsed = BossCourier.parseTasks(fullText)
                                                val existingKeys = bossPendingTasks
                                                    .map { BossCourier.taskKey(it) }.toSet()
                                                val completedKeys = bossCompletedTasks
                                                    .map { BossCourier.taskKey(it) }.toSet()
                                                // QC round 2 N6: dedupe
                                                // WITHIN the parsed list
                                                // too — two identical
                                                // TUGAS lines in one reply
                                                // used to both queue.
                                                val fresh = parsed
                                                    .distinctBy { BossCourier.taskKey(it) }
                                                    .filter {
                                                        BossCourier.taskKey(it) !in existingKeys &&
                                                            BossCourier.taskKey(it) !in completedKeys
                                                    }
                                                if (fresh.isNotEmpty()) {
                                                    bossPendingTasks = bossPendingTasks + fresh
                                                }
                                                // Remember this reply as
                                                // a source of the pending
                                                // queue when any of its
                                                // tasks is pending now —
                                                // including a repeat reply
                                                // whose tasks de-duplicated
                                                // away, so clearing the
                                                // queue also dismisses it.
                                                val pendingKeys = bossPendingTasks
                                                    .map { BossCourier.taskKey(it) }.toSet()
                                                if (parsed.any {
                                                        BossCourier.taskKey(it) in pendingKeys
                                                    }
                                                ) {
                                                    bossPendingReplyFingerprints += fingerprint
                                                }
                                            }
                                        }
                                    }
                                }
                            )
                            webViewManager.getOrCreateWebView(
                                context = context,
                                account = account,
                                onProgressChanged = onProgressChanged,
                                onUsageCaptured = { captured, isManual ->
                                    handleUsageCaptured(account.id, captured, showToast = isManual)
                                },
                                onUsageSyncFailed = {
                                    Toast.makeText(
                                        this@MainActivity,
                                        "Pastikan akun sudah login di muse.ai untuk sync kuota.",
                                        Toast.LENGTH_SHORT
                                    ).show()
                                },
                                onRendererGone = {
                                    warmAccountIds = webViewManager.warmAccountIds
                                    if (activeAccountId == account.id) {
                                        webViewRenderEpoch++
                                    }
                                },
                                onShowFileChooser = ::launchFileChooser
                            ).also {
                                warmAccountIds = webViewManager.warmAccountIds
                            }
                        },
                        onBackToAccounts = { returnToHome() },
                        onSwitchAccount = { nextAccount ->
                            if (!bossBusyToast()) openAccount(nextAccount)
                        },
                        navigationLocked = courierRunning || bossInstructionInFlight,
                        onNavigationLocked = { bossBusyToast() },
                        onSyncUsage = { webView ->
                            // Tahap 1 — Boss: quota sync is a muse.ai
                            // feature; Gemini has no equivalent here.
                            if (activeAccount.isBoss) {
                                Toast.makeText(
                                    this@MainActivity,
                                    "Kuota Gemini tidak disinkron di sini.",
                                    Toast.LENGTH_SHORT
                                ).show()
                            } else {
                                webViewManager.scanUsageNow(webView)
                            }
                        },
                        onWebAction = { testId ->
                            webViewManager.triggerWebAction(activeAccount.id, testId)
                        }
                    )
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        isAppForeground = true
        webViewManager.appForeground = true
        val currentId = activeAccountId
        if (currentId != null) {
            if (sessionStartElapsedMs == 0L) {
                sessionStartElapsedMs = SystemClock.elapsedRealtime()
            }
            webViewManager.resumeActiveWebView(currentId)
        } else {
            refreshTelemetry(probeNetwork = false, checkCookies = true)
        }
    }

    override fun onPause() {
        isAppForeground = false
        webViewManager.appForeground = false
        // Courier guard: a courier run is a guided foreground run.
        // If the app goes to the background, stop it instead of
        // burning up to 180s per worker on paused WebViews. The
        // run's finally block keeps the pending tasks and reports
        // the run as paused/interrupted.
        if (courierRunning) courierJob?.cancel()
        // Same for the Boss instruction send: without this its
        // composer polling would wake the global JS timers again
        // and could send while the app is in the background.
        if (bossInstructionInFlight) bossInstructionJob?.cancel()
        flushActiveSessionDuration()
        webViewManager.flushAllCookies()
        webViewManager.pauseAllWebViews()
        super.onPause()
    }

    private fun refreshTelemetry(probeNetwork: Boolean, checkCookies: Boolean = true) {
        lifecycleScope.launch {
            warmAccountIds = webViewManager.warmAccountIds
            val detectedCookies = if (checkCookies) {
                webViewManager.accountsWithCookies(accounts.map { it.id }).also {
                    cookieAccountIds = it
                }
            } else {
                cookieAccountIds
            }
            if (checkCookies) {
                dailyActivity = accountRepository.loadRecentDailyActivity()
            }

            val snapshot = withContext(Dispatchers.IO) {
                telemetryCollector.collectLocalSnapshot(
                    multiProfileSupported = webViewManager.isMultiProfileSupported,
                    warmWebViewCount = webViewManager.warmCount,
                    cookieProfileCount = detectedCookies.size,
                    previous = telemetry
                )
            }
            telemetry = if (probeNetwork) snapshot.copy(isProbing = true) else snapshot

            if (probeNetwork) {
                telemetry = telemetryCollector.probeMuseEndpoint(telemetry)
            }
        }
    }

    /**
     * Heat fix (1.3.2-bos): this used to force the display's highest
     * refresh-rate mode (e.g. 120Hz) for the whole session. Three
     * warm WebViews compositing at 120Hz is a steady GPU/CPU load
     * and Ambri's phone felt hot. Cap at 60Hz instead: pick the
     * fastest same-resolution mode that is still <= ~60Hz, or the
     * slowest same-resolution mode when every mode is above 60Hz.
     */
    @Suppress("DEPRECATION")
    private fun capRefreshRateAt60() {
        runCatching {
            val currentDisplay: Display = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                display ?: windowManager.defaultDisplay
            } else {
                windowManager.defaultDisplay
            } ?: return

            val currentMode = currentDisplay.mode ?: return
            val sameResolution = currentDisplay.supportedModes.filter {
                it.physicalWidth == currentMode.physicalWidth &&
                    it.physicalHeight == currentMode.physicalHeight
            }
            val cappedMode = sameResolution
                .filter { it.refreshRate <= 60.5f }
                .maxByOrNull { it.refreshRate }
                ?: sameResolution.minByOrNull { it.refreshRate }
                ?: return

            // Always pin the capped mode, even when the current
            // mode is already <=60Hz, so adaptive refresh cannot
            // raise it back to 90/120Hz mid-session.
            window.attributes = window.attributes.apply {
                preferredDisplayModeId = cappedMode.modeId
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun configureSystemBars(isHome: Boolean) {
        if (isHome) {
            window.statusBarColor = 0xFF2A7566.toInt()
            window.navigationBarColor = 0xFFFAF4DF.toInt()
            WindowCompat.getInsetsController(window, window.decorView).apply {
                isAppearanceLightStatusBars = false
                isAppearanceLightNavigationBars = true
            }
        } else {
            val obsidian = 0xFF060A07.toInt()
            window.statusBarColor = obsidian
            window.navigationBarColor = obsidian
            WindowCompat.getInsetsController(window, window.decorView).apply {
                isAppearanceLightStatusBars = false
                isAppearanceLightNavigationBars = false
            }
        }
    }

    /**
     * True (with a toast) while the courier or the Boss instruction
     * send is driving a WebView. Manual navigation away — home,
     * account switch, notification tap, Back — is refused then, so
     * nothing pauses/evicts the WebView mid-run. The courier's own
     * openAccount(silent = true) calls do not pass through here.
     */
    private fun bossBusyToast(): Boolean {
        if (!courierRunning && !bossInstructionInFlight) return false
        Toast.makeText(
            this,
            "Kurir Bos sedang berjalan — tunggu sampai selesai dulu.",
            Toast.LENGTH_SHORT
        ).show()
        return true
    }

    private fun returnToHome() {
        // Heat fix (1.3.2-bos) QC M3: going home pauses all
        // WebViews + global JS timers. While the courier (or the
        // Boss instruction send) is driving a WebView, that would
        // freeze the worker's streaming reply mid-run, so stay on
        // the account screen until it finishes. Backgrounding the
        // app still cancels the courier explicitly in onPause.
        if (bossBusyToast()) return
        flushActiveSessionDuration()
        webViewManager.flushAllCookies()
        webViewManager.pauseAllWebViews()
        activeAccountId = null
        // No network probe on every return home (heat/battery);
        // the home LaunchedEffect already refreshes local
        // telemetry, and the manual refresh button still probes.
        refreshTelemetry(probeNetwork = false, checkCookies = true)
    }

    private fun flushActiveSessionDuration() {
        val currentId = activeAccountId ?: return
        if (sessionStartElapsedMs <= 0L) return

        val elapsedSeconds = ((SystemClock.elapsedRealtime() - sessionStartElapsedMs) / 1000L)
            .coerceAtLeast(0L)
        sessionStartElapsedMs = 0L
        if (elapsedSeconds == 0L) return

        val updated = accounts.map { item ->
            if (item.id == currentId) {
                item.copy(totalSessionSeconds = item.totalSessionSeconds + elapsedSeconds)
            } else {
                item
            }
        }
        accounts = updated
        accountRepository.saveAccounts(updated)
    }

    /**
     * Open [account] in the foreground. [silent] is for courier-driven
     * opens: they must NOT inflate openCount / daily opens (those
     * count Ambri's own opens, not the courier moving between chats).
     */
    private fun openAccount(account: MuseAccount, silent: Boolean = false) {
        if (activeAccountId != null && activeAccountId != account.id) {
            flushActiveSessionDuration()
        }

        val nowMs = System.currentTimeMillis()
        val updated = accounts.map { item ->
            if (item.id == account.id) {
                if (silent) {
                    item.copy(status = AccountStatus.ACTIVE, unreadCount = 0)
                } else {
                    item.copy(
                        status = AccountStatus.ACTIVE,
                        lastOpenedText = accountRepository.formatOpenedTimestamp(),
                        openCount = item.openCount + 1,
                        lastOpenedEpochMs = nowMs,
                        unreadCount = 0
                    )
                }
            } else {
                item
            }
        }
        accounts = updated
        accountRepository.saveAccounts(updated)
        if (!silent) {
            accountRepository.recordDailyOpen()
            dailyActivity = accountRepository.loadRecentDailyActivity()
        }
        sessionStartElapsedMs = SystemClock.elapsedRealtime()
        // Wake a cached WebView synchronously (timers were paused
        // globally at home/background) instead of waiting for
        // recomposition; no-op when the view is not warm yet, the
        // attach listener resumes it then.
        webViewManager.resumeActiveWebView(account.id)
        activeAccountId = account.id
        // 1.3.3-bos: NO auto preset instruction on Boss open. The
        // old auto-send filled the Gemini composer on every app
        // run (its sent-flag was memory-only) and the text often
        // sat there unsent, annoying Ambri and risking a generic
        // task reply. The preset is manual-only now ("Kirim
        // instruksi Bos"), and the Motion Graphic template prompt
        // is self-contained.
    }

    private fun createAndOpenAccount(label: String, accentId: String) {
        val nowMs = System.currentTimeMillis()
        val newAccount = MuseAccount(
            id = accountRepository.newProfileId(),
            label = label,
            status = AccountStatus.ACTIVE,
            accentId = accentId,
            lastOpenedText = accountRepository.formatOpenedTimestamp(),
            openCount = 1,
            lastOpenedEpochMs = nowMs
        )
        val updated = accounts + newAccount
        accounts = updated
        accountRepository.saveAccounts(updated)
        accountRepository.recordDailyOpen()
        dailyActivity = accountRepository.loadRecentDailyActivity()
        sessionStartElapsedMs = SystemClock.elapsedRealtime()
        activeAccountId = newAccount.id
    }

    // ------------------------------------------------------------------
    // Tahap 2 — Boss courier run (guided foreground run, see the field
    // comment above). Started only from the "Jalankan tugas Bos" button
    // on the Boss card, and only when the Boss's latest reply actually
    // contains TUGAS lines.
    //
    // Rules enforced here (QC fixes):
    // - A send result of "" / unknown / TIMEOUT is undelivered: the
    //   run does not wait 180s and does not mark it delivered.
    // - No fixed 2s delay: the run waits (up to 15s) for the composer
    //   to be ready before sending.
    // - The summary is only sent when the run was not interrupted,
    //   and pending tasks are only cleared when the summary was
    //   actually sent; otherwise tasks are kept for a later run.
    // - Cleanup always runs, even on cancellation (NonCancellable).
    // - Only Boss + 2 workers: tasks for a 3rd+ worker are reported
    //   undelivered instead of evicting a warm WebView.
    // ------------------------------------------------------------------

    // Only a verified send counts: typed-but-unsent text in the
    // composer is NOT success (live bug 2026-12-13).
    private fun isSendSuccess(result: String): Boolean = result == "SENT"

    /**
     * Manual Boss preset instruction ("Kirim instruksi Bos").
     * 1.3.3-bos: manual only — the old auto-send on Boss open
     * filled the Gemini composer every app run and often never
     * submitted. The Motion Graphic template is self-contained
     * and does not need the preset first.
     */
    private fun sendBossInstruction() {
        sendBossPrompt(
            prompt = MuseAccount.BOSS_PRESET_INSTRUCTION,
            successMessage = "Instruksi Bos terkirim ke Gemini."
        )
    }

    /** Template Motion Graphic: build the full Gemini command in-app. */
    private fun sendMotionGraphicTemplate(
        theme: String,
        durationSeconds: Int,
        callToAction: String
    ) {
        if (theme.isBlank() || callToAction.isBlank()) {
            Toast.makeText(
                this,
                "Isi tema/produk dan teks akhir dulu.",
                Toast.LENGTH_SHORT
            ).show()
            return
        }
        sendBossPrompt(
            prompt = BossTemplates.motionGraphicPrompt(
                theme = theme,
                durationSeconds = durationSeconds,
                callToAction = callToAction
            ),
            successMessage = "Template Motion Graphic terkirim ke Bos — " +
                "tunggu balasan TUGAS-nya, lalu jalankan kurir."
        )
    }

    /**
     * Send one prompt to the Boss (Gemini) chat with the same
     * guards as the courier: foreground only, composer-ready
     * wait, navigation locked while in flight (bossInstruction-
     * InFlight), refuse to append onto text Ambri already typed,
     * and only claim success when the send is verified (composer
     * emptied / Gemini generating), never for merely-typed text.
     */
    private fun sendBossPrompt(prompt: String, successMessage: String) {
        val boss = accounts.firstOrNull { it.isBoss } ?: return
        if (courierRunning || bossInstructionInFlight) {
            Toast.makeText(
                this,
                "Kurir Bos sedang berjalan — tunggu sampai selesai dulu.",
                Toast.LENGTH_SHORT
            ).show()
            return
        }
        bossInstructionInFlight = true
        bossInstructionJob = lifecycleScope.launch {
            try {
                if (activeAccountId != boss.id) openAccount(boss)
                if (!isAppForeground) return@launch
                if (!waitForComposerReady(boss.id, isBoss = true)) {
                    Toast.makeText(
                        this@MainActivity,
                        "Kotak chat Gemini belum siap — coba lagi sebentar lagi.",
                        Toast.LENGTH_SHORT
                    ).show()
                    return@launch
                }
                val existingComposer = readComposerTextSuspend(boss.id, isBoss = true)
                if (existingComposer == null) {
                    Toast.makeText(
                        this@MainActivity,
                        "Kotak chat Gemini belum bisa dibaca — coba lagi sebentar lagi.",
                        Toast.LENGTH_SHORT
                    ).show()
                    return@launch
                }
                if (existingComposer.isNotBlank()) {
                    // Never append onto Ambri's text (including a
                    // leftover unsent preset from 1.3.2). The Boss
                    // chat is open now so he can clear it himself.
                    Toast.makeText(
                        this@MainActivity,
                        "Kotak chat Gemini masih ada teks — hapus dulu, lalu kirim lagi.",
                        Toast.LENGTH_LONG
                    ).show()
                    return@launch
                }
                if (!isAppForeground) return@launch
                val baselineReply = readReplyOrNullSuspend(boss.id, isBoss = true)
                val result = sendPromptVerifiedSuspend(
                    boss.id, prompt, isBoss = true, baselineReply = baselineReply
                )
                when {
                    isSendSuccess(result) -> Toast.makeText(
                        this@MainActivity, successMessage, Toast.LENGTH_LONG
                    ).show()
                    result == "TYPED_NOT_SENT" -> Toast.makeText(
                        this@MainActivity,
                        "Teks sudah terketik di Gemini tapi belum terkirim — " +
                            "tap tombol kirim (panah) di Gemini.",
                        Toast.LENGTH_LONG
                    ).show()
                    result == "COMPOSER_NOT_EMPTY" -> Toast.makeText(
                        this@MainActivity,
                        "Kotak chat Gemini masih ada teks — hapus dulu, lalu kirim lagi.",
                        Toast.LENGTH_LONG
                    ).show()
                    else -> Toast.makeText(
                        this@MainActivity,
                        "Gagal kirim ke Gemini ($result) — buka Bos dan kirim manual.",
                        Toast.LENGTH_LONG
                    ).show()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Toast.makeText(
                    this@MainActivity,
                    "Gagal kirim ke Gemini — buka Bos dan kirim manual.",
                    Toast.LENGTH_LONG
                ).show()
            } finally {
                bossInstructionInFlight = false
            }
        }
    }

    private fun loadDismissedBossReplyFingerprints(): List<String> {
        val raw = getSharedPreferences(BOSS_COURIER_PREFS, Context.MODE_PRIVATE)
            .getString(KEY_DISMISSED_BOSS_REPLIES, null) ?: return emptyList()
        return raw.split("\n").filter { it.isNotBlank() }
    }

    private fun saveDismissedBossReplyFingerprints(): Boolean {
        // commit(), not apply(): the dismissal must survive Ambri
        // closing the app immediately after tapping "Hapus".
        return getSharedPreferences(BOSS_COURIER_PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(
                KEY_DISMISSED_BOSS_REPLIES,
                dismissedBossReplyFingerprints.joinToString("\n")
            )
            .commit()
    }

    /**
     * "Hapus antrean": clear ONLY the pending queue. The source
     * reply fingerprints are persisted as dismissed so the same
     * Gemini replies cannot re-queue after a restart; completed
     * tasks and "Jalankan ulang semua" are left untouched.
     */
    private fun clearBossPendingTasks() {
        if (courierRunning || bossInstructionInFlight) {
            Toast.makeText(this, "Kurir Bos sedang berjalan.", Toast.LENGTH_SHORT).show()
            return
        }
        val clearedCount = bossPendingTasks.size
        if (clearedCount == 0) return
        dismissedBossReplyFingerprints = BossCourier.mergeDismissedFingerprints(
            existing = dismissedBossReplyFingerprints,
            newlyDismissed = bossPendingReplyFingerprints
        )
        val saved = saveDismissedBossReplyFingerprints()
        bossPendingTasks = emptyList()
        bossPendingReplyFingerprints.clear()
        Toast.makeText(
            this,
            if (saved) {
                "Antrean Bos dihapus ($clearedCount tugas)."
            } else {
                "Antrean dihapus, tapi penyimpanan gagal — " +
                    "tugas bisa masuk lagi setelah aplikasi dibuka ulang."
            },
            if (saved) Toast.LENGTH_SHORT else Toast.LENGTH_LONG
        ).show()
    }

    private fun startBossCourierRun(rerunCompleted: Boolean) {
        val boss = accounts.firstOrNull { it.isBoss } ?: return
        if (courierRunning || bossInstructionInFlight) {
            Toast.makeText(this, "Kurir Bos sedang berjalan.", Toast.LENGTH_SHORT).show()
            return
        }
        val workers = accounts.filter { !it.isBoss }
        if (workers.size > 2) {
            Toast.makeText(
                this,
                "Kurir dibatasi ke Boss + 2 pekerja (maks 3 WebView hangat). " +
                    "Tugas untuk pekerja ke-3 ke atas tidak dijalankan.",
                Toast.LENGTH_LONG
            ).show()
        }
        val allowedWorkerLabels = workers.take(2).map { it.label }
        val tasksToRun: List<CourierTask> = if (rerunCompleted) {
            bossPendingTasks + bossCompletedTasks
        } else {
            bossPendingTasks
        }
        if (tasksToRun.isEmpty()) {
            Toast.makeText(
                this,
                "Balasan Bos belum berisi TUGAS. Minta Gemini jawab dengan format TUGAS.",
                Toast.LENGTH_LONG
            ).show()
            return
        }
        courierRunning = true
        courierJob = lifecycleScope.launch {
            // Preflight: the summary must be sendable to Gemini
            // BEFORE workers spend tokens. A leftover draft in the
            // Boss composer would block the summary, keep delivered
            // tasks pending, and a re-run would duplicate them.
            // QC2 B1: preflight is inside try/catch — backgrounding
            // here cancels the job, and courierRunning must never
            // stay true forever (navigation would lock for good).
            try {
                openAccount(boss, silent = true)
                val bossComposerReady = isAppForeground &&
                    waitForComposerReady(boss.id, isBoss = true)
                val bossComposer = if (bossComposerReady) {
                    readComposerTextSuspend(boss.id, isBoss = true)
                } else {
                    null
                }
                if (bossComposer == null || bossComposer.isNotBlank()) {
                    Toast.makeText(
                        this@MainActivity,
                        if (bossComposer == null) {
                            "Kotak chat Gemini belum siap — kurir belum dijalankan."
                        } else {
                            "Kotak chat Gemini masih ada teks — hapus dulu, " +
                                "baru jalankan kurir."
                        },
                        Toast.LENGTH_LONG
                    ).show()
                    courierRunning = false
                    return@launch
                }
            } catch (e: CancellationException) {
                courierRunning = false
                throw e
            } catch (e: Exception) {
                courierRunning = false
                Toast.makeText(
                    this@MainActivity,
                    "Kurir belum bisa mulai — coba lagi sebentar lagi.",
                    Toast.LENGTH_LONG
                ).show()
                return@launch
            }
            val results = mutableListOf<CourierResult>()
            val attempted = mutableListOf<CourierTask>()
            var interrupted = false
            try {
                for (task in tasksToRun) {
                    if (!isActive || !isAppForeground) {
                        interrupted = true
                        break
                    }
                    val workerLabel = BossCourier.resolveWorker(task, workers.map { it.label })
                    val worker = workerLabel?.let { label ->
                        accounts.firstOrNull { !it.isBoss && it.label == label }
                    }
                    if (worker == null || worker.label !in allowedWorkerLabels) {
                        val reason = if (worker == null) {
                            "Pekerja tidak ditemukan: ${task.targetLabel}."
                        } else {
                            "Di luar batas 2 pekerja: ${task.targetLabel}."
                        }
                        results += CourierResult(task = task, resultText = reason, delivered = false)
                        // Unknown worker: deterministic failure, mark
                        // attempted so it is not re-run forever.
                        // Limit-blocked worker: do NOT mark attempted —
                        // it stays pending and may run if a worker slot
                        // frees up.
                        if (worker == null) attempted += task
                        continue
                    }
                    // Open the worker in the foreground (warms its
                    // WebView; Boss + 2 workers = the 3-warm cap) and
                    // send the task once the composer is ready.
                    // QC round 2 N2: do NOT check warmAccountIds
                    // here — openAccount only sets state, the WebView
                    // is created during recomposition, so a check
                    // right after openAccount fires spuriously for
                    // cold workers after restart. The warm check
                    // lives AFTER waitForComposerReady below, which
                    // gives composition time.
                    openAccount(worker, silent = true)
                    if (!isAppForeground) {
                        interrupted = true
                        break
                    }
                    if (!waitForComposerReady(worker.id, isBoss = false)) {
                        results += CourierResult(
                            task = task,
                            resultText = "Kotak chat ${worker.label} belum siap.",
                            delivered = false
                        )
                        attempted += task
                        continue
                    }
                    // QC round 2 N2: warm check AFTER the composer
                    // is ready (composition has happened by now, so
                    // this no longer fires spuriously). Check the
                    // Boss too, not just the worker: if the Boss was
                    // evicted, the summary step would have to reload
                    // Gemini from scratch, so stop the run instead
                    // of burning the wait on a page that is not there.
                    if (worker.id !in webViewManager.warmAccountIds ||
                        boss.id !in webViewManager.warmAccountIds
                    ) {
                        val evicted = if (worker.id !in webViewManager.warmAccountIds) {
                            worker.label
                        } else {
                            "Bos — Gemini"
                        }
                        interrupted = true
                        results += CourierResult(
                            task = task,
                            resultText = "WebView $evicted tidak lagi hangat — kurir dijeda.",
                            delivered = false
                        )
                        attempted += task
                        break
                    }
                    // Snapshot the worker's reply BEFORE sending, so
                    // waitForWorkerReply can only accept a NEW reply.
                    // QC round 2 N8: the baseline is nullable — null
                    // means the baseline read timed out ("no
                    // baseline"), which is different from an empty
                    // chat (""). QC round 3 #13: a null baseline
                    // does NOT accept any non-blank reply — see
                    // waitForWorkerReply, which re-snapshots on
                    // the first poll after the send and only
                    // accepts a change from that snapshot.
                    val baselineReply: String? =
                        readReplyOrNullSuspend(worker.id, isBoss = false)
                    val sendResult = sendPromptVerifiedSuspend(
                        worker.id, task.taskText, isBoss = false,
                        baselineReply = baselineReply
                    )
                    if (!isSendSuccess(sendResult)) {
                        results += CourierResult(
                            task = task,
                            resultText = "Tidak bisa kirim ke ${worker.label} " +
                                "($sendResult — selector UNVERIFIED-LIVE).",
                            delivered = false
                        )
                        attempted += task
                        continue
                    }
                    val reply = waitForWorkerReply(worker.id, baselineReply)
                    results += CourierResult(
                        task = task,
                        resultText = reply.ifBlank { "(pekerja tidak membalas dalam batas waktu)" },
                        delivered = reply.isNotBlank()
                    )
                    attempted += task
                }
            } catch (e: CancellationException) {
                interrupted = true
            } finally {
                // Cleanup must always run, even on cancellation.
                withContext(NonCancellable) {
                    var summarySent = false
                    var summaryResultCode = ""
                    try {
                        if (!interrupted && results.isNotEmpty()) {
                            // QC tahap 3: this finally runs in
                            // NonCancellable, so onPause cancelling
                            // the job cannot stop it. Never wake
                            // the global JS timers or send the
                            // summary while backgrounded; tasks
                            // stay pending and the run can repeat.
                            if (!isAppForeground) {
                                interrupted = true
                            } else {
                                openAccount(boss, silent = true)
                                if (waitForComposerReady(boss.id, isBoss = true) &&
                                    isAppForeground
                                ) {
                                    val summary = BossCourier.buildSummary(results)
                                    val bossBaseline =
                                        readReplyOrNullSuspend(boss.id, isBoss = true)
                                    val summaryResult = sendPromptVerifiedSuspend(
                                        boss.id, summary, isBoss = true,
                                        baselineReply = bossBaseline
                                    )
                                    summaryResultCode = summaryResult
                                    summarySent = isSendSuccess(summaryResult)
                                } else if (!isAppForeground) {
                                    interrupted = true
                                }
                            }
                        }
                    } catch (e: Exception) {
                        summarySent = false
                    } finally {
                        if (summarySent) {
                            // QC round 2 N4: only DELIVERED tasks are
                            // cleared from pending and marked completed.
                            // Failed tasks (send failed, no reply,
                            // worker not found, evicted) stay pending
                            // so Gemini can retry them — without
                            // needing "Jalankan ulang semua", which
                            // would also re-run the successful ones.
                            val deliveredKeys = results
                                .filter { it.delivered }
                                .map { BossCourier.taskKey(it.task) }.toSet()
                            bossPendingTasks = bossPendingTasks.filter {
                                BossCourier.taskKey(it) !in deliveredKeys
                            }
                            if (bossPendingTasks.isEmpty()) {
                                bossPendingReplyFingerprints.clear()
                            }
                            val completedKeys = bossCompletedTasks
                                .map { BossCourier.taskKey(it) }.toSet()
                            bossCompletedTasks = bossCompletedTasks +
                                attempted.filter {
                                    BossCourier.taskKey(it) in deliveredKeys &&
                                        BossCourier.taskKey(it) !in completedKeys
                                }
                            Toast.makeText(
                                this@MainActivity,
                                "Kurir selesai: ${results.count { it.delivered }}/${results.size} tugas terkirim.",
                                Toast.LENGTH_LONG
                            ).show()
                        } else {
                            // Summary was NOT sent: keep every pending
                            // task (attempted ones stay pending too, so
                            // nothing is lost) and say so plainly.
                            if (interrupted) {
                                Toast.makeText(
                                    this@MainActivity,
                                    "Kurir dijeda — tugas yang belum selesai tetap tersimpan.",
                                    Toast.LENGTH_LONG
                                ).show()
                            } else {
                                Toast.makeText(
                                    this@MainActivity,
                                    if (summaryResultCode == "COMPOSER_NOT_EMPTY") {
                                        "Ringkasan belum terkirim: kotak chat Gemini " +
                                            "masih ada teks. Hapus teks itu dulu — " +
                                            "jangan jalankan kurir lagi sebelum bersih."
                                    } else {
                                        "Ringkasan ke Bos gagal dikirim — tugas tetap tersimpan, coba lagi."
                                    },
                                    Toast.LENGTH_LONG
                                ).show()
                            }
                        }
                        courierRunning = false
                    }
                }
            }
        }
    }

    /**
     * Wait (polling, up to 15s) until the chat composer exists in the
     * warm WebView. Replaces the old fixed 2s delay.
     */
    private suspend fun waitForComposerReady(profileId: String, isBoss: Boolean): Boolean {
        val deadlineMs = SystemClock.elapsedRealtime() + 15_000L
        while (SystemClock.elapsedRealtime() < deadlineMs) {
            // QC round 2 N1: this is a plain suspend fun on
            // ComponentActivity (not a CoroutineScope), so bare
            // `isActive` does not compile here — use the current
            // coroutine context instead.
            if (!currentCoroutineContext().isActive) return false
            // Backgrounded mid-wait (incl. the courier summary in
            // NonCancellable): stop polling instead of waking the
            // global JS timers via ensureWebViewAwake.
            if (!isAppForeground) return false
            if (isComposerReadySuspend(profileId, isBoss)) return true
            delay(500L)
        }
        return false
    }

    private suspend fun isComposerReadySuspend(profileId: String, isBoss: Boolean): Boolean =
        withTimeoutOrNull(5_000L) {
            suspendCancellableCoroutine { cont ->
                webViewManager.isComposerReady(profileId, isBoss) { ready ->
                    if (cont.isActive) cont.resume(ready)
                }
            }
        } ?: false

    private suspend fun sendPromptSuspend(
        profileId: String,
        text: String,
        isBoss: Boolean
    ): String = withTimeoutOrNull(10_000L) {
        suspendCancellableCoroutine { cont ->
            webViewManager.sendPrompt(profileId, text, isBoss) { result ->
                if (cont.isActive) cont.resume(result)
            }
        }
    } ?: "TIMEOUT"

    private suspend fun readComposerTextSuspend(
        profileId: String,
        isBoss: Boolean
    ): String? = withTimeoutOrNull(5_000L) {
        suspendCancellableCoroutine { cont ->
            webViewManager.readComposerText(profileId, isBoss) { text ->
                if (cont.isActive) cont.resume(text)
            }
        }
    }

    private suspend fun clickSendButtonSuspend(
        profileId: String,
        isBoss: Boolean
    ): String = withTimeoutOrNull(5_000L) {
        suspendCancellableCoroutine { cont ->
            webViewManager.clickSendButton(profileId, isBoss) { result ->
                if (cont.isActive) cont.resume(result)
            }
        }
    } ?: "TIMEOUT"

    /**
     * Type [text] and only report "SENT" when the submit is
     * verified: the composer emptied, the site is generating, or
     * a new reply appeared. Typed-but-unsent text (live bug
     * 2026-12-13: Gemini's Indonesian "Kirim pesan" button was
     * missed by the old selector and synthetic Enter did not
     * submit) retries the send-button click, then reports
     * "TYPED_NOT_SENT" honestly instead of claiming success.
     * Refuses to type onto a non-empty composer
     * ("COMPOSER_NOT_EMPTY") so Ambri's draft is never merged.
     * Never polls while backgrounded (would wake JS timers).
     */
    private suspend fun sendPromptVerifiedSuspend(
        profileId: String,
        text: String,
        isBoss: Boolean,
        baselineReply: String? = null
    ): String {
        if (!isAppForeground) return "NOT_SENT_BACKGROUND"
        val composerBefore = readComposerTextSuspend(profileId, isBoss)
            ?: return "NO_INPUT"
        if (composerBefore.isNotBlank()) return "COMPOSER_NOT_EMPTY"
        // Baseline generating state: generation that was already
        // running (or unknown) can never prove THIS send submitted.
        val wasGenerating = isGeneratingStateSuspend(profileId, isBoss)

        val typed = sendPromptSuspend(profileId, text, isBoss)
        if (typed == "NO_INPUT" || typed == "NO_WEBVIEW" ||
            typed == "COMPOSER_NOT_EMPTY"
        ) {
            return typed
        }
        // TIMEOUT / "" (JS error) may still have typed+clicked
        // late; the proof rules below decide, never the code alone.
        val sentProbe = text.trim().replace(Regex("\\s+"), " ").take(60)
        var typedConfirmed = false
        val deadlineMs = SystemClock.elapsedRealtime() + 8_000L
        var clickRetries = 0
        var lastClickMs = SystemClock.elapsedRealtime()
        var firstPoll = true
        while (SystemClock.elapsedRealtime() < deadlineMs) {
            if (!currentCoroutineContext().isActive) return "TYPED_NOT_SENT"
            if (!isAppForeground) return "TYPED_NOT_SENT"
            delay(if (firstPoll) 150L else 500L)
            firstPoll = false
            if (!isAppForeground) return "TYPED_NOT_SENT"
            val composer = readComposerTextSuspend(profileId, isBoss)
            val composerNormalised = composer
                ?.trim()?.replace(Regex("\\s+"), " ").orEmpty()
            if (composerNormalised.isNotEmpty() &&
                sentProbe.isNotEmpty() &&
                composerNormalised.contains(sentProbe)
            ) {
                // The text really landed in the composer.
                typedConfirmed = true
            }
            if (composer != null && composer.isBlank()) {
                // Empty composer is proof only with corroboration:
                // text was seen typed, or generation/reply newly
                // started. Empty alone could be a rejected insert.
                if (typedConfirmed) return "SENT"
                if (!isAppForeground) return "TYPED_NOT_SENT"
                if (wasGenerating == false &&
                    isGeneratingStateSuspend(profileId, isBoss) == true
                ) {
                    return "SENT"
                }
                if (wasGenerating == false && baselineReply != null) {
                    if (!isAppForeground) return "TYPED_NOT_SENT"
                    val reply = readReplyOrNullSuspend(profileId, isBoss)
                    if (!reply.isNullOrBlank() && reply != baselineReply) {
                        return "SENT"
                    }
                }
                // Keep waiting: generation may start a beat later.
            }
            // While our text still sits in the composer, generating
            // or a changing old reply proves nothing about THIS send.
            val nowMs = SystemClock.elapsedRealtime()
            if (typedConfirmed &&
                composerNormalised.contains(sentProbe) &&
                clickRetries < 2 && nowMs - lastClickMs >= 1_500L &&
                isAppForeground
            ) {
                clickRetries++
                lastClickMs = nowMs
                clickSendButtonSuspend(profileId, isBoss)
            }
        }
        if (!isAppForeground) return "TYPED_NOT_SENT"
        val finalComposer = readComposerTextSuspend(profileId, isBoss)
        return when {
            finalComposer != null && finalComposer.isBlank() && typedConfirmed ->
                "SENT"
            finalComposer != null && finalComposer.isNotBlank() ->
                "TYPED_NOT_SENT"
            else -> "UNKNOWN_SEND_RESULT"
        }
    }

    /** Generating state, or null when unknown (never proof of send). */
    private suspend fun isGeneratingStateSuspend(
        profileId: String,
        isBoss: Boolean
    ): Boolean? = withTimeoutOrNull(5_000L) {
        suspendCancellableCoroutine { cont ->
            webViewManager.isGeneratingState(profileId, isBoss) { generating ->
                if (cont.isActive) cont.resume(generating)
            }
        }
    }

    private suspend fun readReplySuspend(profileId: String, isBoss: Boolean): String =
        readReplyOrNullSuspend(profileId, isBoss) ?: ""

    /**
     * Nullable reply read: null means the JS callback never fired
     * within 10s (timeout), "" means the page answered with an
     * empty reply. QC round 2 N8: the courier needs the
     * distinction — a timed-out baseline must be treated as "no
     * baseline", not as an empty baseline, or the stale-accept
     * window reopens.
     */
    private suspend fun readReplyOrNullSuspend(profileId: String, isBoss: Boolean): String? =
        withTimeoutOrNull(10_000L) {
            suspendCancellableCoroutine { cont ->
                webViewManager.readLastReplyText(profileId, isBoss) { text ->
                    if (cont.isActive) cont.resume(text)
                }
            }
        }

    private suspend fun isGeneratingSuspend(profileId: String, isBoss: Boolean): Boolean =
        withTimeoutOrNull(10_000L) {
            suspendCancellableCoroutine { cont ->
                webViewManager.isGenerating(profileId, isBoss) { generating ->
                    if (cont.isActive) cont.resume(generating)
                }
            }
        } ?: true

    /**
     * Poll the worker's latest reply until a NEW reply (different
     * from [baseline], the reply snapshot taken before the task was
     * sent) stops changing and the site no longer shows a stop
     * button, or the 180s cap is hit. Returns "" on timeout — the
     * caller reports it as undelivered and never returns stale text
     * as if it were the answer to this task.
     *
     * QC round 2 N8 (old rule, superseded by #13 below): [baseline]
     * is null when the baseline read timed out ("no baseline") —
     * then ANY non-blank reply was accepted, because there was no
     * stale text to mistake it for, and a timed-out baseline was
     * no longer confused with an empty chat (""). QC round 3 #13: that rule had a
     * stale-accept window — a null baseline plus an old reply
     * still on screen plus a missed stop button meant the old
     * reply was stable across 2 polls and returned as success.
     * So a null baseline is now re-snapshotted on the first
     * poll AFTER the send (see below): the first text seen
     * after sending becomes the baseline, and only a CHANGE
     * from it is accepted. Trade-off, same as the known
     * residual limit: if the worker already replied within
     * the first 2 s poll, that new reply is seeded as the
     * baseline and the run times out instead of returning
     * stale text — a false timeout, not a false success.
     * Known residual limit: if the baseline
     * is a real non-empty reply and the worker answers with
     * EXACTLY the same text, the two cannot be told apart by
     * text alone, so that reply still times out instead of
     * being returned as stale text — a false timeout, not a
     * false success.
     */
    private suspend fun waitForWorkerReply(workerId: String, baseline: String?): String {
        // QC round 3 #13 (null-baseline rule): when the pre-send
        // baseline timed out (null), there is no trusted snapshot
        // of the old reply, so the first text observed AFTER the
        // send is seeded as the baseline and is never accepted
        // itself — only a later change from it counts as the new
        // reply. A non-null baseline keeps the old behaviour.
        var postSendBaseline: String? = baseline
        var postSendSeeded: Boolean = baseline != null
        var lastText = baseline ?: ""
        var stablePolls = 0
        val deadlineMs = SystemClock.elapsedRealtime() + 180_000L
        while (SystemClock.elapsedRealtime() < deadlineMs) {
            // QC round 2 N1: plain suspend fun — see
            // waitForComposerReady for why bare `isActive` is wrong here.
            if (!currentCoroutineContext().isActive) return ""
            delay(2000L)
            val text = readReplySuspend(workerId, isBoss = false)
            val generating = isGeneratingSuspend(workerId, isBoss = false)
            if (!postSendSeeded) {
                postSendBaseline = text
                postSendSeeded = true
                lastText = text
                stablePolls = 0
                continue
            }
            val isNewReply = text.isNotBlank() &&
                (postSendBaseline.isNullOrEmpty() || text != postSendBaseline)
            if (isNewReply && !generating) {
                if (text == lastText) {
                    stablePolls++
                    if (stablePolls >= 2) return text
                } else {
                    stablePolls = 0
                }
            } else {
                stablePolls = 0
            }
            lastText = text
        }
        return ""
    }

    private fun renameAccount(account: MuseAccount, newLabel: String) {
        // Boss rename is blocked: the courier matches workers by
        // label, and the Boss slot must stay "Bos — Gemini".
        if (account.isBoss) {
            Toast.makeText(this, "Nama Profil Bos tidak bisa diubah.", Toast.LENGTH_SHORT).show()
            return
        }
        val cleanLabel = newLabel.trim()
        if (cleanLabel.isEmpty()) return
        // QC round 2 item 15: a worker must not take the Boss
        // label — the courier and the preset instruction treat
        // "Bos — Gemini" as the single Boss slot, so a worker
        // with that label would be mistaken for the Boss.
        if (BossCourier.normalizeLabel(cleanLabel) ==
            BossCourier.normalizeLabel("Bos — Gemini")
        ) {
            Toast.makeText(
                this,
                "Nama \"Bos — Gemini\" khusus untuk Profil Bos.",
                Toast.LENGTH_SHORT
            ).show()
            return
        }
        // No duplicate worker labels: the courier resolves UNTUK by
        // label, so two workers with the same label would be ambiguous.
        val duplicate = accounts.any {
            it.id != account.id && !it.isBoss &&
                BossCourier.normalizeLabel(it.label) == BossCourier.normalizeLabel(cleanLabel)
        }
        if (duplicate) {
            Toast.makeText(
                this,
                "Nama \"$cleanLabel\" sudah dipakai pekerja lain.",
                Toast.LENGTH_SHORT
            ).show()
            return
        }
        val updated = accounts.map { item ->
            if (item.id == account.id) item.copy(label = cleanLabel) else item
        }
        accounts = updated
        accountRepository.saveAccounts(updated)
    }

    private fun resetAccountSession(account: MuseAccount) {
        if (activeAccountId == account.id) {
            flushActiveSessionDuration()
            activeAccountId = null
        }
        webViewManager.resetOrDeleteProfile(account.id)
        warmAccountIds = webViewManager.warmAccountIds
        val updated = accounts.map { item ->
            if (item.id == account.id) {
                item.copy(
                    status = AccountStatus.NEW,
                    lastOpenedText = "Sesi direset",
                    usageQuota = null
                )
            } else {
                item
            }
        }
        accounts = updated
        accountRepository.saveAccounts(updated)
        refreshTelemetry(probeNetwork = false, checkCookies = true)
    }

    private fun handleUsageCaptured(
        accountId: String,
        captured: MuseUsageQuota,
        showToast: Boolean
    ) {
        val target = accounts.firstOrNull { it.id == accountId } ?: return
        val normalized = captured.copy(syncedAtText = accountRepository.formatSyncTimestamp())
        val previous = target.usageQuota
        val valuesChanged = previous == null ||
            previous.planName != normalized.planName ||
            previous.weeklyUsedPercent != normalized.weeklyUsedPercent ||
            previous.weeklyResetText != normalized.weeklyResetText ||
            previous.additionalUsedPercent != normalized.additionalUsedPercent ||
            previous.additionalLeftText != normalized.additionalLeftText ||
            previous.additionalPermanent != normalized.additionalPermanent

        val updated = accounts.map { item ->
            if (item.id == accountId) item.copy(usageQuota = normalized) else item
        }
        accounts = updated
        accountRepository.saveAccounts(updated)

        if (showToast) {
            val parts = buildList {
                normalized.weeklyUsedPercent?.let { add("Weekly $it%") }
                normalized.additionalUsedPercent?.let { add("Extra $it%") }
            }.joinToString(" • ")
            val suffix = if (parts.isNotEmpty()) ": $parts" else ""
            Toast.makeText(
                this,
                "Kuota ${target.label} tersimpan$suffix",
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    private fun deleteAccount(account: MuseAccount) {
        // Tahap 1 — Boss: the single Boss slot cannot be deleted
        // (reset its session from its card menu instead).
        if (account.isBoss) {
            Toast.makeText(this, "Profil Bos tidak bisa dihapus.", Toast.LENGTH_SHORT).show()
            return
        }
        if (activeAccountId == account.id) {
            sessionStartElapsedMs = 0L
            activeAccountId = null
        }
        webViewManager.resetOrDeleteProfile(account.id)
        warmAccountIds = webViewManager.warmAccountIds
        val updated = accounts.filterNot { it.id == account.id }
        accounts = updated
        accountRepository.saveAccounts(updated)
        refreshTelemetry(probeNetwork = false, checkCookies = true)
    }

    private fun closeWarmTab(account: MuseAccount) {
        webViewManager.destroyWebView(account.id, clearCache = false)
        warmAccountIds = webViewManager.warmAccountIds
        refreshTelemetry(probeNetwork = false, checkCookies = false)
    }

    private fun closeAllWarmTabs() {
        webViewManager.destroyAll()
        warmAccountIds = webViewManager.warmAccountIds
        refreshTelemetry(probeNetwork = false, checkCookies = false)
    }

    private fun launchFileChooser(
        filePathCallback: ValueCallback<Array<Uri>>,
        fileChooserParams: WebChromeClient.FileChooserParams
    ): Boolean {
        pendingFileCallback?.onReceiveValue(null)
        pendingFileCallback = filePathCallback

        val intent = runCatching {
            fileChooserParams.createIntent().apply {
                if (fileChooserParams.mode == WebChromeClient.FileChooserParams.MODE_OPEN_MULTIPLE) {
                    putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
                }
            }
        }.getOrElse {
            pendingFileCallback = null
            filePathCallback.onReceiveValue(null)
            return false
        }

        return runCatching {
            fileChooserLauncher.launch(intent)
            true
        }.getOrElse {
            pendingFileCallback = null
            filePathCallback.onReceiveValue(null)
            false
        }
    }

    private fun parseFileChooserResult(resultCode: Int, data: Intent?): Array<Uri>? {
        if (resultCode != Activity.RESULT_OK || data == null) return null

        val clipData = data.clipData
        if (clipData != null && clipData.itemCount > 0) {
            return Array(clipData.itemCount) { index ->
                clipData.getItemAt(index).uri
            }
        }
        return WebChromeClient.FileChooserParams.parseResult(resultCode, data)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleNotificationIntent(intent)
    }

    private fun handleNotificationIntent(intent: Intent?) {
        val targetAccountId = intent?.getStringExtra(MuseNotificationHelper.EXTRA_ACCOUNT_ID) ?: return
        val target = accounts.firstOrNull { it.id == targetAccountId } ?: return
        if (bossBusyToast()) return
        openAccount(target)
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    private fun updateAccountField(accountId: String, transform: (MuseAccount) -> MuseAccount) {
        val updated = accounts.map { if (it.id == accountId) transform(it) else it }
        accounts = updated
        accountRepository.saveAccounts(updated)
    }

    override fun onDestroy() {
        courierJob?.cancel()
        flushActiveSessionDuration()
        pendingFileCallback?.onReceiveValue(null)
        pendingFileCallback = null
        webViewManager.destroyAll()
        super.onDestroy()
    }
}
