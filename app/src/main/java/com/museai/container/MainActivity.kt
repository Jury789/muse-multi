package com.museai.container

import android.Manifest
import android.app.Activity
import android.app.DownloadManager
import android.net.Uri as AndroidUri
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
import com.museai.container.ui.CourierStage
import com.museai.container.ui.CourierTaskStatus
import com.museai.container.ui.CourierTaskUiState
import com.museai.container.ui.CourierResultLink
import com.museai.container.ui.CourierUiState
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
import org.json.JSONArray
import org.json.JSONObject
import kotlin.coroutines.resume

// "Hapus antrean" persistence: fingerprints of Boss replies whose
// queued tasks Ambri cleared, so the observer re-emitting the same
// pre-existing Gemini reply after a restart cannot re-queue them.
private const val BOSS_COURIER_PREFS = "boss_courier"
private const val KEY_DISMISSED_BOSS_REPLIES = "dismissed_reply_fingerprints"
private const val KEY_STASHED_SUMMARY = "stashed_summary_results"
private const val KEY_COMPLETED_TASKS = "completed_courier_tasks"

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
    // 1.3.4-bos — structured monitor-panel state. Survives the
    // run (completed/failed/cancelled stay visible until Ambri
    // dismisses the panel or starts another run/prompt).
    private var courierUiState by mutableStateOf<CourierUiState?>(null)
    private var courierCancelRequested = false
    private var courierInterruptedByBackground = false
    // Profiles the courier/prompt is driving; mirrored into
    // MuseWebViewManager.keepAwakeAccountIds so they are never
    // paused while Ambri monitors from home.
    private var drivenAccountIds by mutableStateOf<Set<String>>(emptySet())
    // Delivered worker results whose summary could not be sent
    // (background/cancel): stashed so the next run sends them in
    // its summary instead of re-running those workers.
    private var stashedSummaryResults: List<CourierResult> = emptyList()
        set(value) {
            field = value
            stashedSummaryCount = value.size
        }
    private var stashedSummaryCount by mutableIntStateOf(0)
    private var homeRestJob: Job? = null
    // Profiles whose WebView was borrowed to show a result link;
    // restored to their target URL before the next driven use.
    private val displacedAccountIds = mutableSetOf<String>()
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
        loadPersistedCourierMemory()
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
                        bossStashedSummaryCount = stashedSummaryCount,
                        courierRunning = courierRunning,
                        bossPromptInFlight = bossInstructionInFlight,
                        courierUiState = courierUiState,
                        onCancelCourier = { cancelCourierOrPrompt() },
                        onDismissCourierPanel = {
                            if (!courierRunning && !bossInstructionInFlight) {
                                courierUiState = null
                            }
                        },
                        onViewCourierProfile = { viewCourierProfile() },
                        onBossBusyAction = { bossBusyToast() },
                        onOpenResultUrl = { url, accountId ->
                            openResultUrl(url, accountId)
                        },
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
                        onOpenAccount = { target -> manualOpenAccount(target) },
                        onRunBossCourier = { startBossCourierRun(rerunCompleted = false) },
                        onRunBossCourierRerun = { startBossCourierRun(rerunCompleted = true) },
                        onClearBossPendingTasks = { clearBossPendingTasks() },
                        onSendBossInstruction = { sendBossInstruction() },
                        onSendMotionGraphicTemplate = { theme, duration, cta ->
                            sendMotionGraphicTemplate(theme, duration, cta)
                        },
                        onAddAccountClick = { if (!bossBusyToast()) showAddSheet = true },
                        onRenameAccount = { target, newLabel -> if (!bossBusyToast()) renameAccount(target, newLabel) },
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
                            registerAccountCallbacks(account)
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
                            manualOpenAccount(nextAccount)
                        },
                        navigationLocked = courierRunning || bossInstructionInFlight,
                        onNavigationLocked = { bossBusyToast() },
                        keepWebViewAwake = activeAccount.id in drivenAccountIds,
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
        if (courierRunning) {
            courierInterruptedByBackground = true
            courierJob?.cancel()
        }
        // Same for the Boss instruction send: without this its
        // composer polling would wake the global JS timers again
        // and could send while the app is in the background.
        if (bossInstructionInFlight) {
            courierInterruptedByBackground = true
            bossInstructionJob?.cancel()
        }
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
     * True (with a toast) for DANGEROUS actions while the courier
     * or Boss prompt send is driving a WebView: delete/reset/
     * close/rename/add profile, clear queue, second run, manual
     * instruction/template. Navigation itself is no longer
     * trapped (1.3.4-bos): Back/home is always allowed and the
     * home panel monitors the run; only opening a DIFFERENT
     * profile is refused (manualOpenAccount), so nothing pauses
     * or fights the driven WebView/composer mid-run.
     */
    private fun bossBusyToast(): Boolean {
        if (!courierRunning && !bossInstructionInFlight) return false
        Toast.makeText(
            this,
            "Kurir Bos sedang berjalan — pantau atau batalkan dari " +
                "panel Kurir Bos di halaman utama.",
            Toast.LENGTH_LONG
        ).show()
        return true
    }

    /** Manual profile open, safe while the courier runs. */
    private fun manualOpenAccount(target: MuseAccount) {
        if (courierRunning || bossInstructionInFlight) {
            val drivenId = courierUiState?.activeAccountId
            if (target.id == drivenId) {
                openAccount(target)
            } else {
                val drivenLabel = courierUiState?.activeAccountLabel
                    ?: "profil lain"
                Toast.makeText(
                    this,
                    "Kurir sedang mengerjakan $drivenLabel — pantau dari " +
                        "panel Kurir Bos, atau tap Lihat profil.",
                    Toast.LENGTH_LONG
                ).show()
            }
            return
        }
        openAccount(target)
    }

    /**
     * Open a result link from the monitor panel without leaving
     * the app (external-app links are blocked on Ambri's phone):
     * video files go through DownloadManager, other links load
     * in the Boss WebView.
     */
    private fun openResultUrl(url: String, accountId: String? = null) {
        val lowerPath = url.lowercase()
            .substringBefore("?")
            .substringBefore("#")
        val isVideo = lowerPath.endsWith(".mp4") ||
            lowerPath.endsWith(".webm")
        if (isVideo) {
            val fileName = url.substringBefore("?")
                .substringAfterLast("/")
                .ifBlank { "hasil-motion-graphic.mp4" }
            val request = DownloadManager.Request(AndroidUri.parse(url))
                .setTitle(fileName)
                .apply {
                    // Result links may need the worker session:
                    // carry profile cookies + UA like the in-page
                    // download path does.
                    webViewManager.cookieHeaderForUrl(url, accountId)?.let { cookie ->
                        addRequestHeader("Cookie", cookie)
                    }
                    webViewManager.warmUserAgent()?.let { userAgent ->
                        addRequestHeader("User-Agent", userAgent)
                    }
                }
                .setDescription("Mengunduh hasil motion graphic")
                .setNotificationVisibility(
                    DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED
                )
                .setDestinationInExternalPublicDir(
                    android.os.Environment.DIRECTORY_DOWNLOADS,
                    fileName
                )
            val manager = getSystemService(
                Context.DOWNLOAD_SERVICE
            ) as? DownloadManager
            if (manager == null) {
                Toast.makeText(
                    this,
                    "Pengunduh tidak tersedia — buka link dari chat pekerja.",
                    Toast.LENGTH_LONG
                ).show()
                return
            }
            runCatching { manager.enqueue(request) }
                .onSuccess {
                    Toast.makeText(
                        this,
                        "Mengunduh $fileName — cek notifikasi unduhan.",
                        Toast.LENGTH_LONG
                    ).show()
                }
                .onFailure {
                    Toast.makeText(
                        this,
                        "Gagal mulai unduhan — buka link dari chat pekerja.",
                        Toast.LENGTH_LONG
                    ).show()
                }
            return
        }
        val boss = accounts.firstOrNull { it.isBoss }
        if (boss == null) {
            Toast.makeText(
                this,
                "Profil Bos tidak ditemukan untuk membuka link hasil.",
                Toast.LENGTH_LONG
            ).show()
            return
        }
        if (courierRunning || bossInstructionInFlight) {
            Toast.makeText(
                this,
                "Kurir masih berjalan — link hasil bisa dibuka " +
                    "setelah selesai, atau tap Lihat profil.",
                Toast.LENGTH_LONG
            ).show()
            return
        }
        ensureDrivenWebView(boss)
        displacedAccountIds += boss.id
        openAccount(boss)
        webViewManager.loadUrlInProfile(boss.id, url)
    }

    private fun viewCourierProfile() {
        val drivenId = courierUiState?.activeAccountId ?: return
        val target = accounts.firstOrNull { it.id == drivenId } ?: return
        openAccount(target)
    }

    private fun updateDrivenAccountIds(ids: Set<String>) {
        drivenAccountIds = ids
        webViewManager.keepAwakeAccountIds = ids
        if (ids.isEmpty()) {
            webViewManager.evictProtectedAccountIds = emptySet()
        }
    }

    /**
     * Narrow keep-awake to ONLY the profile being driven now;
     * pause the previous stage's profile (unless Ambri is
     * looking at it) so three warm pages do not all run timers
     * for the whole courier run (heat).
     */
    private fun setActiveDrivenAccount(account: MuseAccount) {
        drivenAccountIds.forEach { previousId ->
            if (previousId != account.id && previousId != activeAccountId) {
                webViewManager.pauseWebView(previousId)
            }
        }
        updateDrivenAccountIds(setOf(account.id))
    }

    /**
     * After a run/prompt ends on the home panel, give Gemini a
     * short grace window to finish its reply (so TUGAS lines can
     * queue), then pause every WebView + timers. Without this,
     * finishing at home left all warm pages awake forever (heat
     * regression). Opening a profile cancels the rest via the
     * activeAccountId check; returning home later pauses at once.
     */
    private fun scheduleHomeWebViewRest() {
        homeRestJob?.cancel()
        if (activeAccountId != null) {
            // Ambri is watching a profile: pause the others only,
            // never global timers under the visible page.
            webViewManager.pauseOtherWebViews(exceptId = activeAccountId)
            return
        }
        homeRestJob = lifecycleScope.launch {
            // Grace window, extended while Gemini is still
            // generating its reply (template replies can take
            // well over 45s; pausing mid-reply would stop TUGAS
            // from ever queueing). Bounded at ~10 minutes.
            var waitedMs = 0L
            while (waitedMs < 600_000L) {
                delay(15_000L)
                waitedMs += 15_000L
                if (!isAppForeground || activeAccountId != null ||
                    courierRunning || bossInstructionInFlight
                ) {
                    return@launch
                }
                if (waitedMs < 45_000L) continue
                val boss = accounts.firstOrNull { it.isBoss }
                val generating = boss?.let {
                    isGeneratingStateSuspend(it.id, isBoss = true)
                }
                if (generating == false) break
            }
            if (isAppForeground && activeAccountId == null &&
                !courierRunning && !bossInstructionInFlight
            ) {
                webViewManager.pauseAllWebViews()
            }
        }
    }

    private fun updateCourierUiState(
        stage: CourierStage,
        message: String,
        tasks: List<CourierTaskUiState>? = null,
        activeAccount: MuseAccount? = null,
        running: Boolean = true,
        canCancel: Boolean = true
    ) {
        val previous = courierUiState
        courierUiState = CourierUiState(
            stage = stage,
            message = message,
            tasks = tasks ?: previous?.tasks ?: emptyList(),
            startedAtElapsedMs = previous?.startedAtElapsedMs
                ?: SystemClock.elapsedRealtime(),
            finishedAtElapsedMs = if (running) null
                else SystemClock.elapsedRealtime(),
            activeAccountId = activeAccount?.id ?: previous?.activeAccountId,
            activeAccountLabel = activeAccount?.label
                ?: previous?.activeAccountLabel,
            running = running,
            canCancel = canCancel && running,
            resultLinks = previous?.resultLinks ?: emptyList()
        )
    }

    private fun addCourierResultUrls(
        urls: List<String>,
        accountId: String? = null
    ) {
        if (urls.isEmpty()) return
        val previous = courierUiState ?: return
        val merged = (urls.map { CourierResultLink(it, accountId) } +
            previous.resultLinks)
            .distinctBy { it.url }
            .take(3)
        courierUiState = previous.copy(resultLinks = merged)
    }

    private fun updateCourierTaskUi(
        index: Int,
        status: CourierTaskStatus,
        detail: String = "",
        workerLabel: String? = null
    ) {
        val previous = courierUiState ?: return
        val updatedTasks = previous.tasks.mapIndexed { i, task ->
            if (i == index) {
                task.copy(
                    status = status,
                    detail = detail,
                    workerLabel = workerLabel ?: task.workerLabel
                )
            } else {
                task
            }
        }
        courierUiState = previous.copy(tasks = updatedTasks)
    }

    /** Cancel button on the monitor panel (courier or Boss prompt). */
    private fun cancelCourierOrPrompt() {
        if (courierCancelRequested) return
        if (!courierRunning && !bossInstructionInFlight) return
        // Dialog may have stayed open into the summary stage,
        // where cancelling no longer applies.
        if (courierUiState?.canCancel == false) return
        courierCancelRequested = true
        updateCourierUiState(
            stage = CourierStage.CANCELLING,
            message = if (bossInstructionInFlight) {
                "Membatalkan pengiriman ke Gemini di titik aman berikutnya."
            } else {
                "Membatalkan di titik aman berikutnya — tugas yang " +
                    "belum selesai tetap antre."
            },
            canCancel = false
        )
        courierJob?.cancel()
        bossInstructionJob?.cancel()
    }

    private fun returnToHome() {
        flushActiveSessionDuration()
        webViewManager.flushAllCookies()
        if (courierRunning || bossInstructionInFlight) {
            // 1.3.4-bos: Ambri may monitor from home. Do NOT
            // pauseAllWebViews here — pauseTimers is global and
            // would freeze the driven worker/Boss mid-run. The
            // driven profiles stay awake via keepAwakeAccountIds;
            // full pause happens when nothing runs, or on app
            // background (onPause cancels the run first).
            activeAccountId = null
            refreshTelemetry(probeNetwork = false, checkCookies = true)
            return
        }
        val finishedRecently = courierUiState?.finishedAtElapsedMs?.let {
            SystemClock.elapsedRealtime() - it < 600_000L
        } == true
        activeAccountId = null
        if (finishedRecently) {
            // Gemini may still be writing its reply; rest after
            // it finishes generating instead of freezing it now.
            scheduleHomeWebViewRest()
        } else {
            webViewManager.pauseAllWebViews()
        }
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
    private fun registerAccountCallbacks(account: MuseAccount) {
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
    }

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

    /**
     * 1.3.4-bos — make sure the courier-driven profile has a warm,
     * awake WebView WITHOUT forcing it on screen. A cold profile
     * (after restart) is created detached and loaded; Ambri stays
     * on the home panel unless he taps "Lihat profil".
     */
    private fun ensureDrivenWebView(account: MuseAccount) {
        registerAccountCallbacks(account)
        if (account.id in webViewManager.warmAccountIds) {
            webViewManager.resumeCourierWebView(account.id)
            if (displacedAccountIds.remove(account.id)) {
                // Borrowed for a result link earlier: go back to
                // the chat page before preflight looks for the
                // composer.
                webViewManager.loadUrlInProfile(account.id, account.targetUrl)
            }
            return
        }
        val webView = webViewManager.getOrCreateWebView(
            context = this,
            account = account,
            onProgressChanged = {},
            onUsageCaptured = { captured, isManual ->
                handleUsageCaptured(account.id, captured, showToast = isManual)
            },
            onUsageSyncFailed = {},
            onRendererGone = {
                warmAccountIds = webViewManager.warmAccountIds
                if (activeAccountId == account.id) {
                    webViewRenderEpoch++
                }
            },
            onShowFileChooser = ::launchFileChooser
        )
        warmAccountIds = webViewManager.warmAccountIds
        displacedAccountIds.remove(account.id)
        if (isAppForeground &&
            (webView.url.isNullOrBlank() || webView.url == "about:blank")
        ) {
            webView.loadUrl(account.targetUrl)
        }
        webViewManager.resumeCourierWebView(account.id)
    }

    /**
     * Courier move to [account]: if Ambri is watching a profile,
     * follow him to the next driven profile (guided run); if he
     * is on the home panel, stay there and drive off-screen.
     */
    private fun openDrivenAccount(account: MuseAccount) {
        setActiveDrivenAccount(account)
        ensureDrivenWebView(account)
        if (activeAccountId != null && activeAccountId != account.id) {
            openAccount(account, silent = true)
        }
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
     * wait, refuse to append onto text Ambri already typed, and
     * only claim success when the send is verified (composer
     * emptied / Gemini generating), never for merely-typed text.
     * 1.3.4-bos: shown on the home monitor panel; Ambri may go
     * home while it sends, or cancel from the panel.
     */
    private fun sendBossPrompt(prompt: String, successMessage: String) {
        val boss = accounts.firstOrNull { it.isBoss } ?: return
        if (courierRunning || bossInstructionInFlight) {
            bossBusyToast()
            return
        }
        bossInstructionInFlight = true
        courierCancelRequested = false
        courierInterruptedByBackground = false
        courierUiState = null
        updateDrivenAccountIds(setOf(boss.id))
        updateCourierUiState(
            stage = CourierStage.SENDING_BOSS_PROMPT,
            message = "Mengirim perintah ke Gemini — boleh pantau " +
                "dari halaman utama.",
            tasks = emptyList(),
            activeAccount = boss
        )
        bossInstructionJob = lifecycleScope.launch {
            var promptDelivered = false
            var promptFailureMessage: String? = null
            try {
                openDrivenAccount(boss)
                if (!isAppForeground) return@launch
                if (!waitForComposerReady(boss.id, isBoss = true)) {
                    promptFailureMessage =
                        "Kotak chat Gemini belum siap — coba lagi sebentar lagi."
                    Toast.makeText(
                        this@MainActivity,
                        "Kotak chat Gemini belum siap — coba lagi sebentar lagi.",
                        Toast.LENGTH_SHORT
                    ).show()
                    return@launch
                }
                val existingComposer = readComposerTextSuspend(boss.id, isBoss = true)
                if (existingComposer == null) {
                    promptFailureMessage =
                        "Kotak chat Gemini belum bisa dibaca — coba lagi sebentar lagi."
                    Toast.makeText(
                        this@MainActivity,
                        "Kotak chat Gemini belum bisa dibaca — coba lagi sebentar lagi.",
                        Toast.LENGTH_SHORT
                    ).show()
                    return@launch
                }
                if (existingComposer.isNotBlank()) {
                    // Never append onto Ambri's text (including a
                    // leftover unsent preset from 1.3.2). Open the
                    // Boss chat so he can clear it himself.
                    promptFailureMessage =
                        "Kotak chat Gemini masih ada teks — tap Lihat profil, hapus dulu, lalu kirim lagi."
                    Toast.makeText(
                        this@MainActivity,
                        "Kotak chat Gemini masih ada teks — tap Lihat profil, hapus dulu, lalu kirim lagi.",
                        Toast.LENGTH_LONG
                    ).show()
                    return@launch
                }
                if (!isAppForeground) return@launch
                val baselineReply = readReplyOrNullSuspend(boss.id, isBoss = true)
                // Shield the verified send: cancelling mid-send
                // must not leave a possibly-sent prompt reported
                // as cancelled (duplicate on re-send). Cancel
                // applies before/after this point instead.
                val result = withContext(NonCancellable) {
                    sendPromptVerifiedSuspend(
                        boss.id, prompt, isBoss = true,
                        baselineReply = baselineReply
                    )
                }
                when {
                    isSendSuccess(result) -> {
                        promptDelivered = true
                        Toast.makeText(
                            this@MainActivity, successMessage, Toast.LENGTH_LONG
                        ).show()
                    }
                    result == "TYPED_NOT_SENT" -> {
                        promptFailureMessage =
                            "Teks sudah terketik di Gemini tapi belum terkirim — " +
                                "tap Lihat profil lalu tombol kirim (panah) di Gemini."
                            Toast.makeText(
                            this@MainActivity,
                            promptFailureMessage,
                            Toast.LENGTH_LONG
                        ).show()
                    }
                    result == "COMPOSER_NOT_EMPTY" -> {
                        promptFailureMessage =
                            "Kotak chat Gemini masih ada teks — tap Lihat profil, hapus dulu, lalu kirim lagi."
                            Toast.makeText(
                            this@MainActivity,
                            promptFailureMessage,
                            Toast.LENGTH_LONG
                        ).show()
                    }
                    else -> {
                        promptFailureMessage = if (result in setOf(
                                "UNKNOWN_SEND_RESULT", "TIMEOUT"
                            )
                        ) {
                            "Pengiriman ke Gemini tidak pasti ($result) — " +
                                "cek chat Gemini dulu sebelum kirim ulang."
                        } else {
                            "Gagal kirim ke Gemini ($result) — buka Bos dan kirim manual."
                        }
                        Toast.makeText(
                            this@MainActivity,
                            promptFailureMessage,
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }
            } catch (e: CancellationException) {
                promptFailureMessage = if (courierInterruptedByBackground) {
                    "Aplikasi ke background — pengiriman ke Gemini dibatalkan."
                } else {
                    "Pengiriman ke Gemini dibatalkan."
                }
                throw e
            } catch (e: Exception) {
                promptFailureMessage =
                    "Gagal kirim ke Gemini — buka Bos dan kirim manual."
                Toast.makeText(
                    this@MainActivity,
                    promptFailureMessage,
                    Toast.LENGTH_LONG
                ).show()
            } finally {
                bossInstructionInFlight = false
                if (!courierRunning) {
                    updateDrivenAccountIds(emptySet())
                    scheduleHomeWebViewRest()
                }
                updateCourierUiState(
                    stage = when {
                        promptDelivered -> CourierStage.COMPLETED
                        courierCancelRequested ||
                            courierInterruptedByBackground ->
                            CourierStage.CANCELLED
                        else -> CourierStage.FAILED
                    },
                    message = if (promptDelivered) {
                        if (courierCancelRequested) {
                            "Perintah sudah terkirim ke Gemini sebelum " +
                                "pembatalan berlaku."
                        } else {
                            successMessage
                        }
                    } else {
                        promptFailureMessage
                            ?: "Pengiriman ke Gemini belum berhasil."
                    },
                    activeAccount = boss,
                    running = false
                )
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
     * Persist stashed summary results + completed tasks so a
     * process death after backgrounding cannot resurrect
     * delivered tasks from the Boss observer re-emission.
     */
    private fun persistCourierMemory() {
        runCatching {
            val stashJson = JSONArray()
            stashedSummaryResults.forEach { result ->
                stashJson.put(
                    JSONObject()
                        .put("taskText", result.task.taskText)
                        .put("targetLabel", result.task.targetLabel)
                        .put("resultText", result.resultText)
                        .put("delivered", result.delivered)
                )
            }
            val completedJson = JSONArray()
            bossCompletedTasks.takeLast(50).forEach { task ->
                completedJson.put(
                    JSONObject()
                        .put("taskText", task.taskText)
                        .put("targetLabel", task.targetLabel)
                )
            }
            getSharedPreferences(BOSS_COURIER_PREFS, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_STASHED_SUMMARY, stashJson.toString())
                .putString(KEY_COMPLETED_TASKS, completedJson.toString())
                .commit()
        }
    }

    private fun loadPersistedCourierMemory() {
        runCatching {
            val prefs = getSharedPreferences(
                BOSS_COURIER_PREFS, Context.MODE_PRIVATE
            )
            prefs.getString(KEY_STASHED_SUMMARY, null)?.let { raw ->
                val array = JSONArray(raw)
                stashedSummaryResults = List(array.length()) { i ->
                    val item = array.getJSONObject(i)
                    CourierResult(
                        task = CourierTask(
                            taskText = item.optString("taskText"),
                            targetLabel = item.optString("targetLabel")
                        ),
                        resultText = item.optString("resultText"),
                        delivered = item.optBoolean("delivered", true)
                    )
                }.filter { it.task.taskText.isNotBlank() }
            }
            prefs.getString(KEY_COMPLETED_TASKS, null)?.let { raw ->
                val array = JSONArray(raw)
                bossCompletedTasks = List(array.length()) { i ->
                    val item = array.getJSONObject(i)
                    CourierTask(
                        taskText = item.optString("taskText"),
                        targetLabel = item.optString("targetLabel")
                    )
                }.filter { it.taskText.isNotBlank() }
            }
        }
    }

    /**
     * "Hapus antrean": clear ONLY the pending queue. The source
     * reply fingerprints are persisted as dismissed so the same
     * Gemini replies cannot re-queue after a restart; completed
     * tasks and "Jalankan ulang semua" are left untouched.
     */
    private fun clearBossPendingTasks() {
        if (courierRunning || bossInstructionInFlight) {
            bossBusyToast()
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
            bossBusyToast()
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
        if (tasksToRun.isEmpty() && stashedSummaryResults.isEmpty()) {
            Toast.makeText(
                this,
                "Balasan Bos belum berisi TUGAS. Minta Gemini jawab dengan format TUGAS.",
                Toast.LENGTH_LONG
            ).show()
            return
        }
        courierRunning = true
        courierCancelRequested = false
        courierInterruptedByBackground = false
        courierUiState = null
        webViewManager.evictProtectedAccountIds =
            setOf(boss.id) + workers.take(2).map { it.id }
        updateDrivenAccountIds(setOf(boss.id))
        if (rerunCompleted) {
            // Explicit re-run supersedes any stashed summary.
            stashedSummaryResults = emptyList()
            persistCourierMemory()
        }
        updateCourierUiState(
            stage = CourierStage.PREPARING,
            message = if (tasksToRun.isEmpty()) {
                "Mengirim ringkasan tersimpan ke Gemini. " +
                    "Boleh pantau dari halaman utama."
            } else {
                "Memeriksa kotak chat Gemini sebelum tugas " +
                    "dikirim. Boleh pantau dari halaman utama."
            },
            tasks = tasksToRun.map { task ->
                CourierTaskUiState(workerLabel = task.targetLabel)
            },
            activeAccount = boss
        )
        stashedSummaryResults.forEach { stashed ->
            val sourceId = accounts.firstOrNull {
                !it.isBoss &&
                    BossCourier.normalizeLabel(it.label) ==
                    BossCourier.normalizeLabel(stashed.task.targetLabel)
            }?.id
            addCourierResultUrls(
                BossCourier.extractResultUrls(stashed.resultText),
                accountId = sourceId
            )
        }
        courierJob = lifecycleScope.launch {
            // Preflight: the summary must be sendable to Gemini
            // BEFORE workers spend tokens. A leftover draft in the
            // Boss composer would block the summary, keep delivered
            // tasks pending, and a re-run would duplicate them.
            // QC2 B1: preflight is inside try/catch — backgrounding
            // here cancels the job, and courierRunning must never
            // stay true forever (navigation would lock for good).
            try {
                openDrivenAccount(boss)
                val bossComposerReady = isAppForeground &&
                    waitForComposerReady(boss.id, isBoss = true)
                val bossComposer = if (bossComposerReady) {
                    readComposerTextSuspend(boss.id, isBoss = true)
                } else {
                    null
                }
                if (bossComposer == null || bossComposer.isNotBlank()) {
                    val preflightMessage = if (
                        courierInterruptedByBackground
                    ) {
                        "Aplikasi ke background — kurir dibatalkan, " +
                            "tugas tetap antre."
                    } else if (bossComposer == null) {
                        "Kotak chat Gemini belum siap — kurir belum dijalankan."
                    } else {
                        "Kotak chat Gemini masih ada teks — tap Lihat profil, " +
                            "hapus dulu, baru jalankan kurir."
                    }
                    Toast.makeText(
                        this@MainActivity,
                        preflightMessage,
                        Toast.LENGTH_LONG
                    ).show()
                    courierUiState?.tasks?.indices?.forEach { index ->
                        updateCourierTaskUi(
                            index,
                            if (courierInterruptedByBackground ||
                                courierCancelRequested
                            ) {
                                CourierTaskStatus.CANCELLED
                            } else {
                                CourierTaskStatus.FAILED
                            },
                            detail = "Belum dijalankan, tetap antre"
                        )
                    }
                    updateCourierUiState(
                        stage = if (courierInterruptedByBackground ||
                            courierCancelRequested
                        ) {
                            CourierStage.CANCELLED
                        } else {
                            CourierStage.FAILED
                        },
                        message = preflightMessage,
                        activeAccount = boss,
                        running = false
                    )
                    courierRunning = false
                    updateDrivenAccountIds(emptySet())
                    scheduleHomeWebViewRest()
                    return@launch
                }
            } catch (e: CancellationException) {
                courierUiState?.tasks?.indices?.forEach { index ->
                    updateCourierTaskUi(
                        index,
                        CourierTaskStatus.CANCELLED,
                        detail = "Belum dijalankan, tetap antre"
                    )
                }
                updateCourierUiState(
                    stage = CourierStage.CANCELLED,
                    message = if (courierInterruptedByBackground) {
                        "Aplikasi ke background — kurir dibatalkan, " +
                            "tugas tetap antre."
                    } else {
                        "Kurir dibatalkan sebelum tugas dikirim."
                    },
                    activeAccount = boss,
                    running = false
                )
                courierRunning = false
                updateDrivenAccountIds(emptySet())
                scheduleHomeWebViewRest()
                throw e
            } catch (e: Exception) {
                courierUiState?.tasks?.indices?.forEach { index ->
                    updateCourierTaskUi(
                        index,
                        CourierTaskStatus.FAILED,
                        detail = "Belum dijalankan, tetap antre"
                    )
                }
                updateCourierUiState(
                    stage = CourierStage.FAILED,
                    message = "Kurir belum bisa mulai — coba lagi sebentar lagi.",
                    activeAccount = boss,
                    running = false
                )
                courierRunning = false
                updateDrivenAccountIds(emptySet())
                scheduleHomeWebViewRest()
                Toast.makeText(
                    this@MainActivity,
                    "Kurir belum bisa mulai — coba lagi sebentar lagi.",
                    Toast.LENGTH_LONG
                ).show()
                return@launch
            }
            val results = mutableListOf<CourierResult>()
            var interrupted = false
            try {
                for ((taskIndex, task) in tasksToRun.withIndex()) {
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
                        updateCourierTaskUi(
                            taskIndex,
                            CourierTaskStatus.FAILED,
                            detail = if (worker == null) {
                                reason
                            } else {
                                "$reason Tetap antre."
                            }
                        )
                        results += CourierResult(
                            task = task,
                            resultText = reason,
                            delivered = false,
                            deterministicFailure = worker == null
                        )
                        // Unknown worker: deterministic failure,
                        // cleared from pending and remembered in
                        // completed so it never re-queues.
                        // Limit-blocked worker stays pending and
                        // may run if a worker slot frees up.
                        continue
                    }
                    // 1.3.4-bos: drive the worker off-screen when
                    // Ambri is on the home panel; follow on screen
                    // only when he is already watching a profile.
                    updateCourierUiState(
                        stage = CourierStage.SENDING_TO_WORKER,
                        message = "Mengirim tugas ke ${worker.label}.",
                        activeAccount = worker
                    )
                    updateCourierTaskUi(
                        taskIndex,
                        CourierTaskStatus.RUNNING,
                        detail = "Mengirim tugas",
                        workerLabel = worker.label
                    )
                    openDrivenAccount(worker)
                    if (!isAppForeground) {
                        interrupted = true
                        break
                    }
                    if (!waitForComposerReady(worker.id, isBoss = false)) {
                        updateCourierTaskUi(
                            taskIndex,
                            CourierTaskStatus.FAILED,
                            detail = "Kotak chat belum siap"
                        )
                        results += CourierResult(
                            task = task,
                            resultText = "Kotak chat ${worker.label} belum siap.",
                            delivered = false
                        )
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
                        updateCourierTaskUi(
                            taskIndex,
                            CourierTaskStatus.FAILED,
                            detail = "WebView $evicted tidak lagi hangat"
                        )
                        results += CourierResult(
                            task = task,
                            resultText = "WebView $evicted tidak lagi hangat — kurir dijeda.",
                            delivered = false
                        )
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
                    // Shield the verified send (see Boss prompt):
                    // a cancel landing here must not duplicate a
                    // task that actually reached the worker.
                    val sendResult = withContext(NonCancellable) {
                        sendPromptVerifiedSuspend(
                            worker.id, task.taskText, isBoss = false,
                            baselineReply = baselineReply
                        )
                    }
                    if (!isSendSuccess(sendResult)) {
                        val ambiguousSend = sendResult in setOf(
                            "TYPED_NOT_SENT", "UNKNOWN_SEND_RESULT", "TIMEOUT"
                        )
                        if (ambiguousSend) {
                            // The message may already be in the
                            // worker chat; recording it delivered
                            // with an honest note prevents a
                            // duplicate re-send next run.
                            updateCourierTaskUi(
                                taskIndex,
                                CourierTaskStatus.DONE,
                                detail = "Mungkin sudah terkirim — cek chat pekerja"
                            )
                            results += CourierResult(
                                task = task,
                                resultText = "Pengiriman ke ${worker.label} " +
                                    "terputus ($sendResult) dan tugas " +
                                    "mungkin sudah terkirim. Cek chat " +
                                    "${worker.label} sebelum mengulang.",
                                delivered = true
                            )
                            interrupted = true
                            break
                        }
                        updateCourierTaskUi(
                            taskIndex,
                            CourierTaskStatus.FAILED,
                            detail = "Gagal kirim ($sendResult)"
                        )
                        results += CourierResult(
                            task = task,
                            resultText = "Tidak bisa kirim ke ${worker.label} " +
                                "($sendResult — selector UNVERIFIED-LIVE).",
                            delivered = false
                        )
                        continue
                    }
                    if (courierCancelRequested) {
                        // Task reached the worker, then Ambri
                        // cancelled before the reply wait. Record
                        // it delivered with an honest note so it
                        // is cleared, summarised, never re-sent.
                        updateCourierTaskUi(
                            taskIndex,
                            CourierTaskStatus.DONE,
                            detail = "Terkirim, dibatalkan sebelum balasan"
                        )
                        results += CourierResult(
                            task = task,
                            resultText = "Tugas terkirim ke ${worker.label}, " +
                                "lalu kurir dibatalkan sebelum balasan " +
                                "ditunggu. Cek chat ${worker.label} untuk hasilnya.",
                            delivered = true
                        )
                        interrupted = true
                        break
                    }
                    updateCourierUiState(
                        stage = CourierStage.WAITING_WORKER,
                        message = "Menunggu balasan ${worker.label} — " +
                            "boleh keluar dan pantau dari halaman utama.",
                        activeAccount = worker
                    )
                    updateCourierTaskUi(
                        taskIndex,
                        CourierTaskStatus.RUNNING,
                        detail = "Menunggu balasan"
                    )
                    // Provisional delivered record BEFORE the wait:
                    // cancel/background during the wait must not
                    // leave a sent task pending for duplicate
                    // re-send. Replaced by the real reply below.
                    val provisionalIndex = results.size
                    results += CourierResult(
                        task = task,
                        resultText = "Tugas terkirim ke ${worker.label}, " +
                            "lalu kurir terputus sebelum balasan " +
                            "ditunggu. Cek chat ${worker.label} untuk hasilnya.",
                        delivered = true
                    )
                    val reply = waitForWorkerReply(worker.id, baselineReply)
                    if (reply.isNotBlank()) {
                        updateCourierTaskUi(
                            taskIndex,
                            CourierTaskStatus.DONE,
                            detail = "Balasan diterima"
                        )
                    }
                    if (reply.isNotBlank()) {
                        addCourierResultUrls(
                            BossCourier.extractResultUrls(reply),
                            accountId = worker.id
                        )
                    }
                    val stillGenerating = reply.isBlank() &&
                        isGeneratingSuspend(worker.id, isBoss = false)
                    if (stillGenerating) {
                        updateCourierTaskUi(
                            taskIndex,
                            CourierTaskStatus.DONE,
                            detail = "Masih bekerja melewati batas tunggu — cek chat pekerja"
                        )
                    } else if (reply.isBlank()) {
                        updateCourierTaskUi(
                            taskIndex,
                            CourierTaskStatus.FAILED,
                            detail = "Tidak membalas dalam batas waktu"
                        )
                    }
                    results[provisionalIndex] = CourierResult(
                        task = task,
                        resultText = when {
                            reply.isNotBlank() -> reply
                            stillGenerating ->
                                "${worker.label} masih bekerja melewati " +
                                    "batas tunggu kurir. Tugas tidak " +
                                    "diulang; cek chat ${worker.label} " +
                                    "untuk hasil akhirnya."
                            else ->
                                "(pekerja tidak membalas dalam batas waktu)"
                        },
                        delivered = reply.isNotBlank() || stillGenerating
                    )
                }
            } catch (e: CancellationException) {
                interrupted = true
            } catch (e: Exception) {
                interrupted = true
            } finally {
                // Cleanup must always run, even on cancellation.
                withContext(NonCancellable) {
                    var summarySent = false
                    var summaryAmbiguous = false
                    var summaryResultCode = ""
                    // Mark tasks that never finished as cancelled
                    // on the panel; they stay in the real queue.
                    if (interrupted) {
                        val deliveredKeysNow = results
                            .filter { it.delivered }
                            .map { BossCourier.taskKey(it.task) }.toSet()
                        courierUiState?.tasks?.forEachIndexed { index, taskUi ->
                            val taskDelivered = tasksToRun.getOrNull(index)
                                ?.let {
                                    BossCourier.taskKey(it) in deliveredKeysNow
                                } == true
                            when {
                                taskDelivered &&
                                    taskUi.status == CourierTaskStatus.RUNNING ->
                                    updateCourierTaskUi(
                                        index,
                                        CourierTaskStatus.DONE,
                                        detail = "Terkirim, hasil disimpan"
                                    )
                                taskUi.status == CourierTaskStatus.QUEUED ||
                                    taskUi.status == CourierTaskStatus.RUNNING ->
                                    updateCourierTaskUi(
                                        index,
                                        CourierTaskStatus.CANCELLED,
                                        detail = "Tetap antre"
                                    )
                                else -> Unit
                            }
                        }
                    }
                    val summaryResults =
                        stashedSummaryResults + results
                    try {
                        // Normal finish, or Ambri cancelled after
                        // some workers already replied: send what
                        // finished to Gemini so delivered tasks are
                        // cleared and never re-run on the next run.
                        // Background interruption never sends.
                        val shouldSendSummary = summaryResults.isNotEmpty() &&
                            (!interrupted ||
                                (courierCancelRequested &&
                                    summaryResults.any { it.delivered }))
                        if (shouldSendSummary) {
                            // QC tahap 3: this finally runs in
                            // NonCancellable, so onPause cancelling
                            // the job cannot stop it. Never wake
                            // the global JS timers or send the
                            // summary while backgrounded; tasks
                            // stay pending and the run can repeat.
                            if (!isAppForeground) {
                                interrupted = true
                            } else {
                                updateCourierUiState(
                                    stage = if (courierCancelRequested) {
                                        CourierStage.CANCELLING
                                    } else {
                                        CourierStage.SENDING_SUMMARY
                                    },
                                    message = if (courierCancelRequested) {
                                        "Mengirim hasil yang sudah selesai " +
                                            "ke Gemini sebelum berhenti."
                                    } else {
                                        "Mengirim ringkasan hasil pekerja " +
                                            "ke Gemini."
                                    },
                                    activeAccount = boss,
                                    canCancel = false
                                )
                                openDrivenAccount(boss)
                                if (waitForComposerReady(boss.id, isBoss = true) &&
                                    isAppForeground
                                ) {
                                    val summary =
                                        BossCourier.buildSummary(summaryResults)
                                    val bossBaseline =
                                        readReplyOrNullSuspend(boss.id, isBoss = true)
                                    val summaryResult = sendPromptVerifiedSuspend(
                                        boss.id, summary, isBoss = true,
                                        baselineReply = bossBaseline
                                    )
                                    summaryResultCode = summaryResult
                                    summarySent = isSendSuccess(summaryResult)
                                    if (!summarySent && summaryResult in setOf(
                                            "TYPED_NOT_SENT",
                                            "UNKNOWN_SEND_RESULT",
                                            "TIMEOUT"
                                        )
                                    ) {
                                        // May already be in Gemini;
                                        // treating it as sent avoids
                                        // a duplicate summary.
                                        summarySent = true
                                        summaryAmbiguous = true
                                    }
                                    if (!summarySent && !isAppForeground) {
                                        interrupted = true
                                    }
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
                            val deliveredKeys = summaryResults
                                .filter { it.delivered }
                                .map { BossCourier.taskKey(it.task) }.toSet()
                            stashedSummaryResults = emptyList()
                            val deterministicKeys = summaryResults
                                .filter { it.deterministicFailure }
                                .map { BossCourier.taskKey(it.task) }.toSet()
                            bossPendingTasks = bossPendingTasks.filter {
                                BossCourier.taskKey(it) !in deliveredKeys &&
                                    BossCourier.taskKey(it) !in deterministicKeys
                            }
                            if (bossPendingTasks.isEmpty()) {
                                bossPendingReplyFingerprints.clear()
                            }
                            val completedKeys = bossCompletedTasks
                                .map { BossCourier.taskKey(it) }.toSet()
                            bossCompletedTasks = bossCompletedTasks +
                                summaryResults
                                    .filter {
                                        it.delivered || it.deterministicFailure
                                    }
                                    .map { it.task }
                                    .filter {
                                        BossCourier.taskKey(it) !in completedKeys
                                    }
                                    .distinctBy { BossCourier.taskKey(it) }
                            val deliveredCount =
                                summaryResults.count { it.delivered }
                            if (courierCancelRequested) {
                                updateCourierUiState(
                                    stage = CourierStage.CANCELLED,
                                    message = "Dibatalkan. $deliveredCount hasil " +
                                        "selesai sudah dikirim ke Gemini; " +
                                        "tugas belum selesai tetap antre." +
                                        if (summaryAmbiguous) {
                                            " Ringkasan mungkin sudah " +
                                                "terkirim — cek chat Gemini " +
                                                "sebelum menjalankan lagi."
                                        } else {
                                            ""
                                        },
                                    activeAccount = boss,
                                    running = false
                                )
                                Toast.makeText(
                                    this@MainActivity,
                                    "Kurir dibatalkan — hasil selesai " +
                                        "sudah dikirim ke Gemini.",
                                    Toast.LENGTH_LONG
                                ).show()
                            } else {
                                updateCourierUiState(
                                    stage = CourierStage.COMPLETED,
                                    message = "$deliveredCount/${summaryResults.size} " +
                                        "tugas terkirim dan ringkasan sudah " +
                                        "dikirim ke Gemini." +
                                        if (summaryAmbiguous) {
                                            " Ringkasan mungkin sudah " +
                                                "terkirim — cek chat Gemini " +
                                                "sebelum menjalankan lagi."
                                        } else {
                                            ""
                                        },
                                    activeAccount = boss,
                                    running = false
                                )
                                Toast.makeText(
                                    this@MainActivity,
                                    "Kurir selesai: $deliveredCount/${summaryResults.size} tugas terkirim.",
                                    Toast.LENGTH_LONG
                                ).show()
                            }
                        } else {
                            // Summary was NOT sent. Delivered results
                            // are stashed for the next run's summary
                            // and cleared from pending so those
                            // workers are never re-run; unfinished
                            // tasks stay pending.
                            val deliveredResults = summaryResults
                                .filter { it.delivered }
                            if (deliveredResults.isNotEmpty()) {
                                val stashKeys = stashedSummaryResults
                                    .map { BossCourier.taskKey(it.task) }
                                    .toSet()
                                stashedSummaryResults =
                                    stashedSummaryResults +
                                        deliveredResults.filter {
                                            BossCourier.taskKey(it.task) !in stashKeys
                                        }
                                val deliveredKeys = deliveredResults
                                    .map { BossCourier.taskKey(it.task) }
                                    .toSet()
                                bossPendingTasks = bossPendingTasks.filter {
                                    BossCourier.taskKey(it) !in deliveredKeys
                                }
                                val completedKeys = bossCompletedTasks
                                    .map { BossCourier.taskKey(it) }.toSet()
                                bossCompletedTasks = bossCompletedTasks +
                                    deliveredResults.map { it.task }.filter {
                                        BossCourier.taskKey(it) !in completedKeys
                                    }.distinctBy { BossCourier.taskKey(it) }
                            }
                            val deterministicTasks = summaryResults
                                .filter { it.deterministicFailure }
                                .map { it.task }
                            if (deterministicTasks.isNotEmpty()) {
                                val deterministicKeys = deterministicTasks
                                    .map { BossCourier.taskKey(it) }.toSet()
                                bossPendingTasks = bossPendingTasks.filter {
                                    BossCourier.taskKey(it) !in deterministicKeys
                                }
                                val completedKeys = bossCompletedTasks
                                    .map { BossCourier.taskKey(it) }.toSet()
                                bossCompletedTasks = bossCompletedTasks +
                                    deterministicTasks.filter {
                                        BossCourier.taskKey(it) !in completedKeys
                                    }.distinctBy { BossCourier.taskKey(it) }
                            }
                            if (interrupted) {
                                val cancelMessage = when {
                                    courierInterruptedByBackground ->
                                        "Aplikasi ke background — kurir dijeda. " +
                                            "Hasil yang sudah selesai disimpan " +
                                            "dan dikirim pada ringkasan " +
                                            "berikutnya, tidak diulang; tugas " +
                                            "belum selesai tetap antre. Bila " +
                                            "ringkasan sempat terkirim, cek " +
                                            "chat Gemini sebelum menjalankan lagi."
                                    courierCancelRequested ->
                                        "Kurir dibatalkan — tugas yang belum " +
                                            "selesai tetap antre."
                                    else ->
                                        "Kurir dijeda — tugas yang belum " +
                                            "selesai tetap tersimpan."
                                }
                                updateCourierUiState(
                                    stage = CourierStage.CANCELLED,
                                    message = cancelMessage,
                                    activeAccount = boss,
                                    running = false
                                )
                                Toast.makeText(
                                    this@MainActivity,
                                    cancelMessage,
                                    Toast.LENGTH_LONG
                                ).show()
                            } else {
                                val failureMessage =
                                    if (summaryResultCode == "COMPOSER_NOT_EMPTY") {
                                        "Ringkasan belum terkirim: kotak chat Gemini " +
                                            "masih ada teks. Hapus teks itu dulu — " +
                                            "jangan jalankan kurir lagi sebelum bersih."
                                    } else {
                                        "Ringkasan ke Bos gagal dikirim — tugas tetap tersimpan, coba lagi."
                                    }
                                updateCourierUiState(
                                    stage = CourierStage.FAILED,
                                    message = failureMessage,
                                    activeAccount = boss,
                                    running = false
                                )
                                Toast.makeText(
                                    this@MainActivity,
                                    failureMessage,
                                    Toast.LENGTH_LONG
                                ).show()
                            }
                        }
                        persistCourierMemory()
                        courierRunning = false
                        if (!bossInstructionInFlight) {
                            updateDrivenAccountIds(emptySet())
                            scheduleHomeWebViewRest()
                        }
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
        val startMs = SystemClock.elapsedRealtime()
        var deadlineMs = startMs + 180_000L
        while (SystemClock.elapsedRealtime() < deadlineMs) {
            // QC round 2 N1: plain suspend fun — see
            // waitForComposerReady for why bare `isActive` is wrong here.
            if (!currentCoroutineContext().isActive) return ""
            delay(2000L)
            val text = readReplySuspend(workerId, isBoss = false)
            val generating = isGeneratingSuspend(workerId, isBoss = false)
            // Render tasks (MP4) can take far over 180s: keep
            // waiting while the worker is still generating, up
            // to ~10 minutes, instead of declaring failure and
            // duplicating the task on the next run.
            if (generating &&
                SystemClock.elapsedRealtime() + 10_000L >= deadlineMs &&
                SystemClock.elapsedRealtime() < startMs + 600_000L
            ) {
                deadlineMs = SystemClock.elapsedRealtime() + 60_000L
            }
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
        manualOpenAccount(target)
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
