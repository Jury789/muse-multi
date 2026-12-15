package com.museai.container

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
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
import android.view.View
import android.view.ViewGroup
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView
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
import com.museai.container.ui.ApprovalCardUiState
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
import kotlinx.coroutines.channels.Channel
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
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.coroutines.resume

// "Hapus antrean" persistence: fingerprints of Boss replies whose
// queued tasks Ambri cleared, so the observer re-emitting the same
// pre-existing Gemini reply after a restart cannot re-queue them.
private const val BOSS_COURIER_PREFS = "boss_courier"
private const val KEY_DISMISSED_BOSS_REPLIES = "dismissed_reply_fingerprints"
private const val KEY_STASHED_SUMMARY = "stashed_summary_results"
private const val KEY_COMPLETED_TASKS = "completed_courier_tasks"
private const val KEY_COMPLETED_SOURCES = "completed_source_fingerprints"
private const val KEY_PENDING_WATCH_QC = "pending_boss_watch_qc"
private const val KEY_PENDING_WATCH_AT = "pending_boss_watch_at"
// QC3 M-2: queue/verdict baseline captured when the watch
// was parked, so resume fast-settle only fires on evidence
// that changed during the interruption. Verdict stamp is
// elapsedRealtime (same boot comparable; after a reboot it
// can only read as "not changed", the safe direction).
private const val KEY_PENDING_WATCH_BASE_PENDING =
    "pending_boss_watch_base_pending"
private const val KEY_PENDING_WATCH_BASE_VERDICT_AT =
    "pending_boss_watch_base_verdict_at"
// 1.4.0-bos: count-free text hashes of Boss replies whose
// TUGAS were already queued, so an observer re-emit with a
// changed model-response node count (or after a restart)
// can never queue the same revision task twice.
private const val KEY_PROCESSED_REPLY_TEXT_HASHES =
    "processed_reply_text_hashes"
