package com.museai.container

import android.annotation.SuppressLint
import android.app.DownloadManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.RenderProcessGoneDetail
import android.webkit.URLUtil
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebStorage
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.webkit.ProfileStore
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import com.museai.container.ui.MuseAccount
import com.museai.container.ui.MuseUsageQuota
import org.json.JSONObject

class MuseWebViewManager {
    // Set by MainActivity onResume/onPause. JS entry points must
    // never wake global timers while backgrounded (heat fix).
    @Volatile
    var appForeground: Boolean = true

    private val mainHandler = Handler(Looper.getMainLooper())

    /**
     * 1.3.5-bos ROOT-CAUSE FIX. Every courier JS entry point used
     * to run via `webView.post { evaluateJavascript(...) }`.
     * View.post() on a DETACHED view does not run: Android queues
     * the runnable until the view attaches again. From the home
     * panel the driven WebView is detached (workspace onRelease
     * removed it), so isComposerReady callbacks never fired,
     * each poll burned its 5s timeout, and after ~16s the panel
     * reported "Kotak chat Gemini belum siap" with nothing typed
     * (live 2026-12-13) — even though the same send worked while
     * the profile was visible/guided. All WebView work must go
     * through the main looper instead, never View.post.
     */
    private fun runOnMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            block()
        } else {
            mainHandler.post(block)
        }
    }

    /** Evaluate JS on the main thread, attached or not. */
    private fun evalJs(
        webView: WebView,
        js: String,
        onRawResult: (String?) -> Unit
    ) {
        runOnMain {
            ensureWebViewAwake(webView)
            webView.evaluateJavascript(js) { raw -> onRawResult(raw) }
        }
    }

    /**
     * 1.3.4-bos — profiles the courier / Boss-prompt send is
     * actively driving. They must stay awake while Ambri watches
     * from the home panel: pauseOtherWebViews, the detach
     * listener and the workspace onRelease all skip these ids.
     * Backgrounding the app still pauses everything
     * (pauseAllWebViews ignores this set) and MainActivity
     * cancels the run there.
     */
    @Volatile
    var keepAwakeAccountIds: Set<String> = emptySet()

    /**
     * Profiles that must not be evicted from the warm cache
     * during a courier run (Boss + allowed workers). Wider than
     * keepAwake: protected profiles may still be paused when
     * another stage is active, they just stay warm.
     */
    @Volatile
    var evictProtectedAccountIds: Set<String> = emptySet()

    /**
     * 1.4.1-bos always-on Boss observer: while the Boss
     * profile is warm its page stays awake (never paused,
     * never evicted, global timers not paused under it) so
     * a TUGAS reply to a command Ambri typed by hand queues
     * on home without reopening the profile. Boss only —
     * workers still pause/rest exactly as before (heat).
     * Cleared on long background / Boss destroy, after
     * which pauseAllWebViews rests everything again.
     */
    @Volatile
    var bossObserverAccountId: String? = null

    fun isBossObserver(accountId: String): Boolean =
        accountId == bossObserverAccountId

    /** Pause the global JS timers again after a home poll. */
    fun pauseTimersGlobal() {
        if (keepAwakeAccountIds.isNotEmpty()) return
        // 1.4.1: timers are global; pausing them freezes
        // the always-on Boss observer too.
        if (bossObserverAccountId != null) return
        val webView = cachedWebViews.values.firstOrNull() ?: return
        runOnMain { runCatching { webView.pauseTimers() } }
    }

    fun pauseWebView(accountId: String) {
        if (accountId in keepAwakeAccountIds) return
        if (isBossObserver(accountId)) return
        cachedWebViews[accountId]?.let { webView ->
            runOnMain { runCatching { webView.onPause() } }
        }
    }

    fun isKeepAwake(accountId: String): Boolean = accountId in keepAwakeAccountIds

    /** Cookie header for [url] from any warm isolated profile. */
    fun cookieHeaderForUrl(url: String, accountId: String? = null): String? {
        if (!isMultiProfileSupported) {
            return runCatching {
                android.webkit.CookieManager.getInstance().getCookie(url)
            }.getOrNull()?.takeIf { it.isNotBlank() }
        }
        val store = ProfileStore.getInstance()
        val candidates = if (accountId != null) {
            listOf(accountId)
        } else {
            cachedWebViews.keys.toList()
        }
        for (candidateId in candidates) {
            val cookie = runCatching {
                store.getProfile(candidateId)?.cookieManager?.getCookie(url)
            }.getOrNull()
            if (!cookie.isNullOrBlank()) return cookie
        }
        return null
    }

    fun warmUserAgent(): String? =
        cachedWebViews.values.firstOrNull()?.settings?.userAgentString

    fun loadUrlInProfile(accountId: String, url: String) {
        val webView = cachedWebViews[accountId] ?: return
        // Mark loading NOW, not at onPageStarted: the composer
        // wait starts polling immediately and must not judge
        // the old (wrong-host) page while this load is queued.
        pageLoading[accountId] = true
        runOnMain {
            ensureWebViewAwake(webView)
            webView.loadUrl(url)
        }
    }

    /** Resume a warm WebView the courier drives off-screen. */
    fun resumeCourierWebView(accountId: String) {
        val webView = cachedWebViews[accountId] ?: return
        runOnMain { ensureWebViewAwake(webView) }
    }

    private val cachedWebViews = LinkedHashMap<String, WebView>(4, 0.75f, true)

    // QC tahap 3 M3-2: monotonic renderer epoch per profile,
    // bumped the moment its WebView is destroyed for ANY reason
    // (renderer gone, evict, close, reset). Send verification
    // and the worker-reply wait snapshot it and treat any
    // change as "the page that produced this evidence is gone"
    // — a recreated page's empty composer can never prove SENT.
    // Never reset: monotonic for the life of the process.
    private val rendererEpochs = mutableMapOf<String, Int>()

    fun rendererEpoch(profileId: String): Int =
        rendererEpochs[profileId] ?: 0

    // QC tahap 3 minor 2: page-load-in-flight per profile, so
    // the composer wait never early-exits on a wrong host that
    // is still navigating (recovery loadUrl away from a result
    // link, SSO redirect hop back to the chat).
    private val pageLoading = mutableMapOf<String, Boolean>()

    fun isPageLoading(profileId: String): Boolean =
        pageLoading[profileId] == true
    private val progressCallbacks = mutableMapOf<String, (Int) -> Unit>()
    private val usageCallbacks = mutableMapOf<String, (MuseUsageQuota, Boolean) -> Unit>()
    private val syncFailedCallbacks = mutableMapOf<String, () -> Unit>()
    private val rendererGoneCallbacks = mutableMapOf<String, () -> Unit>()
    private val identityCallbacks = mutableMapOf<String, (String) -> Unit>()
    private val sessionStatusCallbacks = mutableMapOf<String, (String?, String?, Boolean) -> Unit>()
    private val incomingMessageCallbacks = mutableMapOf<String, (String) -> Unit>()
    private val approvalsCallbacks = mutableMapOf<String, (Int) -> Unit>()
    private val scheduledTasksCallbacks = mutableMapOf<String, (List<String>) -> Unit>()
    // Tahap 1 — Boss: full Gemini reply text (not the 140-char preview).
    // QC1-1: the 4th argument is the BOUND manual-send
    // evidence (baseline identity/count/text hash +
    // expiry), or null. A bare boolean could be spent on
    // the old reply or stick past its generation.
    private val bossReplyCallbacks = mutableMapOf<
        String,
        (String, Int, String,
            BossObserverLogic.ManualEvidence?) -> Unit
        >()
    // 1.4.0-bos "ketuk pintu": door-knock events from the
    // driven page's MutationObserver (see DoorKnockJs).
    // (token, kind, generating -1|0|1, replyLen, replyHash,
    // taskVisible -1|0|1); signals only, never chat text.
    private val doorKnockCallbacks = mutableMapOf<
        String,
        (String, String, Int, Int, String, Int) -> Unit
        >()

    fun setDoorKnockCallback(
        accountId: String,
        onDoorKnock: (String, String, Int, Int, String, Int) -> Unit
    ) {
        doorKnockCallbacks[accountId] = onDoorKnock
    }

    fun setAccountEventCallbacks(
        accountId: String,
        onIdentityDetected: (String) -> Unit,
        onSessionStatus: (vmState: String?, vmName: String?, expired: Boolean) -> Unit,
        onIncomingMessage: (String) -> Unit,
        onApprovalsUpdated: (Int) -> Unit,
        onScheduledTasksUpdated: (List<String>) -> Unit,
        // Tahap 1 — Boss only; ignored for Muse workers.
        // 1.4.1 QC1-1: + bound manual-send evidence.
        onBossReplyFull: (String, Int, String,
            BossObserverLogic.ManualEvidence?) -> Unit =
            { _, _, _, _ -> }
    ) {
        identityCallbacks[accountId] = onIdentityDetected
        sessionStatusCallbacks[accountId] = onSessionStatus
        incomingMessageCallbacks[accountId] = onIncomingMessage
        approvalsCallbacks[accountId] = onApprovalsUpdated
        scheduledTasksCallbacks[accountId] = onScheduledTasksUpdated
        bossReplyCallbacks[accountId] = onBossReplyFull
    }

    /**
     * Heat fix (1.3.2-bos) QC M1: pauseTimers() is global and is
     * applied at home/background, so every JS entry point the
     * courier/instruction flow uses must wake timers synchronously
     * BEFORE evaluating script — the recomposition/post resume
     * paths alone race with waitForComposerReady/sendPrompt.
     */
    private fun ensureWebViewAwake(webView: WebView) {
        // 1.4.1: during the bounded background Boss watch
        // (and courier runs) the driven/observed page may
        // wake even while the activity is paused; every
        // other page still rests in background (heat).
        val accountId = cachedWebViews.entries
            .firstOrNull { it.value === webView }?.key
        val mayWake = appForeground ||
            (accountId != null &&
                (accountId in keepAwakeAccountIds ||
                    isBossObserver(accountId)))
        if (!mayWake) return
        runCatching {
            webView.resumeTimers()
            webView.onResume()
        }
    }

    fun triggerWebAction(accountId: String, testId: String): Boolean {
        val webView = cachedWebViews[accountId] ?: return false
        ensureWebViewAwake(webView)
        val safeId = JSONObject.quote(testId)
        evalJs(
            webView,
            "(function(){var el=document.querySelector('[data-testid='+$safeId+']');if(el){el.click();return true;}return false;})()"
        ) { }
        return true
    }

    // ------------------------------------------------------------------
    // Tahap 1 — sendPrompt (Boss Gemini + Muse workers)
    //
    // All selectors below are UNVERIFIED-LIVE: they were picked from
    // public web-automation sources (see build note) and have NOT been
    // checked against the live sites on a phone. Google/Meta change
    // their DOM often; if a selector stops matching, the JS returns
    // 'NO_INPUT' and the caller must report it instead of guessing.
    // Enter is the fallback for both sites.
    // ------------------------------------------------------------------

    /**
     * Type [text] into the chat composer of the warm WebView for
     * [profileId] and send it. [isBoss] selects the Gemini selectors,
     * otherwise the Muse selectors. Result is delivered to [onResult]
     * as 'TYPED_CLICK_SCHEDULED', 'TYPED_NO_BUTTON', 'NO_INPUT' or
     * 'NO_WEBVIEW' — typed is NOT sent; the caller must verify the
     * composer emptied before claiming SENT (1.3.3-bos).
     */
    fun sendPrompt(
        profileId: String,
        text: String,
        isBoss: Boolean,
        onResult: (String) -> Unit
    ) {
        val webView = cachedWebViews[profileId]
        if (webView == null) {
            onResult("NO_WEBVIEW")
            return
        }
        val promptJson = JSONObject.quote(text)
        val js = if (isBoss) GeminiComposerJs.sendJs(promptJson)
        else MuseComposerJs.sendJs(promptJson)
        evalJs(webView, js) { raw -> onResult(decodeJsString(raw)) }
    }

    /**
     * Read the latest assistant reply text from the warm WebView.
     * Returns "" when there is no reply yet / no warm WebView.
     */
    fun readLastReplyText(
        profileId: String,
        isBoss: Boolean,
        onResult: (String) -> Unit
    ) {
        val webView = cachedWebViews[profileId]
        if (webView == null) {
            onResult("")
            return
        }
        val js = if (isBoss) GEMINI_LAST_REPLY_JS else MuseComposerJs.replyJs()
        evalJs(webView, js) { raw -> onResult(decodeJsString(raw)) }
    }

    /**
     * True while the site shows a stop/cancel button (i.e. it is still
     * generating). The courier also requires the reply text to be
     * stable across two polls before treating it as finished.
     */
    fun isGenerating(
        profileId: String,
        isBoss: Boolean,
        onResult: (Boolean) -> Unit
    ) {
        val webView = cachedWebViews[profileId]
        if (webView == null) {
            // Unknown, not "finished": the caller must NOT treat a
            // missing/evicted WebView as a settled reply.
            onResult(true)
            return
        }
        val js = if (isBoss) GEMINI_IS_GENERATING_JS else MuseComposerJs.generatingJs()
        evalJs(webView, js) { raw ->
                // QC round 2 item 22: only an explicit "false"
                // means "not generating". A null callback (page
                // not ready, JS error) or any other value is
                // unknown, and unknown must be treated as
                // generating — otherwise the wait loop would take
                // a half-written reply as finished.
                onResult(raw?.trim() != "false")
        }
    }

    /**
     * Generating state with an explicit unknown: true/false only
     * when the page answered, null when there is no warm WebView
     * or the JS callback gave no usable value. Send verification
     * uses this so an unknown/timeout can never count as proof a
     * message was submitted.
     */
    fun isGeneratingState(
        profileId: String,
        isBoss: Boolean,
        onResult: (Boolean?) -> Unit
    ) {
        val webView = cachedWebViews[profileId]
        if (webView == null) {
            onResult(null)
            return
        }
        val js = if (isBoss) GEMINI_IS_GENERATING_JS else MuseComposerJs.generatingJs()
        evalJs(webView, js) { raw ->
            onResult(
                when (raw?.trim()) {
                    "true" -> true
                    "false" -> false
                    else -> null
                }
            )
        }
    }

    /**
     * True when the chat composer exists in the warm WebView, i.e. the
     * page has loaded far enough to accept a prompt. Used by the
     * courier's ready-wait instead of a fixed delay.
     */
    fun isComposerReady(
        profileId: String,
        isBoss: Boolean,
        onResult: (Boolean) -> Unit
    ) {
        val webView = cachedWebViews[profileId]
        if (webView == null) {
            onResult(false)
            return
        }
        val js = if (isBoss) GeminiComposerJs.readyJs()
        else MuseComposerJs.readyJs()
        evalJs(webView, js) { raw -> onResult(raw?.trim() == "true") }
    }

    /**
     * Current composer text, or null when there is no warm WebView /
     * no composer. "" means the composer exists and is empty. Used
     * to (a) refuse to append a Boss prompt onto text Ambri already
     * typed, and (b) verify a send really submitted: a sent message
     * leaves the composer empty, a merely-typed one does not
     * (live bug 2026-12-13: preset text sat unsent in Gemini).
     */
    fun readComposerText(
        profileId: String,
        isBoss: Boolean,
        onResult: (String?) -> Unit
    ) {
        val webView = cachedWebViews[profileId]
        if (webView == null) {
            onResult(null)
            return
        }
        val js = if (isBoss) GeminiComposerJs.textJs()
        else MuseComposerJs.textJs()
        evalJs(webView, js) { raw ->
                // The JS returns null when no composer exists and a
                // string (possibly "") otherwise; evaluateJavascript
                // JSON-encodes strings, so a bare "null" is distinct.
                if (raw.isNullOrBlank() || raw.trim() == "null") {
                    onResult(null)
                } else {
                    onResult(decodeJsString(raw))
                }
        }
    }

    /**
     * Click the chat send button if a visible, enabled one is found
     * near the composer. Result "CLICKED" or "NO_BUTTON". Used by
     * the send verification loop when typed text is still sitting
     * in the composer (the framework may enable the button a beat
     * after insertion, and Gemini's Indonesian UI labels it
     * "Kirim pesan", which the old "Send"-only selector missed).
     */
    fun clickSendButton(
        profileId: String,
        isBoss: Boolean,
        onResult: (String) -> Unit
    ) {
        val webView = cachedWebViews[profileId]
        if (webView == null) {
            onResult("NO_WEBVIEW")
            return
        }
        val js = if (isBoss) GeminiComposerJs.clickSendJs()
        else MuseComposerJs.clickSendJs()
        evalJs(webView, js) { raw -> onResult(decodeJsString(raw)) }
    }

    /**
     * 1.3.6-bos — read a pending approval/permission card from
     * the warm WebView, as a JSON string (see ApprovalJs).
     * NO_WEBVIEW when the profile is not warm; the caller must
     * not treat that as "no card" for a driven profile.
     */
    fun readApprovalCard(
        profileId: String,
        onResult: (String) -> Unit
    ) {
        val webView = cachedWebViews[profileId]
        if (webView == null) {
            onResult("NO_WEBVIEW")
            return
        }
        evalJs(webView, ApprovalJs.detectJs()) { raw ->
            onResult(decodeJsString(raw))
        }
    }

    /**
     * 1.3.6-bos — forward Ambri's home-panel decision to the
     * real approval button. The JS re-detects the card and
     * refuses (CHANGED / NONE) when it is not the exact card
     * Ambri saw; it never clicks on its own initiative.
     */
    fun clickApprovalButton(
        profileId: String,
        action: ApprovalAction,
        expectedFingerprint: String,
        onResult: (String) -> Unit
    ) {
        val webView = cachedWebViews[profileId]
        if (webView == null) {
            onResult("NO_WEBVIEW")
            return
        }
        evalJs(
            webView,
            ApprovalJs.clickJs(action, expectedFingerprint)
        ) { raw -> onResult(decodeJsString(raw)) }
    }

    /**
     * 1.4.0-bos — install the door-knock MutationObserver
     * in the driven page after a verified send. [token]
     * identifies this wait (stale knocks/removes are
     * ignored); [probe] is the head of the already-sent
     * task, used only inside the page for taskVisible
     * watchdog snapshots and never logged. Result code:
     * INSTALLED / ALREADY / WRONG_HOST / NO_WEBVIEW.
     */
    fun installDoorKnock(
        profileId: String,
        isBoss: Boolean,
        token: String,
        probe: String,
        onResult: (String) -> Unit
    ) {
        val webView = cachedWebViews[profileId]
        if (webView == null) {
            onResult("NO_WEBVIEW")
            return
        }
        evalJs(
            webView,
            DoorKnockJs.installJs(
                JSONObject.quote(token),
                isBoss,
                JSONObject.quote(probe)
            )
        ) { raw -> onResult(decodeJsString(raw)) }
    }

    /**
     * 1.4.0-bos — rare watchdog snapshot (45s): reinstalls
     * the observer when the page navigated/reloaded, then
     * returns the snapshot JSON (see DoorKnockJs). Empty
     * string when there is no warm WebView.
     */
    fun doorKnockSnapshot(
        profileId: String,
        isBoss: Boolean,
        token: String,
        probe: String,
        onResult: (String) -> Unit
    ) {
        val webView = cachedWebViews[profileId]
        if (webView == null) {
            onResult("")
            return
        }
        evalJs(
            webView,
            DoorKnockJs.snapshotJs(
                JSONObject.quote(token),
                isBoss,
                JSONObject.quote(probe)
            )
        ) { raw -> onResult(decodeJsString(raw)) }
    }

    /**
     * QC3 Major2 — pre-send reply snapshot (count + hash
     * only, no observer install): captured before a worker
     * task is sent as the evidence comparator for a fast
     * reply / empty baseline. Empty string when there is
     * no warm WebView; hostOk=0 in the JSON means wrong
     * host and must be treated as unknown, not empty chat.
     */
    fun preSendReplySnapshot(
        profileId: String,
        isBoss: Boolean,
        onResult: (String) -> Unit
    ) {
        val webView = cachedWebViews[profileId]
        if (webView == null) {
            onResult("")
            return
        }
        evalJs(
            webView,
            DoorKnockJs.preSendSnapshotJs(isBoss)
        ) { raw -> onResult(decodeJsString(raw)) }
    }

    /**
     * 1.4.0-bos — disconnect the observer, but only when
     * [token] still owns it (JS-side token guard), so a
     * finishing wait can never tear down a newer wait's
     * observer. Fire-and-forget: cleanup must also work
     * from a cancelled coroutine's finally.
     */
    fun removeDoorKnock(profileId: String, token: String) {
        val webView = cachedWebViews[profileId] ?: return
        evalJs(
            webView,
            DoorKnockJs.removeJs(JSONObject.quote(token))
        ) { }
    }

    /**
     * 1.4.1-bos — always-on Boss observer snapshot JSON
     * (text/count/identity/generating/hostOk, see
     * DoorKnockJs.bossReplySnapshotJs). Empty string when
     * the Boss profile is not warm.
     */
    fun bossReplySnapshot(
        profileId: String,
        onResult: (String) -> Unit
    ) {
        val webView = cachedWebViews[profileId]
        if (webView == null) {
            onResult("")
            return
        }
        evalJs(webView, DoorKnockJs.bossReplySnapshotJs()) { raw ->
            onResult(decodeJsString(raw))
        }
    }

    /**
     * 1.4.1-bos — poke the page Boss observer, reinstall
     * only when the light poke says it is gone. QC2 minor
     * (heat): the old poke re-sent the whole ~17k
     * observer script every native tick; now a live
     * observer gets a tiny poke and the full script is
     * sent once per (re)install. Fire-and-forget; the
     * emit stays quiet/busy gated in JS.
     */
    fun pokeBossObserver(profileId: String) {
        val webView = cachedWebViews[profileId] ?: return
        evalJs(webView, DoorKnockJs.bossObserverPokeJs()) { raw ->
            if (decodeJsString(raw) != "POKED") {
                evalJs(
                    webView, DoorKnockJs.geminiObserverJs()
                ) { }
            }
        }
    }

    /**
     * QC2 M1 — clear page-side bound manual evidence so
     * native consumption/clear cannot be undone by the
     * next snapshot re-adopting the page copy.
     * Fire-and-forget; native also remembers the consumed
     * baseline in case this races a page reload.
     */
    fun clearBossEvidence(profileId: String) {
        val webView = cachedWebViews[profileId] ?: return
        evalJs(webView, DoorKnockJs.clearBossEvidenceJs()) { }
    }

    /**
     * 1.4.1-bos — feed a native Boss snapshot into the
     * exact same handler the page observer emit uses, so
     * manual/template/verdict replies share one queue path.
     */
    fun deliverBossReply(
        profileId: String,
        fullText: String,
        replyCount: Int,
        identityHash: String,
        evidence: BossObserverLogic.ManualEvidence?
    ) {
        bossReplyCallbacks[profileId]?.invoke(
            fullText, replyCount, identityHash, evidence
        )
    }

    /** Rest the Boss observer page too (long background). */
    fun restBossObserver() {
        bossObserverAccountId = null
        pauseAllWebViews()
    }

    /**
     * 1.3.5-bos — safe composer diagnostics for the panel error
     * and "Salin Laporan Tes": host+path (no query), readyState,
     * visibility, composer found/tag, viewport, plus native
     * attached/size. Never page text. [onResult] receives a
     * JSON object string; jsAnswered=false when there is no
     * warm WebView (the caller adds its own timeout case).
     */
    fun composerDiagnostics(
        profileId: String,
        isBoss: Boolean,
        onResult: (String) -> Unit
    ) {
        val webView = cachedWebViews[profileId]
        if (webView == null) {
            onResult(nativeDiagnosticJson(profileId, jsAnswered = false))
            return
        }
        val js = if (isBoss) GeminiComposerJs.diagnosticsJs()
        else MuseComposerJs.diagnosticsJs()
        evalJs(webView, js) { raw ->
            val page = runCatching {
                JSONObject(decodeJsString(raw))
            }.getOrNull()
            if (page == null) {
                onResult(nativeDiagnosticJson(profileId, jsAnswered = false))
            } else {
                page.put("jsAnswered", true)
                page.put("attached", webView.isAttachedToWindow)
                page.put("webViewWidth", webView.width)
                page.put("webViewHeight", webView.height)
                // Belt and braces: host+path only, even if the
                // page JS ever returned more.
                val hostPath = TestReport.sanitizeUrl(
                    "https://" + page.optString("host") +
                        page.optString("path")
                )
                page.put("hostPath", hostPath)
                page.remove("host")
                page.remove("path")
                onResult(page.toString())
            }
        }
    }

    /**
     * Native-only diagnostic JSON (no JS): used when the page
     * never answered, so the report can still say whether the
     * WebView was attached/sized and which host+path it was on.
     * Must be called on the main thread (WebView getters).
     */
    fun nativeDiagnosticJson(profileId: String, jsAnswered: Boolean): String {
        val webView = cachedWebViews[profileId]
        return JSONObject().apply {
            put("hostPath", TestReport.sanitizeUrl(webView?.url))
            put("readyState", "")
            put("visibility", "")
            put("composerFound", JSONObject.NULL)
            put("composerTag", "")
            put("innerWidth", 0)
            put("innerHeight", 0)
            put("jsAnswered", jsAnswered)
            put("attached", webView?.isAttachedToWindow ?: false)
            put("webViewWidth", webView?.width ?: 0)
            put("webViewHeight", webView?.height ?: 0)
        }.toString()
    }

    /**
     * Sanitised host+path of the warm WebView's current URL, or
     * "" when there is none. Native-only (no JS), so the
     * composer wait can spot a login/wrong-host page cheaply on
     * every poll. Main thread only (WebView getter).
     */
    fun nativeHostPath(profileId: String): String {
        val url = cachedWebViews[profileId]?.url ?: return ""
        return TestReport.sanitizeUrl(url).takeIf { it != "-" } ?: ""
    }

    /** evaluateJavascript returns a JSON-encoded string; unwrap it. */
    private fun decodeJsString(raw: String?): String {
        if (raw.isNullOrBlank() || raw == "null") return ""
        return runCatching {
            org.json.JSONTokener(raw).nextValue().toString()
        }.getOrDefault(raw.trim().trim('"'))
    }

    val isMultiProfileSupported: Boolean
        get() = WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)

    val warmAccountIds: Set<String>
        get() = cachedWebViews.keys.toSet()

    val warmCount: Int
        get() = cachedWebViews.size

    fun accountsWithCookies(accountIds: List<String>): Set<String> {
        if (!isMultiProfileSupported) return emptySet()
        val store = ProfileStore.getInstance()
        return buildSet {
            accountIds.forEach { id ->
                val hasCookie = runCatching {
                    store.getProfile(id)?.cookieManager?.hasCookies() == true
                }.getOrDefault(false)
                if (hasCookie) add(id)
            }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    fun getOrCreateWebView(
        context: Context,
        account: MuseAccount,
        onProgressChanged: (Int) -> Unit,
        onUsageCaptured: (MuseUsageQuota, isManual: Boolean) -> Unit,
        onUsageSyncFailed: () -> Unit,
        onRendererGone: () -> Unit,
        onShowFileChooser: (
            filePathCallback: ValueCallback<Array<Uri>>,
            fileChooserParams: WebChromeClient.FileChooserParams
        ) -> Boolean
    ): WebView {
        progressCallbacks[account.id] = onProgressChanged
        usageCallbacks[account.id] = onUsageCaptured
        syncFailedCallbacks[account.id] = onUsageSyncFailed
        rendererGoneCallbacks[account.id] = onRendererGone
        pauseOtherWebViews(exceptId = account.id)

        cachedWebViews[account.id]?.let { existing ->
            (existing.parent as? ViewGroup)?.removeView(existing)
            // Undo driven-host styling (1.3.5-bos): a WebView
            // handed to the workspace must be visible/touchable;
            // the driven host re-applies its styling in update.
            existing.alpha = 1f
            existing.isClickable = true
            existing.isFocusable = true
            existing.isFocusableInTouchMode = true
            // M2: drop the driven-host touch blocker so the
            // workspace WebView receives taps again.
            existing.setOnTouchListener(null)
            existing.importantForAccessibility =
                View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
            runOnMain {
                if (!appForeground) return@runOnMain
                existing.resumeTimers()
                existing.onResume()
                existing.requestLayout()
                existing.invalidate()
                if (existing.url.isNullOrBlank() || existing.url == "about:blank") {
                    existing.loadUrl(account.targetUrl)
                } else if (account.isBoss) {
                    // 1.4.1: SPA navigation never refires
                    // onPageFinished; poke the always-on
                    // observer on every reuse (QC2: light
                    // poke, full reinstall only if gone).
                    pokeBossObserver(account.id)
                } else {
                    if (account.id !in keepAwakeAccountIds) {
                        existing.evaluateJavascript("window.__museSyncUsageNow && window.__museSyncUsageNow(false)", null)
                    }
                }
            }
            return existing
        }

        evictOldestWarmIfNeeded(exceptId = account.id)

        if (isMultiProfileSupported) {
            ProfileStore.getInstance().getOrCreateProfile(account.id)
        }

        val webView = WebView(context).apply {
            // Assign isolated profile immediately before touching WebSettings or navigation
            configureIsolatedProfile(this, account.id)

            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            setBackgroundColor(0xFF060A07.toInt())
            isVerticalScrollBarEnabled = true
            isHorizontalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS

            addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
                override fun onViewAttachedToWindow(v: View) {
                    val wv = v as? WebView ?: return
                    nudgeWebViewPaint(wv)
                }

                override fun onViewDetachedFromWindow(v: View) {
                    // Courier-driven profile stays awake off-screen
                    // so Ambri can monitor from the home panel.
                    // 1.4.1: the observed Boss page too.
                    if (account.id !in keepAwakeAccountIds &&
                        !isBossObserver(account.id)
                    ) {
                        (v as? WebView)?.onPause()
                    }
                }
            })

            settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                databaseEnabled = true
                cacheMode = WebSettings.LOAD_DEFAULT
                allowFileAccess = true
                allowContentAccess = true
                mediaPlaybackRequiresUserGesture = false
                mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                useWideViewPort = true
                loadWithOverviewMode = true
                setSupportZoom(true)
                builtInZoomControls = true
                displayZoomControls = false
            }

            addJavascriptInterface(MuseUsageBridge(account.id), "MuseContainerBridge")

            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(
                    view: WebView?,
                    request: WebResourceRequest?
                ): Boolean {
                    val uri = request?.url ?: return false
                    val scheme = uri.scheme?.lowercase() ?: return false
                    if (scheme == "https" || scheme == "http") {
                        return false
                    }
                    runCatching {
                        context.startActivity(Intent(Intent.ACTION_VIEW, uri))
                    }
                    return true
                }

                override fun onPageStarted(
                    view: WebView?,
                    url: String?,
                    favicon: android.graphics.Bitmap?
                ) {
                    super.onPageStarted(view, url, favicon)
                    pageLoading[account.id] = true
                }

                override fun onPageFinished(view: WebView?, url: String?) {
                    super.onPageFinished(view, url)
                    pageLoading[account.id] = false
                    if (view == null || url.isNullOrBlank()) return
                    // Tahap 1 — Boss: Gemini observer only on the
                    // real Gemini host (exact or subdomain), never
                    // on a look-alike URL containing the string.
                    val host = runCatching { Uri.parse(url).host }
                        .getOrNull()?.lowercase() ?: ""
                    if (account.isBoss && (host == "gemini.google.com" ||
                            host.endsWith(".gemini.google.com"))
                    ) {
                        view.evaluateJavascript(GEMINI_OBSERVER_JS, null)
                    } else if (!account.isBoss &&
                        (host == "muse.ai" || host.endsWith(".muse.ai"))
                    ) {
                        view.evaluateJavascript(USAGE_OBSERVER_JS, null)
                    }
                }

                override fun onRenderProcessGone(
                    view: WebView?,
                    detail: RenderProcessGoneDetail?
                ): Boolean {
                    // M3: capture the callback first —
                    // destroyWebView removes it from the map, so
                    // looking it up afterwards always found null
                    // and no host ever recreated the WebView.
                    val callback = rendererGoneCallbacks[account.id]
                    // M3-3: dedicated renderer-gone teardown —
                    // detach from parent and destroy directly.
                    // The normal destroyWebView path calls
                    // stopLoading/loadUrl("about:blank")/
                    // clearHistory/removeAllViews on a WebView
                    // whose renderer is already dead, which is
                    // exactly what must not be touched.
                    destroyRendererGoneWebView(account.id)
                    callback?.invoke()
                    return true
                }
            }

            webChromeClient = object : WebChromeClient() {
                override fun onProgressChanged(view: WebView?, newProgress: Int) {
                    progressCallbacks[account.id]?.invoke(newProgress)
                }

                override fun onShowFileChooser(
                    webView: WebView?,
                    filePathCallback: ValueCallback<Array<Uri>>?,
                    fileChooserParams: FileChooserParams?
                ): Boolean {
                    if (filePathCallback == null || fileChooserParams == null) {
                        return false
                    }
                    return onShowFileChooser(filePathCallback, fileChooserParams)
                }
            }

            setDownloadListener { url, userAgent, contentDisposition, mimetype, _ ->
                enqueueDownload(
                    context = context,
                    profileId = account.id,
                    url = url,
                    userAgent = userAgent,
                    contentDisposition = contentDisposition,
                    mimeType = mimetype
                )
            }
        }

        cachedWebViews[account.id] = webView
        return webView
    }

    private fun configureIsolatedProfile(webView: WebView, profileId: String) {
        if (isMultiProfileSupported) {
            val profile = ProfileStore.getInstance().getOrCreateProfile(profileId)
            WebViewCompat.setProfile(webView, profileId)
            profile.cookieManager.setAcceptCookie(true)
            profile.cookieManager.setAcceptThirdPartyCookies(webView, true)
        } else {
            val cookieManager = CookieManager.getInstance()
            cookieManager.setAcceptCookie(true)
            cookieManager.setAcceptThirdPartyCookies(webView, true)
        }
    }

    private fun enqueueDownload(
        context: Context,
        profileId: String,
        url: String,
        userAgent: String,
        contentDisposition: String,
        mimeType: String
    ) {
        val uri = Uri.parse(url)
        val scheme = uri.scheme?.lowercase()
        if (scheme != "https" && scheme != "http") {
            Toast.makeText(
                context,
                "Unduhan skema $scheme belum didukung langsung.",
                Toast.LENGTH_SHORT
            ).show()
            return
        }

        runCatching {
            val fileName = URLUtil.guessFileName(url, contentDisposition, mimeType)
            val cookie = if (isMultiProfileSupported) {
                runCatching { ProfileStore.getInstance().getProfile(profileId) }
                    .getOrNull()
                    ?.cookieManager
                    ?.getCookie(url)
            } else {
                CookieManager.getInstance().getCookie(url)
            }

            val request = DownloadManager.Request(uri).apply {
                setMimeType(mimeType)
                if (!cookie.isNullOrBlank()) {
                    addRequestHeader("Cookie", cookie)
                }
                if (userAgent.isNotBlank()) {
                    addRequestHeader("User-Agent", userAgent)
                }
                setTitle(fileName)
                setDescription("Mengunduh dari Muse AI")
                setNotificationVisibility(
                    DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED
                )
                setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, fileName)
            }

            val manager = context.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
            manager.enqueue(request)
            Toast.makeText(context, "Mengunduh $fileName", Toast.LENGTH_SHORT).show()
        }.onFailure {
            Toast.makeText(context, "Gagal memulai unduhan", Toast.LENGTH_SHORT).show()
        }
    }

    fun pauseOtherWebViews(exceptId: String? = null) {
        cachedWebViews.forEach { (id, webView) ->
            // Never pause a profile the courier is driving, even
            // when Ambri opens the monitored profile manually.
            if (id != exceptId && id !in keepAwakeAccountIds &&
                !isBossObserver(id)
            ) {
                runCatching { webView.onPause() }
            }
        }
    }

    fun pauseAllWebViews() {
        // 1.3.8-bos: never pause courier keep-awake profiles or
        // global JS timers while a run drives them, even if a
        // stray home/background path calls this mid-run.
        // 1.4.1: same for the always-on observed Boss page;
        // restBossObserver() clears it first when resting
        // for real (long background / destroy).
        cachedWebViews.forEach { (id, webView) ->
            if (id !in keepAwakeAccountIds &&
                !isBossObserver(id)
            ) {
                runCatching { webView.onPause() }
            }
        }
        if (keepAwakeAccountIds.isNotEmpty()) return
        if (bossObserverAccountId != null) return
        // Heat fix (1.3.2-bos): also pause JS timers so the three
        // warm pages (Gemini + 2 Muse) truly rest at home / in the
        // background instead of running their observers and page
        // timers. pauseTimers() is GLOBAL for all WebViews, so it
        // is only safe here where nothing is active; every resume
        // path calls resumeTimers() again (openAccount and the
        // attach listener synchronously, plus ensureWebViewAwake
        // at the top of sendPrompt / readLastReplyText /
        // isGenerating / isComposerReady), so opening an account
        // or running the courier wakes timers before any JS the
        // courier depends on.
        cachedWebViews.values.firstOrNull()?.let { webView ->
            runCatching { webView.pauseTimers() }
        }
    }

    fun resumeActiveWebView(accountId: String) {
        val webView = cachedWebViews[accountId] ?: return
        runCatching {
            nudgeWebViewPaint(webView)
        }
    }

    private fun nudgeWebViewPaint(webView: WebView) {
        if (!appForeground) return
        runOnMain {
            if (!appForeground) return@runOnMain
            webView.resumeTimers()
            webView.onResume()
            webView.requestLayout()
            webView.invalidate()
            webView.evaluateJavascript(
                "(function(){try{requestAnimationFrame(function(){if(document.documentElement){document.documentElement.style.opacity='0.999';requestAnimationFrame(function(){document.documentElement.style.opacity='';});}});}catch(e){}})()",
                null
            )
        }
    }

    private fun evictOldestWarmIfNeeded(exceptId: String) {
        while (cachedWebViews.size >= MAX_WARM_WEBVIEWS) {
            val victim = cachedWebViews.keys.firstOrNull {
                it != exceptId && it !in keepAwakeAccountIds &&
                    it !in evictProtectedAccountIds &&
                    !isBossObserver(it)
            } ?: break
            destroyWebView(victim, clearCache = false)
        }
    }

    fun flushAllCookies() {
        if (isMultiProfileSupported) {
            val store = ProfileStore.getInstance()
            cachedWebViews.keys.forEach { id ->
                runCatching { store.getProfile(id)?.cookieManager?.flush() }
            }
        } else {
            runCatching { CookieManager.getInstance().flush() }
        }
    }

    /** Drop every per-profile callback (shared by both destroys). */
    private fun removeProfileCallbacks(profileId: String) {
        progressCallbacks.remove(profileId)
        usageCallbacks.remove(profileId)
        syncFailedCallbacks.remove(profileId)
        rendererGoneCallbacks.remove(profileId)
        identityCallbacks.remove(profileId)
        sessionStatusCallbacks.remove(profileId)
        incomingMessageCallbacks.remove(profileId)
        approvalsCallbacks.remove(profileId)
        scheduledTasksCallbacks.remove(profileId)
        bossReplyCallbacks.remove(profileId)
        doorKnockCallbacks.remove(profileId)
        pageLoading.remove(profileId)
        if (bossObserverAccountId == profileId) {
            bossObserverAccountId = null
        }
    }

    fun destroyWebView(profileId: String, clearCache: Boolean = true) {
        removeProfileCallbacks(profileId)
        val webView = cachedWebViews.remove(profileId) ?: return
        // M3-2: any destruction invalidates evidence gathered
        // from this page (send verification / reply wait).
        rendererEpochs[profileId] = rendererEpoch(profileId) + 1
        (webView.parent as? ViewGroup)?.removeView(webView)
        webView.stopLoading()
        webView.loadUrl("about:blank")
        webView.clearHistory()
        if (clearCache) {
            webView.clearCache(true)
        }
        webView.removeAllViews()
        webView.destroy()
    }

    /**
     * QC tahap 3 M3-3 — renderer-gone teardown ONLY. The
     * renderer process is already dead, so the normal cleanup
     * (stopLoading / loadUrl("about:blank") / clearHistory /
     * removeAllViews) must NOT run on this WebView. Detach it
     * from its parent and destroy it directly; the epoch bump
     * invalidates any in-flight send/reply evidence, and the
     * host recreates a fresh WebView for the profile.
     */
    fun destroyRendererGoneWebView(profileId: String) {
        removeProfileCallbacks(profileId)
        val webView = cachedWebViews.remove(profileId) ?: return
        rendererEpochs[profileId] = rendererEpoch(profileId) + 1
        (webView.parent as? ViewGroup)?.removeView(webView)
        webView.destroy()
    }

    fun resetOrDeleteProfile(profileId: String) {
        destroyWebView(profileId, clearCache = true)

        if (isMultiProfileSupported) {
            val profileStore = ProfileStore.getInstance()
            val profile = runCatching { profileStore.getProfile(profileId) }.getOrNull()
            if (profile != null) {
                profile.cookieManager.removeAllCookies(null)
                profile.cookieManager.flush()
                profile.webStorage.deleteAllData()
                runCatching { profileStore.deleteProfile(profileId) }
            }
        } else {
            val cookieManager = CookieManager.getInstance()
            cookieManager.removeAllCookies(null)
            cookieManager.flush()
            WebStorage.getInstance().deleteAllData()
        }
    }

    fun destroyAll() {
        val keys = cachedWebViews.keys.toList()
        keys.forEach { destroyWebView(it, clearCache = false) }
    }

    fun scanUsageNow(webView: WebView) {
        evalJs(webView, USAGE_OBSERVER_JS) {
            evalJs(
                webView,
                "window.__museSyncUsageNow && window.__museSyncUsageNow(true)"
            ) { }
        }
    }

    private inner class MuseUsageBridge(
        private val accountId: String
    ) {
        @JavascriptInterface
        fun onUsageParsed(jsonPayload: String, isManual: Boolean) {
            val parsed = runCatching {
                val obj = JSONObject(jsonPayload)
                MuseUsageQuota(
                    planName = obj.optString("planName", "").trim(),
                    weeklyUsedPercent = if (obj.has("weeklyUsedPercent") && !obj.isNull("weeklyUsedPercent")) {
                        obj.optInt("weeklyUsedPercent").coerceIn(0, 100)
                    } else {
                        null
                    },
                    weeklyResetText = obj.optString("weeklyResetText", "").trim(),
                    additionalUsedPercent = if (obj.has("additionalUsedPercent") && !obj.isNull("additionalUsedPercent")) {
                        obj.optInt("additionalUsedPercent").coerceIn(0, 100)
                    } else {
                        null
                    },
                    additionalLeftText = obj.optString("additionalLeftText", "").trim(),
                    additionalPermanent = obj.optBoolean("additionalPermanent", false),
                    syncedAtEpochMs = System.currentTimeMillis()
                )
            }.getOrNull() ?: return

            if (parsed.weeklyUsedPercent == null && parsed.additionalUsedPercent == null) return

            postToWebView { usageCallbacks[accountId]?.invoke(parsed, isManual) }
        }

        @JavascriptInterface
        fun onSyncFailed() {
            postToWebView { syncFailedCallbacks[accountId]?.invoke() }
        }

        @JavascriptInterface
        fun onIdentityDetected(name: String) {
            val clean = name.trim()
            if (clean.isEmpty()) return
            postToWebView { identityCallbacks[accountId]?.invoke(clean) }
        }

        @JavascriptInterface
        fun onSessionStatus(vmState: String?, vmName: String?, expired: Boolean) {
            val cleanState = vmState?.trim()?.takeIf { it.isNotEmpty() }
            val cleanName = vmName?.trim()?.takeIf { it.isNotEmpty() }
            postToWebView { sessionStatusCallbacks[accountId]?.invoke(cleanState, cleanName, expired) }
        }

        @JavascriptInterface
        fun onIncomingMessage(preview: String) {
            val clean = preview.trim()
            postToWebView { incomingMessageCallbacks[accountId]?.invoke(clean) }
        }

        /**
         * Tahap 1 — Boss: full Gemini reply text, called
         * by GEMINI_OBSERVER_JS. QC1-1: sendEvidence=1
         * only with the bound baseline (identity/count/
         * text hash captured when generating started);
         * native re-checks that this reply is after that
         * baseline before classify may use it.
         */
        @JavascriptInterface
        fun onBossReplyFull(
            fullText: String,
            replyCount: Int,
            identityHash: String,
            sendEvidence: Int,
            evidenceIdentity: String,
            evidenceCount: Int,
            evidenceHash: String
        ) {
            val clean = BossCourier.canonicalReplyText(
                fullText
            )
            if (clean.isEmpty()) return
            val identity = identityHash.trim().take(64)
            val nowMs = android.os.SystemClock
                .elapsedRealtime()
            val evidence = if (sendEvidence != 0) {
                BossObserverLogic.ManualEvidence(
                    baselineIdentity =
                        evidenceIdentity.trim().take(64),
                    baselineCount = evidenceCount,
                    baselineTextHash =
                        evidenceHash.trim().take(128),
                    armedAtMs = nowMs,
                    lastGeneratingAtMs = nowMs
                )
            } else {
                null
            }
            postToWebView {
                bossReplyCallbacks[accountId]
                    ?.invoke(
                        clean, replyCount, identity, evidence
                    )
            }
        }

        /** Legacy 4-arg emit (unbound evidence: ignored). */
        @JavascriptInterface
        fun onBossReplyFull(
            fullText: String,
            replyCount: Int,
            identityHash: String,
            sendEvidence: Int
        ) {
            onBossReplyFull(
                fullText, replyCount, identityHash,
                0, "", -1, ""
            )
        }

        /** Legacy 3-arg emit (page JS from before 1.4.1). */
        @JavascriptInterface
        fun onBossReplyFull(
            fullText: String,
            replyCount: Int,
            identityHash: String
        ) {
            onBossReplyFull(
                fullText, replyCount, identityHash,
                0, "", -1, ""
            )
        }

        /**
         * 1.4.0-bos — door knock from DoorKnockJs observer.
         * QC1 minor: an empty token from the page is
         * rejected here — renderer-gone wakes waits via a
         * separate internal path, never an empty-token
         * knock a page script could forge.
         */
        @JavascriptInterface
        fun onDoorKnock(
            token: String,
            kind: String,
            generating: Int,
            replyLen: Int,
            replyHash: String,
            taskVisible: Int
        ) {
            if (token.isBlank() || kind.isBlank()) return
            postToWebView {
                doorKnockCallbacks[accountId]?.invoke(
                    token, kind,
                    generating.coerceIn(-1, 1),
                    replyLen.coerceAtLeast(0),
                    replyHash.take(64),
                    taskVisible.coerceIn(-1, 1)
                )
            }
        }

        @JavascriptInterface
        fun onApprovalsUpdated(count: Int) {
            postToWebView { approvalsCallbacks[accountId]?.invoke(count.coerceAtLeast(0)) }
        }

        @JavascriptInterface
        fun onScheduledTasksUpdated(tasksJson: String) {
            val list = runCatching {
                val arr = org.json.JSONArray(tasksJson)
                buildList(arr.length()) {
                    for (i in 0 until arr.length()) {
                        val item = arr.optString(i, "").trim()
                        if (item.isNotEmpty()) add(item)
                    }
                }
            }.getOrDefault(emptyList())
            postToWebView { scheduledTasksCallbacks[accountId]?.invoke(list) }
        }

        private fun postToWebView(block: () -> Unit) {
            // 1.3.5-bos: always the main looper. webView.post on
            // a detached driven WebView would queue the Boss
            // reply until re-attach, so TUGAS from a template
            // sent at home might never queue. Never deliver on
            // the JS bridge thread (queue state is Compose state).
            mainHandler.post(block)
        }
    }

    companion object {
        private const val MAX_WARM_WEBVIEWS = 3

        // --------------------------------------------------------------
        // Tahap 1 — sendPrompt / read-reply selectors.
        // UNVERIFIED-LIVE (see build note): picked from public
        // web-automation sources, NOT checked on a live phone.
        //
        // Muse (muse.ai) — sources: AgentStudio connectors doc
        // (textarea[aria-label="Message"], button[aria-label="Send"]),
        // Muse-Chat-MCP + hackmit (composer [data-hatch-composer-root]
        // textarea, fallback [data-lexical-editor="true"], send = Enter).
        // Muse observer already in this app reads assistant messages via
        // [aria-label*="Assistant message"] / [data-testid*="assistant-message"].
        //
        // Gemini (gemini.google.com) composer selectors live in
        // GeminiComposerJs (1.3.5-bos: rich-textarea / ql-editor /
        // contenteditable / textarea, ID + EN labels, hidden and
        // search elements rejected, one finder shared by ready /
        // read / send / click / diagnostics). Replies below:
        // model-response / .model-response-text / message-content.
        // --------------------------------------------------------------

        // Composer/send finders live in GeminiComposerJs and
        // MuseComposerJs (QC tahap 2: one shared finder per site
        // for ready/read/send/click/diagnostics, exact ID+EN
        // labels first, button must sit beside the composer).

        // QC1-3: canonical extraction, same as observer
        // emit / snapshot / door-knock paths.
        private val GEMINI_LAST_REPLY_JS =
            "(function(){\n" +
                DoorKnockJs.canonicalTextJs() + "\n" +
                """if(!(location.hostname==='gemini.google.com'||location.hostname.slice(-18)==='.gemini.google.com')) return '';
              var nodes=document.querySelectorAll('model-response');
              if(!nodes.length) nodes=document.querySelectorAll('message-content');
              if(!nodes.length) nodes=document.querySelectorAll('.model-response-text');
              if(!nodes.length) return '';
              return dkCanonicalText(nodes[nodes.length-1]);
            })()""".trimIndent()




        // 1.4.0-bos: multi-signal generating probe (Stop/
        // Berhenti/Hentikan ID+EN, aria-busy, progressbar,
        // generating/streaming/typing indicators, activity
        // status text), shared with the door-knock observer
        // in DoorKnockJs. UNVERIFIED-LIVE selectors; reply
        // stability is still required before settling, so a
        // missed signal alone cannot finish a half reply,
        // and a false signal is capped by the hard limit.
        private val GEMINI_IS_GENERATING_JS =
            DoorKnockJs.generatingJs(isBoss = true)

        /**
         * Tahap 1 — Gemini reply observer: full latest
         * model response to onBossReplyFull after 4s quiet
         * + not-generating, pre-existing reply emitted once
         * on open, identity = preceding user message
         * (QC3 Major1). The JS lives in DoorKnockJs
         * (geminiObserverJs) so its contract is unit-
         * testable; see there for the full rationale.
         */
        private val GEMINI_OBSERVER_JS =
            DoorKnockJs.geminiObserverJs()

        private val USAGE_OBSERVER_JS = """
            (function() {
              if (!location.hostname || location.hostname.indexOf('muse.ai') === -1) return;

              var FALLBACK_SUB_ACTION_ID = '406cd44441421b58cea8309747129141947de9f499';

              function parseSubscriptionObject(sub) {
                if (!sub || typeof sub !== 'object') return null;
                var usage = sub.usage || {};
                var weeklyPct = typeof usage.percentUsed === 'number' ? Math.round(usage.percentUsed) : null;
                if (weeklyPct === null && typeof sub.usageRowValueLabel === 'string') {
                  var wm = sub.usageRowValueLabel.match(/(\d{1,3})\s*%/);
                  if (wm) weeklyPct = parseInt(wm[1], 10);
                }

                var resetText = '';
                if (typeof sub.statusSubtitle === 'string' && sub.statusSubtitle.trim()) {
                  resetText = sub.statusSubtitle
                    .replace(/^weekly\s+limit\s+resets?(?:\s+on)?\s+/i, '')
                    .replace(/^resets?(?:\s+on)?\s+/i, '')
                    .trim();
                } else if (typeof usage.resetsAt === 'number' && usage.resetsAt > 0) {
                  try {
                    var d = new Date(usage.resetsAt * 1000);
                    resetText = d.toLocaleDateString('en-US', { month: 'short', day: 'numeric' });
                  } catch (e) {}
                }

                var planName = '';
                if (typeof sub.usageRowLabel === 'string' && sub.usageRowLabel.trim()) {
                  planName = sub.usageRowLabel.trim();
                } else if (sub.tier && typeof sub.tier.name === 'string') {
                  planName = sub.tier.name.trim();
                }

                var addPct = null;
                var addLeft = '';
                if (typeof sub.topupRowValueLabel === 'string' && sub.topupRowValueLabel.trim()) {
                  var am = sub.topupRowValueLabel.match(/(\d{1,3})\s*%\s*used(?:\s*\(([^)]+)\))?/i);
                  if (am) {
                    addPct = parseInt(am[1], 10);
                    if (am[2]) addLeft = am[2].trim();
                  } else {
                    addLeft = sub.topupRowValueLabel.trim();
                  }
                }
                if (addPct === null && typeof sub.topupTotal === 'number' && sub.topupTotal > 0 && typeof sub.topupBalance === 'number') {
                  addPct = Math.max(0, Math.min(100, Math.round((1 - (sub.topupBalance / sub.topupTotal)) * 100)));
                }
                var addPermanent = !!(
                  (typeof sub.topupTotal === 'number' && sub.topupTotal > 0) ||
                  (typeof sub.topupBalance === 'number' && sub.topupBalance > 0) ||
                  (typeof sub.topupRowLabel === 'string' && sub.topupRowLabel.trim())
                );

                if (weeklyPct === null && addPct === null) return null;
                return {
                  planName: planName,
                  weeklyUsedPercent: weeklyPct,
                  weeklyResetText: resetText,
                  additionalUsedPercent: addPct,
                  additionalLeftText: addLeft,
                  additionalPermanent: addPermanent
                };
              }

              function parseRscText(text) {
                if (!text || text.indexOf('"subscription"') === -1) return null;
                var lines = text.split(/\r?\n/);
                for (var i = 0; i < lines.length; i++) {
                  var line = lines[i].trim();
                  var colonIdx = line.indexOf(':');
                  var jsonPart = colonIdx > 0 && colonIdx <= 4 ? line.slice(colonIdx + 1) : line;
                  if (jsonPart.charAt(0) !== '{') continue;
                  try {
                    var parsed = JSON.parse(jsonPart);
                    if (parsed && parsed.subscription) {
                      return parseSubscriptionObject(parsed.subscription);
                    }
                  } catch (e) {}
                }
                return null;
              }

              function extractDomUsage() {
                var body = document.body;
                if (!body) return null;
                var rawText = body.innerText || '';
                if (!rawText || (rawText.indexOf('% used') === -1 && rawText.indexOf('Weekly limit') === -1)) {
                  return null;
                }

                var lines = rawText.split(/\r?\n/).map(function(s) { return s.trim(); }).filter(Boolean);
                var usageIdx = -1;
                for (var i = 0; i < lines.length; i++) {
                  if (/^usage$/i.test(lines[i])) {
                    usageIdx = i;
                    break;
                  }
                }

                var slice = usageIdx >= 0 ? lines.slice(usageIdx + 1, usageIdx + 24) : lines;
                var endIdx = slice.length;
                for (var j = 0; j < slice.length; j++) {
                  if (/^(language|appearance|meta account|redeem invite code)$/i.test(slice[j])) {
                    endIdx = j;
                    break;
                  }
                }
                var block = slice.slice(0, endIdx);
                var addIdx = -1;
                for (var k = 0; k < block.length; k++) {
                  if (/additional\s+tokens/i.test(block[k])) {
                    addIdx = k;
                    break;
                  }
                }

                var weeklyLines = addIdx >= 0 ? block.slice(0, addIdx) : block;
                var addLines = addIdx >= 0 ? block.slice(addIdx) : [];

                var weeklyText = weeklyLines.join('\n');
                var addText = addLines.join('\n');

                var weeklyPctMatch = weeklyText.match(/(\d{1,3})\s*%\s*used/i);
                var weeklyResetMatch = weeklyText.match(/weekly\s+limit\s+resets?(?:\s+on)?\s+([^\n]+)/i);
                var planName = '';
                for (var p = 0; p < weeklyLines.length; p++) {
                  var line = weeklyLines[p];
                  if (/%|\bweekly\b|\bupgrade\b|\bnever expires\b/i.test(line)) continue;
                  if (line.length >= 2 && line.length <= 36) {
                    planName = line;
                    break;
                  }
                }

                var addPctMatch = addText.match(/(\d{1,3})\s*%\s*used(?:\s*\(([^)]+)\))?/i);
                var addLeftMatch = addText.match(/\(([^)]*(?:left|tokens)[^)]*)\)/i);
                var addPermanent = /never\s+expires/i.test(addText);

                var weeklyPct = weeklyPctMatch ? parseInt(weeklyPctMatch[1], 10) : null;
                var addPct = addPctMatch ? parseInt(addPctMatch[1], 10) : null;
                if (weeklyPct === null && addPct === null) return null;

                return {
                  planName: planName,
                  weeklyUsedPercent: weeklyPct,
                  weeklyResetText: weeklyResetMatch ? weeklyResetMatch[1].trim() : '',
                  additionalUsedPercent: addPct,
                  additionalLeftText: addPctMatch && addPctMatch[2]
                    ? addPctMatch[2].trim()
                    : (addLeftMatch ? addLeftMatch[1].trim() : ''),
                  additionalPermanent: addPermanent
                };
              }

              function emitQuota(parsed, isManual) {
                if (!parsed) return false;
                var key = JSON.stringify(parsed);
                if (isManual || window.__museLastUsagePayload !== key) {
                  window.__museLastUsagePayload = key;
                  if (window.MuseContainerBridge && window.MuseContainerBridge.onUsageParsed) {
                    window.MuseContainerBridge.onUsageParsed(key, !!isManual);
                  }
                }
                return true;
              }

              async function resolveSubscriptionActionId() {
                if (window.__museSubActionId) return window.__museSubActionId;
                try {
                  var scripts = document.querySelectorAll('script[src*="/_next/static/"]');
                  for (var i = 0; i < scripts.length; i++) {
                    var src = scripts[i].src;
                    if (!src) continue;
                    try {
                      var res = await window.__museRawFetch(src, { cache: 'force-cache' });
                      var txt = await res.text();
                      var m = txt.match(/["']([0-9a-f]{40,42})["'][^;\n]{0,120}"fetchSubscriptionAction"/);
                      if (m && m[1]) {
                        window.__museSubActionId = m[1];
                        return m[1];
                      }
                    } catch (e) {}
                  }
                } catch (e) {}
                return FALLBACK_SUB_ACTION_ID;
              }

              async function fetchQuotaDirect(isManual) {
                if (window.__museQuotaFetching) return false;
                window.__museQuotaFetching = true;
                try {
                  var actionId = await resolveSubscriptionActionId();
                  var res = await window.__museRawFetch('/', {
                    method: 'POST',
                    credentials: 'include',
                    headers: {
                      'Accept': 'text/x-component',
                      'Content-Type': 'text/plain;charset=UTF-8',
                      'Next-Action': actionId
                    },
                    body: JSON.stringify([{ includeAgreement: false }])
                  });
                  if (res && res.ok) {
                    var txt = await res.text();
                    var parsed = parseRscText(txt);
                    if (parsed) {
                      return emitQuota(parsed, isManual);
                    }
                  }
                } catch (e) {
                } finally {
                  window.__museQuotaFetching = false;
                }
                return false;
              }

              window.__museSyncUsageNow = async function(isManual) {
                var ok = await fetchQuotaDirect(isManual);
                if (!ok) {
                  var domParsed = extractDomUsage();
                  ok = emitQuota(domParsed, isManual);
                }
                if (!ok && isManual && window.MuseContainerBridge && window.MuseContainerBridge.onSyncFailed) {
                  window.MuseContainerBridge.onSyncFailed();
                }
                return ok;
              };

              if (!window.__museRawFetch) {
                window.__museRawFetch = window.fetch.bind(window);
                window.fetch = async function() {
                  var args = arguments;
                  var url = typeof args[0] === 'string' ? args[0] : (args[0] && args[0].url) || '';
                  var res = await window.__museRawFetch.apply(window, args);
                  try {
                    if (url && url.indexOf('/api/session') !== -1) {
                      var sClone = res.clone();
                      sClone.json().then(function(sData) {
                        if (window.MuseContainerBridge && window.MuseContainerBridge.onSessionStatus) {
                          window.MuseContainerBridge.onSessionStatus(
                            sData && (sData.vm_state || sData.status) ? String(sData.vm_state || sData.status) : '',
                            sData && sData.vm_name ? String(sData.vm_name) : '',
                            res.status === 401
                          );
                        }
                      }).catch(function() {
                        if (res.status === 401 && window.MuseContainerBridge && window.MuseContainerBridge.onSessionStatus) {
                          window.MuseContainerBridge.onSessionStatus('', '', true);
                        }
                      });
                    } else if (res.status === 401 && url && url.indexOf('muse.ai') !== -1) {
                      if (window.MuseContainerBridge && window.MuseContainerBridge.onSessionStatus) {
                        window.MuseContainerBridge.onSessionStatus('', '', true);
                      }
                    }
                    if (url && (url === '/' || url.indexOf('muse.ai/') !== -1) && url.indexOf('/api/falco') === -1) {
                      var clone = res.clone();
                      clone.text().then(function(txt) {
                        var subParsed = parseRscText(txt);
                        if (subParsed) {
                          emitQuota(subParsed, false);
                        } else if (/\/api\/hatch\/.*(chat|message|run|agent|stream)/i.test(url)) {
                          if (window.__musePostChatTimer) clearTimeout(window.__musePostChatTimer);
                          window.__musePostChatTimer = setTimeout(function() {
                            window.__museSyncUsageNow(false);
                          }, 2200);
                        }
                      }).catch(function() {});
                    }
                  } catch (e) {}
                  return res;
                };
              }

              if (!window.__museUsageObserverInstalled) {
                window.__museUsageObserverInstalled = true;
                var timer = null;
                var pendingSince = 0;
                var observer = new MutationObserver(function() {
                  // Heat fix (1.3.2-bos): 2s debounce, not 500ms,
                  // with a 6s max wait so constant mutations
                  // cannot starve the quota scan forever.
                  // extractDomUsage() reads the whole page's
                  // innerText; quota does not need sub-second
                  // freshness, and the fetch hook above already
                  // emits quota from real network responses.
                  var now = Date.now();
                  if (!pendingSince) pendingSince = now;
                  if (timer) clearTimeout(timer);
                  var wait = Math.min(2000, Math.max(0, 6000 - (now - pendingSince)));
                  timer = setTimeout(function() {
                    timer = null;
                    pendingSince = 0;
                    var domParsed = extractDomUsage();
                    if (domParsed) emitQuota(domParsed, false);
                  }, wait);
                });
                if (document.body) {
                  observer.observe(document.body, { childList: true, subtree: true, characterData: true });
                }
              }

              if (!window.__museExtendedObserversInstalled) {
                window.__museExtendedObserversInstalled = true;
                window.__musePageSettled = false;
                window.__museLastAssistantCount = 0;
                window.__museLastIdentity = '';
                window.__museLastApprovals = -1;
                window.__museLastTasksJson = '';

                function detectIdentity() {
                  try {
                    var t = document.title || '';
                    var m = t.match(/Chat\s*[—\-]\s*(.+)$/i);
                    var name = m && m[1] ? m[1].trim() : '';
                    if (!name) {
                      var idEl = document.querySelector('[data-testid="hatch-status-panel-sliding-surface"] [data-testid*="identity"], header [data-testid*="user"]');
                      if (idEl && idEl.textContent) name = idEl.textContent.trim().split('\n')[0].trim();
                    }
                    if (name && name !== window.__museLastIdentity && window.MuseContainerBridge && window.MuseContainerBridge.onIdentityDetected) {
                      window.__museLastIdentity = name;
                      window.MuseContainerBridge.onIdentityDetected(name);
                    }
                  } catch (e) {}
                }

                function detectPanelState() {
                  try {
                    var panel = document.querySelector('[data-testid="hatch-status-panel-sliding-surface"]');
                    if (!panel) return;
                    var text = panel.innerText || '';
                    var apprMatch = text.match(/Approvals?\s*\(?(\d+)\)?/i);
                    var apprCount = apprMatch ? parseInt(apprMatch[1], 10) : 0;
                    if (apprCount !== window.__museLastApprovals && window.MuseContainerBridge && window.MuseContainerBridge.onApprovalsUpdated) {
                      window.__museLastApprovals = apprCount;
                      window.MuseContainerBridge.onApprovalsUpdated(apprCount);
                    }
                    var tasks = [];
                    var headings = panel.querySelectorAll('h3');
                    for (var i = 0; i < headings.length; i++) {
                      var ht = (headings[i].textContent || '').trim();
                      if (/scheduled tasks?/i.test(ht)) {
                        tasks.push(ht);
                        var nextEl = headings[i].nextElementSibling;
                        if (nextEl) {
                          var items = nextEl.querySelectorAll('li, [role="listitem"], p');
                          for (var j = 0; j < items.length && tasks.length < 6; j++) {
                            var it = (items[j].textContent || '').trim();
                            if (it) tasks.push(it);
                          }
                        }
                      }
                    }
                    var tJson = JSON.stringify(tasks);
                    if (tJson !== window.__museLastTasksJson && window.MuseContainerBridge && window.MuseContainerBridge.onScheduledTasksUpdated) {
                      window.__museLastTasksJson = tJson;
                      window.MuseContainerBridge.onScheduledTasksUpdated(tJson);
                    }
                  } catch (e) {}
                }

                function detectIncomingAssistant() {
                  try {
                    var msgs = document.querySelectorAll('[aria-label*="Assistant message" i], [data-testid*="assistant-message" i]');
                    var count = msgs.length;
                    if (!window.__musePageSettled) {
                      window.__museLastAssistantCount = count;
                      return;
                    }
                    if (count > window.__museLastAssistantCount) {
                      window.__museLastAssistantCount = count;
                      var last = msgs[count - 1];
                      var preview = last && last.innerText ? last.innerText.trim().slice(0, 140) : 'Pesan baru dari Muse';
                      if (window.MuseContainerBridge && window.MuseContainerBridge.onIncomingMessage) {
                        window.MuseContainerBridge.onIncomingMessage(preview);
                      }
                    }
                  } catch (e) {}
                }

                if (window.Notification && !window.__museNotifHooked) {
                  window.__museNotifHooked = true;
                  var OrigNotif = window.Notification;
                  window.Notification = function(title, opts) {
                    try {
                      var body = (opts && opts.body) ? String(opts.body) : String(title || '');
                      if (window.MuseContainerBridge && window.MuseContainerBridge.onIncomingMessage) {
                        window.MuseContainerBridge.onIncomingMessage(body.slice(0, 140));
                      }
                    } catch (e) {}
                    return new OrigNotif(title, opts);
                  };
                  window.Notification.permission = OrigNotif.permission;
                  window.Notification.requestPermission = OrigNotif.requestPermission ? OrigNotif.requestPermission.bind(OrigNotif) : undefined;
                }

                setTimeout(function() {
                  window.__musePageSettled = true;
                  detectIdentity();
                  detectPanelState();
                  var msgs = document.querySelectorAll('[aria-label*="Assistant message" i], [data-testid*="assistant-message" i]');
                  window.__museLastAssistantCount = msgs.length;
                }, 2500);

                var extTimer = null;
                var extPendingSince = 0;
                var extObserver = new MutationObserver(function() {
                  // Heat fix (1.3.2-bos): 1.5s debounce, not
                  // 600ms, with a 5s max wait so identity /
                  // approvals / incoming detection cannot be
                  // starved by constant mutations.
                  var now = Date.now();
                  if (!extPendingSince) extPendingSince = now;
                  if (extTimer) clearTimeout(extTimer);
                  var wait = Math.min(1500, Math.max(0, 5000 - (now - extPendingSince)));
                  extTimer = setTimeout(function() {
                    extTimer = null;
                    extPendingSince = 0;
                    detectIdentity();
                    detectPanelState();
                    detectIncomingAssistant();
                  }, wait);
                });
                if (document.body) {
                  extObserver.observe(document.body, { childList: true, subtree: true, characterData: true });
                }
              }

              // Auto-sync once shortly after page load without needing to open General
              if (!window.__museInitialSyncScheduled) {
                window.__museInitialSyncScheduled = true;
                setTimeout(function() {
                  window.__museSyncUsageNow(false);
                }, 1400);
              }
            })();
        """.trimIndent()
    }
}