// QC2-2: Boss send sequence (proof a new prompt/summary
// was sent since a reply was seen) + the last verdict
// reply identity kept separately from the 50-entry
// processed set, so eviction can never resurrect an old
// verdict as NEW.
private const val KEY_BOSS_SEND_SEQUENCE = "boss_send_sequence"
private const val KEY_LAST_VERDICT_REPLY = "last_verdict_reply"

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
    // 1.3.7: source reply fingerprints of completed tasks,
    // persisted so clearing completed after a restart still
    // dismisses the reply that produced them (no re-queue).
    private var completedSourceFingerprints: List<String> =
        emptyList()
    private var courierJob: Job? = null
    private var courierRunning by mutableStateOf(false)
    // 1.3.4-bos — structured monitor-panel state. Survives the
    // run (completed/failed/cancelled stay visible until Ambri
    // dismisses the panel or starts another run/prompt).
    private var courierUiState by mutableStateOf<CourierUiState?>(null)
    // 1.3.6-bos — approval cards mirrored to the home panel,
    // per-profile work status, and the last decision notice.
    private var approvalCards by
        mutableStateOf<Map<String, ApprovalCardUiState>>(emptyMap())
    private var approvalNotice by mutableStateOf<String?>(null)
    private var profileWorkStatus by
        mutableStateOf<Map<String, ProfileWorkStatus>>(emptyMap())
    private val profileFinishedAtElapsedMs = mutableMapOf<String, Long>()
    private val notifiedApprovalFingerprints = mutableSetOf<String>()
    private val approvalUnknownCounts = mutableMapOf<String, Int>()
    private var homePollRoundRobin = 0
    private var homeDiscoveryRoundRobin = 0
    private var lastWaitApprovalCapExceeded = false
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
    // 1.3.7-bos — Boss-reply watch. After a template/prompt or a
    // courier summary is delivered, Gemini still has to write
    // its reply. 1.3.6 detached the Boss WebView and paused the
    // global timers at that point, so the reply observer never
    // queued TUGAS until Ambri opened the Gemini profile by
    // hand, and the Bos status fell back to Diam/siap. The watch
    // keeps the Boss driven/awake on the home panel, status
    // Sedang bekerja, until the queue/verdict lands or a bounded
    // timeout/background/cancel ends it honestly.
    private var bossReplyWatchJob: Job? = null
    private var bossReplyWatchActive by mutableStateOf(false)
    private var bossReplyWatchQc = false
    private var bossReplyWatchGeneration = 0
    private var pendingBossWatchSetAtMs: Long = 0L
    // QC3 M-2: baseline at park time (see
    // parkPendingBossWatch). Persisted with the parked
    // watch so a process-death resume compares against
    // the same baseline, not against whatever old queue/
    // verdict happens to be on home at resume time.
    private var pendingBossWatchBasePending: Int = 0
    private var pendingBossWatchBaseVerdictAtMs: Long = 0L
    private var suppressPendingWatchPersist = false
    private var pendingBossWatchQc: Boolean? = null
        set(value) {
            field = value
            if (suppressPendingWatchPersist) return
            pendingBossWatchSetAtMs =
                if (value == null) 0L
                else System.currentTimeMillis()
            if (value == null) {
                pendingBossWatchBasePending = 0
                pendingBossWatchBaseVerdictAtMs = 0L
            }
            runCatching {
                val edit = getSharedPreferences(
                    BOSS_COURIER_PREFS, Context.MODE_PRIVATE
                ).edit()
                if (value == null) {
                    edit.remove(KEY_PENDING_WATCH_QC)
                        .remove(KEY_PENDING_WATCH_AT)
                        .remove(KEY_PENDING_WATCH_BASE_PENDING)
                        .remove(
                            KEY_PENDING_WATCH_BASE_VERDICT_AT
                        )
                } else {
                    edit.putBoolean(KEY_PENDING_WATCH_QC, value)
                        .putLong(
                            KEY_PENDING_WATCH_AT,
                            System.currentTimeMillis()
                        )
                        .putInt(
                            KEY_PENDING_WATCH_BASE_PENDING,
                            pendingBossWatchBasePending
                        )
                        .putLong(
                            KEY_PENDING_WATCH_BASE_VERDICT_AT,
                            pendingBossWatchBaseVerdictAtMs
                        )
                }
                edit.commit()
            }
        }

    /**
     * QC3 M-2: park a Boss-reply watch for resume,
     * capturing the queue/verdict baseline AT PARK TIME.
     * Resume fast-settle compares against this baseline,
     * so a leftover queue or old verdict that already
     * existed before the interruption can never settle
     * the resumed watch as if it were new evidence.
     */
    private fun parkPendingBossWatch(qcPhase: Boolean) {
        pendingBossWatchBasePending = bossPendingTasks.size
        pendingBossWatchBaseVerdictAtMs =
            lastBossQcVerdictAtMs
        pendingBossWatchQc = qcPhase
    }
    private var lastBossQcVerdict: String? = null
    private var lastBossQcVerdictAtMs: Long = 0L
    // 1.4.1-bos always-on Boss observer (manual commands
    // included): native debounced loop while the Boss
    // profile is warm + bounded background watch under the
    // FGS. See BossObserverLogic for the root cause.
    private var bossObserverJob: Job? = null
    private var bossObserverActive by mutableStateOf(false)
    private var bossBackgroundWatchActive = false
    private var bossBackgroundSinceMs: Long = 0L
    private var bossObserverGenerating by
        mutableStateOf<Boolean?>(null)
    private var bossObserverFedHash: String = ""
    // QC1-1: bound manual-send evidence (baseline +
    // expiry), never a bare boolean. Armed by the native
    // loop / adopted from the page observer, consumed
    // only by a reply provably after its baseline.
    private var bossManualEvidence:
        BossObserverLogic.ManualEvidence? = null
    // QC2 M1: baselines whose evidence was consumed or
    // cleared. Page-side evidence used to survive native
    // consumption, get re-adopted from the next snapshot,
    // and re-queue a cleared reply on a lazy-load count
    // rise. Consuming now clears the page copy AND
    // remembers the baseline; adoption/application refuse
    // a consumed baseline even if a page copy resurfaces.
    private val bossEvidenceConsumedBaselines =
        linkedSetOf<String>()

    /**
     * QC2 M1: consume/clear bound evidence everywhere:
     * remember every known baseline (native + page),
     * null the native copy, clear the page copy.
     */
    private fun consumeBossEvidence(
        bossAccountId: String?,
        vararg evidences:
            BossObserverLogic.ManualEvidence?
    ) {
        (evidences.toList() + bossManualEvidence)
            .filterNotNull()
            .forEach { evidence ->
                bossEvidenceConsumedBaselines +=
                    BossObserverLogic
                        .evidenceBaselineKey(evidence)
            }
        while (bossEvidenceConsumedBaselines.size >
            BossObserverLogic.MAX_CONSUMED_BASELINES
        ) {
            bossEvidenceConsumedBaselines.remove(
                bossEvidenceConsumedBaselines.first()
            )
        }
        bossManualEvidence = null
        bossAccountId?.let {
            webViewManager.clearBossEvidence(it)
        }
    }
    // QC1-5: wakes the observer loop out of an idle
    // backoff delay on resume / Boss open / return home.
    private val bossObserverWake =
        Channel<Unit>(Channel.CONFLATED)
    // QC1-4: monotonic courier run id; handoff payloads
    // only chain results stamped with the current run.
    private var courierRunSequence: Long = 0L
    private var lastBossVerdictReason: String = ""
    // 1.3.7-bos — structured courier event log + stop reason, so
    // a cancelled run always says why (kipas-mini cancelled with
    // no card and no recorded cause). App-generated wording and
    // stage/result codes only; never chat content.
    private val courierEventLog = mutableListOf<String>()
    // 1.4.0-bos "ketuk pintu": bounded door-knock log for
    // Salin Laporan Tes (clock, profile, event, state;
    // never chat content) + the wake routing from the JS
    // bridge to the one active wait/watch per profile.
    private val doorKnockLog = mutableListOf<String>()
    private var doorKnockSequence = 0
    /**
     * QC1 M4: one wait/watch wake registration, identified
     * by its knock token. Cleanup is identity-checked so
     * a cancelled/superseded watch removes only its own
     * wake/observer/channel, never a newer watch's.
     * Renderer-gone is a separate internal callback — it
     * never travels as an empty-token page knock.
     */
    private class DoorKnockWakeRegistration(
        val token: String,
        val wake: (DoorKnockLogic.KnockEvent) -> Unit,
        val rendererGone: () -> Unit
    )

    private val doorKnockWake = mutableMapOf<
        String,
        DoorKnockWakeRegistration
        >()

    private fun registerDoorKnockWake(
        profileId: String,
        token: String,
        channel: Channel<DoorKnockLogic.KnockEvent>
    ) {
        doorKnockWake[profileId] = DoorKnockWakeRegistration(
            token = token,
            wake = { event -> channel.trySend(event) },
            rendererGone = {
                channel.trySend(
                    DoorKnockLogic.KnockEvent(
                        kind = DoorKnockLogic.KnockKind
                            .RENDERER_GONE
                    )
                )
            }
        )
    }

    /** Remove only if [token] still owns the registration. */
    private fun unregisterDoorKnockWake(
        profileId: String,
        token: String
    ) {
        if (doorKnockWake[profileId]?.token == token) {
            doorKnockWake.remove(profileId)
        }
    }
    private var lastWorkerWaitFailureCode = ""
    private var lastWorkerWaitFailureMessage = ""
    private val processedBossReplyTextHashes =
        linkedSetOf<String>()
    // QC1 M7: highest replyCount seen per processed text
    // hash (verdict-only/dismissed included), so a re-emit
    // with a changed node count is never fresh while a
    // genuinely new identical reply (higher count) is.
    private val processedBossReplySeen =
        linkedMapOf<String, DoorKnockLogic.SeenBossReply>()
    // QC2-2: incremented on every verified/ambiguous Boss
    // prompt or summary send, persisted so the comparison
    // against a seen reply survives restart.
    private var bossSendSequence: Long = 0L
    // QC2-2: last verdict reply (hash + seen identity),
    // stored apart from the evicting 50-entry processed
    // set and persisted; an evicted verdict re-emit is
    // still classified against this, never NEW.
    private var lastVerdictReplyHash: String = ""
    private var lastVerdictReplySeen:
        DoorKnockLogic.SeenBossReply? = null
    private var courierLogStartedAtMs: Long = 0L
    private var lastCourierStopReason: String = ""
    private var lastCourierExceptionName: String? = null
    // 1.3.5-bos — last safe composer diagnostic + last panel
    // error, for the specific panel wording and Salin Laporan Tes.
    private var lastComposerDiagnostic by mutableStateOf<ComposerDiagnostic?>(null)
    private var lastComposerDiagnosticAtMs: Long = 0L
    private var lastPanelError by mutableStateOf<String?>(null)
    // M3 — driven-host renderer recreation: epoch in the host
    // key forces a fresh WebView after renderer death (bounded
    // per run); rendererDeadAccountId marks the profile whose
    // renderer died past the bound so stages fail honestly and
    // fast instead of waiting on a WebView that is gone.
    private var drivenRenderEpoch by mutableIntStateOf(0)
    private var rendererRecreatesThisRun = 0
    private var rendererDeadAccountId by mutableStateOf<String?>(null)
    // QC tahap 3 M3-1: profiles whose renderer died at ANY
    // point in the current run/prompt, recorded from the FIRST
    // death — not only past the recreate bound. A death after
    // a verified send ends the wait delivered-ambiguous (task
    // never re-queued); the per-profile epoch in
    // MuseWebViewManager pinpoints deaths inside a stage.
    // Reset at each run/prompt start.
    private val rendererGoneThisRun = mutableSetOf<String>()
    // QC3 minor 4: profile whose LAST composer-wait failure
    // was actually caused by renderer death (dead past the
    // bound, or died during that wait and never became
    // ready). Wording uses this, not any death this run: a
    // death that recreated cleanly must not mask a later
    // login/wrong-host failure.
    private var composerFailureRendererGoneId: String? = null
    private var bossInstructionJob: Job? = null
    private var templateTheme by mutableStateOf("")
    private var templateDuration by mutableIntStateOf(15)
    private var templateCta by mutableStateOf("Cek keranjang kuning")
    private var isAppForeground by mutableStateOf(true)
    // 1.3.8-bos: physical activity resumed state, separate from
    // isAppForeground (logical "may drive WebViews"). On a virtual
    // display Ambri uses his main screen while Muse Multi runs
    // here, so onPause must NOT cancel the courier/watch.
    private var activityResumed = true
    private fun courierWorkActive(): Boolean =
        courierRunning || bossInstructionInFlight ||
            bossReplyWatchActive || bossBackgroundWatchActive

    // 1.3.9-bos: official foreground service for the whole
    // run. Live 2026-12-15 (1.3.8, virtual display): pause
    // logic alone still cancelled code BACKGROUND at 60%.
    // Service starts at run start, updates with the honest
    // stage percent, stops when the last stage ends; never
    // while idle. Best-effort until proven live.
    private var foregroundServiceRunning = false
    private var foregroundServiceText = ""
    private var foregroundServiceStartFailed = false
    private var foregroundServiceStartRequestedAtMs = 0L
    private var foregroundServiceFailureLogged = false
    private var activityDestroyed = false

    /**
     * A run starting while the activity is physically
     * paused (virtual display, Ambri on the main screen)
     * may still drive WebViews: logical foreground follows
     * the run + foreground service, not physical resume.
     */
    private fun beginForegroundRun() {
        isAppForeground = ForegroundRunLogic.mayDriveWebViews(
            activityResumed = activityResumed,
            workActive = true
        )
        webViewManager.appForeground = true
        foregroundServiceFailureLogged = false
        foregroundServiceStartFailed = false
        // Fresh run: never show the previous run's stage
        // percent in the notification (QC1 minor).
        syncForegroundService(freshRun = true)
    }

    private fun syncForegroundService(
        freshRun: Boolean = false
    ) {
        // QC2 M2: a destroyed activity must never resurrect
        // the service from a NonCancellable cleanup.
        if (activityDestroyed) {
            CourierForegroundService.stop(this)
            foregroundServiceRunning = false
            foregroundServiceText = ""
            return
        }
        // QC1 M3: cross-check belief against the service's
        // own flag. Grace window covers the async start;
        // after it, a dead service is retried, not trusted.
        if (foregroundServiceRunning &&
            !CourierForegroundService.isRunning &&
            SystemClock.elapsedRealtime() -
                foregroundServiceStartRequestedAtMs > 5_000L
        ) {
            foregroundServiceRunning = false
            foregroundServiceText = ""
            if (!foregroundServiceFailureLogged) {
                foregroundServiceFailureLogged = true
                logCourierEvent("FGS_DIED_RETRY")
            }
        }
        val panel = if (freshRun) null else courierUiState
        val text = ForegroundRunLogic.notificationText(
            stageLabel = panel?.progressLabel
                ?: if (bossBackgroundWatchActive &&
                    !courierRunning &&
                    !bossInstructionInFlight &&
                    !bossReplyWatchActive
                ) {
                    "Memantau balasan Gemini"
                } else {
                    "Kurir Bos berjalan"
                },
            percent = panel?.progressPercent ?: 0
        )
        when (ForegroundRunLogic.decide(
            workActive = courierWorkActive(),
            serviceRunning = foregroundServiceRunning ||
                CourierForegroundService.isRunning,
            textChanged = text != foregroundServiceText
        )) {
            ForegroundRunLogic.Action.START,
            ForegroundRunLogic.Action.UPDATE -> {
                // Throttle refused-start retries in the
                // periodic sync (watch/wait loops, QC2 M1).
                if (foregroundServiceStartFailed &&
                    SystemClock.elapsedRealtime() -
                        foregroundServiceStartRequestedAtMs <
                        15_000L
                ) {
                    return
                }
                foregroundServiceStartRequestedAtMs =
                    SystemClock.elapsedRealtime()
                val started = CourierForegroundService
                    .startOrUpdate(this, text)
                if (started) {
                    if (!foregroundServiceRunning) {
                        logCourierEvent("FGS_START")
                    }
                    foregroundServiceRunning = true
                    foregroundServiceText = text
                    foregroundServiceStartFailed = false
                    foregroundServiceFailureLogged = false
                } else {
                    // Android refused the start/update
                    // (background restriction). Run continues
                    // best-effort; never block or cancel it.
                    foregroundServiceStartFailed = true
                    if (!foregroundServiceFailureLogged) {
                        foregroundServiceFailureLogged = true
                        logCourierEvent("FGS_START_FAILED")
                    }
                }
            }
            ForegroundRunLogic.Action.STOP -> {
                CourierForegroundService.stop(this)
                foregroundServiceRunning = false
                foregroundServiceText = ""
                logCourierEvent("FGS_STOP")
            }
            ForegroundRunLogic.Action.NONE -> Unit
        }
    }

    /** After a run ends while physically backgrounded, rest. */
    private fun restIfBackgroundedAfterRun() {
        if (ForegroundRunLogic.shouldRestAfterRun(
                activityResumed = activityResumed,
                workActive = courierWorkActive()
            )
        ) {
            isAppForeground = false
            webViewManager.appForeground = false
            webViewManager.pauseAllWebViews()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        capRefreshRateAt60()
        configureSystemBars(isHome = true)

        accountRepository = AccountRepository(this)
        dismissedBossReplyFingerprints = loadDismissedBossReplyFingerprints()
        loadProcessedBossReplyTextHashes().forEach { line ->
            DoorKnockLogic.decodeSeenBossReply(line)
                ?.let { (hash, seen) ->
                    processedBossReplyTextHashes += hash
                    processedBossReplySeen[hash] = seen
                }
        }
        runCatching {
            val prefs = getSharedPreferences(
                BOSS_COURIER_PREFS, Context.MODE_PRIVATE
            )
            bossSendSequence =
                prefs.getLong(KEY_BOSS_SEND_SEQUENCE, 0L)
            prefs.getString(KEY_LAST_VERDICT_REPLY, null)
                ?.let { line ->
                    DoorKnockLogic.decodeSeenBossReply(line)
                        ?.let { (hash, seen) ->
                            lastVerdictReplyHash = hash
                            lastVerdictReplySeen = seen
                        }
                }
        }
        loadPersistedCourierMemory()
        // Resume a Boss-reply watch interrupted by process
        // death in background (30-minute expiry).
        runCatching {
            val prefs = getSharedPreferences(
                BOSS_COURIER_PREFS, Context.MODE_PRIVATE
            )
            val at = prefs.getLong(KEY_PENDING_WATCH_AT, 0L)
            if (prefs.contains(KEY_PENDING_WATCH_QC) &&
                System.currentTimeMillis() - at < 1_800_000L
            ) {
                // Load without refreshing the expiry timestamp.
                suppressPendingWatchPersist = true
                pendingBossWatchQc =
                    prefs.getBoolean(KEY_PENDING_WATCH_QC, false)
                pendingBossWatchSetAtMs = at
                // QC3 M-2: restore the park-time baseline.
                // Legacy prefs (parked by an older build)
                // have none: fall back to the CURRENT
                // queue/verdict state, so old evidence can
                // never fast-settle — the resumed watch
                // simply watches for genuinely new evidence.
                pendingBossWatchBasePending = prefs.getInt(
                    KEY_PENDING_WATCH_BASE_PENDING,
                    bossPendingTasks.size
                )
                pendingBossWatchBaseVerdictAtMs = prefs.getLong(
                    KEY_PENDING_WATCH_BASE_VERDICT_AT,
                    lastBossQcVerdictAtMs
                )
                suppressPendingWatchPersist = false
            } else if (prefs.contains(KEY_PENDING_WATCH_QC)) {
                prefs.edit().remove(KEY_PENDING_WATCH_QC)
                    .remove(KEY_PENDING_WATCH_AT)
                    .remove(KEY_PENDING_WATCH_BASE_PENDING)
                    .remove(KEY_PENDING_WATCH_BASE_VERDICT_AT)
                    .commit()
            }
        }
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
                  // 1.3.6-bos — light home poll (3s) ONLY for
                  // profiles that can change state: the driven
                  // profile, profiles with a known approval, and
                  // profiles already showing a card. Idle home
                  // never wakes a WebView (heat fix preserved).
                  LaunchedEffect(
                      activeAccountId, courierRunning,
                      bossInstructionInFlight, bossReplyWatchActive,
                      isAppForeground
                  ) {
                      while (activeAccountId == null) {
                          if (isAppForeground) {
                              pollHomeApprovalAndStatus()
                          }
                          delay(4_000L)
                      }
                  }
                  Box(modifier = Modifier.fillMaxSize()) {
                    // 1.3.5-bos — driven WebView host. While the
                    // courier / Boss prompt runs and Ambri watches
                    // from home, the driven profile's WebView stays
                    // ATTACHED with a real full-screen layout
                    // behind the opaque home UI (alpha 0, no touch,
                    // no focus, hidden from accessibility). A
                    // detached WebView has zero size, so Gemini's
                    // composer/send button measure 0x0 and cannot
                    // be found/clicked; attached+laid-out fixes
                    // that without forcing the profile on screen.
                    // Only the one driven profile is hosted; the
                    // rest stay detached and paused (heat fix).
                    val drivenAccount = accounts.firstOrNull {
                        it.id in drivenAccountIds
                    }
                    // 1.4.1: while the always-on Boss observer
                    // runs at home, host the warm Boss page
                    // behind home (real layout size) so its
                    // observer/snapshot read a laid-out page
                    // and a manual TUGAS queues here. A driven
                    // courier/watch profile takes the host.
                    val observedBoss = accounts.firstOrNull {
                        it.isBoss && bossObserverActive &&
                            it.id in warmAccountIds
                    }
                    val hostedAccount = if (
                        courierRunning ||
                        bossInstructionInFlight ||
                        bossReplyWatchActive
                    ) {
                        drivenAccount
                    } else {
                        observedBoss
                    }
                    if (hostedAccount != null) {
                        key(hostedAccount.id, drivenRenderEpoch) {
                            DrivenWebViewHost(hostedAccount)
                        }
                    }
                    AccountSwitcherScreen(
                        accounts = accounts,
                        bossAccount = accounts.firstOrNull { it.isBoss },
                        bossPendingTaskCount = bossPendingTasks.size,
                        bossCompletedTaskCount = bossCompletedTasks.size,
                        bossStashedSummaryCount = stashedSummaryCount,
                        courierRunning = courierRunning,
                        bossPromptInFlight = bossInstructionInFlight,
                        bossWatchActive = bossReplyWatchActive,
                        courierUiState = courierUiState,
                        approvalCards = approvalCards.values
                            .sortedBy { it.accountLabel },
                        approvalNotice = approvalNotice,
                        profileWorkStatus = profileWorkStatus,
                        onApprovalDecision = { accountId, action ->
                            decideApproval(accountId, action)
                        },
                        onViewApprovalProfile = { accountId ->
                            viewApprovalProfile(accountId)
                        },
                        onCancelCourier = { cancelCourierOrPrompt() },
                        onDismissCourierPanel = {
                            if (!courierRunning && !bossInstructionInFlight && !bossReplyWatchActive) {
                                courierUiState = null
                            }
                        },
                        onCopyTestReport = { copyTestReport() },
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
                        onClearBossCompletedTasks = { clearBossCompletedTasks() },
                        onClearStashedSummary = { clearStashedSummary() },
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
                                    handleRendererGone(account)
                                },
                                onShowFileChooser = ::launchFileChooser
                            ).also {
                                warmAccountIds = webViewManager.warmAccountIds
                                if (account.isBoss) {
                                    ensureBossObserver()
                                }
                            }
                        },
                        onBackToAccounts = { returnToHome() },
                        onSwitchAccount = { nextAccount ->
                            manualOpenAccount(nextAccount)
                        },
                        navigationLocked = courierRunning || bossInstructionInFlight || bossReplyWatchActive,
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

    /**
     * 1.3.5-bos — attached-but-invisible host for the one driven
     * WebView while Ambri monitors from home. Real layout (so
     * the page viewport/composer/send button have real sizes),
     * alpha 0 behind the opaque home UI, no touch/focus/
     * accessibility. Leaving home for "Lihat profil" hands the
     * same WebView to the workspace; onRelease must not remove
     * it from the workspace if the workspace already adopted it
     * (parent identity check), and must not pause it — the rest
     * schedule / workspace own pausing.
     */
    @Composable
    private fun DrivenWebViewHost(account: MuseAccount) {
        val hostParent = remember(account.id) {
            arrayOfNulls<ViewGroup>(1)
        }
        AndroidView(
            modifier = Modifier.fillMaxSize(),
            factory = { context ->
                registerAccountCallbacks(account)
                webViewManager.getOrCreateWebView(
                    context = context,
                    account = account,
                    onProgressChanged = {},
                    onUsageCaptured = { captured, isManual ->
                        handleUsageCaptured(
                            account.id, captured, showToast = isManual
                        )
                    },
                    onUsageSyncFailed = {},
                    onRendererGone = { handleRendererGone(account) },
                    onShowFileChooser = ::launchFileChooser
                ).also { webView ->
                    warmAccountIds = webViewManager.warmAccountIds
                    // A fresh WebView now exists for this profile:
                    // it is no longer renderer-dead.
                    if (rendererDeadAccountId == account.id) {
                        rendererDeadAccountId = null
                    }
                    // Minor 9: record the first parent on attach,
                    // so onRelease before the first update still
                    // knows which parent is ours.
                    webView.addOnAttachStateChangeListener(
                        object : View.OnAttachStateChangeListener {
                            override fun onViewAttachedToWindow(v: View) {
                                if (hostParent[0] == null) {
                                    hostParent[0] = v.parent as? ViewGroup
                                }
                                v.removeOnAttachStateChangeListener(this)
                            }
                            override fun onViewDetachedFromWindow(v: View) {}
                        }
                    )
                    applyDrivenHostStyle(webView)
                    if (isAppForeground &&
                        (webView.url.isNullOrBlank() ||
                            webView.url == "about:blank")
                    ) {
                        webView.loadUrl(account.targetUrl)
                    }
                    webViewManager.resumeCourierWebView(account.id)
                }
            },
            update = { webView ->
                hostParent[0] = webView.parent as? ViewGroup
                applyDrivenHostStyle(webView)
                webViewManager.resumeCourierWebView(account.id)
            },
            onRelease = { webView ->
                val parent = webView.parent as? ViewGroup
                // Minor 9: hostParent still null means update
                // never ran (released in the first frame); the
                // workspace cannot have adopted it yet, so treat
                // it as ours and clean up instead of leaking an
                // invisible touch-blocked WebView.
                if (parent == null || hostParent[0] == null ||
                    parent === hostParent[0]
                ) {
                    parent?.removeView(webView)
                    // Restore normal styling; getOrCreateWebView
                    // also resets this when the workspace adopts
                    // the view, so it can never open invisible.
                    webView.alpha = 1f
                    webView.isClickable = true
                    webView.isFocusable = true
                    webView.isFocusableInTouchMode = true
                    webView.setOnTouchListener(null)
                    webView.importantForAccessibility =
                        View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
                    // Run finished at home: detaching fires the
                    // manager's onPause, which could freeze
                    // Gemini mid-reply before its TUGAS lines
                    // queue. Resume for the existing grace window;
                    // scheduleHomeWebViewRest pauses everything
                    // once generation ends. Stage switches keep
                    // courierRunning/bossInstructionInFlight true,
                    // so the previous profile still pauses (heat).
                    if (!courierRunning && !bossInstructionInFlight && !bossReplyWatchActive &&
                        isAppForeground
                    ) {
                        webViewManager.resumeCourierWebView(account.id)
                    }
                }
                // else: workspace already adopted this WebView;
                // touching it here would detach/blank the
                // visible profile. Leave it alone.
            }
        )
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun applyDrivenHostStyle(webView: android.webkit.WebView) {
        webView.alpha = 0f
        webView.isClickable = false
        webView.isFocusable = false
        webView.isFocusableInTouchMode = false
        // M2: explicit touch blocker. Alpha 0 + not clickable
        // alone lets taps through gaps in the home UI reach the
        // invisible page (links/buttons under the panel). The
        // listener is removed on workspace adoption
        // (getOrCreateWebView / workspace update) and on release.
        webView.setOnTouchListener { _, _ -> true }
        // Drop native focus so a DOM focus left over from the
        // workspace cannot keep the keyboard up over home. JS
        // insert still works: ed.focus() in the page does not
        // need native view focus, and the touch blocker above
        // prevents tap-to-focus while driven.
        webView.clearFocus()
        webView.importantForAccessibility =
            View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
    }

    /**
     * M3 — renderer death for [account]. Visible workspace:
     * recreate via render epoch (existing behaviour). Driven
     * profile during a run: recreate the driven host a bounded
     * number of times; past the bound mark it renderer-dead so
     * composer/worker waits abort with a specific honest error
     * and the panel cancel stays usable. Idle profile: just
     * refresh warm state; the next open recreates it.
     */
    private fun handleRendererGone(account: MuseAccount) {
        warmAccountIds = webViewManager.warmAccountIds
        // M3-1: record from the first death, driven or visible
        // or idle. Stages snapshot the manager epoch, so a
        // pre-send death that recreates cleanly does not poison
        // a later stage; a post-send death is never lost just
        // because recreation was still within the bound.
        rendererGoneThisRun += account.id
        // 1.4.0-bos: wake an event-driven wait/watch on
        // this profile immediately instead of letting it
        // sleep until the next 45s watchdog. QC1 minor:
        // internal renderer-gone path, separate from page
        // knocks (empty page tokens are rejected).
        doorKnockWake[account.id]?.rendererGone?.invoke()
        if (activeAccountId == account.id) {
            webViewRenderEpoch++
            return
        }
        val driven = (courierRunning || bossInstructionInFlight || bossReplyWatchActive) &&
            account.id in drivenAccountIds
        if (!driven) return
        if (CourierLogic.shouldRecreateRenderer(rendererRecreatesThisRun)) {
            rendererRecreatesThisRun++
            drivenRenderEpoch++
        } else {
            rendererDeadAccountId = account.id
        }
    }

    /** Composer failure wording with renderer-death context. */
    private fun composerFailureFor(
        profileId: String,
        profileLabel: String,
        isBoss: Boolean
    ): String = TestReport.composerFailureMessage(
        profileLabel, isBoss = isBoss,
        diagnostic = lastComposerDiagnostic,
        // QC3 minor 4: only a currently-dead renderer or a
        // death that caused the last composer-wait failure
        // counts for wording — not any death this run.
        rendererGone = rendererDeadAccountId == profileId ||
            composerFailureRendererGoneId == profileId
    )

    /** Record a diagnostic with its capture time (minor 5). */
    private fun setComposerDiagnostic(diagnostic: ComposerDiagnostic?) {
        lastComposerDiagnostic = diagnostic
        lastComposerDiagnosticAtMs =
            if (diagnostic == null) 0L else SystemClock.elapsedRealtime()
    }

    /**
     * 1.3.5-bos — "Salin Laporan Tes": safe clipboard report
     * (version, time, session status, queue, panel stage/
     * message/duration, last error, sanitised result links,
     * last composer diagnostic). No password/cookie/token/
     * chat content — see TestReport's safety contract.
     */
    @Suppress("DEPRECATION")
    private fun copyTestReport() {
        val versionName = runCatching {
            packageManager.getPackageInfo(packageName, 0).versionName
        }.getOrNull() ?: "1.4.1-bos"
        val timeText = SimpleDateFormat(
            "yyyy-MM-dd HH:mm:ss z", Locale.US
        ).format(Date())
        val ordered = accounts.sortedByDescending { it.isBoss }
        val sessions = ordered.map { account ->
            TestReport.sessionLine(
                label = account.label,
                statusLabel = account.status.label,
                warm = account.id in webViewManager.warmAccountIds,
                hasCookie = account.id in cookieAccountIds,
                sessionExpired = account.sessionExpired
            )
        }
        val panel = courierUiState
        val durationSeconds = panel?.let {
            val end = it.finishedAtElapsedMs
                ?: SystemClock.elapsedRealtime()
            ((end - it.startedAtElapsedMs) / 1000L).coerceAtLeast(0L)
        }
        val report = TestReport.format(
            versionName = versionName,
            timeText = timeText,
            sessions = sessions,
            queueCount = bossPendingTasks.size,
            completedCount = bossCompletedTasks.size,
            stashedSummaryCount = stashedSummaryCount,
            panelStage = panel?.stage?.label,
            panelMessage = panel?.message,
            panelDurationSeconds = durationSeconds,
            panelRunning = panel?.running == true,
            lastError = lastPanelError,
            resultLinks = panel?.resultLinks?.map { it.url }
                ?: emptyList(),
            diagnostic = lastComposerDiagnostic,
            diagnosticAgeSeconds = lastComposerDiagnostic?.let {
                ((SystemClock.elapsedRealtime() -
                    lastComposerDiagnosticAtMs) / 1000L).coerceAtLeast(0L)
            },
            workStatusLines = ordered.map { account ->
                "${account.label}: " +
                    (profileWorkStatus[account.id]
                        ?: ProfileWorkStatus.IDLE).label
            },
            courierLogLines = courierEventLog.toList() +
                listOf(
                    "FOREGROUND_SERVICE running=" +
                        CourierForegroundService.isRunning +
                        " belief=" + foregroundServiceRunning +
                        " notifPermission=" +
                        (Build.VERSION.SDK_INT <
                            Build.VERSION_CODES.TIRAMISU ||
                            ContextCompat.checkSelfPermission(
                                this,
                                Manifest.permission
                                    .POST_NOTIFICATIONS
                            ) == PackageManager.PERMISSION_GRANTED) +
                        " startFailed=" +
                        foregroundServiceStartFailed +
                        " activityResumed=" + activityResumed
                ) +
                if (lastCourierStopReason.isNotBlank()) {
                    listOf(
                        "STOP_REASON $lastCourierStopReason"
                    )
                } else {
                    emptyList()
                },
            progressPercent = panel?.progressPercent,
            doorKnockLogLines = doorKnockLog.toList(),
            approvalLines = approvalCards.values.map { card ->
                "${card.accountLabel}: situs " +
                    card.site.ifBlank { "(tidak terbaca)" } +
                    ", pilihan " + card.buttonLabels.keys
                        .joinToString("/") { it.name }
            },
            verdictLine = BossObserverLogic.verdictReportLine(
                verdict = lastBossQcVerdict,
                reason = lastBossVerdictReason,
                totalPending = bossPendingTasks.size
            ),
            observerLine = BossObserverLogic.observerReportLine(
                active = bossObserverActive,
                bossWarm = accounts.firstOrNull { it.isBoss }
                    ?.id in webViewManager.warmAccountIds,
                backgroundWatch = bossBackgroundWatchActive,
                generating = bossObserverGenerating
            )
        )
        val clipboard = getSystemService(
            Context.CLIPBOARD_SERVICE
        ) as? ClipboardManager
        if (clipboard == null) {
            Toast.makeText(
                this, "Clipboard tidak tersedia.", Toast.LENGTH_SHORT
            ).show()
            return
        }
        clipboard.setPrimaryClip(
            ClipData.newPlainText("Laporan Tes Muse Multi", report)
        )
        Toast.makeText(this, "Laporan tes disalin", Toast.LENGTH_SHORT)
            .show()
    }

    override fun onResume() {
        super.onResume()
        activityResumed = true
        isAppForeground = true
        webViewManager.appForeground = true
        // 1.4.1: background Boss watch ends on return; the
        // always-on observer catches up from the page
        // snapshot (a reply that landed while rested still
        // queues, dedupe permitting).
        bossBackgroundWatchActive = false
        ensureBossObserver(wake = true)
        val currentId = activeAccountId
        if (currentId != null) {
            if (sessionStartElapsedMs == 0L) {
                sessionStartElapsedMs = SystemClock.elapsedRealtime()
            }
            webViewManager.resumeActiveWebView(currentId)
        } else {
            refreshTelemetry(probeNetwork = false, checkCookies = true)
        }
        syncForegroundService()
        maybeResumePendingBossWatch()
    }

    override fun onPause() {
        activityResumed = false
        flushActiveSessionDuration()
        webViewManager.flushAllCookies()
        if (courierWorkActive()) {
            // 1.3.8-bos: do NOT cancel courier / Boss send / reply
            // watch on background. Live 2026-12-15 (virtual
            // display, Ambri on main screen): every round died
            // code BACKGROUND at 85%, summary stashed, Muse 2
            // reply truncated before its MP4 link, Gemini REVISI
            // 3x. Keep logical foreground + driven WebViews awake
            // until the run finishes; restIfBackgroundedAfterRun
            // pauses everything then. Non-driven WebViews pause.
            logCourierEvent("BACKGROUND_CONTINUE fgs=" +
                CourierForegroundService.isRunning)
            syncForegroundService()
            webViewManager.pauseOtherWebViews()
            super.onPause()
            return
        }
        // 1.4.1: Boss warm -> bounded background watch
        // under the FGS, so a manual command's reply still
        // queues while Ambri is on his main screen / another
        // app. The observer loop rests everything itself
        // after BACKGROUND_WATCH_CAP_MS. Logical foreground
        // stays off; only the observed Boss page may wake.
        val boss = accounts.firstOrNull { it.isBoss }
        if (boss != null &&
            boss.id in webViewManager.warmAccountIds
        ) {
            bossBackgroundWatchActive = true
            bossBackgroundSinceMs =
                SystemClock.elapsedRealtime()
            isAppForeground = false
            webViewManager.appForeground = false
            webViewManager.bossObserverAccountId = boss.id
            ensureBossObserver(wake = true)
            logCourierEvent("BOSS_BG_WATCH_START")
            syncForegroundService()
            webViewManager.pauseOtherWebViews()
            super.onPause()
            return
        }
        isAppForeground = false
        webViewManager.appForeground = false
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
                    cookieProfileCount = detectedCookies.count { id ->
                        accounts.any { it.id == id && !it.isBoss }
                    },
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
        if (!courierRunning && !bossInstructionInFlight && !bossReplyWatchActive) return false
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
        // 1.3.7: the reply watch alone never traps navigation;
        // Ambri may open a worker while Gemini writes. The watch
        // resumes queue detection when he returns home.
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
        if (courierRunning || bossInstructionInFlight || bossReplyWatchActive) {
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
        val previousIds = drivenAccountIds
        // Narrow keep-awake FIRST: pauseWebView guards keepAwake,
        // so pausing before narrowing was a no-op (QC2 Major).
        updateDrivenAccountIds(setOf(account.id))
        previousIds.forEach { previousId ->
            if (previousId != account.id && previousId != activeAccountId) {
                webViewManager.pauseWebView(previousId)
            }
        }
    }

    /**
     * After a run/prompt ends on the home panel, give Gemini a
     * short grace window to finish its reply (so TUGAS lines can
     * queue), then pause every WebView + timers. Without this,
     * finishing at home left all warm pages awake forever (heat
     * regression). Opening a profile cancels the rest via the
     * activeAccountId check; returning home later pauses at once.
     */
    private fun scheduleHomeWebViewRest(
        clearlyFailedOverride: Boolean? = null
    ) {
        if (bossReplyWatchActive) return
        // 1.4.1: the always-on observer owns the Boss page;
        // this rest only pauses workers (pauseAll skips the
        // observed Boss and global timers under it).
        ensureBossObserver()
        // 1.3.8: run ended while physically backgrounded (virtual
        // display): rest now instead of keeping timers awake.
        if (!activityResumed && !courierWorkActive()) {
            restIfBackgroundedAfterRun()
            return
        }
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
            // Minor 10: a clearly FAILED run sent nothing Gemini
            // could reply to, so it rests at the first check
            // where generating is clearly false (capped even if
            // unknown); completed/cancelled runs keep full grace.
            // QC tahap 3 minor 1: callers whose final stage is
            // only just being set pass clearlyFailed explicitly
            // (the Boss-prompt finally used to schedule BEFORE
            // setting FAILED, so grace never shortened); the
            // stage read is the fallback for settled panels.
            val clearlyFailed = clearlyFailedOverride
                ?: (courierUiState?.stage == CourierStage.FAILED)
            var waitedMs = 0L
            while (waitedMs < 600_000L) {
                delay(15_000L)
                waitedMs += 15_000L
                if (!isAppForeground || activeAccountId != null ||
                    courierRunning || bossInstructionInFlight
                ) {
                    return@launch
                }
                if (waitedMs < CourierLogic.homeRestMinGraceMs(clearlyFailed)) {
                    continue
                }
                val boss = accounts.firstOrNull { it.isBoss }
                val generating = boss?.let {
                    isGeneratingStateSuspend(it.id, isBoss = true)
                }
                if (CourierLogic.shouldRestHomeWebViews(
                        clearlyFailed, waitedMs, generating
                    )
                ) {
                    break
                }
            }
            if (isAppForeground && activeAccountId == null &&
                !courierRunning && !bossInstructionInFlight && !bossReplyWatchActive
            ) {
                webViewManager.pauseAllWebViews()
            }
        }
    }

    private fun logCourierEvent(event: String) {
        val now = SystemClock.elapsedRealtime()
        if (courierLogStartedAtMs == 0L) courierLogStartedAtMs = now
        val atSeconds = ((now - courierLogStartedAtMs) / 1000L)
            .coerceAtLeast(0L)
        courierEventLog += "+${atSeconds}s " +
            event.replace(Regex("\\s+"), " ").take(160)
        // QC1 minor: evict routine lines before FGS /
        // failure / verdict lines.
        val bounded = DoorKnockLogic.boundedCourierLog(
            courierEventLog.toList(), maxLines = 40
        )
        courierEventLog.clear()
        courierEventLog.addAll(bounded)
    }

    private fun resetCourierLog() {
        courierEventLog.clear()
        doorKnockLog.clear()
        lastWorkerWaitFailureCode = ""
        lastWorkerWaitFailureMessage = ""
        courierLogStartedAtMs = SystemClock.elapsedRealtime()
        lastCourierStopReason = ""
        lastCourierExceptionName = null
    }

    /** Wall clock HH:MM:SS for an elapsedRealtime instant. */
    private fun clockTextForElapsed(elapsedMs: Long): String {
        val wallMs = System.currentTimeMillis() -
            (SystemClock.elapsedRealtime() - elapsedMs)
        return SimpleDateFormat("HH:mm:ss", Locale.US)
            .format(Date(wallMs))
    }

    /**
     * 1.4.0-bos: one bounded knock-log line (clock,
     * profile, event, state). Signals only — the knock
     * event carries no chat content by construction.
     */
    private fun logDoorKnock(
        profileLabel: String,
        event: DoorKnockLogic.KnockEvent,
        state: DoorKnockLogic.State
    ) {
        // Generic activity wakes approval checks but would
        // flood the bounded log and push real movement out.
        if (event.kind ==
            DoorKnockLogic.KnockKind.ACTIVITY
        ) {
            return
        }
        doorKnockLog += DoorKnockLogic.knockLogLine(
            clock = clockTextForElapsed(
                SystemClock.elapsedRealtime()
            ),
            profileLabel = profileLabel,
            kind = event.kind,
            waitState = state.waitState
        )
        while (doorKnockLog.size >
            DoorKnockLogic.MAX_KNOCK_LOG_LINES
        ) {
            doorKnockLog.removeAt(0)
        }
    }

    private suspend fun installDoorKnockSuspend(
        profileId: String,
        isBoss: Boolean,
        token: String,
        probe: String
    ): String = withTimeoutOrNull(5_000L) {
        suspendCancellableCoroutine { cont ->
            webViewManager.installDoorKnock(
                profileId, isBoss, token, probe
            ) { result ->
                if (cont.isActive) cont.resume(result)
            }
        }
    } ?: "TIMEOUT"

    private suspend fun doorKnockSnapshotSuspend(
        profileId: String,
        isBoss: Boolean,
        token: String,
        probe: String
    ): JSONObject? {
        val jsonText = withTimeoutOrNull(5_000L) {
            suspendCancellableCoroutine<String> { cont ->
                webViewManager.doorKnockSnapshot(
                    profileId, isBoss, token, probe
                ) { json ->
                    if (cont.isActive) cont.resume(json)
                }
            }
        } ?: return null
        if (jsonText.isBlank()) return null
        return runCatching { JSONObject(jsonText) }.getOrNull()
    }

    /**
     * QC3 Major2: pre-send reply count/hash snapshot.
     * Returns (count, hash); (-1, "") = unknown (timeout,
     * no WebView, or wrong host hostOk=0 — never read as
     * an empty chat). Bounded 3s: a healthy page answers
     * in milliseconds and the send itself is next.
     */
    private suspend fun preSendReplySnapshotSuspend(
        profileId: String,
        isBoss: Boolean
    ): Pair<Int, String> {
        val jsonText = withTimeoutOrNull(3_000L) {
            suspendCancellableCoroutine<String> { cont ->
                webViewManager.preSendReplySnapshot(
                    profileId, isBoss
                ) { json ->
                    if (cont.isActive) cont.resume(json)
                }
            }
        } ?: return -1 to ""
        if (jsonText.isBlank()) return -1 to ""
        val snapshot = runCatching {
            JSONObject(jsonText)
        }.getOrNull() ?: return -1 to ""
        if (snapshot.optInt("hostOk", 0) != 1) return -1 to ""
        val count = snapshot.optInt("replyCount", -1)
        if (count < 0) return -1 to ""
        return count to snapshot.optString("replyHash")
    }

    /** Snapshot JSON -> knock event (watchdog synthesis). */
    private fun knockEventFromSnapshot(
        kind: DoorKnockLogic.KnockKind,
        snapshot: JSONObject,
        replyChanged: Boolean
    ): DoorKnockLogic.KnockEvent = DoorKnockLogic.KnockEvent(
        kind = kind,
        generating = when (snapshot.optInt("generating", -1)) {
            1 -> true
            0 -> false
            else -> null
        },
        replyChanged = replyChanged,
        taskVisible = when (snapshot.optInt("taskVisible", -1)) {
            1 -> true
            0 -> false
            else -> null
        },
        replyHash = snapshot.optString("replyHash"),
        replyLen = snapshot.optInt("replyLen", 0),
        // QC2-1: absent on old snapshots = unknown (-1),
        // never evidence by itself.
        replyCount = snapshot.optInt("replyCount", -1)
            .takeIf { it >= 0 }
    )

    private fun updateCourierUiState(
        stage: CourierStage,
        message: String,
        tasks: List<CourierTaskUiState>? = null,
        activeAccount: MuseAccount? = null,
        running: Boolean = true,
        canCancel: Boolean = true,
        progressPercentOverride: Int? = null,
        progressLabelOverride: String? = null,
        // 1.4.0-bos: knock panel refreshes (last-movement
        // clock) must not flood the bounded courier log;
        // the knock itself is in the door-knock log.
        logEvent: Boolean = true
    ) {
        val previous = courierUiState
        val rawPercent = progressPercentOverride ?: CourierLogic
            .progressPercent(
                stageName = stage.name,
                activeWorkerLabel = activeAccount?.label
                    ?: previous?.activeAccountLabel,
                qcPhase = bossReplyWatchQc ||
                    stage == CourierStage.SENDING_SUMMARY,
                previousPercent = previous?.progressPercent ?: 0
            )
        // Monotonic within a run: Muse 2 (85) before Muse 1
        // must not rewind the bar; explicit overrides for a
        // fresh watch phase still apply via a reset panel.
        val percent = if (progressPercentOverride != null) {
            rawPercent
        } else {
            maxOf(rawPercent, previous?.progressPercent ?: 0)
        }
        if (logEvent) {
            logCourierEvent(
                "STAGE ${stage.name} $percent% — $message"
            )
        }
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
            resultLinks = previous?.resultLinks ?: emptyList(),
            progressPercent = percent,
            progressLabel = progressLabelOverride
                ?: CourierLogic.progressLabel(percent)
        )
        if (!running && (stage == CourierStage.FAILED ||
                stage == CourierStage.CANCELLED)
        ) {
            lastPanelError = message
        }
        if (!running && stage == CourierStage.COMPLETED) {
            lastPanelError = null
        }
        // 1.3.9: keep the foreground-service notification on
        // the honest stage/percent; no-op when no run/service.
        if (foregroundServiceRunning || courierWorkActive()) {
            syncForegroundService()
        }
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
        workerLabel: String? = null,
        logEvent: Boolean = true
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
        val task = updatedTasks.getOrNull(index)
        if (task != null && logEvent) {
            logCourierEvent(
                "TASK ${task.workerLabel} ${task.status.name}" +
                    if (task.detail.isNotBlank()) {
                        " — ${task.detail}"
                    } else {
                        ""
                    }
            )
        }
    }

    /**
     * 1.3.7-bos — keep the Boss WebView driven/awake after a
     * delivered prompt/template ([qcPhase]=false, progress
     * 10 -> 30 -> 40) or courier summary ([qcPhase]=true,
     * progress 95 -> 100 on LOLOS) until Gemini's reply queues
     * TUGAS / lands a verdict / clearly settles.
     * 1.4.0-bos: event-driven ("ketuk pintu") — a
     * MutationObserver in the Gemini page knocks on
     * generating/reply changes and the existing Boss-reply
     * observer queues TUGAS/verdict; a 45s watchdog
     * re-snapshots and applies 10m silence / 20m hard
     * limits. Background and panel cancel end it with an
     * honest panel message, never silently.
     */
    private fun maybeResumePendingBossWatch() {
        val pendingQc = pendingBossWatchQc ?: return
        if (pendingBossWatchSetAtMs > 0L &&
            System.currentTimeMillis() -
                pendingBossWatchSetAtMs >= 1_800_000L
        ) {
            pendingBossWatchQc = null
            logCourierEvent("WATCH_PENDING_EXPIRED")
            return
        }
        if (courierRunning || bossInstructionInFlight ||
            bossReplyWatchActive || !isAppForeground
        ) {
            return
        }
        val boss = accounts.firstOrNull { it.isBoss } ?: return
        // QC3 M-2: capture the park-time baseline BEFORE
        // startBossReplyWatch clears the parked watch
        // (and its baseline fields with it).
        val resumeBaseline = BossObserverLogic.watchBaseline(
            pendingCount = pendingBossWatchBasePending,
            verdictAtMs = pendingBossWatchBaseVerdictAtMs
        )
        startBossReplyWatch(
            boss = boss,
            qcPhase = pendingQc,
            initialPercent = if (pendingQc) 95 else 30,
            initialMessage = "Melanjutkan pemantauan " +
                "balasan Gemini dari beranda.",
            resumeEvidence = true,
            resumeBaseline = resumeBaseline
        )
    }

    private fun startBossReplyWatch(
        boss: MuseAccount,
        qcPhase: Boolean,
        initialPercent: Int,
        initialMessage: String,
        resumeEvidence: Boolean = false,
        // QC3 M-2: park-time baseline for resume
        // fast-settle; null on a fresh watch.
        resumeBaseline: BossObserverLogic.WatchBaseline? =
            null
    ) {
        if (activityDestroyed) return
        bossReplyWatchJob?.cancel()
        val generation = ++bossReplyWatchGeneration
        pendingBossWatchQc = null
        bossReplyWatchQc = qcPhase
        bossReplyWatchActive = true
        beginForegroundRun()
        homeRestJob?.cancel()
        updateDrivenAccountIds(setOf(boss.id))
        setWorkStatus(boss.id, ProfileWorkStatus.WORKING)
        // QC1-6: baseline is the queue/verdict state at
        // watch start, fresh or resumed — never zeroed.
        // Queue/verdict that landed before an interruption
        // is already on home; zeroing made it settle as a
        // fresh 40% / fresh verdict. The resumed watch
        // settles only on evidence after this baseline, or
        // ends honestly naming the total queue.
        val watchBaseline = BossObserverLogic.watchBaseline(
            pendingCount = bossPendingTasks.size,
            verdictAtMs = lastBossQcVerdictAtMs
        )
        val baselinePending = watchBaseline.pendingCount
        logCourierEvent(
            "WATCH_START qc=$qcPhase " +
                "pending=$baselinePending " +
                "resume=$resumeEvidence"
        )
        updateCourierUiState(
            stage = CourierStage.WAITING_BOSS_REPLY,
            message = initialMessage,
            activeAccount = boss,
            progressPercentOverride = initialPercent
        )
        bossReplyWatchJob = lifecycleScope.launch {
            val watchStartMs = SystemClock.elapsedRealtime()
            var notGeneratingPolls = 0
            var announcedWriting = false
            var finished = false
            // Reply-text stability: the Gemini stop-button
            // selector is UNVERIFIED-LIVE, so not-generating
            // alone never settles the watch. The reply must
            // CHANGE from baseline and then stay identical
            // across polls (hash only; content never logged).
            var baselineReplyHash: String? = null
            var lastReplyHash: String? = null
            var stableReplyPolls = 0
            var replyChanged = false
            var unknownSinceMs = 0L
            var awayPausedMs = 0L
            // 1.4.0-bos door-knock state for this watch.
            val knockToken = "dk-${++doorKnockSequence}-" +
                "e${webViewManager.rendererEpoch(boss.id)}"
            val knockEpochAtStart =
                webViewManager.rendererEpoch(boss.id)
            val knockChannel =
                Channel<DoorKnockLogic.KnockEvent>(
                    Channel.UNLIMITED
                )
            var knockState = DoorKnockLogic.initial(watchStartMs)
            var nextWatchdogAtMs = watchStartMs +
                DoorKnockLogic.WATCHDOG_INTERVAL_MS
            var lastKnockPanelAtMs = 0L
            var watchFailureMessage = ""
            registerDoorKnockWake(boss.id, knockToken, knockChannel)
            var bossConfirmFailures = 0
            var bossConfirmFailFirstAtMs = 0L
            var bossConfirmFatal:
                DoorKnockLogic.Decision? = null
            var lastAwayFgsSyncMs = 0L
            fun replySettled(
                verdictFresh: Boolean = false,
                newPending: Int = 0
            ): Boolean = CourierLogic.bossWatchSettled(
                replyChanged = replyChanged,
                verdictFresh = verdictFresh,
                newPending = newPending,
                stableReplyPolls = stableReplyPolls,
                // Page died after evidence landed: unknown
                // state for 45s + stable text also settles,
                // instead of a false FAILED. A REPLY_STABLE
                // knock or a 45s-unchanged watchdog hash
                // sets stable/not-generating directly.
                notGeneratingPolls = if (unknownSinceMs > 0L &&
                    SystemClock.elapsedRealtime() -
                        unknownSinceMs >= 45_000L
                ) {
                    maxOf(notGeneratingPolls, 2)
                } else {
                    notGeneratingPolls
                }
            )
            fun announceWriting() {
                if (announcedWriting) return
                announcedWriting = true
                setWorkStatus(boss.id, ProfileWorkStatus.WORKING)
                updateCourierUiState(
                    stage = CourierStage.WAITING_BOSS_REPLY,
                    message = if (qcPhase) {
                        "Gemini sedang QC hasil pekerja — " +
                            "pantau dari beranda."
                    } else {
                        "Gemini sedang menulis tugas — " +
                            "antrean akan muncul otomatis " +
                            "di beranda."
                    },
                    activeAccount = boss,
                    progressPercentOverride =
                        if (qcPhase) 95 else 30
                )
            }
            // QC3 Minor2: ONE confirm-failure counter for
            // both the REPLY_STABLE knock confirm and the
            // 45s watchdog confirm. Previously only stable-
            // knock failures counted toward the fatal
            // decision, so a page whose stable knock never
            // arrives (generating probe stuck unknown, JS
            // stable timer now bounded) looped to the hard
            // cap. Unsettle + 45s watchdog backoff, never
            // tight retry; repeated failures end with the
            // named decision (same thresholds as the worker
            // confirm). A readable watchdog / confirmed
            // stable knock resets the counter.
            // QC4 minor: fresh verdict / newly queued
            // tasks mean the Boss reply already landed;
            // that evidence outranks any confirm failure.
            fun bossEvidenceLandedNow(): Boolean =
                DoorKnockLogic.bossEvidenceLanded(
                    qcPhase = qcPhase,
                    verdictFresh = qcPhase &&
                        BossObserverLogic.verdictFreshSince(
                            watchBaseline,
                            lastBossQcVerdictAtMs
                        ),
                    newPending = BossObserverLogic
                        .freshPendingSince(
                            watchBaseline,
                            bossPendingTasks.size
                        )
                )
            fun noteBossConfirmFailure(source: String) {
                // QC4 minor: never count a confirm failure
                // once verdict/queue evidence landed, and
                // never reset the stable polls settlement
                // needs — clear any earlier fatal instead.
                if (bossEvidenceLandedNow()) {
                    bossConfirmFailures = 0
                    bossConfirmFailFirstAtMs = 0L
                    bossConfirmFatal = null
                    logCourierEvent(
                        "WATCH_CONFIRM_EVIDENCE_LANDED source=" +
                            source
                    )
                    return
                }
                val failNowMs = SystemClock.elapsedRealtime()
                if (bossConfirmFailures == 0) {
                    bossConfirmFailFirstAtMs = failNowMs
                }
                bossConfirmFailures++
                knockState = DoorKnockLogic.unsettled(knockState)
                stableReplyPolls = 0
                nextWatchdogAtMs = maxOf(
                    nextWatchdogAtMs,
                    failNowMs +
                        DoorKnockLogic.WATCHDOG_INTERVAL_MS
                )
                bossConfirmFatal = DoorKnockLogic
                    .confirmFailureDecision(
                        reason = DoorKnockLogic
                            .ConfirmFailure.READ_FAILED,
                        consecutiveFailures =
                            bossConfirmFailures,
                        spanMs = failNowMs -
                            bossConfirmFailFirstAtMs
                    )
                logCourierEvent(
                    "WATCH_CONFIRM_FAIL source=" + source +
                        " n=" + bossConfirmFailures +
                        " backoff45s"
                )
            }
            try {
                val installResult = installDoorKnockSuspend(
                    boss.id, isBoss = true,
                    token = knockToken, probe = ""
                )
                logCourierEvent(
                    "WATCH_KNOCK_INSTALL $installResult"
                )
                var initialGenerating: Boolean? = null
                doorKnockSnapshotSuspend(
                    boss.id, isBoss = true,
                    token = knockToken, probe = ""
                )?.let { snapshot ->
                    val event = knockEventFromSnapshot(
                        DoorKnockLogic.KnockKind.INSTALLED,
                        snapshot,
                        replyChanged = false
                    )
                    initialGenerating = event.generating
                    knockState = DoorKnockLogic.onEvent(
                        knockState, event,
                        SystemClock.elapsedRealtime()
                    )
                    logDoorKnock(boss.label, event, knockState)
                }
                // 1.4.1: seed the reply baseline NOW, before
                // any knock can claim a change. Live 1.4.0
                // settled "selesai, belum ada TUGAS" at 12s:
                // an early REPLY_CHANGED/STABLE knock on the
                // old/partial reply granted full credit with
                // no baseline to compare against.
                readReplyOrNullSuspend(
                    boss.id, isBoss = true, timeoutMs = 2_000L
                )?.let { baselineText ->
                    val hash = BossCourier.replyFingerprint(
                        baselineText.length.toString() + ":" +
                            baselineText.takeLast(2_000)
                    )
                    baselineReplyHash = hash
                    lastReplyHash = hash
                }
                // QC2 minor + QC3 M-2: resumed watch whose
                // queue/verdict CHANGED from the park-time
                // baseline during the interruption settles
                // NOW, honestly naming that evidence —
                // never stuck for the 120s no-reply bound.
                // A leftover queue / old verdict that
                // already existed at park time does NOT
                // settle: the watch keeps watching for the
                // genuinely new reply. No baseline supplied
                // (should not happen on resume) falls back
                // to the watch-start baseline, which can
                // never fast-settle. Still generating =
                // keep watching instead.
                val resumeMessage = BossObserverLogic
                    .resumePreExistingSettleMessage(
                        resumeEvidence = resumeEvidence,
                        qcPhase = qcPhase,
                        pendingCount =
                            bossPendingTasks.size,
                        verdict = lastBossQcVerdict,
                        baseline = resumeBaseline
                            ?: watchBaseline,
                        verdictAtMs = lastBossQcVerdictAtMs
                    )
                if (resumeMessage != null &&
                    initialGenerating != true
                ) {
                    logCourierEvent(
                        "WATCH_RESUME_PREEXISTING qc=" +
                            "$qcPhase pending=" +
                            bossPendingTasks.size +
                            " basePending=" +
                            (resumeBaseline?.pendingCount
                                ?: -1)
                    )
                    setWorkStatus(
                        boss.id, ProfileWorkStatus.DONE
                    )
                    updateCourierUiState(
                        stage = if (
                            bossPendingTasks.isNotEmpty()
                        ) {
                            CourierStage.QUEUE_READY
                        } else {
                            CourierStage.BOSS_REPLY_DONE
                        },
                        message = resumeMessage,
                        activeAccount = boss,
                        running = false,
                        progressPercentOverride =
                            if (qcPhase) 95 else 40
                    )
                    finished = true
                }
                while (!finished &&
                    SystemClock.elapsedRealtime() -
                    watchStartMs - awayPausedMs <
                    DoorKnockLogic.BOSS_HARD_LIMIT_MS
                ) {
                    if (!isAppForeground) break
                    // Ambri opened a worker profile: Boss page
                    // is paused, so pause the watch deadline
                    // too instead of timing out on him.
                    if (activeAccountId != null &&
                        activeAccountId != boss.id
                    ) {
                        if (awayPausedMs >= 1_800_000L) {
                            parkPendingBossWatch(qcPhase)
                            // Honest bound: away pause can
                            // extend the 20m hard cap by at
                            // most +30m, then the watch is
                            // parked for resume, not endless.
                            logCourierEvent(
                                "WATCH_AWAY_CAP awayMin=" +
                                    (awayPausedMs / 60_000L) +
                                    " hardCapPlusMax30m"
                            )
                            break
                        }
                        // QC1 minor: away poll 5s (was 2s),
                        // FGS sync throttled to 15s; paused
                        // time measured, not assumed.
                        val awayNowMs =
                            SystemClock.elapsedRealtime()
                        if (awayNowMs - lastAwayFgsSyncMs >=
                            15_000L
                        ) {
                            lastAwayFgsSyncMs = awayNowMs
                            syncForegroundService()
                        }
                        val awayStartMs =
                            SystemClock.elapsedRealtime()
                        delay(5_000L)
                        val awayMs =
                            SystemClock.elapsedRealtime() -
                                awayStartMs
                        awayPausedMs += awayMs
                        // Away time is not Gemini silence.
                        knockState = DoorKnockLogic
                            .shiftForApproval(knockState, awayMs)
                        nextWatchdogAtMs += awayMs
                        continue
                    }
                    if (generation != bossReplyWatchGeneration) {
                        break
                    }
                    // 1.4.0-bos: silence/hard decision before
                    // sleeping on the knock channel. Gemini
                    // generating does not extend silence: a
                    // writing reply changes its text, so 10
                    // quiet minutes means stuck.
                    val decisionNowMs =
                        SystemClock.elapsedRealtime()
                    val decision = DoorKnockLogic.decide(
                        state = knockState,
                        nowMs = decisionNowMs,
                        silenceLimitMs =
                            DoorKnockLogic.BOSS_SILENCE_LIMIT_MS,
                        hardLimitMs =
                            DoorKnockLogic.BOSS_HARD_LIMIT_MS,
                        generatingExtendsSilence = false
                    )
                    if (decision !=
                        DoorKnockLogic.Decision.CONTINUE &&
                        decision !=
                        DoorKnockLogic.Decision.SETTLED
                    ) {
                        watchFailureMessage =
                            DoorKnockLogic.failureMessage(
                                decision, "Gemini"
                            )
                        logCourierEvent(
                            "WATCH_KNOCK_FAIL " +
                                DoorKnockLogic.failureCode(decision)
                        )
                        setWorkStatus(
                            boss.id, ProfileWorkStatus.IDLE
                        )
                        updateCourierUiState(
                            stage = CourierStage.FAILED,
                            message = watchFailureMessage +
                                if (bossPendingTasks.isNotEmpty()) {
                                    " Total antrean " +
                                        "${bossPendingTasks.size} " +
                                        "tugas tetap ada di beranda."
                                } else {
                                    ""
                                },
                            activeAccount = boss,
                            running = false
                        )
                        finished = true
                        break
                    }
                    val waitMs = minOf(
                        nextWatchdogAtMs - decisionNowMs,
                        DoorKnockLogic.msUntilDecision(
                            state = knockState,
                            nowMs = decisionNowMs,
                            silenceLimitMs =
                                DoorKnockLogic
                                    .BOSS_SILENCE_LIMIT_MS,
                            hardLimitMs =
                                DoorKnockLogic.BOSS_HARD_LIMIT_MS,
                            generatingExtendsSilence = false
                        )
                    ).coerceIn(
                        250L,
                        DoorKnockLogic.WATCHDOG_INTERVAL_MS
                    )
                    val knockEvent = withTimeoutOrNull(waitMs) {
                        knockChannel.receive()
                    }
                    var generating: Boolean? =
                        knockEvent?.generating
                    if (knockEvent == null) {
                        nextWatchdogAtMs =
                            SystemClock.elapsedRealtime() +
                                DoorKnockLogic.WATCHDOG_INTERVAL_MS
                        syncForegroundService()
                        var snapshotSeen = false
                        doorKnockSnapshotSuspend(
                            boss.id, isBoss = true,
                            token = knockToken, probe = ""
                        )?.let { snapshot ->
                            snapshotSeen = true
                            // QC4 minor: snapshot hash change
                            // is a reply change — feed the
                            // silence clock even when the
                            // observer knock was missed.
                            val event = knockEventFromSnapshot(
                                DoorKnockLogic.KnockKind.WATCHDOG,
                                snapshot,
                                replyChanged = DoorKnockLogic
                                    .watchdogReplyChanged(
                                        knockState.lastReplyHash,
                                        snapshot.optString(
                                            "replyHash"
                                        )
                                    )
                            )
                            knockState = DoorKnockLogic.onEvent(
                                knockState, event,
                                SystemClock.elapsedRealtime()
                            )
                            logDoorKnock(
                                boss.label, event, knockState
                            )
                            generating = event.generating
                        }
                        val reply = readReplyOrNullSuspend(
                            boss.id, isBoss = true,
                            timeoutMs = 2_000L
                        )
                        var watchdogHashChanged = false
                        if (reply != null) {
                            val hash = BossCourier
                                .replyFingerprint(
                                    reply.length.toString() + ":" +
                                        reply.takeLast(2_000)
                                )
                            if (baselineReplyHash == null) {
                                baselineReplyHash = hash
                                lastReplyHash = hash
                            } else if (hash == lastReplyHash) {
                                // 45s unchanged is stronger
                                // than the old 3x2s polls —
                                // but only as settlement
                                // credit when it is a NEW
                                // reply vs baseline (1.4.1).
                                if (hash != baselineReplyHash) {
                                    replyChanged = true
                                    stableReplyPolls = maxOf(
                                        stableReplyPolls, 3
                                    )
                                }
                            } else {
                                watchdogHashChanged = true
                                lastReplyHash = hash
                                stableReplyPolls = 0
                                if (hash != baselineReplyHash) {
                                    replyChanged = true
                                }
                            }
                        }
                        // Heat (QC2 minor): the snapshot
                        // already ran the same generating
                        // probe; only re-probe when it
                        // answered nothing at all.
                        if (!snapshotSeen) {
                            generating = isGeneratingStateSuspend(
                                boss.id, isBoss = true,
                                timeoutMs = 2_000L
                            ) ?: generating
                        }
                        when (generating) {
                            true -> {
                                notGeneratingPolls = 0
                                unknownSinceMs = 0L
                                setWorkStatus(
                                    boss.id,
                                    ProfileWorkStatus.WORKING
                                )
                                announceWriting()
                            }
                            false -> {
                                notGeneratingPolls = maxOf(
                                    notGeneratingPolls, 2
                                )
                                unknownSinceMs = 0L
                            }
                            null -> {
                                if (unknownSinceMs == 0L) {
                                    unknownSinceMs =
                                        SystemClock
                                            .elapsedRealtime()
                                }
                            }
                        }
                        if (reply == null &&
                            generating == null &&
                            unknownSinceMs == 0L
                        ) {
                            unknownSinceMs =
                                SystemClock.elapsedRealtime()
                        }
                        // QC3 Minor2: watchdog confirm
                        // failures count toward the same
                        // fatal decision as stable-knock
                        // failures (see noteBossConfirmFailure).
                        // A hash that just changed is
                        // progress, not failure; a readable
                        // reply with a known generating
                        // state resets the counter.
                        if (DoorKnockLogic
                                .bossWatchdogConfirmFailure(
                                    replyReadable =
                                        reply != null,
                                    generating = generating,
                                    replyHashChanged =
                                        watchdogHashChanged,
                                    evidenceLanded =
                                        bossEvidenceLandedNow()
                                )
                        ) {
                            noteBossConfirmFailure("watchdog")
                        } else {
                            bossConfirmFailures = 0
                            bossConfirmFailFirstAtMs = 0L
                        }
                    } else {
                        knockState = DoorKnockLogic.onEvent(
                            knockState, knockEvent,
                            SystemClock.elapsedRealtime()
                        )
                        logDoorKnock(
                            boss.label, knockEvent, knockState
                        )
                        when (knockEvent.kind) {
                            DoorKnockLogic.KnockKind
                                .REPLY_CHANGED -> {
                                // 1.4.1: a knock alone is not
                                // proof of a NEW reply (old
                                // reply re-render knocks too).
                                // replyChanged is set only by
                                // hash-vs-baseline confirms
                                // (stable knock / watchdog).
                                stableReplyPolls = 0
                                if (generating == true) {
                                    notGeneratingPolls = 0
                                    announceWriting()
                                }
                            }
                            DoorKnockLogic.KnockKind
                                .REPLY_STABLE -> {
                                // QC1 M3: a page stable knock
                                // alone never settles the Boss
                                // watch. Confirm natively once
                                // (snapshot + reply read +
                                // generating) before granting
                                // stable/not-generating credit.
                                val snap = doorKnockSnapshotSuspend(
                                    boss.id, isBoss = true,
                                    token = knockToken, probe = ""
                                )
                                val snapGenerating = snap
                                    ?.optInt("generating", -1)
                                val snapReplyLen = snap
                                    ?.optInt("replyLen", 0) ?: 0
                                val replyText =
                                    readReplyOrNullSuspend(
                                        boss.id, isBoss = true,
                                        timeoutMs = 2_000L
                                    )
                                val nativeGenerating =
                                    isGeneratingStateSuspend(
                                        boss.id, isBoss = true,
                                        timeoutMs = 2_000L
                                    )
                                val confirmed =
                                    snapGenerating == 0 &&
                                        snapReplyLen > 0 &&
                                        !replyText.isNullOrBlank() &&
                                        nativeGenerating == false &&
                                        (knockEvent.replyLen
                                            ?: 0) > 0 &&
                                        knockEvent.generating ==
                                            false
                                if (confirmed) {
                                    val hash = BossCourier
                                        .replyFingerprint(
                                            replyText!!.length
                                                .toString() + ":" +
                                                replyText
                                                    .takeLast(2_000)
                                        )
                                    // Only a hash that differs
                                    // from a known baseline is
                                    // a changed reply; a first
                                    // confirmed hash seeds the
                                    // baseline without claiming
                                    // change (queue/verdict
                                    // evidence still settles).
                                    // 1.4.1: stable/not-generating
                                    // credit ONLY for a changed
                                    // reply — the old reply
                                    // sitting stable while Gemini
                                    // thinks must never settle
                                    // the watch as "finished".
                                    if (baselineReplyHash ==
                                        null
                                    ) {
                                        baselineReplyHash = hash
                                    } else if (hash !=
                                        baselineReplyHash
                                    ) {
                                        replyChanged = true
                                        stableReplyPolls = maxOf(
                                            stableReplyPolls, 3
                                        )
                                        notGeneratingPolls =
                                            maxOf(
                                                notGeneratingPolls,
                                                2
                                            )
                                    }
                                    unknownSinceMs = 0L
                                    bossConfirmFailures = 0
                                    bossConfirmFailFirstAtMs = 0L
                                    lastReplyHash = hash
                                } else {
                                    // QC2 minor + QC3 Minor2:
                                    // shared confirm-failure
                                    // counter (stable knock and
                                    // watchdog alike).
                                    noteBossConfirmFailure(
                                        "stable"
                                    )
                                }
                            }
                            DoorKnockLogic.KnockKind
                                .GENERATING_STARTED -> {
                                notGeneratingPolls = 0
                                unknownSinceMs = 0L
                                announceWriting()
                            }
                            DoorKnockLogic.KnockKind
                                .GENERATING_STOPPED -> {
                                notGeneratingPolls = maxOf(
                                    notGeneratingPolls, 1
                                )
                            }
                            else -> Unit
                        }
                    }
                    // QC1 minor: queue can shrink during
                    // the watch; a negative delta is not
                    // fresh work.
                    val newPending = BossObserverLogic
                        .freshPendingSince(
                            watchBaseline,
                            bossPendingTasks.size
                        )
                    val verdictFresh = qcPhase &&
                        BossObserverLogic.verdictFreshSince(
                            watchBaseline,
                            lastBossQcVerdictAtMs
                        )
                    // QC phase: verdict outranks queue, progress
                    // stays 95 (revision queue) or 100 (LOLOS).
                    if (verdictFresh &&
                        replySettled(verdictFresh, newPending)
                    ) {
                        setWorkStatus(
                            boss.id, ProfileWorkStatus.DONE
                        )
                        when (lastBossQcVerdict) {
                            "LOLOS" -> updateCourierUiState(
                                stage = CourierStage.COMPLETED,
                                message = "Gemini QC: LOLOS. " +
                                    "Link MP4 ada di balasan " +
                                    "Gemini dan panel hasil." +
                                    if (bossPendingTasks
                                            .isNotEmpty()
                                    ) {
                                        " Total antrean " +
                                            "${bossPendingTasks.size} " +
                                            "tugas lanjutan di " +
                                            "beranda."
                                    } else {
                                        ""
                                    },
                                activeAccount = boss,
                                running = false,
                                progressPercentOverride = 100
                            )
                            "DITAHAN" -> updateCourierUiState(
                                stage = CourierStage
                                    .BOSS_REPLY_DONE,
                                message = BossObserverLogic
                                    .ditahanPanelMessage(
                                        lastBossVerdictReason,
                                        bossPendingTasks.size
                                    ),
                                activeAccount = boss,
                                running = false,
                                progressPercentOverride = 95,
                                progressLabelOverride =
                                    "QC Gemini: DITAHAN"
                            )
                            else -> updateCourierUiState(
                                stage = if (newPending > 0) {
                                    CourierStage.QUEUE_READY
                                } else {
                                    CourierStage.BOSS_REPLY_DONE
                                },
                                // 1.4.0-bos: total pending is
                                // the headline count, same
                                // number as the queue button
                                // (root cause of 1 vs 2).
                                message = DoorKnockLogic
                                    .queuePanelMessage(
                                        freshCount = newPending,
                                        totalPending =
                                            bossPendingTasks.size,
                                        revision = true
                                    ),
                                activeAccount = boss,
                                running = false,
                                progressPercentOverride = 95,
                                progressLabelOverride =
                                    "QC Gemini: REVISI"
                            )
                        }
                        finished = true
                        break
                    }
                    if (newPending > 0 && !qcPhase &&
                        replySettled(false, newPending)
                    ) {
                        setWorkStatus(
                            boss.id, ProfileWorkStatus.DONE
                        )
                        updateCourierUiState(
                            stage = CourierStage.QUEUE_READY,
                            message = DoorKnockLogic
                                .queuePanelMessage(
                                    freshCount = newPending,
                                    totalPending =
                                        bossPendingTasks.size,
                                    revision = false
                                ),
                            activeAccount = boss,
                            running = false,
                            progressPercentOverride = 40
                        )
                        finished = true
                        break
                    }
                    if (newPending > 0 && qcPhase &&
                        !verdictFresh &&
                        replySettled(false, newPending)
                    ) {
                        setWorkStatus(
                            boss.id, ProfileWorkStatus.DONE
                        )
                        updateCourierUiState(
                            stage = CourierStage.QUEUE_READY,
                            message = "Verdict QC tidak " +
                                "terdeteksi. " + DoorKnockLogic
                                .queuePanelMessage(
                                    freshCount = newPending,
                                    totalPending =
                                        bossPendingTasks.size,
                                    revision = false
                                ),
                            activeAccount = boss,
                            running = false,
                            progressPercentOverride = 95,
                            progressLabelOverride = "QC Gemini"
                        )
                        finished = true
                        break
                    }
                    // QC4 minor: evidence-landed settlement
                    // above runs before this fatal decision,
                    // and landed verdict/queue evidence
                    // suppresses the fatal outright — the
                    // watch keeps waiting for settlement
                    // instead of failing over a reply that
                    // already arrived.
                    if (bossConfirmFatal != null &&
                        DoorKnockLogic.bossEvidenceLanded(
                            qcPhase = qcPhase,
                            verdictFresh = verdictFresh,
                            newPending = newPending
                        )
                    ) {
                        bossConfirmFatal = null
                        bossConfirmFailures = 0
                        bossConfirmFailFirstAtMs = 0L
                        logCourierEvent(
                            "WATCH_CONFIRM_FATAL_SUPPRESSED " +
                                "evidenceLanded"
                        )
                    }
                    // QC2 minor + QC3 Minor2: repeated Boss
                    // confirm failures (stable knock or
                    // watchdog) end the watch with the named
                    // decision, queue/verdict already landed
                    // stays on home.
                    bossConfirmFatal?.let { fatal ->
                        watchFailureMessage =
                            DoorKnockLogic.failureMessage(
                                fatal, "Gemini"
                            )
                        logCourierEvent(
                            "WATCH_CONFIRM_FATAL " +
                                DoorKnockLogic.failureCode(fatal)
                        )
                        setWorkStatus(
                            boss.id, ProfileWorkStatus.IDLE
                        )
                        updateCourierUiState(
                            stage = CourierStage.FAILED,
                            message = watchFailureMessage +
                                if (bossPendingTasks
                                        .isNotEmpty()
                                ) {
                                    " Total antrean " +
                                        "${bossPendingTasks.size} " +
                                        "tugas tetap ada di " +
                                        "beranda."
                                } else {
                                    ""
                                },
                            activeAccount = boss,
                            running = false,
                            progressPercentOverride =
                                if (qcPhase) 95 else 30
                        )
                        finished = true
                    }
                    if (finished) break
                    // Generating/reply state was gathered by
                    // the knock or the 45s watchdog above;
                    // no 2s polling remains in this watch.
                    if (unknownSinceMs > 0L &&
                        SystemClock.elapsedRealtime() -
                            unknownSinceMs >= 45_000L &&
                        !replyChanged &&
                        bossPendingTasks.size <= baselinePending &&
                        !verdictFresh
                    ) {
                        logCourierEvent("WATCH_UNKNOWN_STATE")
                        lastCourierStopReason =
                            "WATCH_UNKNOWN_STATE"
                        setWorkStatus(
                            boss.id, ProfileWorkStatus.IDLE
                        )
                        updateCourierUiState(
                            stage = CourierStage.BOSS_REPLY_DONE,
                            message = "Status Gemini tidak " +
                                "terbaca (halaman login / WebView " +
                                "tidak menjawab) — pemantauan " +
                                "dihentikan. Buka profil Bos " +
                                "untuk cek.",
                            activeAccount = boss,
                            running = false,
                            progressPercentOverride =
                                if (qcPhase) 95 else 30,
                            progressLabelOverride =
                                "Status Gemini tidak terbaca"
                        )
                        finished = true
                        break
                    }
                    val elapsed = SystemClock.elapsedRealtime() -
                        watchStartMs - awayPausedMs
                    // 1.4.1: never declare "finished, no
                    // TUGAS" before the reply is proven
                    // changed-vs-baseline + stable + not
                    // generating for a minimum watch age
                    // (live premature settle at 12s ended
                    // the watch and the queue only appeared
                    // after opening the Boss profile).
                    val settledNoQueue = CourierLogic
                        .bossWatchNoQueueSettled(
                            elapsedMs = elapsed,
                            replyChangedFromBaseline =
                                replyChanged,
                            stableReplyPolls =
                                stableReplyPolls,
                            notGeneratingPolls =
                                notGeneratingPolls,
                            verdictFresh = verdictFresh,
                            newPending = newPending
                        )
                    if (settledNoQueue &&
                        bossPendingTasks.size <= baselinePending &&
                        !verdictFresh
                    ) {
                        setWorkStatus(
                            boss.id, ProfileWorkStatus.DONE
                        )
                        updateCourierUiState(
                            stage = CourierStage.BOSS_REPLY_DONE,
                            message = if (qcPhase) {
                                "Balasan QC Gemini selesai, " +
                                    "tapi verdict " +
                                    "LOLOS/REVISI/DITAHAN " +
                                    "tidak terdeteksi otomatis. " +
                                    "Cek chat Gemini."
                            } else if (!replyChanged) {
                                "Belum ada balasan Gemini yang " +
                                    "terdeteksi. Cek chat Gemini " +
                                    "— jangan kirim ulang sebelum " +
                                    "memastikan."
                            } else {
                                "Balasan Gemini selesai, tapi " +
                                    "belum ada TUGAS yang " +
                                    "terdeteksi. Cek chat Gemini " +
                                    "/ format TUGAS-nya."
                            } + if (bossPendingTasks.isNotEmpty()) {
                                " Total antrean " +
                                    "${bossPendingTasks.size} " +
                                    "tugas tetap ada di beranda."
                            } else {
                                ""
                            },
                            activeAccount = boss,
                            running = false,
                            progressPercentOverride =
                                if (qcPhase) 95 else 30,
                            progressLabelOverride = if (qcPhase) {
                                "QC Gemini"
                            } else {
                                "Balasan selesai, belum ada TUGAS"
                            }
                        )
                        finished = true
                        break
                    }
                    // Honest knock panel line, throttled;
                    // percent stays the stage milestone.
                    val panelNowMs =
                        SystemClock.elapsedRealtime()
                    if (panelNowMs - lastKnockPanelAtMs >=
                        5_000L
                    ) {
                        lastKnockPanelAtMs = panelNowMs
                        updateCourierUiState(
                            stage = CourierStage
                                .WAITING_BOSS_REPLY,
                            message = DoorKnockLogic
                                .panelMessage(
                                    label = "Gemini",
                                    state = knockState,
                                    lastMovementClock =
                                        clockTextForElapsed(
                                            knockState
                                                .lastMovementAtMs
                                        )
                                ),
                            activeAccount = boss,
                            progressPercentOverride =
                                if (qcPhase) 95 else 30,
                            logEvent = false
                        )
                    }
                }
                if (!finished && isAppForeground &&
                    currentCoroutineContext().isActive &&
                    generation == bossReplyWatchGeneration
                ) {
                    logCourierEvent("WATCH_TIMEOUT")
                    setWorkStatus(boss.id, ProfileWorkStatus.IDLE)
                    updateCourierUiState(
                        stage = CourierStage.FAILED,
                        message = watchFailureMessage.ifBlank {
                            "Menunggu balasan Gemini melewati " +
                                "batas maksimum 20 menit — " +
                                "pemantauan dihentikan supaya " +
                                "HP tidak panas. Buka profil " +
                                "Bos untuk cek balasannya."
                        } + if (bossPendingTasks.isNotEmpty()) {
                            " Total antrean " +
                                "${bossPendingTasks.size} tugas " +
                                "tetap ada di beranda."
                        } else {
                            ""
                        },
                        activeAccount = boss,
                        running = false
                    )
                }
            } catch (e: CancellationException) {
                logCourierEvent("WATCH_CANCELLED")
                throw e
            } finally {
                // QC1 M4: cleanup is identity/token-checked.
                // This watch always removes its OWN wake,
                // observer (JS token guard) and channel —
                // even when cancel/supersede already bumped
                // the generation, which used to leak all
                // three. Shared state is only torn down by
                // the current generation, so a stale finally
                // never kills a newer watch.
                unregisterDoorKnockWake(boss.id, knockToken)
                if (!CourierLogic.rendererEpochChanged(
                        knockEpochAtStart,
                        webViewManager.rendererEpoch(boss.id)
                    )
                ) {
                    webViewManager.removeDoorKnock(
                        boss.id, knockToken
                    )
                }
                knockChannel.close()
                if (DoorKnockLogic.shouldCleanupShared(
                        generation, bossReplyWatchGeneration
                    )
                ) {
                    bossReplyWatchActive = false
                    bossReplyWatchQc = false
                    // QC1 M1: clear keep-awake BEFORE resting,
                    // or pauseAllWebViews skips the Boss page
                    // and global timers run on in background.
                    if (!courierRunning &&
                        !bossInstructionInFlight
                    ) {
                        updateDrivenAccountIds(emptySet())
                    }
                    syncForegroundService()
                    restIfBackgroundedAfterRun()
                    if (!courierRunning &&
                        !bossInstructionInFlight &&
                        isAppForeground
                    ) {
                        scheduleHomeWebViewRest()
                    }
                }
            }
        }
    }

    // ------------------------------------------------------------------
    // 1.3.6-bos — approval cards on the home panel + work status.
    // A pending Muse permission card (live 2026-12-14) blocked the
    // courier revision send: the task sat typed-but-unsent in
    // Muse 2 and the run cancelled. Now the card is mirrored to
    // home, Ambri decides there (never auto-approved), and the
    // courier pauses instead of cancelling around it.
    // ------------------------------------------------------------------

    private fun setWorkStatus(accountId: String, status: ProfileWorkStatus) {
        val previous = profileWorkStatus[accountId]
        if (previous != status) {
            profileWorkStatus = profileWorkStatus + (accountId to status)
        }
        if (status == ProfileWorkStatus.DONE &&
            previous != ProfileWorkStatus.DONE
        ) {
            profileFinishedAtElapsedMs[accountId] =
                SystemClock.elapsedRealtime()
        }
    }

    private fun clearApprovalState(accountId: String) {
        approvalCards[accountId]?.let { old ->
            notifiedApprovalFingerprints.remove(
                accountId + ":" + old.fingerprint
            )
        }
        if (approvalCards.containsKey(accountId)) {
            approvalCards = approvalCards - accountId
        }
        approvalUnknownCounts.remove(accountId)
        if (profileWorkStatus[accountId] ==
            ProfileWorkStatus.WAITING_APPROVAL
        ) {
            setWorkStatus(accountId, ProfileWorkStatus.IDLE)
        }
    }

    private fun finishedRecently(accountId: String): Boolean {
        val at = profileFinishedAtElapsedMs[accountId] ?: return false
        return SystemClock.elapsedRealtime() - at < 600_000L
    }

    private suspend fun readApprovalCardSuspend(
        accountId: String
    ): String? = withTimeoutOrNull(3_000L) {
        suspendCancellableCoroutine { cont ->
            webViewManager.readApprovalCard(accountId) { json ->
                if (cont.isActive) cont.resume(json)
            }
        }
    }

    private suspend fun clickApprovalSuspend(
        accountId: String,
        action: ApprovalAction,
        fingerprint: String
    ): String = withTimeoutOrNull(5_000L) {
        suspendCancellableCoroutine { cont ->
            webViewManager.clickApprovalButton(
                accountId, action, fingerprint
            ) { result ->
                if (cont.isActive) cont.resume(result)
            }
        }
    } ?: "TIMEOUT"

    /**
     * Refresh one profile's mirrored approval card. Returns the
     * card, or null when none is pending / the page did not
     * answer. Only warm profiles are probed; a cold profile is
     * never woken just to look for a card (heat).
     */
    private suspend fun refreshApprovalCard(
        account: MuseAccount
    ): ApprovalCardUiState? {
        if (!isAppForeground ||
            account.id !in webViewManager.warmAccountIds
        ) {
            if (approvalCards.containsKey(account.id)) {
                approvalUnknownCounts[account.id] =
                    (approvalUnknownCounts[account.id] ?: 0) + 1
            }
            return approvalCards[account.id]
        }
        val jsonText = readApprovalCardSuspend(account.id)
        if (jsonText == null || jsonText == "NO_WEBVIEW" ||
            jsonText.isBlank()
        ) {
            approvalUnknownCounts[account.id] =
                (approvalUnknownCounts[account.id] ?: 0) + 1
            return approvalCards[account.id]
        }
        val obj = runCatching { JSONObject(jsonText) }.getOrNull()
        if (obj == null) {
            approvalUnknownCounts[account.id] =
                (approvalUnknownCounts[account.id] ?: 0) + 1
            return approvalCards[account.id]
        }
        approvalUnknownCounts.remove(account.id)
        if (!obj.optBoolean("found")) {
            approvalCards[account.id]?.let { old ->
                notifiedApprovalFingerprints.remove(
                    account.id + ":" + old.fingerprint
                )
                approvalCards = approvalCards - account.id
            }
            if (account.pendingApprovalsCount > 0) {
                updateAccountField(account.id) {
                    it.copy(pendingApprovalsCount = 0)
                }
            }
            return null
        }
        val labelsObj = obj.optJSONObject("labels")
        val labels = mutableMapOf<ApprovalAction, String>()
        ApprovalAction.entries.forEach { action ->
            val label = labelsObj?.optString(action.name)?.trim()
            if (!label.isNullOrBlank()) labels[action] = label
        }
        val body = obj.optString("body").trim()
        if (!ApprovalLogic.isApprovalCard(body, labels.keys)) {
            approvalCards[account.id]?.let { old ->
                notifiedApprovalFingerprints.remove(
                    account.id + ":" + old.fingerprint
                )
                approvalCards = approvalCards - account.id
            }
            if (account.pendingApprovalsCount > 0) {
                updateAccountField(account.id) {
                    it.copy(pendingApprovalsCount = 0)
                }
            }
            return null
        }
        val previous = approvalCards[account.id]
        if (account.pendingApprovalsCount != 1) {
            updateAccountField(account.id) {
                it.copy(pendingApprovalsCount = 1)
            }
        }
        val card = ApprovalCardUiState(
            accountId = account.id,
            accountLabel = account.label,
            title = obj.optString("title").trim(),
            body = body,
            site = obj.optString("site").trim()
                .ifBlank { ApprovalLogic.extractSite(body) },
            buttonLabels = labels,
            fingerprint = obj.optString("fingerprint").trim()
                .ifBlank { ApprovalLogic.fingerprint(body) },
            actionInFlight = previous?.actionInFlight == true &&
                previous.fingerprint ==
                obj.optString("fingerprint").trim()
        )
        if (previous?.fingerprint != card.fingerprint) {
            approvalCards = approvalCards + (account.id to card)
            val notifyKey = account.id + ":" + card.fingerprint
            if (notifiedApprovalFingerprints.add(notifyKey)) {
                MuseNotificationHelper.showApprovalAlert(
                    this, account.id, account.label, 1
                )
            }
        }
        setWorkStatus(account.id, ProfileWorkStatus.WAITING_APPROVAL)
        return approvalCards[account.id] ?: card
    }

    /**
     * Home poll: approval cards + generating state for the few
     * profiles that can change. Sequential, warm-only, and a
     * no-op when nothing is driven and no approval is known.
     */
    private suspend fun pollHomeApprovalAndStatus() {
        if (!isAppForeground || activeAccountId != null) return
        // Status expiry for every profile (cheap, no JS).
        accounts.forEach { account ->
            val status = profileWorkStatus[account.id]
            if (status == ProfileWorkStatus.DONE &&
                !finishedRecently(account.id)
            ) {
                setWorkStatus(account.id, ProfileWorkStatus.IDLE)
            }
            if (status == ProfileWorkStatus.WORKING &&
                !courierRunning && !bossInstructionInFlight && !bossReplyWatchActive &&
                !(account.isBoss &&
                    bossObserverGenerating == true) &&
                !approvalCards.containsKey(account.id)
            ) {
                setWorkStatus(
                    account.id,
                    if (finishedRecently(account.id)) {
                        ProfileWorkStatus.DONE
                    } else {
                        ProfileWorkStatus.IDLE
                    }
                )
            }
            if (account.id !in profileWorkStatus) {
                setWorkStatus(
                    account.id,
                    if (finishedRecently(account.id)) {
                        ProfileWorkStatus.DONE
                    } else {
                        ProfileWorkStatus.IDLE
                    }
                )
            }
        }
        val drivenId = courierUiState?.activeAccountId
        val courierActive = courierRunning || bossInstructionInFlight || bossReplyWatchActive
        // One owner per profile: while the courier runs it polls
        // the driven profile itself; home poll covers the rest
        // round-robin (one warm profile per tick) so a card on
        // a non-driven worker still surfaces without waking
        // every WebView every few seconds (heat).
        val warm = accounts.filter {
            it.id in webViewManager.warmAccountIds &&
                !(courierActive && it.id == drivenId)
        }
        if (warm.isEmpty()) return
        val urgent = warm.filter {
            it.pendingApprovalsCount > 0 ||
                approvalCards.containsKey(it.id)
        }
        // Heat: full round-robin discovery only while the
        // courier runs or a profile finished recently (card
        // likely); idle home with no urgent profile does not
        // wake WebViews at all. Urgent profiles also rotate
        // one per tick instead of monopolising the poll.
        val discovery = courierRunning ||
            bossInstructionInFlight ||
            accounts.any { finishedRecently(it.id) }
        // Every 4th tick is a discovery slot so a stale urgent
        // profile cannot starve card discovery elsewhere.
        val pool = when {
            urgent.isNotEmpty() &&
                !(discovery && homePollRoundRobin % 4 == 3) -> urgent
            discovery -> warm
            urgent.isNotEmpty() -> urgent
            else -> return
        }
        val discoverySlot = discovery &&
            homePollRoundRobin % 4 == 3
        val index = if (discoverySlot) {
            val i = homeDiscoveryRoundRobin % pool.size
            homeDiscoveryRoundRobin++
            i
        } else {
            homePollRoundRobin % pool.size
        }
        homePollRoundRobin++
        val targets = listOf(pool[index])
        for (account in targets) {
            if (!isAppForeground || activeAccountId != null) return
            val card = refreshApprovalCard(account)
            if (card != null) {
                webViewManager.pauseWebView(account.id)
                continue
            }
            val generating = isGeneratingStateSuspend(
                account.id, isBoss = account.isBoss,
                timeoutMs = 2_000L
            )
            setWorkStatus(
                account.id,
                ApprovalLogic.resolveWorkStatus(
                    hasApprovalCard = false,
                    generating = generating,
                    courierActiveOnProfile = false,
                    finishedRecently = finishedRecently(account.id)
                )
            )
            // Non-driven profile: pause again even while the
            // courier runs on another profile (heat, QC3 M5).
            webViewManager.pauseWebView(account.id)
        }
        if (!courierActive) {
            webViewManager.pauseTimersGlobal()
        }
    }

    /**
     * Forward Ambri's home-panel decision to the real card.
     * Fingerprint-guarded in JS; the result is reported
     * honestly and the panel refreshes either way.
     */
    private fun decideApproval(accountId: String, action: ApprovalAction) {
        val account = accounts.firstOrNull { it.id == accountId } ?: return
        val card = approvalCards[accountId] ?: return
        if (card.actionInFlight) return
        approvalCards = approvalCards + (accountId to
            card.copy(actionInFlight = true))
        lifecycleScope.launch {
            val result = if (isAppForeground) {
                clickApprovalSuspend(accountId, action, card.fingerprint)
            } else {
                "BACKGROUND"
            }
            when (result) {
                "CLICKED" -> {
                    // Verify the card actually cleared (or was
                    // replaced by a new one) before claiming so.
                    var cleared = false
                    for (attempt in 0 until 6) {
                        delay(700L)
                        if (refreshApprovalCard(account) == null) {
                            cleared = true
                            break
                        }
                    }
                    val sameCardStillThere = !cleared &&
                        approvalCards[accountId]?.fingerprint ==
                        card.fingerprint
                    if (sameCardStillThere) {
                        approvalCards[accountId]?.let { current ->
                            approvalCards = approvalCards +
                                (accountId to current.copy(
                                    actionInFlight = false
                                ))
                        }
                    }
                    approvalNotice = when {
                        cleared ->
                            "Izin ${account.label} sudah diputuskan " +
                                "(${card.buttonLabels[action] ?: action.name})."
                        sameCardStillThere ->
                            "Keputusan izin ${account.label} terkirim " +
                                "tapi kartu yang sama masih tampil — " +
                                "coba lagi atau tap Lihat profil."
                        else ->
                            "Keputusan izin ${account.label} terkirim, " +
                                "kartu berikutnya masih tampil di panel."
                    }
                    if (cleared) {
                        setWorkStatus(
                            accountId,
                            if (courierRunning ||
                                bossInstructionInFlight
                            ) {
                                ProfileWorkStatus.WORKING
                            } else {
                                ProfileWorkStatus.IDLE
                            }
                        )
                    }
                }
                "CHANGED" -> {
                    approvalCards[accountId]?.let { current ->
                        approvalCards = approvalCards + (accountId to
                            current.copy(actionInFlight = false))
                    }
                    refreshApprovalCard(account)
                    approvalCards[accountId]?.let { current ->
                        if (current.actionInFlight) {
                            approvalCards = approvalCards +
                                (accountId to current.copy(
                                    actionInFlight = false
                                ))
                        }
                    }
                    approvalNotice =
                        "Kartu izin ${account.label} berubah sebelum " +
                            "diklik — periksa kartu terbaru di panel, " +
                            "lalu putuskan lagi."
                }
                "NONE" -> {
                    clearApprovalState(accountId)
                    approvalNotice =
                        "Kartu izin ${account.label} sudah tidak ada " +
                            "(mungkin sudah diputuskan di profilnya)."
                }
                else -> {
                    approvalCards[accountId]?.let { current ->
                        approvalCards = approvalCards + (accountId to
                            current.copy(actionInFlight = false))
                    }
                    approvalNotice =
                        "Keputusan izin ${account.label} belum " +
                            "terkirim ($result) — tap Lihat profil " +
                            "untuk memutuskan langsung di sana."
                }
            }
        }
    }

    private fun viewApprovalProfile(accountId: String) {
        val target = accounts.firstOrNull { it.id == accountId } ?: return
        if ((courierRunning || bossInstructionInFlight || bossReplyWatchActive) &&
            courierUiState?.activeAccountId != accountId
        ) {
            Toast.makeText(
                this,
                "Kurir sedang mengerjakan profil lain — putuskan " +
                    "izin ${target.label} dari panel beranda ini.",
                Toast.LENGTH_LONG
            ).show()
            return
        }
        manualOpenAccount(target)
    }

    /**
     * 1.3.6-bos — after an approval card cleared, finish a send
     * that was typed-but-unsent WITHOUT retyping (no duplicate):
     * click the real send button only while our task text is
     * still in the composer, then verify like a normal send.
     */
    private suspend fun resumeTypedSend(
        account: MuseAccount,
        taskText: String,
        baselineReply: String?
    ): String {
        // QC1 Blocker 1: SENT only on strict proof — our probe
        // text seen in the composer, then the composer empty
        // after clicking send, same renderer epoch. An already
        // empty composer, generating state, or a changed reply
        // proves nothing (could be older work).
        val startEpoch = webViewManager.rendererEpoch(account.id)
        fun epochChanged(): Boolean = CourierLogic
            .rendererEpochChanged(
                startEpoch, webViewManager.rendererEpoch(account.id)
            )
        val probe = ApprovalLogic.normalizeComposerProbe(taskText)
        if (probe.isEmpty()) return "UNKNOWN_SEND_RESULT"
        val composer = readComposerTextSuspend(
            account.id, isBoss = account.isBoss
        )
        val composerNorm = ApprovalLogic
            .normalizeComposerProbe(composer.orEmpty())
        // Exact full-text match: a shared 60-char prefix or a
        // draft quoting the task must never be sent as the task.
        if (composerNorm != probe) {
            return "UNKNOWN_SEND_RESULT"
        }
        val clickResult = clickSendButtonSuspend(
            account.id, isBoss = account.isBoss
        )
        if (clickResult != "CLICKED") {
            return "TYPED_NOT_SENT_KEPT"
        }
        if (epochChanged()) return "UNKNOWN_SEND_RESULT"
        val deadlineMs = SystemClock.elapsedRealtime() + 8_000L
        while (SystemClock.elapsedRealtime() < deadlineMs) {
            if (!isAppForeground) return "UNKNOWN_SEND_RESULT"
            delay(500L)
            if (epochChanged()) return "UNKNOWN_SEND_RESULT"
            val now = readComposerTextSuspend(
                account.id, isBoss = account.isBoss,
                timeoutMs = 2_000L
            )
            if (epochChanged()) return "UNKNOWN_SEND_RESULT"
            if (now != null && now.isBlank()) return "SENT"
        }
        val finalComposer = readComposerTextSuspend(
            account.id, isBoss = account.isBoss, timeoutMs = 1_000L
        )
        return if (ApprovalLogic.normalizeComposerProbe(
                finalComposer.orEmpty()
            ) == probe
        ) {
            // Proven still unsent: caller keeps the task queued
            // for a later resume, never marks it delivered.
            "TYPED_NOT_SENT_KEPT"
        } else {
            "UNKNOWN_SEND_RESULT"
        }
    }

    /**
     * Courier pause around a pending approval card: panel shows
     * "Butuh izin di X", the task is neither sent nor marked
     * done, and the run resumes by itself once Ambri decides
     * (home panel or profile). Returns false only when the run
     * must stop (cancel / background); the task then stays
     * queued exactly as before.
     */
    private suspend fun awaitApprovalClear(
        account: MuseAccount,
        taskIndex: Int? = null,
        resumeStage: CourierStage,
        resumeMessage: String,
        maxWaitMs: Long = 600_000L
    ): Boolean {
        var card = refreshApprovalCard(account)
        if (card == null) return true
        updateCourierUiState(
            stage = CourierStage.WAITING_APPROVAL,
            message = "Butuh izin di ${account.label} — putuskan " +
                "di panel izin beranda, kurir lanjut otomatis. " +
                "Waktu izin tidak memakan batas tunggu " +
                "(maks +${maxWaitMs / 60_000L} menit).",
            activeAccount = account,
            canCancel = true
        )
        logCourierEvent(
            "APPROVAL_WAIT_START ${account.label} " +
                "capPlusMax${maxWaitMs / 60_000L}m"
        )
        val waitStartMs = SystemClock.elapsedRealtime()
        var lastApprovalFgsSyncMs = 0L
        if (taskIndex != null) {
            updateCourierTaskUi(
                taskIndex, CourierTaskStatus.RUNNING,
                detail = "Menunggu izin di ${account.label}",
                workerLabel = account.label
            )
        }
        while (card != null) {
            if (!currentCoroutineContext().isActive ||
                courierCancelRequested || !isAppForeground
            ) {
                if (lastCourierStopReason.isBlank()) {
                    lastCourierStopReason =
                        CourierLogic.courierStopReason(
                            background = !isAppForeground,
                            cancelRequested =
                                courierCancelRequested,
                            approvalBlocked = true,
                            exceptionName = null
                        )
                }
                logCourierEvent(
                    "APPROVAL_WAIT_STOP $lastCourierStopReason"
                )
                return false
            }
            // QC1 Major 8: a card that only ever returns
            // "unknown" (JS timeout / dead WebView) must not
            // hang the courier forever; the task stays queued.
            if (SystemClock.elapsedRealtime() - waitStartMs >
                maxWaitMs
            ) {
                lastCourierStopReason = "APPROVAL_BLOCKED"
                logCourierEvent(
                    "APPROVAL_TIMEOUT ${account.label}"
                )
                approvalNotice =
                    "Menunggu izin ${account.label} terlalu lama — " +
                        "kurir dijeda, hasil tersimpan dan tidak " +
                        "diulang. Putuskan izin lalu jalankan lagi."
                return false
            }
            if ((approvalUnknownCounts[account.id] ?: 0) >= 10) {
                lastCourierStopReason = "APPROVAL_BLOCKED"
                logCourierEvent(
                    "APPROVAL_UNKNOWN ${account.label}"
                )
                approvalNotice =
                    "Kartu izin ${account.label} tidak bisa " +
                        "diperiksa lagi — kurir dijeda, tugas " +
                        "tetap antre. Tap Lihat profil."
                return false
            }
            // QC1 minor: approval refresh 4s (was 2s),
            // FGS sync throttled to 15s during the loop.
            val approvalNowMs = SystemClock.elapsedRealtime()
            if (approvalNowMs - lastApprovalFgsSyncMs >=
                15_000L
            ) {
                lastApprovalFgsSyncMs = approvalNowMs
                syncForegroundService()
            }
            delay(4_000L)
            card = refreshApprovalCard(account)
        }
        updateCourierUiState(
            stage = resumeStage,
            message = resumeMessage,
            activeAccount = account
        )
        setWorkStatus(account.id, ProfileWorkStatus.WORKING)
        return true
    }

    /** Cancel button on the monitor panel (courier or Boss prompt). */
    private fun cancelCourierOrPrompt() {
        if (bossReplyWatchActive && !courierRunning &&
            !bossInstructionInFlight
        ) {
            logCourierEvent("WATCH_CANCELLED_BY_USER")
            pendingBossWatchQc = null
            bossReplyWatchGeneration++
            bossReplyWatchJob?.cancel()
            bossReplyWatchActive = false
            syncForegroundService()
            accounts.firstOrNull { it.isBoss }?.let { boss ->
                setWorkStatus(boss.id, ProfileWorkStatus.IDLE)
            }
            updateCourierUiState(
                stage = CourierStage.CANCELLED,
                message = "Pemantauan balasan Gemini dibatalkan. " +
                    "Antrean tetap bisa muncul saat profil Bos " +
                    "dibuka.",
                running = false
            )
            updateDrivenAccountIds(emptySet())
            scheduleHomeWebViewRest()
            return
        }
        if (courierCancelRequested) return
        if (!courierRunning && !bossInstructionInFlight && !bossReplyWatchActive) return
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
        if (courierRunning || bossInstructionInFlight || bossReplyWatchActive) {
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
        // 1.4.1: returning home never freezes the Boss
        // observer — a manual reply still queues here.
        ensureBossObserver(wake = true)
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
    /**
     * 1.4.1-bos — always-on Boss reply observer.
     *
     * While the Boss profile is warm this loop (Boss only,
     * debounced) keeps the Boss page awake, pokes/
     * reinstalls the page observer, and reads a reply
     * snapshot. A stable snapshot feeds the same handler
     * as the page emit, so a command Ambri typed by hand
     * in the Gemini chat queues on home exactly like a
     * template/instruction reply — no reopening the profile.
     * Streaming/partial text never feeds (QC1-2 feed gate:
     * never while generating is detected except a 5-minute
     * stable task/verdict, longer stable window for
     * task/verdict than casual text); old/cleared replies
     * at app start are stopped by the handler's
     * processed-hash + dismissed-fingerprint dedupe.
     * Manual evidence is bound to the pre-generating
     * baseline and expires (QC1-1). Background: bounded
     * FGS watch, then everything rests; resume catches up
     * from the snapshot. Foreground heat (QC1-5): the tick
     * backs off while stable and the observer rests after
     * 10 idle minutes at home — Boss page + global timers
     * pause and the alpha-0 host leaves — while resume /
     * Boss open / return home re-ensure it, so manual
     * scope is preserved.
     */
    private fun ensureBossObserver(wake: Boolean = false) {
        if (activityDestroyed) return
        val boss = accounts.firstOrNull { it.isBoss } ?: return
        if (boss.id !in webViewManager.warmAccountIds) return
        webViewManager.bossObserverAccountId = boss.id
        if (bossObserverJob?.isActive == true) {
            bossObserverActive = true
            if (wake) bossObserverWake.trySend(Unit)
            return
        }
        bossObserverActive = true
        logCourierEvent("BOSS_OBSERVER_START")
        bossObserverJob = lifecycleScope.launch {
            var lastHash = ""
            var hashStableSinceMs =
                SystemClock.elapsedRealtime()
            var lastActivityMs = hashStableSinceMs
            // Last snapshot seen while NOT generating: the
            // honest pre-send baseline for bound evidence.
            var lastIdleIdentity = ""
            var lastIdleCount = -1
            var lastIdleHash = ""
            var baselineStableTicks = 0
            try {
                while (isActive && !activityDestroyed) {
                    val currentBoss = accounts
                        .firstOrNull { it.isBoss }
                    if (currentBoss == null ||
                        currentBoss.id !in
                        webViewManager.warmAccountIds
                    ) {
                        break
                    }
                    if (!activityResumed) {
                        val bgElapsed =
                            SystemClock.elapsedRealtime() -
                                bossBackgroundSinceMs
                        if (!bossBackgroundWatchActive ||
                            !BossObserverLogic
                                .backgroundWatchMayContinue(
                                    bgElapsed
                                )
                        ) {
                            // Long background: rest for
                            // real. Resume re-ensures the
                            // observer and catches up.
                            logCourierEvent(
                                "BOSS_BG_WATCH_REST"
                            )
                            bossBackgroundWatchActive = false
                            webViewManager.restBossObserver()
                            syncForegroundService()
                            break
                        }
                    }
                    var tickActive = courierRunning ||
                        bossInstructionInFlight ||
                        bossReplyWatchActive ||
                        bossBackgroundWatchActive ||
                        activeAccountId != null
                    var generatingNow: Boolean? = null
                    var snapshotUnknown = false
                    // Courier/instruction drive their own
                    // stages; the observer only needs to
                    // watch when nobody else owns the Boss
                    // reply (watch phase included: feeding
                    // there helps the queue land at 40%).
                    if (!courierRunning &&
                        !bossInstructionInFlight
                    ) {
                        registerAccountCallbacks(currentBoss)
                        webViewManager.bossObserverAccountId =
                            currentBoss.id
                        webViewManager.pokeBossObserver(
                            currentBoss.id
                        )
                        val snapshot =
                            bossReplySnapshotSuspend(
                                currentBoss.id
                            )
                        if (snapshot == null ||
                            snapshot.optInt("hostOk", 0) != 1 ||
                            snapshot.optInt(
                                "suppressed", 0
                            ) != 0
                        ) {
                            // QC2 M4: suppressed/unknown/
                            // unreadable snapshot is
                            // ACTIVITY, never idle proof.
                            // The old loop let the idle
                            // clock run through these and
                            // rested the Boss page after
                            // 10m mid-manual-generation.
                            snapshotUnknown = true
                            tickActive = true
                            lastActivityMs =
                                SystemClock
                                    .elapsedRealtime()
                            bossObserverGenerating = null
                        } else {
                            val nowMs =
                                SystemClock.elapsedRealtime()
                            val text = BossCourier
                                .canonicalReplyText(
                                    snapshot.optString("text")
                                )
                            val identity = snapshot
                                .optString("identity")
                            val count = snapshot
                                .optInt("count", 0)
                            val generating = when (
                                snapshot.optInt(
                                    "generating", -1
                                )
                            ) {
                                1 -> true
                                0 -> false
                                else -> null
                            }
                            bossObserverGenerating =
                                generating
                            generatingNow = generating
                            if (BossObserverLogic
                                    .snapshotCountsAsActivity(
                                        snapshotReadable =
                                            true,
                                        suppressed = false,
                                        generating =
                                            generating
                                    )
                            ) {
                                // QC2 M4: unknown probe
                                // is activity, no rest.
                                snapshotUnknown = true
                                tickActive = true
                                lastActivityMs = nowMs
                            }
                            // Same hash format as the page
                            // evidence baseline (dkTextHash
                            // == DoorKnockLogic.replyHash).
                            val hash = if (text.isBlank()) {
                                ""
                            } else {
                                DoorKnockLogic.replyHash(text)
                            }
                            if (hash != lastHash) {
                                lastHash = hash
                                hashStableSinceMs = nowMs
                                lastActivityMs = nowMs
                                baselineStableTicks = 0
                            }
                            // Adopt the page-side bound
                            // evidence when native has none
                            // live: its baseline was captured
                            // at the first generating mutation,
                            // earlier than this tick.
                            val nativeEvidence =
                                bossManualEvidence
                            val pageBaselineIsCurrent =
                                snapshot.optString(
                                    "evidenceHash"
                                ) == hash &&
                                    snapshot.optInt(
                                        "evidenceCount", -1
                                    ) == count
                            // QC2 M1: never re-adopt a
                            // baseline already consumed/
                            // cleared native-side.
                            val pageBaselineKey =
                                BossObserverLogic
                                    .evidenceBaselineKey(
                                        snapshot.optString(
                                            "evidenceIdentity"
                                        ),
                                        snapshot.optInt(
                                            "evidenceCount", -1
                                        ),
                                        snapshot.optString(
                                            "evidenceHash"
                                        )
                                    )
                            if ((nativeEvidence == null ||
                                    nativeEvidence
                                        .isExpired(nowMs)) &&
                                !pageBaselineIsCurrent &&
                                pageBaselineKey !in
                                bossEvidenceConsumedBaselines &&
                                snapshot.optInt(
                                    "evidenceLive", 0
                                ) == 1
                            ) {
                                val expiresInMs = snapshot
                                    .optLong(
                                        "evidenceExpiresInMs",
                                        0L
                                    )
                                // QC2 minor: bridge TTL
                                // from the page's last-
                                // generating age, not
                                // from now (which would
                                // extend the TTL).
                                val generatingAgeMs =
                                    snapshot.optLong(
                                        "evidenceGenerating" +
                                            "AgeMs", -1L
                                    )
                                val lastGenMs = when {
                                    generatingAgeMs >= 0L ->
                                        nowMs -
                                            generatingAgeMs
                                    else ->
                                        BossObserverLogic
                                            .bridgedLastGeneratingAtMs(
                                                nowMs,
                                                expiresInMs
                                            )
                                }
                                if (lastGenMs != null) {
                                    bossManualEvidence =
                                        BossObserverLogic
                                            .ManualEvidence(
                                                baselineIdentity =
                                                    snapshot
                                                        .optString(
                                                            "evidenceIdentity"
                                                        ),
                                                baselineCount =
                                                    snapshot
                                                        .optInt(
                                                            "evidenceCount",
                                                            -1
                                                        ),
                                                baselineTextHash =
                                                    snapshot
                                                        .optString(
                                                            "evidenceHash"
                                                        ),
                                                armedAtMs =
                                                    lastGenMs,
                                                lastGeneratingAtMs =
                                                    lastGenMs
                                            )
                                }
                            }
                            if (generating == true) {
                                tickActive = true
                                lastActivityMs = nowMs
                                // QC1-1: arm bound to the
                                // pre-generating baseline
                                // (last idle snapshot), or
                                // the current snapshot when
                                // no idle baseline exists.
                                // Refresh never re-bases.
                                bossManualEvidence =
                                    BossObserverLogic
                                        .armManualEvidence(
                                            existing =
                                                bossManualEvidence,
                                            baselineIdentity =
                                                if (lastIdleHash
                                                        .isNotBlank()
                                                ) {
                                                    lastIdleIdentity
                                                } else {
                                                    identity
                                                },
                                            baselineCount =
                                                if (lastIdleHash
                                                        .isNotBlank()
                                                ) {
                                                    lastIdleCount
                                                } else {
                                                    count
                                                },
                                            baselineTextHash =
                                                lastIdleHash
                                                    .ifBlank { hash },
                                            nowMs = nowMs
                                        )
                                if (!bossReplyWatchActive) {
                                    setWorkStatus(
                                        currentBoss.id,
                                        ProfileWorkStatus
                                            .WORKING
                                    )
                                }
                            } else if (generating == false) {
                                lastIdleIdentity = identity
                                lastIdleCount = count
                                lastIdleHash = hash
                                // Generation ended and the
                                // latest reply is still the
                                // evidence baseline: no new
                                // reply was produced. Clear
                                // after two stable ticks so
                                // evidence cannot later bless
                                // a lazy-load re-emit.
                                if (BossObserverLogic
                                        .isEvidenceBaselineReply(
                                            bossManualEvidence,
                                            identity,
                                            count,
                                            hash
                                        )
                                ) {
                                    baselineStableTicks++
                                    if (baselineStableTicks >= 2) {
                                        consumeBossEvidence(
                                            currentBoss.id
                                        )
                                        baselineStableTicks = 0
                                        logCourierEvent(
                                            "BOSS_EVIDENCE_" +
                                                "CLEARED_BASELINE"
                                        )
                                    }
                                } else {
                                    baselineStableTicks = 0
                                }
                            }
                            // QC1-1: expired evidence is
                            // dropped, never sticky.
                            val evidenceNow =
                                bossManualEvidence
                            if (evidenceNow != null &&
                                evidenceNow.isExpired(nowMs)
                            ) {
                                consumeBossEvidence(
                                    currentBoss.id
                                )
                                logCourierEvent(
                                    "BOSS_EVIDENCE_EXPIRED"
                                )
                            }
                            val hasTaskOrVerdict =
                                text.isNotBlank() &&
                                    (BossCourier.parseTasks(
                                        text
                                    ).isNotEmpty() ||
                                        CourierLogic
                                            .parseQcVerdict(
                                                text
                                            ) != null)
                            // Fed key includes count +
                            // identity: an identical manual
                            // re-send (same text, new node)
                            // must feed again; the handler
                            // dedupe decides fresh vs old.
                            val fedKey = hash + "@" + count +
                                "@" + identity
                            if (BossObserverLogic
                                    .shouldFeedSnapshot(
                                        replyTextBlank =
                                            text.isBlank(),
                                        alreadyFedHash =
                                            hash.isNotBlank() &&
                                                fedKey ==
                                                bossObserverFedHash,
                                        stableMs = nowMs -
                                            hashStableSinceMs,
                                        generating = generating,
                                        hasTaskOrVerdict =
                                            hasTaskOrVerdict
                                    )
                            ) {
                                bossObserverFedHash = fedKey
                                lastActivityMs = nowMs
                                logCourierEvent(
                                    "BOSS_OBSERVER_FEED " +
                                        "count=" + count
                                )
                                webViewManager.deliverBossReply(
                                    profileId = currentBoss.id,
                                    fullText = text,
                                    replyCount = count,
                                    identityHash = identity,
                                    evidence =
                                        bossManualEvidence
                                )
                            }
                            if (generating == false &&
                                !bossReplyWatchActive &&
                                profileWorkStatus[
                                    currentBoss.id
                                ] == ProfileWorkStatus.WORKING
                            ) {
                                setWorkStatus(
                                    currentBoss.id,
                                    if (finishedRecently(
                                            currentBoss.id
                                        )
                                    ) {
                                        ProfileWorkStatus.DONE
                                    } else {
                                        ProfileWorkStatus.IDLE
                                    }
                                )
                            }
                        }
                    } else {
                        lastActivityMs =
                            SystemClock.elapsedRealtime()
                    }
                    val idleStableMs =
                        SystemClock.elapsedRealtime() -
                            lastActivityMs
                    // QC1-5 foreground idle rest: only at
                    // home, nothing active, page stable for
                    // the full bound. Resume / Boss open /
                    // return home re-ensure + wake.
                    if (BossObserverLogic
                            .shouldRestForegroundIdle(
                                stableMs = idleStableMs,
                                active = tickActive,
                                bossOnScreen =
                                    activeAccountId ==
                                        currentBoss.id,
                                activityResumed =
                                    activityResumed
                            )
                    ) {
                        logCourierEvent(
                            "BOSS_OBSERVER_IDLE_REST"
                        )
                        webViewManager.restBossObserver()
                        break
                    }
                    // Backoff also while Ambri sits in a
                    // worker profile (rest still only at
                    // home: pauseAll must never pause the
                    // visible page).
                    val delayActive = courierRunning ||
                        bossInstructionInFlight ||
                        bossReplyWatchActive ||
                        bossBackgroundWatchActive ||
                        generatingNow == true ||
                        snapshotUnknown ||
                        activeAccountId == currentBoss.id
                    withTimeoutOrNull(
                        BossObserverLogic.observerTickMs(
                            stableMs = idleStableMs,
                            active = delayActive
                        )
                    ) {
                        bossObserverWake.receive()
                    }
                }
            } finally {
                bossObserverActive = false
                bossObserverGenerating = null
                if (!activityResumed &&
                    bossBackgroundWatchActive
                ) {
                    bossBackgroundWatchActive = false
                    syncForegroundService()
                }
            }
        }
    }

    private suspend fun bossReplySnapshotSuspend(
        profileId: String
    ): JSONObject? {
        val jsonText = withTimeoutOrNull(3_000L) {
            suspendCancellableCoroutine<String> { cont ->
                webViewManager.bossReplySnapshot(
                    profileId
                ) { json ->
                    if (cont.isActive) cont.resume(json)
                }
            }
        } ?: return null
        if (jsonText.isBlank()) return null
        return runCatching { JSONObject(jsonText) }.getOrNull()
    }

    private fun registerAccountCallbacks(account: MuseAccount) {
        // 1.4.0-bos: route door knocks to the active
        // wait/watch for this profile (token-checked
        // there). No active wait = knock dropped; the
        // observer only exists during a wait anyway.
        webViewManager.setDoorKnockCallback(account.id) {
                token, kind, generating, replyLen,
                replyHash, taskVisible ->
            // QC1 B1/minor: replyLen is carried through
            // (it used to be discarded), and only the
            // exact registered wait token is accepted —
            // empty/foreign page tokens are dropped.
            val registration = doorKnockWake[account.id]
                ?: return@setDoorKnockCallback
            if (!DoorKnockLogic.wakeAccepts(
                    registration.token, token
                )
            ) {
                return@setDoorKnockCallback
            }
            val knockKind = runCatching {
                DoorKnockLogic.KnockKind.valueOf(kind)
            }.getOrNull() ?: return@setDoorKnockCallback
            registration.wake(
                DoorKnockLogic.KnockEvent(
                    kind = knockKind,
                    generating = when (generating) {
                        1 -> true
                        0 -> false
                        else -> null
                    },
                    replyChanged = knockKind ==
                        DoorKnockLogic.KnockKind.REPLY_CHANGED,
                    taskVisible = when (taskVisible) {
                        1 -> true
                        0 -> false
                        else -> null
                    },
                    replyHash = replyHash,
                    replyLen = replyLen
                )
            )
        }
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
            onBossReplyFull = { rawFullText, replyCount,
                    identityHash, pageEvidence ->
                // QC1-3: one canonical text for dedupe,
                // classify, parse and panel, whichever
                // path delivered the reply.
                val fullText = BossCourier
                    .canonicalReplyText(rawFullText)
                // 1.4.1 panel outcome tracking for replies
                // that land outside a watch/courier (manual
                // command): queue/verdict/DITAHAN must show
                // on home by themselves.
                var panelFreshQueued = 0
                var panelVerdict: String? = null
                var panelParsedCount = 0
                // Tahap 2 — Boss only. Accumulate the
                // TUGAS lines in the reply; never
                // replace the pending list (a casual
                // reply parses to zero tasks and must
                // not wipe tasks already waiting), and
                // never re-queue a task that already
                // ran in a completed run.
                if (account.isBoss) {
                    // QC2-2: identity in the emit key, or a
                    // new identical reply at the same node
                    // count would be dropped before classify.
                    val replyKey = BossCourier.replyFingerprint(
                        fullText, replyCount
                    ) + "@" + identityHash
                    // QC1-1: bound evidence (page or native)
                    // counts only for a reply provably after
                    // its baseline and before expiry. The
                    // old reply re-emitting during a long
                    // generating phase never spends it; a
                    // duplicate key for the reply it belongs
                    // to consumes it instead of leaving it
                    // sticky for a later lazy-load re-emit.
                    val evidenceNowMs =
                        SystemClock.elapsedRealtime()
                    val evidenceTextHash =
                        DoorKnockLogic.replyHash(fullText)
                    // QC2 M1: a consumed/cleared baseline
                    // never applies again, whichever copy
                    // (page or native) resurfaces it.
                    val livePageEvidence = pageEvidence
                        ?.takeUnless {
                            BossObserverLogic
                                .isConsumedBaseline(
                                    it,
                                    bossEvidenceConsumedBaselines
                                )
                        }
                    val liveNativeEvidence =
                        bossManualEvidence?.takeUnless {
                            BossObserverLogic
                                .isConsumedBaseline(
                                    it,
                                    bossEvidenceConsumedBaselines
                                )
                        }
                    val manualSendEvidence =
                        BossObserverLogic
                            .manualEvidenceApplies(
                                livePageEvidence,
                                identityHash,
                                replyCount,
                                evidenceTextHash,
                                evidenceNowMs
                            ) || BossObserverLogic
                            .manualEvidenceApplies(
                                liveNativeEvidence,
                                identityHash,
                                replyCount,
                                evidenceTextHash,
                                evidenceNowMs
                            )
                    if (replyKey == bossLastReplyKey &&
                        manualSendEvidence
                    ) {
                        consumeBossEvidence(
                            account.id, pageEvidence
                        )
                        logCourierEvent(
                            "BOSS_EVIDENCE_CONSUMED_DUP"
                        )
                    }
                    if (replyKey != bossLastReplyKey) {
                        bossLastReplyKey = replyKey
                        // QC2-2: count-free text hash +
                        // stable preceding-user identity.
                        // EVERY processed reply is recorded
                        // below (verdict-only LOLOS and
                        // dismissed included). A count rise
                        // alone (lazy history / fallback
                        // selector) is a re-emit: it never
                        // refreshes the verdict timestamp or
                        // re-queues. Identical text is fresh
                        // only with a different preceding-user
                        // identity, or (identity unknown) a
                        // count rise after a new Boss send.
                        // An evicted verdict still classifies
                        // against the separate last-verdict
                        // record, never as NEW.
                        val replyTextHash =
                            BossCourier.replyFingerprint(fullText, 0)
                        val seenBefore =
                            processedBossReplySeen[replyTextHash]
                                ?: lastVerdictReplySeen
                                    ?.takeIf {
                                        replyTextHash ==
                                            lastVerdictReplyHash
                                    }
                        val replyClass = DoorKnockLogic
                            .classifyBossReply(
                                seen = seenBefore,
                                replyCount = replyCount,
                                sendSequence = bossSendSequence,
                                identityHash = identityHash,
                                // QC1-1: bound manual-send
                                // evidence only (checked
                                // against its baseline above).
                                sendEvidence =
                                    manualSendEvidence
                            )
                        if (manualSendEvidence) {
                            consumeBossEvidence(
                                account.id, pageEvidence
                            )
                            logCourierEvent(
                                "BOSS_EVIDENCE_CONSUMED"
                            )
                        }
                        val isReemit = replyClass ==
                            DoorKnockLogic.BossReplyClass
                                .REEMIT_OLD
                        if (!isReemit) {
                            CourierLogic.parseQcVerdict(fullText)
                                ?.let { verdict ->
                                    lastBossQcVerdict = verdict
                                    lastBossQcVerdictAtMs =
                                        SystemClock.elapsedRealtime()
                                    lastBossVerdictReason =
                                        CourierLogic
                                            .parseVerdictReason(
                                                fullText, verdict
                                            )
                                    panelVerdict = verdict
                                    logCourierEvent(
                                        "QC_VERDICT $verdict"
                                    )
                                }
                        } else {
                            logCourierEvent(
                                "BOSS_REPLY_REEMIT count=" +
                                    replyCount
                            )
                        }
                        // "Hapus antrean": a reply Ambri
                        // already cleared never queues
                        // again, even when the observer
                        // re-emits it after a restart. A new
                        // reply (or new identical identity)
                        // has a new fingerprint and queues
                        // normally. QC3 Major3:
                        // shouldQueueReply also checks the
                        // legacy 1.3.9 fingerprint form
                        // (no "@identity") so dismissals
                        // persisted before 1.4.0 still match.
                        val fingerprint = replyKey
                        if (!isReemit &&
                            BossCourier.shouldQueueReply(
                                fingerprint,
                                dismissedBossReplyFingerprints
                            )
                        ) {
                            val parsed = BossCourier.parseTasks(fullText)
                            // One merge path for the queue
                            // (DoorKnockLogic.mergePending).
                            // QC3 Minor4: only NEW_IDENTICAL
                            // may bypass the processed-hash
                            // guard (its hash is removed from
                            // the set passed in). Removing it
                            // unconditionally made the guard
                            // dead — alreadyProcessedReply
                            // could never be true. A plain NEW
                            // classification whose text hash
                            // is still in the processed set
                            // (seen record evicted) is now
                            // blocked by the guard as intended;
                            // task-level dedupe against
                            // pending / completed still applies.
                            val isRevisionReply =
                                CourierLogic.parseQcVerdict(
                                    fullText
                                ) == "REVISI"
                            val merge = DoorKnockLogic.mergePending(
                                pending = bossPendingTasks,
                                completed = bossCompletedTasks,
                                parsed = parsed,
                                isRevisionReply = isRevisionReply,
                                replyTextHash = replyTextHash,
                                processedReplyTextHashes =
                                    if (replyClass ==
                                        DoorKnockLogic
                                            .BossReplyClass
                                            .NEW_IDENTICAL
                                    ) {
                                        processedBossReplyTextHashes -
                                            replyTextHash
                                    } else {
                                        processedBossReplyTextHashes
                                    }
                            )
                            if (merge.freshCount > 0) {
                                bossPendingTasks = merge.pending
                                panelFreshQueued =
                                    merge.freshCount
                            }
                            panelParsedCount = parsed.size
                            if (parsed.isNotEmpty()) {
                                logCourierEvent(
                                    "QUEUE_MERGE fresh=" +
                                        "${merge.freshCount} " +
                                        "deduped=" +
                                        "${merge.dedupedCount} " +
                                        "total=" +
                                        "${bossPendingTasks.size} " +
                                        "class=" + replyClass.name +
                                        " alreadyProcessed=" +
                                        merge.alreadyProcessedReply
                                )
                            }
                            // Remember this reply as a source
                            // of the pending queue when any of
                            // its tasks is pending now —
                            // including a repeat reply whose
                            // tasks de-duplicated away, so
                            // clearing the queue also
                            // dismisses it.
                            val pendingKeys = bossPendingTasks
                                .map { BossCourier.taskKey(it) }.toSet()
                            if (parsed.any {
                                    BossCourier.taskKey(it) in pendingKeys
                                }
                            ) {
                                bossPendingReplyFingerprints += fingerprint
                            }
                        }
                        // Record EVERY processed reply —
                        // verdict-only, dismissed, casual and
                        // task replies alike (QC1 M7/QC2-2).
                        // QC4 Major: pass the class so a
                        // REEMIT_OLD after a new send does
                        // not advance the seen sendSequence
                        // (count still updates); the same
                        // record feeds lastVerdictReplySeen
                        // below, protecting it too.
                        val updatedSeen = DoorKnockLogic
                            .updatedSeenBossReply(
                                seen = seenBefore,
                                replyCount = replyCount,
                                sendSequence = bossSendSequence,
                                identityHash = identityHash,
                                replyClass = replyClass
                            )
                        processedBossReplySeen[replyTextHash] =
                            updatedSeen
                        processedBossReplyTextHashes +=
                            replyTextHash
                        while (
                            processedBossReplyTextHashes.size > 50
                        ) {
                            val evicted =
                                processedBossReplyTextHashes.first()
                            processedBossReplyTextHashes
                                .remove(evicted)
                            processedBossReplySeen.remove(evicted)
                        }
                        // QC2-2: the last verdict identity is
                        // kept apart from the evicting set
                        // above (persisted in the same save),
                        // so eviction cannot make it NEW.
                        if (CourierLogic.parseQcVerdict(
                                fullText
                            ) != null
                        ) {
                            lastVerdictReplyHash = replyTextHash
                            lastVerdictReplySeen = updatedSeen
                        }
                        saveProcessedBossReplyTextHashes()
                        // QC1 minor: a feed/emit that lands
                        // queue/verdict evidence wakes the
                        // Boss watch immediately, so the 40%
                        // panel does not wait for the 45s
                        // watchdog. ACTIVITY never resets the
                        // silence clock; the watch re-checks
                        // fresh pending/verdict itself.
                        if (bossReplyWatchActive &&
                            (panelFreshQueued > 0 ||
                                panelVerdict != null)
                        ) {
                            doorKnockWake[account.id]
                                ?.wake?.invoke(
                                    DoorKnockLogic.KnockEvent(
                                        kind = DoorKnockLogic
                                            .KnockKind.ACTIVITY
                                    )
                                )
                            logCourierEvent(
                                "WATCH_WAKE_FEED fresh=" +
                                    panelFreshQueued
                            )
                        }
                        // 1.4.1: outside a watch/courier run
                        // (manual command, observer catch-up)
                        // the panel itself announces the
                        // queue/verdict. Inside a watch the
                        // watch loop panels it (40%/95%/100%
                        // milestones stay honest there).
                        if (!courierRunning &&
                            !bossInstructionInFlight &&
                            !bossReplyWatchActive &&
                            (panelFreshQueued > 0 ||
                                panelVerdict != null)
                        ) {
                            setWorkStatus(
                                account.id,
                                ProfileWorkStatus.DONE
                            )
                            when (panelVerdict) {
                                "LOLOS" ->
                                    updateCourierUiState(
                                        stage = CourierStage
                                            .COMPLETED,
                                        message = "Gemini QC: " +
                                            "LOLOS. Link MP4 " +
                                            "ada di balasan " +
                                            "Gemini." +
                                            if (bossPendingTasks
                                                    .isNotEmpty()
                                            ) {
                                                " Total antrean " +
                                                    "${bossPendingTasks.size} " +
                                                    "tugas lanjutan " +
                                                    "di beranda."
                                            } else {
                                                ""
                                            },
                                        activeAccount = account,
                                        running = false,
                                        progressPercentOverride =
                                            100
                                    )
                                "DITAHAN" ->
                                    updateCourierUiState(
                                        stage = CourierStage
                                            .BOSS_REPLY_DONE,
                                        message = BossObserverLogic
                                            .ditahanPanelMessage(
                                                lastBossVerdictReason,
                                                bossPendingTasks.size
                                            ),
                                        activeAccount = account,
                                        running = false,
                                        progressPercentOverride =
                                            95,
                                        progressLabelOverride =
                                            "QC Gemini: DITAHAN"
                                    )
                                "REVISI" ->
                                    updateCourierUiState(
                                        stage = if (
                                            bossPendingTasks
                                                .isNotEmpty()
                                        ) {
                                            CourierStage
                                                .QUEUE_READY
                                        } else {
                                            CourierStage
                                                .BOSS_REPLY_DONE
                                        },
                                        message = DoorKnockLogic
                                            .queuePanelMessage(
                                                freshCount =
                                                    panelFreshQueued,
                                                totalPending =
                                                    bossPendingTasks
                                                        .size,
                                                revision = true
                                            ),
                                        activeAccount = account,
                                        running = false,
                                        progressPercentOverride =
                                            95,
                                        progressLabelOverride =
                                            "QC Gemini: REVISI"
                                    )
                                else ->
                                    updateCourierUiState(
                                        stage = CourierStage
                                            .QUEUE_READY,
                                        message = DoorKnockLogic
                                            .queuePanelMessage(
                                                freshCount =
                                                    panelFreshQueued,
                                                totalPending =
                                                    bossPendingTasks
                                                        .size,
                                                revision = false
                                            ),
                                        activeAccount = account,
                                        running = false,
                                        progressPercentOverride =
                                            40
                                    )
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
        if (account.isBoss) {
            // 1.4.1: manual commands typed here are watched
            // from the first second (warm check inside).
            // QC1-5: opening Boss also ends any idle rest.
            ensureBossObserver(wake = true)
            webViewManager.pokeBossObserver(account.id)
        }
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
        if (account.isBoss) ensureBossObserver()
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
            onRendererGone = { handleRendererGone(account) },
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
        if (courierRunning || bossInstructionInFlight || bossReplyWatchActive) {
            bossBusyToast()
            return
        }
        bossInstructionInFlight = true
        resetCourierLog()
        beginForegroundRun()
        logCourierEvent("BOSS_PROMPT_START")
        courierCancelRequested = false
        courierInterruptedByBackground = false
        courierUiState = null
        // Minor 5: no stale error/diagnostic from a previous
        // run may leak into this run's panel or report.
        lastPanelError = null
        setComposerDiagnostic(null)
        rendererRecreatesThisRun = 0
        rendererDeadAccountId = null
        rendererGoneThisRun.clear()
        updateDrivenAccountIds(setOf(boss.id))
        setWorkStatus(boss.id, ProfileWorkStatus.WORKING)
        updateCourierUiState(
            stage = CourierStage.SENDING_BOSS_PROMPT,
            message = "Mengirim perintah ke Gemini — boleh pantau " +
                "dari halaman utama.",
            tasks = emptyList(),
            activeAccount = boss,
            progressLabelOverride =
                "Mengirim perintah ke Gemini"
        )
        bossInstructionJob = lifecycleScope.launch {
            var promptDelivered = false
            var promptFailureMessage: String? = null
            // Minor 1: ambiguous send may still get a Gemini
            // reply, so home rest keeps full grace for it.
            var promptAmbiguous = false
            try {
                openDrivenAccount(boss)
                if (!isAppForeground) return@launch
                if (refreshApprovalCard(boss) != null &&
                    !awaitApprovalClear(
                        boss, taskIndex = null,
                        resumeStage = CourierStage.SENDING_BOSS_PROMPT,
                        resumeMessage = "Mengirim perintah ke " +
                            "Gemini — boleh pantau dari halaman utama."
                    )
                ) {
                    promptFailureMessage =
                        "Pengiriman ke Gemini dijeda karena kartu " +
                            "izin — perintah belum terkirim."
                    return@launch
                }
                if (!waitForComposerReady(boss.id, isBoss = true)) {
                    // 1.3.5-bos: specific, honest wording from
                    // the captured diagnostic (login redirect /
                    // wrong page / still loading / not detected /
                    // JS silent). Nothing was typed or sent.
                    promptFailureMessage = composerFailureFor(boss.id, boss.label, isBoss = true)
                    Toast.makeText(
                        this@MainActivity,
                        promptFailureMessage,
                        Toast.LENGTH_LONG
                    ).show()
                    return@launch
                }
                val existingComposer = readComposerTextSuspend(boss.id, isBoss = true)
                if (existingComposer == null) {
                    captureComposerDiagnostic(
                        boss.id, isBoss = true,
                        attempts = lastComposerDiagnostic?.attempts ?: 0
                    )
                    promptFailureMessage = composerFailureFor(boss.id, boss.label, isBoss = true)
                    Toast.makeText(
                        this@MainActivity,
                        promptFailureMessage,
                        Toast.LENGTH_LONG
                    ).show()
                    return@launch
                }
                val composerHoldsPrompt = ApprovalLogic
                    .normalizeComposerProbe(existingComposer) ==
                    ApprovalLogic.normalizeComposerProbe(prompt)
                if (existingComposer.isNotBlank() &&
                    !composerHoldsPrompt
                ) {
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
                // 1.3.6-bos: never type onto a profile blocked
                // by an approval card; pause on the home panel.
                if (!awaitApprovalClear(
                        boss, taskIndex = null,
                        resumeStage = CourierStage.SENDING_BOSS_PROMPT,
                        resumeMessage = "Mengirim perintah ke Gemini — " +
                            "boleh pantau dari halaman utama."
                    )
                ) {
                    promptFailureMessage =
                        "Pengiriman ke Gemini dijeda karena kartu " +
                            "izin — perintah belum terkirim."
                    return@launch
                }
                setWorkStatus(boss.id, ProfileWorkStatus.WORKING)
                val baselineReply = readReplyOrNullSuspend(boss.id, isBoss = true)
                // Shield the verified send: cancelling mid-send
                // must not leave a possibly-sent prompt reported
                // as cancelled (duplicate on re-send). Cancel
                // applies before/after this point instead.
                val result = withContext(NonCancellable) {
                    if (composerHoldsPrompt) {
                        resumeTypedSend(boss, prompt, baselineReply)
                    } else {
                        sendPromptVerifiedSuspend(
                            boss.id, prompt, isBoss = true,
                            baselineReply = baselineReply
                        )
                    }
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
                        promptFailureMessage = when {
                            result in setOf(
                                "UNKNOWN_SEND_RESULT", "TIMEOUT"
                            ) -> {
                                promptAmbiguous = true
                                "Pengiriman ke Gemini tidak pasti ($result) — " +
                                    "cek chat Gemini dulu sebelum kirim ulang."
                            }
                            result == "INSERT_FAILED" ->
                                // Minor 3: partial text may remain
                                // in the composer (JS tries to clear
                                // only its own insert, best effort);
                                // say so and give the manual step
                                // instead of a blind retry that
                                // would hit COMPOSER_NOT_EMPTY.
                                "Kotak chat Gemini terdeteksi, tapi teks " +
                                    "tidak bisa dimasukkan utuh. Perintah " +
                                    "belum terkirim dan sisa teks mungkin " +
                                    "tertinggal di kotak chat — tap Lihat " +
                                    "profil, hapus sisa teks itu manual, " +
                                    "baru kirim lagi (jangan kirim ulang " +
                                    "sebelum bersih). Tap Salin Laporan " +
                                    "Tes bila masih gagal."
                            result == "NO_INPUT" || result == "NO_WEBVIEW" ->
                                composerFailureFor(boss.id, boss.label, isBoss = true)
                            else ->
                                "Gagal kirim ke Gemini ($result) — perintah " +
                                    "belum terkirim. Tap Lihat profil untuk " +
                                    "cek, atau Salin Laporan Tes."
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
                // QC2-2: a delivered/ambiguous prompt is send
                // evidence for identical-reply classification.
                if (promptDelivered || promptAmbiguous) {
                    noteBossSendEvidence()
                }
                // Minor 1: final panel state FIRST, then rest
                // scheduling with explicit clearlyFailed — the
                // old order scheduled rest while the stage was
                // still SENDING_BOSS_PROMPT, so a FAILED prompt
                // never got the fast grace.
                if ((promptDelivered || promptAmbiguous) &&
                    !courierRunning && !isAppForeground
                ) {
                    parkPendingBossWatch(qcPhase = false)
                    logCourierEvent("WATCH_PENDING_BACKGROUND")
                }
                if ((promptDelivered || promptAmbiguous) &&
                    !courierRunning && isAppForeground
                ) {
                    // 1.3.7: do not detach/pause Gemini now —
                    // watch its reply on the home panel so the
                    // TUGAS queue appears without opening the
                    // Gemini profile, Bos status Sedang bekerja.
                    logCourierEvent(
                        "BOSS_PROMPT_DELIVERED " +
                            "ambiguous=$promptAmbiguous"
                    )
                    startBossReplyWatch(
                        boss = boss,
                        qcPhase = false,
                        initialPercent = 10,
                        initialMessage = if (promptAmbiguous) {
                            "Pengiriman ke Gemini tidak pasti — " +
                                "memantau balasannya dari beranda. " +
                                "Jangan kirim ulang dulu."
                        } else {
                            successMessage + " Menunggu balasan " +
                                "Gemini — antrean muncul otomatis " +
                                "di beranda."
                        }
                    )
                } else {
                    val finalStage = when {
                        // Delivered but backgrounded: watch
                        // resumes on return; never 100% yet.
                        promptDelivered ->
                            CourierStage.WAITING_BOSS_REPLY
                        courierCancelRequested ||
                            courierInterruptedByBackground ->
                            CourierStage.CANCELLED
                        else -> CourierStage.FAILED
                    }
                    updateCourierUiState(
                        stage = finalStage,
                        message = if (promptDelivered) {
                            if (courierCancelRequested) {
                                "Perintah sudah terkirim ke Gemini " +
                                    "sebelum pembatalan berlaku."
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
                    if (!courierRunning) {
                        updateDrivenAccountIds(emptySet())
                        scheduleHomeWebViewRest(
                            clearlyFailedOverride =
                                CourierLogic.clearlyFailedForRest(
                                    finalStageIsFailed =
                                        finalStage ==
                                            CourierStage.FAILED,
                                    ambiguousSend = promptAmbiguous
                                )
                        )
                    }
                }
                // Watch (if started above) already acquired
                // the service; this only stops it when no
                // stage remains.
                syncForegroundService()
                restIfBackgroundedAfterRun()
            }
        }
    }

    private fun loadProcessedBossReplyTextHashes(): List<String> {
        val raw = getSharedPreferences(
            BOSS_COURIER_PREFS, Context.MODE_PRIVATE
        ).getString(KEY_PROCESSED_REPLY_TEXT_HASHES, null)
            ?: return emptyList()
        return raw.split("\n").filter { it.isNotBlank() }
            .takeLast(50)
    }

    private fun saveProcessedBossReplyTextHashes() {
        runCatching {
            getSharedPreferences(
                BOSS_COURIER_PREFS, Context.MODE_PRIVATE
            ).edit().putString(
                KEY_PROCESSED_REPLY_TEXT_HASHES,
                // QC2-2: "hash@count@sendSeq@identity" so
                // position identity survives restart; legacy
                // forms load re-emit-safe.
                processedBossReplyTextHashes.joinToString("\n") {
                    hash ->
                    DoorKnockLogic.encodeSeenBossReply(
                        hash,
                        processedBossReplySeen[hash]
                            ?: DoorKnockLogic.SeenBossReply()
                    )
                }
            ).putString(
                KEY_LAST_VERDICT_REPLY,
                lastVerdictReplySeen?.let { seen ->
                    DoorKnockLogic.encodeSeenBossReply(
                        lastVerdictReplyHash, seen
                    )
                }
            ).commit()
        }
    }

    /**
     * QC2-2: proof a new Boss prompt/summary was sent
     * (verified or ambiguous — ambiguous may have landed).
     * Persisted immediately; classifyBossReply compares it
     * against the sequence recorded when a reply was seen.
     */
    private fun noteBossSendEvidence() {
        bossSendSequence++
        runCatching {
            getSharedPreferences(
                BOSS_COURIER_PREFS, Context.MODE_PRIVATE
            ).edit().putLong(
                KEY_BOSS_SEND_SEQUENCE, bossSendSequence
            ).commit()
        }
        logCourierEvent("BOSS_SEND_EVIDENCE seq=$bossSendSequence")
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
                        .put(
                            "ambiguousSend",
                            result.ambiguousSend
                        )
                        .put("runId", result.runId)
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
                .putString(
                    KEY_COMPLETED_SOURCES,
                    completedSourceFingerprints
                        .joinToString("\n")
                )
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
                        delivered = item.optBoolean("delivered", true),
                        ambiguousSend = item.optBoolean(
                            "ambiguousSend", false
                        ),
                        runId = item.optLong("runId", 0L)
                    )
                }.filter { it.task.taskText.isNotBlank() }
            }
            completedSourceFingerprints = prefs
                .getString(KEY_COMPLETED_SOURCES, null)
                ?.split("\n")
                ?.filter { it.isNotBlank() }
                ?: emptyList()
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
        if (courierRunning || bossInstructionInFlight || bossReplyWatchActive) {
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
        // QC1-1 + QC2 M1: cleared queue kills any bound
        // evidence native AND page-side, and remembers
        // the baseline, so a lazy-load count rise cannot
        // re-queue the cleared tasks.
        consumeBossEvidence(
            accounts.firstOrNull { it.isBoss }?.id
        )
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

    /**
     * 1.3.7-bos — clear stale completed tasks WITHOUT rerunning
     * them. The last Boss reply fingerprint is dismissed too, so
     * the observer cannot immediately re-queue the same reply.
     */
    private fun clearBossCompletedTasks() {
        if (courierRunning || bossInstructionInFlight ||
            bossReplyWatchActive
        ) {
            bossBusyToast()
            return
        }
        val clearedCount = bossCompletedTasks.size
        if (clearedCount == 0) return
        // Never dismiss pending-queue sources here: pending
        // is memory-only, so dismissing its source would
        // silently delete the queue after a restart.
        val toDismiss = (completedSourceFingerprints -
            bossPendingReplyFingerprints) +
            if (bossPendingTasks.isEmpty()) {
                listOf(bossLastReplyKey).filter { it.isNotBlank() }
            } else {
                emptyList()
            }
        dismissedBossReplyFingerprints =
            BossCourier.mergeDismissedFingerprints(
                existing = dismissedBossReplyFingerprints,
                newlyDismissed = toDismiss
            )
        val saved = saveDismissedBossReplyFingerprints()
        bossCompletedTasks = emptyList()
        completedSourceFingerprints = emptyList()
        // QC1-1 + QC2 M1: bound evidence dies with the
        // clear, page copy included.
        consumeBossEvidence(
            accounts.firstOrNull { it.isBoss }?.id
        )
        persistCourierMemory()
        logCourierEvent("CLEARED_COMPLETED n=$clearedCount")
        Toast.makeText(
            this,
            if (saved) {
                "Hasil lama dihapus ($clearedCount tugas) — " +
                    "tidak dijalankan ulang."
            } else {
                "Hasil lama dihapus, tapi penyimpanan gagal — " +
                    "tugas lama bisa masuk antrean lagi setelah " +
                    "aplikasi dibuka ulang."
            },
            if (saved) Toast.LENGTH_SHORT else Toast.LENGTH_LONG
        ).show()
    }

    /** 1.3.7-bos — drop a stale stashed summary unsent. */
    private fun clearStashedSummary() {
        if (courierRunning || bossInstructionInFlight ||
            bossReplyWatchActive
        ) {
            bossBusyToast()
            return
        }
        val clearedCount = stashedSummaryResults.size
        if (clearedCount == 0) return
        stashedSummaryResults = emptyList()
        persistCourierMemory()
        logCourierEvent("CLEARED_STASHED_SUMMARY n=$clearedCount")
        Toast.makeText(
            this,
            "Ringkasan tersimpan dihapus ($clearedCount hasil) — " +
                "tidak dikirim ke Gemini.",
            Toast.LENGTH_SHORT
        ).show()
    }

    private fun startBossCourierRun(rerunCompleted: Boolean) {
        val boss = accounts.firstOrNull { it.isBoss } ?: return
        if (courierRunning || bossInstructionInFlight || bossReplyWatchActive) {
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
        val queuedTasks: List<CourierTask> = if (rerunCompleted) {
            (bossPendingTasks + bossCompletedTasks)
                .distinctBy { BossCourier.taskKey(it) }
        } else {
            bossPendingTasks
        }
        // QC1 minor: Muse 1 code task before the Muse 2
        // render task in the same run, or the handoff can
        // never happen. Other queues keep Gemini's order.
        val tasksToRun = BossCourier
            .orderTasksForHandoff(queuedTasks)
        if (tasksToRun.isEmpty() && stashedSummaryResults.isEmpty()) {
            Toast.makeText(
                this,
                "Balasan Bos belum berisi TUGAS. Minta Gemini jawab dengan format TUGAS.",
                Toast.LENGTH_LONG
            ).show()
            return
        }
        courierRunning = true
        // QC1-4: fresh run id; only results stamped with
        // it may chain into a Muse 2 render task.
        val runId = ++courierRunSequence
        val handoffWarnings = mutableListOf<String>()
        resetCourierLog()
        beginForegroundRun()
        logCourierEvent(
            "COURIER_START rerun=$rerunCompleted " +
                "tasks=${tasksToRun.size} " +
                "stash=${stashedSummaryResults.size} " +
                "run=$runId"
        )
        courierCancelRequested = false
        courierInterruptedByBackground = false
        courierUiState = null
        lastPanelError = null
        setComposerDiagnostic(null)
        rendererRecreatesThisRun = 0
        rendererDeadAccountId = null
        rendererGoneThisRun.clear()
        webViewManager.evictProtectedAccountIds =
            setOf(boss.id) + workers.take(2).map { it.id }
        updateDrivenAccountIds(setOf(boss.id))
        // 1.3.7: a rerun supersedes the stashed summary only
        // AFTER preflight passes; dropping it here lost the
        // stash permanently when preflight failed/backgrounded.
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
            activeAccount = boss,
            progressPercentOverride =
                if (tasksToRun.isEmpty()) 95 else 40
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
                if (refreshApprovalCard(boss) != null &&
                    !awaitApprovalClear(
                        boss, taskIndex = null,
                        resumeStage = CourierStage.PREPARING,
                        resumeMessage = "Memeriksa kotak chat " +
                            "Gemini sebelum tugas dikirim."
                    )
                ) {
                    courierUiState?.tasks?.indices?.forEach { index ->
                        updateCourierTaskUi(
                            index, CourierTaskStatus.CANCELLED,
                            detail = "Menunggu izin — tetap antre"
                        )
                    }
                    updateCourierUiState(
                        stage = CourierStage.CANCELLED,
                        message = "Kurir dijeda karena kartu izin " +
                            "di Bos — tugas tetap antre.",
                        activeAccount = boss,
                        running = false
                    )
                    courierRunning = false
                    updateDrivenAccountIds(emptySet())
                    syncForegroundService()
                    restIfBackgroundedAfterRun()
                    scheduleHomeWebViewRest()
                    return@launch
                }
                val bossComposerReady = isAppForeground &&
                    waitForComposerReady(boss.id, isBoss = true)
                val bossComposer = if (bossComposerReady) {
                    readComposerTextSuspend(boss.id, isBoss = true)
                } else {
                    null
                }
                val composerHoldsStashedSummary =
                    bossComposer != null &&
                        stashedSummaryResults.isNotEmpty() &&
                        ApprovalLogic.normalizeComposerProbe(
                            bossComposer
                        ) == ApprovalLogic.normalizeComposerProbe(
                            BossCourier.buildSummary(
                                stashedSummaryResults
                            )
                        )
                if (bossComposer == null ||
                    (bossComposer.isNotBlank() &&
                        !composerHoldsStashedSummary)
                ) {
                    val preflightMessage = if (
                        courierInterruptedByBackground
                    ) {
                        "Aplikasi ke background — kurir dibatalkan, " +
                            "tugas tetap antre."
                    } else if (bossComposer == null) {
                        composerFailureFor(boss.id, boss.label, isBoss = true) + " Kurir belum dijalankan, tugas tetap antre."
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
                    syncForegroundService()
                    restIfBackgroundedAfterRun()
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
                syncForegroundService()
                restIfBackgroundedAfterRun()
                scheduleHomeWebViewRest()
                throw e
            } catch (e: Exception) {
                lastCourierExceptionName = e.javaClass.simpleName
                lastCourierStopReason =
                    "EXCEPTION:$lastCourierExceptionName"
                logCourierEvent(
                    "PREFLIGHT_EXCEPTION $lastCourierExceptionName"
                )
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
                syncForegroundService()
                restIfBackgroundedAfterRun()
                scheduleHomeWebViewRest()
                Toast.makeText(
                    this@MainActivity,
                    "Kurir belum bisa mulai — coba lagi sebentar lagi.",
                    Toast.LENGTH_LONG
                ).show()
                return@launch
            }
            if (rerunCompleted &&
                stashedSummaryResults.isNotEmpty()
            ) {
                stashedSummaryResults = emptyList()
                persistCourierMemory()
                logCourierEvent("RERUN_STASH_SUPERSEDED")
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
                            deterministicFailure = worker == null,
                            runId = runId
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
                    // QC1 Major 9: approval check before the
                    // composer wait too — a modal card can hide
                    // the composer and must pause, not fail.
                    if (refreshApprovalCard(worker) != null &&
                        !awaitApprovalClear(
                            worker, taskIndex = taskIndex,
                            resumeStage =
                                CourierStage.SENDING_TO_WORKER,
                            resumeMessage = "Mengirim tugas ke " +
                                "${worker.label}."
                        )
                    ) {
                        interrupted = true
                        if (lastCourierStopReason.isBlank()) {
                            lastCourierStopReason =
                                "APPROVAL_BLOCKED"
                        }
                        logCourierEvent(
                            "STOP_APPROVAL ${worker.label}"
                        )
                        updateCourierTaskUi(
                            taskIndex,
                            CourierTaskStatus.CANCELLED,
                            detail = "Menunggu izin — tetap antre"
                        )
                        break
                    }
                    if (!waitForComposerReady(worker.id, isBoss = false)) {
                        updateCourierTaskUi(
                            taskIndex,
                            CourierTaskStatus.FAILED,
                            detail = "Kotak chat tidak terdeteksi"
                        )
                        results += CourierResult(
                            task = task,
                            resultText = composerFailureFor(worker.id, worker.label, isBoss = false),
                            delivered = false,
                            runId = runId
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
                        lastCourierStopReason =
                            "WEBVIEW_EVICTED:$evicted"
                        logCourierEvent(
                            "STOP_EVICTED $evicted"
                        )
                        updateCourierTaskUi(
                            taskIndex,
                            CourierTaskStatus.FAILED,
                            detail = "WebView $evicted tidak lagi hangat"
                        )
                        results += CourierResult(
                            task = task,
                            resultText = "WebView $evicted tidak lagi hangat — kurir dijeda.",
                            delivered = false,
                            runId = runId
                        )
                        break
                    }
                    // 1.3.6-bos preflight: a pending approval
                    // card pauses the courier BEFORE anything is
                    // typed (live failure: task typed-but-unsent
                    // behind Muse 2's permission card). The task
                    // stays queued, never marked delivered.
                    if (!awaitApprovalClear(
                            worker, taskIndex = taskIndex,
                            resumeStage = CourierStage.SENDING_TO_WORKER,
                            resumeMessage = "Mengirim tugas ke " +
                                "${worker.label}."
                        )
                    ) {
                        interrupted = true
                        if (lastCourierStopReason.isBlank()) {
                            lastCourierStopReason =
                                "APPROVAL_BLOCKED"
                        }
                        logCourierEvent(
                            "STOP_APPROVAL ${worker.label}"
                        )
                        updateCourierTaskUi(
                            taskIndex,
                            CourierTaskStatus.CANCELLED,
                            detail = "Menunggu izin — tetap antre"
                        )
                        break
                    }
                    setWorkStatus(worker.id, ProfileWorkStatus.WORKING)
                    // 1.4.1 fair division, QC1-4: a
                    // render-only Muse 2 task receives
                    // Muse 1's complete code from THIS run
                    // only (never stash/older project, never
                    // Muse 2's own result, never an
                    // ambiguous-send note). Truncation and
                    // missing-code cases warn on the panel,
                    // in the log and in the Gemini summary.
                    val handoff = BossCourier.chainedHandoff(
                        task, results,
                        currentRunId = runId
                    )
                    val effectiveTaskText = handoff.text
                    if (handoff.chained ||
                        handoff.warning.isNotBlank()
                    ) {
                        logCourierEvent(
                            "HANDOFF ${worker.label} " +
                                handoff.reason +
                                " chars=" +
                                effectiveTaskText.length +
                                " source=" +
                                handoff.sourceChars +
                                " included=" +
                                handoff.includedChars +
                                " truncated=" +
                                handoff.truncated
                        )
                    }
                    if (handoff.warning.isNotBlank()) {
                        handoffWarnings += handoff.warning
                        updateCourierTaskUi(
                            taskIndex,
                            CourierTaskStatus.RUNNING,
                            detail = handoff.warning
                        )
                    }
                    // QC1 Blocker 2 recovery: an earlier run may
                    // have left THIS task typed-but-unsent in the
                    // composer (cancel during approval pause).
                    // Resume that exact text instead of failing
                    // COMPOSER_NOT_EMPTY forever or retyping.
                    val existingComposer = readComposerTextSuspend(
                        worker.id, isBoss = false
                    )
                    val taskProbe = ApprovalLogic
                        .normalizeComposerProbe(effectiveTaskText)
                    val composerHoldsTask = taskProbe.isNotEmpty() &&
                        ApprovalLogic.normalizeComposerProbe(
                            existingComposer.orEmpty()
                        ) == taskProbe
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
                    // QC3 Major2: pre-send reply count/hash,
                    // captured after the baseline text and
                    // immediately before the send. This is
                    // the evidence comparator in the wait: a
                    // fast reply finished before the observer
                    // installs is a count rise / hash change
                    // against THIS snapshot (against the
                    // install snapshot it never moves), and
                    // an empty baseline with pre-send nodes
                    // present is known-untrusted there.
                    // (-1, "") = unknown, never empty chat.
                    val (preSendReplyCount, preSendReplyHash) =
                        preSendReplySnapshotSuspend(
                            worker.id, isBoss = false
                        )
                    logCourierEvent(
                        "WORKER_PRESEND ${worker.label} " +
                            "count=" + preSendReplyCount +
                            " baselineEmpty=" +
                            (baselineReply?.isEmpty() == true) +
                            " baselineUnknown=" +
                            (baselineReply == null)
                    )
                    // Shield the verified send (see Boss prompt):
                    // a cancel landing here must not duplicate a
                    // task that actually reached the worker.
                    var sendResult = withContext(NonCancellable) {
                        if (composerHoldsTask) {
                            resumeTypedSend(
                                worker, effectiveTaskText,
                                baselineReply
                            )
                        } else {
                            sendPromptVerifiedSuspend(
                                worker.id, effectiveTaskText,
                                isBoss = false,
                                baselineReply = baselineReply
                            )
                        }
                    }
                    // 1.3.6-bos: typed-but-unsent behind an
                    // approval card is recoverable — pause for
                    // Ambri's decision, then finish THIS send
                    // (click send only, never retype/duplicate).
                    if (!isSendSuccess(sendResult) &&
                        sendResult in setOf(
                            "TYPED_NOT_SENT", "UNKNOWN_SEND_RESULT",
                            "TIMEOUT"
                        ) &&
                        refreshApprovalCard(worker) != null
                    ) {
                        if (awaitApprovalClear(
                                worker, taskIndex = taskIndex,
                                resumeStage =
                                    CourierStage.SENDING_TO_WORKER,
                                resumeMessage = "Mengirim tugas ke " +
                                    "${worker.label}."
                            )
                        ) {
                            sendResult = withContext(NonCancellable) {
                                resumeTypedSend(
                                    worker, effectiveTaskText,
                                    baselineReply
                                )
                            }
                        }
                    }
                    logCourierEvent(
                        "SEND_RESULT ${worker.label} $sendResult"
                    )
                    if (sendResult == "TYPED_NOT_SENT_KEPT") {
                        // Proven unsent, text still in composer:
                        // task stays queued for resume next run,
                        // never delivered, never summarised away.
                        updateCourierTaskUi(
                            taskIndex,
                            CourierTaskStatus.CANCELLED,
                            detail = "Belum terkirim — tetap antre"
                        )
                        interrupted = true
                        lastCourierStopReason =
                            "TYPED_NOT_SENT_KEPT:${worker.label}"
                        logCourierEvent(
                            "STOP_TYPED_NOT_SENT ${worker.label}"
                        )
                        break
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
                                delivered = true,
                                // QC1-4: app note, never code.
                                ambiguousSend = true,
                                runId = runId
                            )
                            interrupted = true
                            lastCourierStopReason =
                                "AMBIGUOUS_SEND:$sendResult:" +
                                    worker.label
                            logCourierEvent(
                                "STOP_AMBIGUOUS $sendResult " +
                                    worker.label
                            )
                            break
                        }
                        updateCourierTaskUi(
                            taskIndex,
                            CourierTaskStatus.FAILED,
                            detail = if (sendResult == "INSERT_FAILED") {
                                "Teks tidak masuk utuh — cek kotak chat pekerja"
                            } else {
                                "Gagal kirim ($sendResult)"
                            }
                        )
                        results += CourierResult(
                            task = task,
                            resultText = if (sendResult == "INSERT_FAILED") {
                                // Minor 3: nothing was sent, task
                                // stays queued; partial text may
                                // remain in the worker composer
                                // and must be deleted manually
                                // before the next run, or it blocks
                                // with COMPOSER_NOT_EMPTY. Never
                                // auto-resent on top of it.
                                "Teks tugas tidak bisa dimasukkan utuh " +
                                    "ke kotak chat ${worker.label} " +
                                    "(INSERT_FAILED), jadi belum terkirim " +
                                    "dan tugas tetap antre. Sisa teks " +
                                    "mungkin tertinggal di kotak chat " +
                                    "${worker.label} — buka profilnya, " +
                                    "hapus sisa teks itu manual, baru " +
                                    "jalankan kurir lagi."
                            } else {
                                "Tidak bisa kirim ke ${worker.label} " +
                                    "($sendResult — selector UNVERIFIED-LIVE)."
                            },
                            delivered = false,
                            runId = runId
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
                            delivered = true,
                            ambiguousSend = true,
                            runId = runId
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
                        delivered = true,
                        ambiguousSend = true,
                        runId = runId
                    )
                    // M3-1: snapshot the renderer epoch at wait
                    // start (send already verified). ANY death
                    // from here — first death included, not only
                    // past the recreate bound — ends the wait
                    // delivered-ambiguous below; the recreated
                    // page is never used to conclude the task
                    // was not delivered.
                    val epochAtWaitStart =
                        webViewManager.rendererEpoch(worker.id)
                    lastWaitApprovalCapExceeded = false
                    val reply = waitForWorkerReply(
                        worker, baselineReply, taskIndex,
                        taskText = task.taskText,
                        preSendReplyCount = preSendReplyCount,
                        preSendReplyHash = preSendReplyHash
                    )
                    logCourierEvent(
                        "WORKER_REPLY ${worker.label} " +
                            "blank=${reply.isBlank()} " +
                            "chars=${reply.length} " +
                            "waitFailure=" +
                            lastWorkerWaitFailureCode.ifBlank { "-" }
                    )
                    if (reply.isNotBlank()) {
                        setWorkStatus(
                            worker.id, ProfileWorkStatus.DONE
                        )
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
                    val rendererDied = CourierLogic.rendererDiedAfterSend(
                        epochAtWaitStart = epochAtWaitStart,
                        currentEpoch = webViewManager.rendererEpoch(worker.id),
                        replyBlank = reply.isBlank()
                    ) || (reply.isBlank() &&
                        rendererDeadAccountId == worker.id)
                    val approvalCapExceeded =
                        reply.isBlank() && lastWaitApprovalCapExceeded
                    val stillGenerating = reply.isBlank() && !rendererDied &&
                        !approvalCapExceeded &&
                        worker.id in webViewManager.warmAccountIds &&
                        isGeneratingSuspend(worker.id, isBoss = false)
                    if (rendererDied) {
                        updateCourierTaskUi(
                            taskIndex,
                            CourierTaskStatus.DONE,
                            detail = "Halaman pekerja mati — cek chat pekerja"
                        )
                    } else if (stillGenerating) {
                        updateCourierTaskUi(
                            taskIndex,
                            CourierTaskStatus.DONE,
                            detail = "Masih bekerja melewati batas tunggu — cek chat pekerja"
                        )
                    } else if (reply.isBlank()) {
                        updateCourierTaskUi(
                            taskIndex,
                            CourierTaskStatus.FAILED,
                            // 1.4.0-bos: specific silence
                            // reason, not a generic timeout.
                            detail =
                                lastWorkerWaitFailureMessage
                                    .ifBlank {
                                        "Tidak membalas dalam " +
                                            "batas waktu"
                                    }
                        )
                    }
                    results[provisionalIndex] = CourierResult(
                        task = task,
                        resultText = when {
                            reply.isNotBlank() -> reply
                            rendererDied ->
                                "Halaman ${worker.label} mati di tengah " +
                                    "jalan (renderer WebView berhenti) " +
                                    "setelah tugas terkirim. Tugas tidak " +
                                    "diulang; cek chat ${worker.label} " +
                                    "untuk hasil akhirnya."
                            stillGenerating ->
                                "${worker.label} masih bekerja melewati " +
                                    "batas tunggu kurir. Tugas tidak " +
                                    "diulang; cek chat ${worker.label} " +
                                    "untuk hasil akhirnya."
                            approvalCapExceeded ->
                                "Menunggu izin di ${worker.label} " +
                                    "melewati batas setelah tugas " +
                                    "terkirim. Tugas tidak diulang; " +
                                    "putuskan izin lalu cek chat " +
                                    "${worker.label}."
                            lastWorkerWaitFailureMessage
                                .isNotBlank() ->
                                lastWorkerWaitFailureMessage +
                                    " Tugas tetap antre; jangan " +
                                    "jalankan lagi sebelum " +
                                    "memastikan chat pekerja."
                            else ->
                                "(pekerja tidak membalas dalam batas waktu)"
                        },
                        // Renderer death after a verified send:
                        // the task reached the worker, so it is
                        // delivered and never re-sent (duplicate).
                        delivered = reply.isNotBlank() || stillGenerating ||
                            rendererDied || approvalCapExceeded,
                        // QC1-4: only a real worker reply may
                        // chain as code; every note above is
                        // ambiguous for handoff purposes.
                        ambiguousSend = reply.isBlank(),
                        runId = runId
                    )
                }
            } catch (e: CancellationException) {
                interrupted = true
                logCourierEvent("COURIER_CANCELLED_EXCEPTION")
            } catch (e: Exception) {
                interrupted = true
                lastCourierExceptionName =
                    e.javaClass.simpleName
                logCourierEvent(
                    "COURIER_EXCEPTION $lastCourierExceptionName"
                )
            } finally {
                // Cleanup must always run, even on cancellation.
                // QC1 M2: own finally so an exception inside
                // cleanup can never leave courierRunning=true
                // with the foreground service stuck on.
                try {
                withContext(NonCancellable) {
                    var summarySent = false
                    var summaryAmbiguous = false
                    var oldSummaryDelivered = false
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
                                setWorkStatus(
                                    boss.id, ProfileWorkStatus.WORKING
                                )
                                // QC1 Major 9: approval pause
                                // before the summary too; if it
                                // cannot clear, the summary stays
                                // stashed instead of ambiguous-sent.
                                val summaryApprovalClear =
                                    refreshApprovalCard(boss) == null ||
                                        awaitApprovalClear(
                                            boss, taskIndex = null,
                                            resumeStage =
                                                CourierStage
                                                    .SENDING_SUMMARY,
                                            resumeMessage =
                                                "Mengirim ringkasan " +
                                                    "hasil pekerja ke Gemini.",
                                            maxWaitMs = 180_000L
                                        )
                                if (summaryApprovalClear &&
                                    waitForComposerReady(boss.id, isBoss = true) &&
                                    isAppForeground
                                ) {
                                    var summary =
                                        BossCourier.buildSummary(
                                            summaryResults,
                                            handoffWarnings
                                        )
                                    val composerBeforeSummary =
                                        readComposerTextSuspend(
                                            boss.id, isBoss = true
                                        )
                                    if (stashedSummaryResults
                                            .isNotEmpty() &&
                                        results.isNotEmpty() &&
                                        ApprovalLogic
                                            .normalizeComposerProbe(
                                                composerBeforeSummary
                                                    .orEmpty()
                                            ) == ApprovalLogic
                                            .normalizeComposerProbe(
                                                BossCourier.buildSummary(
                                                    stashedSummaryResults
                                                )
                                            )
                                    ) {
                                        val oldSummary = BossCourier
                                            .buildSummary(
                                                stashedSummaryResults
                                            )
                                        val oldResult = resumeTypedSend(
                                            boss, oldSummary,
                                            readReplyOrNullSuspend(
                                                boss.id, isBoss = true
                                            )
                                        )
                                        if (isSendSuccess(oldResult) ||
                                            oldResult in setOf(
                                                "UNKNOWN_SEND_RESULT",
                                                "TIMEOUT"
                                            )
                                        ) {
                                            oldSummaryDelivered = true
                                            summary = BossCourier
                                                .buildSummary(
                                                    results,
                                                    handoffWarnings
                                                )
                                        }
                                    }
                                    val bossBaseline =
                                        readReplyOrNullSuspend(boss.id, isBoss = true)
                                    val bossComposerNow =
                                        readComposerTextSuspend(
                                            boss.id, isBoss = true
                                        )
                                    val summaryResult =
                                        if (ApprovalLogic
                                                .normalizeComposerProbe(
                                                    bossComposerNow
                                                        .orEmpty()
                                                ) == ApprovalLogic
                                                .normalizeComposerProbe(
                                                    summary
                                                )
                                        ) {
                                            resumeTypedSend(
                                                boss, summary,
                                                bossBaseline
                                            )
                                        } else {
                                            sendPromptVerifiedSuspend(
                                                boss.id, summary,
                                                isBoss = true,
                                                baselineReply =
                                                    bossBaseline
                                            )
                                        }
                                    summaryResultCode = summaryResult
                                    summarySent = isSendSuccess(summaryResult)
                                    if (!summarySent && summaryResult in setOf(
                                            "TYPED_NOT_SENT",
                                            "UNKNOWN_SEND_RESULT",
                                            "TIMEOUT"
                                        )
                                    ) {
                                        // May already be in Gemini
                                        // (incl. M3-1/M3-2: Gemini
                                        // renderer died during summary
                                        // verification, so the result
                                        // is UNKNOWN, never SENT from
                                        // the recreated page). Treating
                                        // it as sent clears delivered
                                        // tasks exactly once and avoids
                                        // a duplicate summary / re-run.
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
                        lastCourierExceptionName =
                            e.javaClass.simpleName
                        logCourierEvent(
                            "SUMMARY_EXCEPTION " +
                                "$lastCourierExceptionName"
                        )
                    } finally {
                        // QC2-2: summary sent (incl. ambiguous
                        // treated as sent) is send evidence.
                        if (summarySent) noteBossSendEvidence()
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
                            completedSourceFingerprints =
                                BossCourier
                                    .mergeDismissedFingerprints(
                                        existing =
                                            completedSourceFingerprints,
                                        newlyDismissed =
                                            bossPendingReplyFingerprints +
                                                listOf(bossLastReplyKey)
                                                    .filter {
                                                        it.isNotBlank()
                                                    }
                                    )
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
                                // 1.3.7: 100% is LOLOS only;
                                // summary sent = QC phase 95%.
                                updateCourierUiState(
                                    stage = CourierStage
                                        .WAITING_BOSS_REPLY,
                                    message = "$deliveredCount/${summaryResults.size} " +
                                        "tugas terkirim dan ringkasan sudah " +
                                        "dikirim ke Gemini, menunggu QC." +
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
                                setWorkStatus(
                                    boss.id, ProfileWorkStatus.WORKING
                                )
                                MuseNotificationHelper
                                    .showCourierFinished(
                                        this@MainActivity, boss.id,
                                        "$deliveredCount/" +
                                            "${summaryResults.size} tugas " +
                                            "terkirim, Gemini sedang QC."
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
                            val oldStashKeys = if (
                                oldSummaryDelivered
                            ) {
                                stashedSummaryResults.map {
                                    BossCourier.taskKey(it.task)
                                }.toSet()
                            } else {
                                emptySet()
                            }
                            val deliveredResults = summaryResults
                                .filter { it.delivered }
                                .filter {
                                    BossCourier.taskKey(it.task) !in
                                        oldStashKeys
                                }
                            if (oldSummaryDelivered) {
                                stashedSummaryResults = emptyList()
                            }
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
                                if (lastCourierStopReason.isBlank()) {
                                    lastCourierStopReason =
                                        CourierLogic
                                            .courierStopReason(
                                                background =
                                                    courierInterruptedByBackground,
                                                cancelRequested =
                                                    courierCancelRequested,
                                                approvalBlocked = false,
                                                exceptionName =
                                                    lastCourierExceptionName
                                            )
                                }
                                logCourierEvent(
                                    "COURIER_STOP " +
                                        lastCourierStopReason
                                )
                                val stopNote = " " + CourierLogic
                                    .courierStopExplanation(
                                        lastCourierStopReason
                                    ) + " (kode: " +
                                    lastCourierStopReason + ")"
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
                                } + stopNote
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
                                val failureMessage = when {
                                    summaryResultCode == "INSERT_FAILED" ->
                                        // Minor 3: summary not sent,
                                        // delivered results stay
                                        // stashed (workers not re-run);
                                        // partial summary text may
                                        // remain in Gemini's composer.
                                        "Ringkasan belum terkirim: teks tidak " +
                                            "bisa dimasukkan utuh ke kotak " +
                                            "chat Gemini dan sisa teks " +
                                            "mungkin tertinggal di sana. " +
                                            "Tap Lihat profil, hapus sisa " +
                                            "teks itu manual, baru jalankan " +
                                            "lagi — hasil pekerja tetap " +
                                            "tersimpan dan tidak diulang."
                                    summaryResultCode == "COMPOSER_NOT_EMPTY" ->
                                        "Ringkasan belum terkirim: kotak chat Gemini " +
                                            "masih ada teks. Hapus teks itu dulu — " +
                                            "jangan jalankan kurir lagi sebelum bersih."
                                    summaryResultCode.isEmpty() ->
                                        // Composer never became ready.
                                        composerFailureFor(boss.id, boss.label, isBoss = true) + " Ringkasan belum terkirim; " +
                                            "hasil pekerja tetap tersimpan."
                                    else ->
                                        "Ringkasan ke Bos gagal dikirim " +
                                            "($summaryResultCode) — tugas tetap " +
                                            "tersimpan, coba lagi."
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
                        if (!summarySent &&
                            summaryResults.any { it.delivered }
                        ) {
                            MuseNotificationHelper
                                .showCourierFinished(
                                    this@MainActivity, boss.id,
                                    "Hasil pekerja tersimpan — " +
                                        "ringkasan ke Gemini belum " +
                                        "terkirim, cek panel beranda."
                                )
                        }
                        persistCourierMemory()
                        courierRunning = false
                        logCourierEvent(
                            "COURIER_END summarySent=$summarySent " +
                                "interrupted=$interrupted"
                        )
                        if (summarySent &&
                            !courierCancelRequested &&
                            !isAppForeground
                        ) {
                            parkPendingBossWatch(qcPhase = true)
                            logCourierEvent(
                                "WATCH_PENDING_BACKGROUND qc=true"
                            )
                        }
                        if (summarySent &&
                            !courierCancelRequested &&
                            isAppForeground &&
                            !bossInstructionInFlight
                        ) {
                            // 1.3.7: watch Gemini QC reply
                            // (REVISI queues a revision task,
                            // LOLOS completes at 100%).
                            startBossReplyWatch(
                                boss = boss,
                                qcPhase = true,
                                initialPercent = 95,
                                initialMessage =
                                    "Ringkasan terkirim — Gemini " +
                                        "sedang QC. Verdict " +
                                        "LOLOS/REVISI dan antrean " +
                                        "revisi muncul otomatis " +
                                        "di beranda."
                            )
                        } else if (!bossInstructionInFlight) {
                            updateDrivenAccountIds(emptySet())
                            scheduleHomeWebViewRest()
                        }
                        // QC watch (if started) holds the
                        // service; stop only when idle.
                        syncForegroundService()
                        restIfBackgroundedAfterRun()
                    }
                }
                } finally {
                    if (courierRunning &&
                        !bossReplyWatchActive &&
                        !bossInstructionInFlight
                    ) {
                        courierRunning = false
                    }
                    // QC2 M3: clear keep-awake before rest
                    // even on the exception path.
                    if (!courierWorkActive()) {
                        updateDrivenAccountIds(emptySet())
                    }
                    syncForegroundService()
                    restIfBackgroundedAfterRun()
                    if (!courierWorkActive() &&
                        isAppForeground
                    ) {
                        scheduleHomeWebViewRest()
                    }
                }
            }
        }
    }

    /**
     * Wait (polling, up to 15s) until the chat composer exists in
     * the warm WebView. Replaces the old fixed 2s delay.
     *
     * 1.3.5-bos: counts attempts and always leaves a safe
     * [lastComposerDiagnostic] behind, so a failure can say
     * exactly what happened (login page / wrong host / still
     * loading / composer not detected / JS silent) instead of
     * the old generic "belum siap". Per-attempt timeout is 2s:
     * with JS on the main looper and the driven WebView attached
     * in its host, a healthy page answers in milliseconds; 5s
     * per poll only stretched the live failure to ~16s.
     */
    private suspend fun waitForComposerReady(profileId: String, isBoss: Boolean): Boolean {
        // QC3 minor 4: relevance is judged per wait; snapshot
        // the epoch so a death DURING this wait that never
        // recovers to ready is the failure cause, while an
        // earlier death is not.
        if (composerFailureRendererGoneId == profileId) {
            composerFailureRendererGoneId = null
        }
        val waitStartEpoch = webViewManager.rendererEpoch(profileId)
        fun diedDuringWait(): Boolean =
            CourierLogic.rendererEpochChanged(
                waitStartEpoch,
                webViewManager.rendererEpoch(profileId)
            )
        val deadlineMs = SystemClock.elapsedRealtime() + 15_000L
        var attempts = 0
        var wrongHostPolls = 0
        var previousHostPath = ""
        // Minor 2: when the current wrong host+path started
        // showing with no load in flight. Any URL change or
        // loading state restarts the stability grace, so a
        // recovery loadUrl / SSO hop cannot early-exit.
        var wrongHostStableSinceMs = SystemClock.elapsedRealtime()
        while (SystemClock.elapsedRealtime() < deadlineMs) {
            // QC round 2 N1: this is a plain suspend fun on
            // ComponentActivity (not a CoroutineScope), so bare
            // `isActive` does not compile here — use the current
            // coroutine context instead.
            if (!currentCoroutineContext().isActive) {
                if (rendererDeadAccountId == profileId) {
                    composerFailureRendererGoneId = profileId
                }
                captureComposerDiagnostic(profileId, isBoss, attempts)
                return false
            }
            // Backgrounded mid-wait (incl. the courier summary in
            // NonCancellable): stop polling instead of waking the
            // global JS timers via ensureWebViewAwake.
            if (!isAppForeground) {
                if (rendererDeadAccountId == profileId) {
                    composerFailureRendererGoneId = profileId
                }
                captureComposerDiagnostic(profileId, isBoss, attempts)
                return false
            }
            // M3: renderer dead past the recreate bound — fail
            // now with the specific wording, not after 15s of
            // polling a WebView that no longer exists. A first
            // death within the bound recreates pre-send and the
            // wait simply continues on the fresh page.
            if (rendererDeadAccountId == profileId) {
                composerFailureRendererGoneId = profileId
                captureComposerDiagnostic(profileId, isBoss, attempts)
                return false
            }
            attempts++
            // Minor 9: each poll's timeout respects the overall
            // 15s deadline instead of overshooting it by 2s.
            val remainingMs = deadlineMs - SystemClock.elapsedRealtime()
            if (remainingMs <= 0) break
            if (isComposerReadySuspend(
                    profileId, isBoss,
                    timeoutMs = minOf(2_000L, remainingMs)
                )
            ) {
                // Minor 4+8: one full JS diagnostic on success
                // (readyState/visibility/tag/viewport), not just
                // native state — but capped short (600ms, and
                // never past the deadline) so a slow diagnostic
                // cannot block a proven-ready composer. If it
                // does not answer, keep the proven facts; the
                // ready probe itself answered, so jsAnswered
                // stays honest.
                val diagRemainingMs =
                    deadlineMs - SystemClock.elapsedRealtime()
                // QC3 minor 3: patch from THIS capture's return
                // value, never a reread of the shared global —
                // a concurrent capture for another profile
                // could otherwise be merged in as this one's.
                val captured: ComposerDiagnostic? =
                    if (diagRemainingMs > 150L) {
                        captureComposerDiagnostic(
                            profileId, isBoss, attempts,
                            timeoutMs = minOf(600L, diagRemainingMs)
                        )
                    } else {
                        // No time for a diagnostic: drop any
                        // stale one so the patch below uses
                        // native facts for THIS profile only.
                        setComposerDiagnostic(null)
                        null
                    }
                if (captured == null || captured.composerFound != true) {
                    val label = accounts.firstOrNull { it.id == profileId }
                        ?.label ?: profileId
                    val native = runCatching {
                        JSONObject(
                            webViewManager.nativeDiagnosticJson(
                                profileId, jsAnswered = true
                            )
                        )
                    }.getOrNull()
                    setComposerDiagnostic(
                        ComposerDiagnostic(
                            profileLabel = label,
                            hostPath = captured?.hostPath
                                ?.takeIf { it.isNotBlank() }
                                ?: native?.optString("hostPath") ?: "",
                            readyState = captured?.readyState ?: "",
                            visibility = captured?.visibility ?: "",
                            composerFound = true,
                            composerTag = captured?.composerTag ?: "",
                            attempts = attempts,
                            jsAnswered = true,
                            attached = captured?.attached
                                ?: native?.optBoolean("attached"),
                            webViewWidth = captured?.webViewWidth
                                ?.takeIf { it > 0 }
                                ?: native?.optInt("webViewWidth") ?: 0,
                            webViewHeight = captured?.webViewHeight
                                ?.takeIf { it > 0 }
                                ?: native?.optInt("webViewHeight") ?: 0,
                            viewportWidth = captured?.viewportWidth ?: 0,
                            viewportHeight = captured?.viewportHeight ?: 0
                        )
                    )
                }
                composerFailureRendererGoneId = null
                return true
            }
            // Minor 11 + QC tahap 3 minor 2: login/wrong host
            // consistent across several polls AND stable (same
            // host+path, no load in flight) for the grace period
            // cannot grow a composer; exit early instead of
            // burning the full 15s. A recovery loadUrl still
            // navigating, or an SSO hop, resets both counters.
            val hostPath = runCatching {
                webViewManager.nativeHostPath(profileId)
            }.getOrDefault("")
            val pageLoading = webViewManager.isPageLoading(profileId)
            val nowMs = SystemClock.elapsedRealtime()
            if (pageLoading || hostPath != previousHostPath) {
                wrongHostStableSinceMs = nowMs
            }
            wrongHostPolls = CourierLogic.nextWrongHostPolls(
                previousHostPath = previousHostPath,
                hostPath = hostPath,
                isBoss = isBoss,
                currentPolls = wrongHostPolls,
                pageLoading = pageLoading
            )
            previousHostPath = hostPath
            if (CourierLogic.shouldEarlyExitComposerWait(
                    hostPath, isBoss, wrongHostPolls,
                    stableWrongHostMs = nowMs - wrongHostStableSinceMs
                )
            ) {
                composerFailureRendererGoneId = null
                captureComposerDiagnostic(profileId, isBoss, attempts)
                return false
            }
            val delayMs = minOf(
                400L, deadlineMs - SystemClock.elapsedRealtime()
            )
            if (delayMs <= 0) break
            syncForegroundService()
            delay(delayMs)
        }
        // Timed out: renderer wording only if it died during
        // THIS wait (or is dead past the bound) and the
        // composer never became ready.
        if (diedDuringWait() ||
            rendererDeadAccountId == profileId
        ) {
            composerFailureRendererGoneId = profileId
        }
        captureComposerDiagnostic(profileId, isBoss, attempts)
        return false
    }

    /**
     * Capture the safe diagnostic for [profileId] into
     * [lastComposerDiagnostic]. JS page state when the page
     * answers within 2s; native-only state (jsAnswered=false)
     * when it does not, when backgrounded, or when cancelled.
     * Never throws, never reads page text.
     */
    private suspend fun captureComposerDiagnostic(
        profileId: String,
        isBoss: Boolean,
        attempts: Int,
        // Minor 8: 1s default (was 2s) — a healthy page
        // answers in milliseconds; diagnostics must not stretch
        // every failure/success path. jsAnswered stays honest:
        // a timed-out diagnostic records jsAnswered=false.
        timeoutMs: Long = 1_000L
    ): ComposerDiagnostic {
        val label = accounts.firstOrNull { it.id == profileId }
            ?.label ?: profileId
        val jsonText = if (isAppForeground) {
            composerDiagnosticsSuspend(profileId, isBoss, timeoutMs)
        } else {
            null
        }
        val obj = runCatching {
            JSONObject(
                jsonText ?: webViewManager.nativeDiagnosticJson(
                    profileId, jsAnswered = false
                )
            )
        }.getOrNull()
        val diagnostic = ComposerDiagnostic(
            profileLabel = label,
            hostPath = obj?.optString("hostPath") ?: "",
            readyState = obj?.optString("readyState") ?: "",
            visibility = obj?.optString("visibility") ?: "",
            composerFound = when {
                obj == null || obj.isNull("composerFound") -> null
                else -> obj.optBoolean("composerFound")
            },
            composerTag = obj?.optString("composerTag") ?: "",
            attempts = attempts,
            jsAnswered = obj?.optBoolean("jsAnswered") ?: false,
            attached = obj?.optBoolean("attached"),
            webViewWidth = obj?.optInt("webViewWidth") ?: 0,
            webViewHeight = obj?.optInt("webViewHeight") ?: 0,
            viewportWidth = obj?.optInt("innerWidth") ?: 0,
            viewportHeight = obj?.optInt("innerHeight") ?: 0
        )
        setComposerDiagnostic(diagnostic)
        return diagnostic
    }

    private suspend fun composerDiagnosticsSuspend(
        profileId: String,
        isBoss: Boolean,
        timeoutMs: Long = 1_000L
    ): String? = withTimeoutOrNull(timeoutMs) {
        suspendCancellableCoroutine { cont ->
            webViewManager.composerDiagnostics(profileId, isBoss) { json ->
                if (cont.isActive) cont.resume(json)
            }
        }
    }

    private suspend fun isComposerReadySuspend(
        profileId: String,
        isBoss: Boolean,
        timeoutMs: Long = 2_000L
    ): Boolean =
        withTimeoutOrNull(timeoutMs) {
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
        isBoss: Boolean,
        timeoutMs: Long = 5_000L
    ): String? = withTimeoutOrNull(timeoutMs) {
        suspendCancellableCoroutine { cont ->
            webViewManager.readComposerText(profileId, isBoss) { text ->
                if (cont.isActive) cont.resume(text)
            }
        }
    }

    private suspend fun clickSendButtonSuspend(
        profileId: String,
        isBoss: Boolean,
        timeoutMs: Long = 5_000L
    ): String = withTimeoutOrNull(timeoutMs) {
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
        // QC tahap 3 M3-2: snapshot the renderer epoch before
        // anything is typed. Any change during verification
        // means the page that held the typed text died; the
        // recreated page's empty composer must never prove
        // SENT — the verdict degrades to UNKNOWN_SEND_RESULT
        // (ambiguous: callers never duplicate-send on it).
        val startEpoch = webViewManager.rendererEpoch(profileId)
        fun epochChanged(): Boolean = CourierLogic.rendererEpochChanged(
            startEpoch, webViewManager.rendererEpoch(profileId)
        )
        val composerBefore = readComposerTextSuspend(profileId, isBoss)
            ?: return "NO_INPUT"
        if (composerBefore.isNotBlank()) return "COMPOSER_NOT_EMPTY"
        // Baseline generating state: generation that was already
        // running (or unknown) can never prove THIS send submitted.
        val wasGenerating = isGeneratingStateSuspend(profileId, isBoss)

        val typed = sendPromptSuspend(profileId, text, isBoss)
        if (CourierLogic.isDefinitiveSendFailure(typed)) {
            // The page that answered definitively did not click
            // send (no input / not empty / insert failed), even
            // if it died right after answering.
            return typed
        }
        if (epochChanged()) return "UNKNOWN_SEND_RESULT"
        // M1: TYPED_* is returned only after the JS verified
        // the full text in the composer and clicked/entered, so
        // it is typed evidence from the start — Gemini may empty
        // the composer before the first 150ms poll, and that
        // empty composer then proves SENT instead of degrading
        // to UNKNOWN_SEND_RESULT. TIMEOUT / "" are not evidence:
        // the proof rules below decide those, never the code.
        // M3-2: typed evidence is valid only while the epoch is
        // unchanged; epochChanged() checks guard every SENT.
        val sentProbe = text.trim().replace(Regex("\\s+"), " ").take(60)
        var typedConfirmed = CourierLogic.typedEvidenceFromJsResult(typed)
        val deadlineMs = SystemClock.elapsedRealtime() + 8_000L
        var clickRetries = 0
        var lastClickMs = SystemClock.elapsedRealtime()
        var firstPoll = true
        while (SystemClock.elapsedRealtime() < deadlineMs) {
            // QC3 M-2: epoch change outranks cancel/background.
            CourierLogic.verificationAbortResult(
                epochChanged = epochChanged(),
                cancelledOrBackground =
                    !currentCoroutineContext().isActive ||
                        !isAppForeground
            )?.let { return it }
            // Minor 9: delay and every poll timeout respect the
            // overall 8s verification deadline.
            val delayMs = minOf(
                if (firstPoll) 150L else 500L,
                deadlineMs - SystemClock.elapsedRealtime()
            )
            if (delayMs <= 0) break
            delay(delayMs)
            firstPoll = false
            CourierLogic.verificationAbortResult(
                epochChanged(), !isAppForeground
            )?.let { return it }
            var remainingMs = deadlineMs - SystemClock.elapsedRealtime()
            if (remainingMs <= 0) break
            val composer = readComposerTextSuspend(
                profileId, isBoss, timeoutMs = minOf(5_000L, remainingMs)
            )
            if (epochChanged()) return "UNKNOWN_SEND_RESULT"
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
                if (epochChanged()) return "UNKNOWN_SEND_RESULT"
                if (typedConfirmed) return "SENT"
                CourierLogic.verificationAbortResult(
                    epochChanged(), !isAppForeground
                )?.let { return it }
                remainingMs = deadlineMs - SystemClock.elapsedRealtime()
                if (remainingMs <= 0) break
                if (wasGenerating == false &&
                    isGeneratingStateSuspend(
                        profileId, isBoss,
                        timeoutMs = minOf(5_000L, remainingMs)
                    ) == true
                ) {
                    if (epochChanged()) return "UNKNOWN_SEND_RESULT"
                    return "SENT"
                }
                if (epochChanged()) return "UNKNOWN_SEND_RESULT"
                if (wasGenerating == false && baselineReply != null) {
                    CourierLogic.verificationAbortResult(
                        epochChanged(), !isAppForeground
                    )?.let { return it }
                    remainingMs = deadlineMs - SystemClock.elapsedRealtime()
                    if (remainingMs <= 0) break
                    val reply = readReplyOrNullSuspend(
                        profileId, isBoss,
                        timeoutMs = minOf(10_000L, remainingMs)
                    )
                    if (epochChanged()) return "UNKNOWN_SEND_RESULT"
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
                isAppForeground && !epochChanged()
            ) {
                clickRetries++
                lastClickMs = nowMs
                val clickRemainingMs = deadlineMs - nowMs
                if (clickRemainingMs > 0) {
                    clickSendButtonSuspend(
                        profileId, isBoss,
                        timeoutMs = minOf(5_000L, clickRemainingMs)
                    )
                }
                if (epochChanged()) return "UNKNOWN_SEND_RESULT"
            }
        }
        CourierLogic.verificationAbortResult(
            epochChanged(), !isAppForeground
        )?.let { return it }
        // Bounded final check (minor 9): 1s, not another 5s
        // past the verification deadline.
        val finalComposer = readComposerTextSuspend(
            profileId, isBoss, timeoutMs = 1_000L
        )
        return CourierLogic.verifiedSendResult(
            epochChanged = epochChanged(),
            typedConfirmed = typedConfirmed,
            finalComposerBlank = finalComposer?.isBlank()
        )
    }

    /** Generating state, or null when unknown (never proof of send). */
    private suspend fun isGeneratingStateSuspend(
        profileId: String,
        isBoss: Boolean,
        timeoutMs: Long = 5_000L
    ): Boolean? = withTimeoutOrNull(timeoutMs) {
        suspendCancellableCoroutine { cont ->
            webViewManager.isGeneratingState(profileId, isBoss) { generating ->
                if (cont.isActive) cont.resume(generating)
            }
        }
    }

    /**
     * Nullable reply read: null means the JS callback never fired
     * within 10s (timeout), "" means the page answered with an
     * empty reply. QC round 2 N8: the courier needs the
     * distinction — a timed-out baseline must be treated as "no
     * baseline", not as an empty baseline, or the stale-accept
     * window reopens.
     */
    private suspend fun readReplyOrNullSuspend(
        profileId: String,
        isBoss: Boolean,
        timeoutMs: Long = 10_000L
    ): String? =
        withTimeoutOrNull(timeoutMs) {
            suspendCancellableCoroutine { cont ->
                webViewManager.readLastReplyText(profileId, isBoss) { text ->
                    // QC1-3: canonical text on this path too
                    // (mild: code indentation preserved).
                    if (cont.isActive) {
                        cont.resume(
                            BossCourier
                                .canonicalReplyText(text)
                        )
                    }
                }
            }
        }

    private suspend fun isGeneratingSuspend(
        profileId: String,
        isBoss: Boolean,
        timeoutMs: Long = 10_000L
    ): Boolean =
        withTimeoutOrNull(timeoutMs) {
            suspendCancellableCoroutine { cont ->
                webViewManager.isGenerating(profileId, isBoss) { generating ->
                    if (cont.isActive) cont.resume(generating)
                }
            }
        } ?: true

    /**
     * 1.4.0-bos "ketuk pintu": wait event-driven for a NEW
     * reply (different from [baseline], the reply snapshot
     * taken before the task was sent). A MutationObserver
     * in the worker page knocks on generating start/stop,
     * reply change and reply stable (4s quiet); the courier
     * sleeps on a channel between knocks and only wakes on
     * a 45s watchdog to re-snapshot, check approval cards
     * and apply limits: 10m silence (no movement and no
     * generating signal) fails with a specific reason,
     * generating extends silence for quiet renders, 30m
     * hard cap always ends it. Returns "" on failure with
     * [lastWorkerWaitFailureCode]/Message set — the caller
     * never returns stale text as this task's answer.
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
     *
     * QC3 Major2: [preSendReplyCount]/[preSendReplyHash] are
     * the reply-node count/hash captured BEFORE the send
     * (-1/"" = unknown). They are the extra-evidence
     * comparator for an empty baseline: a fast reply that
     * finished before the observer installed is a count
     * rise / hash change against pre-send, while against
     * the install snapshot it never moves (the old false
     * timeout). An empty baseline with pre-send count > 0
     * is untrusted — the baseline read missed an existing
     * reply — so a hash change from the empty-text hash
     * alone never accepts there (see
     * DoorKnockLogic.preSendExtraEvidence).
     */
    private suspend fun waitForWorkerReply(
        worker: MuseAccount,
        baseline: String?,
        taskIndex: Int? = null,
        taskText: String = "",
        preSendReplyCount: Int = -1,
        preSendReplyHash: String = ""
    ): String {
        val workerId = worker.id
        lastWorkerWaitFailureCode = ""
        lastWorkerWaitFailureMessage = ""
        // QC round 3 #13 (null-baseline rule): when the pre-send
        // baseline timed out (null), there is no trusted snapshot
        // of the old reply, so the first text observed AFTER the
        // send is seeded as the baseline and is never accepted
        // itself — only a later change from it counts as the new
        // reply. A non-null baseline keeps the old behaviour.
        var postSendBaseline: String? = baseline
        val startMs = SystemClock.elapsedRealtime()
        // 1.3.6-bos: time spent blocked on Ambri's approval
        // decision does not eat the reply budget (bounded).
        var approvalWaitMs = 0L
        var approvalPanelShown = false
        var approvalCheckDisabled = false
        var missingWebViewWatchdogs = 0
        // 1.4.0-bos door-knock state for this wait.
        val knockProbe = taskText.trim()
            .replace(Regex("\\s+"), " ").take(80)
        var knockState = DoorKnockLogic.initial(startMs)
        var nextWatchdogAtMs = startMs +
            DoorKnockLogic.WATCHDOG_INTERVAL_MS
        var lastKnockReplyHash = ""
        var lastWatchdogReplyHash = ""
        var lastKnockPanelAtMs = 0L
        var lastKnockPanelState: DoorKnockLogic.WaitState? =
            null
        var lastApprovalCheckAtMs = 0L
        // QC tahap 3 M3-1: the send was already verified when
        // this wait starts. Snapshot the renderer epoch; ANY
        // death from here (first death included) ends the wait
        // immediately and the caller records the task
        // delivered-ambiguous — never re-queued, and the
        // recreated page's blank reply is never read as
        // "not delivered".
        val startEpoch = webViewManager.rendererEpoch(workerId)
        fun epochChanged(): Boolean = CourierLogic.rendererEpochChanged(
            startEpoch, webViewManager.rendererEpoch(workerId)
        )
        val knockToken = "dk-${++doorKnockSequence}-e$startEpoch"
        val knockChannel =
            Channel<DoorKnockLogic.KnockEvent>(Channel.UNLIMITED)
        registerDoorKnockWake(workerId, knockToken, knockChannel)
        // QC1 B1/M1/M2 confirmation bookkeeping. QC3
        // Major2: the evidence comparator starts as the
        // PRE-SEND count/hash; the install snapshot below
        // only fills it when the pre-send snapshot was
        // unknown (old install-comparator behaviour as
        // fallback, never overriding pre-send proof).
        var evidenceBaseReplyHash = preSendReplyHash
        var evidenceBaseReplyCount = preSendReplyCount
        if (DoorKnockLogic.emptyBaselineUntrusted(
                baseline, preSendReplyCount
            )
        ) {
            logCourierEvent(
                "WORKER_BASELINE_EMPTY_UNTRUSTED " +
                    "${worker.label} preCount=" +
                    preSendReplyCount
            )
        }
        var confirmFailCount = 0
        var confirmFailFirstAtMs = 0L
        var confirmFailCategory = ""
        var fatalConfirmDecision: DoorKnockLogic.Decision? = null
        var stoppedAtMs: Long? = null
        var lastApprovalFgsSyncMs = 0L
        // QC2-1: taskVisible is NOT evidence (probe can
        // match an identical older task). QC3 Major2: only
        // generating seen, hash moved, or replyCount rose
        // against the PRE-SEND snapshot (install snapshot
        // only as unknown-pre-send fallback), with the
        // untrusted-empty-baseline guard — composed in
        // pure logic and unit-tested.
        fun extraEvidence(): Boolean =
            DoorKnockLogic.preSendExtraEvidence(
                generatingSeenEver =
                    knockState.generatingSeenEver,
                baselineEmpty =
                    postSendBaseline?.isEmpty() == true,
                preSendReplyHash = evidenceBaseReplyHash,
                lastReplyHash = knockState.lastReplyHash,
                preSendReplyCount = evidenceBaseReplyCount,
                lastReplyCount = knockState.lastReplyCount
            )
        fun noteConfirmFailure(
            reason: DoorKnockLogic.ConfirmFailure
        ) {
            // Unsettle + watchdog backoff: never retry a
            // failed native confirmation tightly (B1).
            knockState = DoorKnockLogic.unsettled(knockState)
            val nowMs = SystemClock.elapsedRealtime()
            nextWatchdogAtMs = maxOf(
                nextWatchdogAtMs, nowMs +
                    DoorKnockLogic.WATCHDOG_INTERVAL_MS
            )
            val category = when (reason) {
                DoorKnockLogic.ConfirmFailure
                    .SAME_AS_BASELINE,
                DoorKnockLogic.ConfirmFailure.EMPTY_REPLY ->
                    "STALE"
                DoorKnockLogic.ConfirmFailure.READ_FAILED,
                DoorKnockLogic.ConfirmFailure
                    .GENERATING_UNKNOWN ->
                    "UNREADABLE"
                else -> ""
            }
            if (category.isEmpty()) {
                logCourierEvent(
                    "WORKER_CONFIRM_FAIL ${worker.label} " +
                        reason.name
                )
                return
            }
            if (category != confirmFailCategory) {
                confirmFailCategory = category
                confirmFailCount = 0
                confirmFailFirstAtMs = nowMs
            }
            confirmFailCount++
            logCourierEvent(
                "WORKER_CONFIRM_FAIL ${worker.label} " +
                    reason.name + " n=" + confirmFailCount
            )
            fatalConfirmDecision = DoorKnockLogic
                .confirmFailureDecision(
                    reason = reason,
                    consecutiveFailures = confirmFailCount,
                    spanMs = nowMs - confirmFailFirstAtMs
                )
        }
        fun failWait(decision: DoorKnockLogic.Decision): String {
            lastWorkerWaitFailureCode =
                DoorKnockLogic.failureCode(decision)
            lastWorkerWaitFailureMessage =
                DoorKnockLogic.failureMessage(decision, worker.label)
            logCourierEvent(
                "WORKER_KNOCK_FAIL ${worker.label} " +
                    lastWorkerWaitFailureCode
            )
            return ""
        }
        fun panelKnock(force: Boolean = false) {
            val nowMs = SystemClock.elapsedRealtime()
            if (!force &&
                knockState.waitState == lastKnockPanelState &&
                nowMs - lastKnockPanelAtMs < 5_000L
            ) {
                return
            }
            lastKnockPanelAtMs = nowMs
            lastKnockPanelState = knockState.waitState
            val message = DoorKnockLogic.panelMessage(
                label = worker.label,
                state = knockState,
                lastMovementClock = clockTextForElapsed(
                    knockState.lastMovementAtMs
                )
            )
            updateCourierUiState(
                stage = CourierStage.WAITING_WORKER,
                message = message,
                activeAccount = worker,
                logEvent = false
            )
            if (taskIndex != null) {
                updateCourierTaskUi(
                    taskIndex, CourierTaskStatus.RUNNING,
                    detail = message,
                    workerLabel = worker.label,
                    logEvent = false
                )
            }
        }
        suspend fun confirmStableReply(): String? {
            if (epochChanged()) {
                noteConfirmFailure(
                    DoorKnockLogic.ConfirmFailure.EPOCH_CHANGED
                )
                return null
            }
            val text = readReplyOrNullSuspend(
                workerId, isBoss = false, timeoutMs = 10_000L
            )
            if (text == null) {
                noteConfirmFailure(
                    DoorKnockLogic.ConfirmFailure.READ_FAILED
                )
                return null
            }
            if (epochChanged()) {
                noteConfirmFailure(
                    DoorKnockLogic.ConfirmFailure.EPOCH_CHANGED
                )
                return null
            }
            val generating = isGeneratingStateSuspend(
                workerId, isBoss = false, timeoutMs = 5_000L
            )
            // QC2-4: unknown (null) is not "not generating".
            // Both checks must answer explicit false; null
            // is a named failure with watchdog backoff
            // (noteConfirmFailure), never an accept.
            if (generating == null) {
                noteConfirmFailure(
                    DoorKnockLogic.ConfirmFailure
                        .GENERATING_UNKNOWN
                )
                return null
            }
            if (generating == true) {
                knockState = DoorKnockLogic.onEvent(
                    knockState,
                    DoorKnockLogic.KnockEvent(
                        kind = DoorKnockLogic.KnockKind
                            .GENERATING_STARTED,
                        generating = true
                    ),
                    SystemClock.elapsedRealtime()
                )
                noteConfirmFailure(
                    DoorKnockLogic.ConfirmFailure.GENERATING
                )
                return null
            }
            // QC1 M1: unknown (null) baseline never
            // accepts; empty trusted baseline needs extra
            // evidence; otherwise text must differ.
            if (text.isBlank()) {
                noteConfirmFailure(
                    DoorKnockLogic.ConfirmFailure.EMPTY_REPLY
                )
                return null
            }
            if (postSendBaseline == null) {
                noteConfirmFailure(
                    DoorKnockLogic.ConfirmFailure
                        .BASELINE_UNKNOWN
                )
                return null
            }
            if (!DoorKnockLogic.confirmGate(
                    baseline = postSendBaseline,
                    text = text,
                    extraEvidence = extraEvidence()
                )
            ) {
                noteConfirmFailure(
                    DoorKnockLogic.ConfirmFailure
                        .SAME_AS_BASELINE
                )
                return null
            }
            // JS already waited 4s quiet (stable) or the
            // stopped-quiet gate did (M2); one native
            // confirmation read guards a missed mutation.
            delay(1_200L)
            if (epochChanged()) {
                noteConfirmFailure(
                    DoorKnockLogic.ConfirmFailure.EPOCH_CHANGED
                )
                return null
            }
            val confirmText = readReplyOrNullSuspend(
                workerId, isBoss = false, timeoutMs = 10_000L
            )
            if (confirmText == null) {
                noteConfirmFailure(
                    DoorKnockLogic.ConfirmFailure.READ_FAILED
                )
                return null
            }
            if (confirmText != text) {
                knockState = DoorKnockLogic.onEvent(
                    knockState,
                    DoorKnockLogic.KnockEvent(
                        kind = DoorKnockLogic.KnockKind
                            .REPLY_CHANGED,
                        generating = generating,
                        replyChanged = true,
                        replyLen = confirmText.length
                    ),
                    SystemClock.elapsedRealtime()
                )
                noteConfirmFailure(
                    DoorKnockLogic.ConfirmFailure
                        .CHANGED_DURING_CONFIRM
                )
                return null
            }
            val generatingAgain = isGeneratingStateSuspend(
                workerId, isBoss = false, timeoutMs = 5_000L
            )
            if (generatingAgain == null) {
                noteConfirmFailure(
                    DoorKnockLogic.ConfirmFailure
                        .GENERATING_UNKNOWN
                )
                return null
            }
            if (generatingAgain == true) {
                noteConfirmFailure(
                    DoorKnockLogic.ConfirmFailure.GENERATING
                )
                return null
            }
            confirmFailCount = 0
            confirmFailCategory = ""
            return text
        }
        suspend fun awaitApprovalIfCard(): Boolean {
            // 1.3.6-bos: an approval card mid-work pauses
            // the wait on the home panel instead of timing
            // out or cancelling; deadlines shift by the
            // blocked time. False = wait must end (cancel
            // or approval cap; task delivered-ambiguous).
            var card = if (approvalCheckDisabled) {
                null
            } else {
                refreshApprovalCard(worker)
            }
            if (card != null &&
                (approvalUnknownCounts[worker.id] ?: 0) >= 10
            ) {
                // Stale card + dead JS must not block a
                // reply that may already exist.
                approvalCheckDisabled = true
                card = null
            }
            if (card == null) {
                if (approvalPanelShown) {
                    approvalPanelShown = false
                    setWorkStatus(
                        worker.id, ProfileWorkStatus.WORKING
                    )
                    panelKnock(force = true)
                }
                return true
            }
            if (!approvalPanelShown) {
                approvalPanelShown = true
                updateCourierUiState(
                    stage = CourierStage.WAITING_APPROVAL,
                    message = "Butuh izin di ${worker.label} — " +
                        "putuskan di panel izin beranda, kurir " +
                        "lanjut otomatis. Waktu izin tidak " +
                        "memakan batas tunggu (maks +30 menit).",
                    activeAccount = worker
                )
                logCourierEvent(
                    "APPROVAL_WAIT_START ${worker.label} " +
                        "capPlusMax30m"
                )
                if (taskIndex != null) {
                    updateCourierTaskUi(
                        taskIndex, CourierTaskStatus.RUNNING,
                        detail = "Menunggu izin di " +
                            worker.label,
                        workerLabel = worker.label
                    )
                }
            }
            while (card != null) {
                if (!currentCoroutineContext().isActive) {
                    return false
                }
                if (epochChanged()) return false
                // QC1 minor: approval refresh 4s (was
                // 2s), FGS sync throttled to 15s.
                val approvalNowMs =
                    SystemClock.elapsedRealtime()
                if (approvalNowMs - lastApprovalFgsSyncMs >=
                    15_000L
                ) {
                    lastApprovalFgsSyncMs = approvalNowMs
                    syncForegroundService()
                }
                val blockedStartMs =
                    SystemClock.elapsedRealtime()
                delay(4_000L)
                val blockedMs = SystemClock.elapsedRealtime() -
                    blockedStartMs
                if (approvalWaitMs < 1_800_000L) {
                    knockState = DoorKnockLogic
                        .shiftForApproval(knockState, blockedMs)
                    nextWatchdogAtMs += blockedMs
                    approvalWaitMs += blockedMs
                } else {
                    lastWaitApprovalCapExceeded = true
                    return false
                }
                card = refreshApprovalCard(worker)
                if (card != null &&
                    (approvalUnknownCounts[worker.id] ?: 0) >= 10
                ) {
                    approvalCheckDisabled = true
                    card = null
                }
            }
            approvalPanelShown = false
            setWorkStatus(worker.id, ProfileWorkStatus.WORKING)
            panelKnock(force = true)
            return true
        }
        try {
            val installResult = installDoorKnockSuspend(
                workerId, isBoss = false,
                token = knockToken, probe = knockProbe
            )
            logCourierEvent(
                "WORKER_KNOCK_INSTALL ${worker.label} " +
                    installResult
            )
            doorKnockSnapshotSuspend(
                workerId, isBoss = false,
                token = knockToken, probe = knockProbe
            )?.let { snapshot ->
                val event = knockEventFromSnapshot(
                    DoorKnockLogic.KnockKind.INSTALLED,
                    snapshot,
                    replyChanged = false
                )
                lastKnockReplyHash = event.replyHash
                lastWatchdogReplyHash = event.replyHash
                // QC3 Major2: install snapshot is only the
                // fallback comparator when the pre-send
                // snapshot was unknown. When pre-send is
                // known it must NOT be overwritten here —
                // a fast reply already sits in this install
                // snapshot, so overwriting would erase the
                // count-rise/hash-change proof. Wrong-host
                // install snapshots (hostOk=0) never fill
                // the comparator either.
                if (evidenceBaseReplyCount < 0 &&
                    snapshot.optInt("hostOk", 0) == 1
                ) {
                    evidenceBaseReplyHash = event.replyHash
                    evidenceBaseReplyCount =
                        event.replyCount ?: -1
                }
                knockState = DoorKnockLogic.onEvent(
                    knockState, event,
                    SystemClock.elapsedRealtime()
                )
                logDoorKnock(worker.label, event, knockState)
                // QC1 M1: a reply already present at
                // install (finished before the observer
                // existed) gets an early watchdog after
                // the quiet window instead of waiting 45s
                // — confirmation still needs stable hash +
                // trusted-baseline evidence there.
                val baseline = postSendBaseline
                if (event.generating == false &&
                    (event.replyLen ?: 0) > 0 &&
                    baseline != null &&
                    (baseline.isEmpty() ||
                        event.replyHash !=
                        DoorKnockLogic.replyHash(
                            baseline.trim()
                        ))
                ) {
                    nextWatchdogAtMs = minOf(
                        nextWatchdogAtMs,
                        SystemClock.elapsedRealtime() +
                            DoorKnockLogic.STABLE_QUIET_MS +
                            500L
                    )
                }
            }
            if (postSendBaseline == null) {
                // Seed once after the send (QC3 #13): only
                // a later change from this text is accepted.
                // QC1 M1: a seed timeout stays UNKNOWN
                // (null) and is retried on the watchdog —
                // it must never become "" (empty chat),
                // which could accept the old reply.
                postSendBaseline = readReplyOrNullSuspend(
                    workerId, isBoss = false,
                    timeoutMs = 5_000L
                )
                if (postSendBaseline == null) {
                    logCourierEvent(
                        "WORKER_SEED_UNKNOWN ${worker.label}"
                    )
                }
            }
            panelKnock(force = true)
            while (true) {
                if (!currentCoroutineContext().isActive) {
                    return ""
                }
                if (epochChanged()) {
                    lastWorkerWaitFailureCode = "RENDERER_GONE"
                    return ""
                }
                val decisionNowMs =
                    SystemClock.elapsedRealtime()
                val decision = DoorKnockLogic.decide(
                    state = knockState,
                    nowMs = decisionNowMs,
                    silenceLimitMs =
                        DoorKnockLogic.WORKER_SILENCE_LIMIT_MS,
                    hardLimitMs =
                        DoorKnockLogic.WORKER_HARD_LIMIT_MS,
                    generatingExtendsSilence = true
                )
                if (decision !=
                    DoorKnockLogic.Decision.CONTINUE &&
                    decision != DoorKnockLogic.Decision.SETTLED
                ) {
                    return failWait(decision)
                }
                val stoppedDueMs = stoppedAtMs?.let {
                    DoorKnockLogic.stoppedConfirmAtMs(
                        it, knockState.lastReplyChangeAtMs
                    )
                }
                val waitMs = minOf(
                    nextWatchdogAtMs - decisionNowMs,
                    DoorKnockLogic.msUntilDecision(
                        state = knockState,
                        nowMs = decisionNowMs,
                        silenceLimitMs =
                            DoorKnockLogic
                                .WORKER_SILENCE_LIMIT_MS,
                        hardLimitMs =
                            DoorKnockLogic.WORKER_HARD_LIMIT_MS,
                        generatingExtendsSilence = true
                    ),
                    stoppedDueMs?.minus(decisionNowMs)
                        ?: Long.MAX_VALUE
                ).coerceIn(
                    250L,
                    DoorKnockLogic.WATCHDOG_INTERVAL_MS
                )
                val knockEvent = withTimeoutOrNull(waitMs) {
                    knockChannel.receive()
                }
                if (knockEvent == null) {
                    // QC1 M2: GENERATING_STOPPED quiet gate
                    // due before the watchdog — confirm only
                    // after >=4s total quiet, never on the
                    // stop signal alone (mid-stream pause).
                    val stopped = stoppedAtMs
                    if (stopped != null &&
                        DoorKnockLogic.stoppedConfirmDue(
                            stopped,
                            knockState.lastReplyChangeAtMs,
                            SystemClock.elapsedRealtime()
                        ) &&
                        SystemClock.elapsedRealtime() <
                        nextWatchdogAtMs
                    ) {
                        stoppedAtMs = null
                        confirmStableReply()?.let { return it }
                        fatalConfirmDecision?.let {
                            return failWait(it)
                        }
                        panelKnock()
                        continue
                    }
                    // 45s watchdog: FGS cross-check, warm /
                    // epoch guard, approval card, snapshot
                    // (reinstalls observer after navigation),
                    // stable confirmation, panel clock.
                    nextWatchdogAtMs =
                        SystemClock.elapsedRealtime() +
                            DoorKnockLogic.WATCHDOG_INTERVAL_MS
                    syncForegroundService()
                    if (epochChanged()) {
                        lastWorkerWaitFailureCode =
                            "RENDERER_GONE"
                        return ""
                    }
                    if (workerId !in
                        webViewManager.warmAccountIds
                    ) {
                        missingWebViewWatchdogs++
                        if (missingWebViewWatchdogs >= 2 ||
                            rendererDeadAccountId == workerId
                        ) {
                            lastWorkerWaitFailureCode =
                                "WEBVIEW_MISSING"
                            lastWorkerWaitFailureMessage =
                                "Halaman ${worker.label} tidak " +
                                    "lagi hangat — cek chat " +
                                    "${worker.label} sebelum " +
                                    "menjalankan lagi."
                            return ""
                        }
                        continue
                    }
                    missingWebViewWatchdogs = 0
                    lastApprovalCheckAtMs =
                        SystemClock.elapsedRealtime()
                    if (!awaitApprovalIfCard()) return ""
                    if (epochChanged()) {
                        lastWorkerWaitFailureCode =
                            "RENDERER_GONE"
                        return ""
                    }
                    if (postSendBaseline == null) {
                        // QC1 M1: seed retry — unknown stays
                        // unknown until a read succeeds.
                        postSendBaseline = readReplyOrNullSuspend(
                            workerId, isBoss = false,
                            timeoutMs = 5_000L
                        )
                        logCourierEvent(
                            "WORKER_SEED_RETRY ${worker.label} " +
                                if (postSendBaseline == null) {
                                    "unknown"
                                } else {
                                    "seeded"
                                }
                        )
                    }
                    val snapshot = doorKnockSnapshotSuspend(
                        workerId, isBoss = false,
                        token = knockToken, probe = knockProbe
                    )
                    if (snapshot != null) {
                        val hash =
                            snapshot.optString("replyHash")
                        val replyChanged =
                            hash.isNotBlank() &&
                                lastKnockReplyHash.isNotBlank() &&
                                hash != lastKnockReplyHash
                        val event = knockEventFromSnapshot(
                            DoorKnockLogic.KnockKind.WATCHDOG,
                            snapshot,
                            replyChanged = replyChanged
                        )
                        val hashUnchangedSinceWatchdog =
                            hash.isNotBlank() &&
                                hash == lastWatchdogReplyHash
                        lastKnockReplyHash = hash
                        lastWatchdogReplyHash = hash
                        knockState = DoorKnockLogic.onEvent(
                            knockState, event,
                            SystemClock.elapsedRealtime()
                        )
                        logDoorKnock(
                            worker.label, event, knockState
                        )
                        // QC1 M1: confirm when the observer
                        // missed the stable knock (reply
                        // changed + hash unchanged), OR when
                        // the reply finished before the
                        // observer existed (replyChangedEver
                        // false) but generating is false, the
                        // hash is stable for the quiet
                        // window and the text provably
                        // differs from a trusted baseline
                        // (empty baseline needs extra
                        // evidence; unknown baseline never).
                        val baseline = postSendBaseline
                        val watchdogEvidence = DoorKnockLogic
                            .watchdogCanConfirm(
                                state = knockState,
                                baselineTrusted =
                                    baseline != null,
                                baselineEmpty =
                                    baseline?.isEmpty() == true,
                                hashDiffersFromBaseline =
                                    baseline != null &&
                                        hash.isNotBlank() &&
                                        hash != DoorKnockLogic
                                            .replyHash(
                                                baseline.trim()
                                            ),
                                extraEvidence =
                                    extraEvidence(),
                                nowMs = SystemClock
                                    .elapsedRealtime()
                            )
                        if (event.generating == false &&
                            hashUnchangedSinceWatchdog &&
                            (knockState.replyChangedEver ||
                                watchdogEvidence)
                        ) {
                            confirmStableReply()?.let {
                                return it
                            }
                            fatalConfirmDecision?.let {
                                return failWait(it)
                            }
                        }
                    }
                    panelKnock()
                    continue
                }
                if (knockEvent.kind ==
                    DoorKnockLogic.KnockKind.RENDERER_GONE
                ) {
                    lastWorkerWaitFailureCode = "RENDERER_GONE"
                    logDoorKnock(
                        worker.label, knockEvent, knockState
                    )
                    return ""
                }
                knockState = DoorKnockLogic.onEvent(
                    knockState, knockEvent,
                    SystemClock.elapsedRealtime()
                )
                if (knockEvent.replyHash.isNotBlank()) {
                    lastKnockReplyHash = knockEvent.replyHash
                }
                logDoorKnock(
                    worker.label, knockEvent, knockState
                )
                panelKnock()
                val approvalCheckDue =
                    knockEvent.kind ==
                        DoorKnockLogic.KnockKind.ACTIVITY ||
                        knockEvent.kind ==
                        DoorKnockLogic.KnockKind
                            .GENERATING_STARTED
                if (approvalCheckDue &&
                    SystemClock.elapsedRealtime() -
                        lastApprovalCheckAtMs >= 5_000L
                ) {
                    lastApprovalCheckAtMs =
                        SystemClock.elapsedRealtime()
                    if (!awaitApprovalIfCard()) return ""
                }
                when (knockEvent.kind) {
                    DoorKnockLogic.KnockKind.REPLY_CHANGED,
                    DoorKnockLogic.KnockKind
                        .GENERATING_STARTED -> {
                        // Reply moved again: any stopped
                        // quiet gate is void (M2).
                        stoppedAtMs = null
                    }
                    DoorKnockLogic.KnockKind
                        .GENERATING_STOPPED -> {
                        // QC1 M2: do not confirm yet — arm
                        // the >=4s total-quiet gate; the
                        // loop wakes when it is due.
                        if (knockState.replyChangedEver) {
                            stoppedAtMs = SystemClock
                                .elapsedRealtime()
                        }
                    }
                    DoorKnockLogic.KnockKind.REPLY_STABLE -> {
                        stoppedAtMs = null
                        confirmStableReply()?.let { return it }
                        fatalConfirmDecision?.let {
                            return failWait(it)
                        }
                        panelKnock()
                    }
                    else -> Unit
                }
            }
        } finally {
            // QC1 M4: identity-checked wake cleanup.
            unregisterDoorKnockWake(workerId, knockToken)
            if (!epochChanged()) {
                webViewManager.removeDoorKnock(
                    workerId, knockToken
                )
            }
            knockChannel.close()
        }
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
        clearApprovalState(account.id)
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
        clearApprovalState(account.id)
        webViewManager.resetOrDeleteProfile(account.id)
        warmAccountIds = webViewManager.warmAccountIds
        val updated = accounts.filterNot { it.id == account.id }
        accounts = updated
        accountRepository.saveAccounts(updated)
        refreshTelemetry(probeNetwork = false, checkCookies = true)
    }

    private fun closeWarmTab(account: MuseAccount) {
        clearApprovalState(account.id)
        webViewManager.destroyWebView(account.id, clearCache = false)
        warmAccountIds = webViewManager.warmAccountIds
        refreshTelemetry(probeNetwork = false, checkCookies = false)
    }

    private fun closeAllWarmTabs() {
        accounts.forEach { clearApprovalState(it.id) }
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
        // Courier-finished taps land on the home panel (result
        // links live there), not inside the Boss profile.
        if (intent?.getBooleanExtra(
                MuseNotificationHelper.EXTRA_OPEN_HOME, false
            ) == true
        ) {
            if (activeAccountId != null) {
                // returnToHome keeps driven profiles awake
                // during a run; panel is the monitor.
                returnToHome()
            }
            return
        }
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
        activityDestroyed = true
        // QC1 M2: never leave the foreground service up
        // with no activity/run behind it.
        courierJob?.cancel()
        bossInstructionJob?.cancel()
        bossReplyWatchJob?.cancel()
        bossObserverJob?.cancel()
        bossBackgroundWatchActive = false
        CourierForegroundService.stop(this)
        foregroundServiceRunning = false
        foregroundServiceText = ""
        flushActiveSessionDuration()
        pendingFileCallback?.onReceiveValue(null)
        pendingFileCallback = null
        webViewManager.destroyAll()
        super.onDestroy()
    }
}
