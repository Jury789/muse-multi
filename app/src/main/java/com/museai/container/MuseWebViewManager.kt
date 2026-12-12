package com.museai.container

import android.annotation.SuppressLint
import android.app.DownloadManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Environment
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
    private val cachedWebViews = LinkedHashMap<String, WebView>(4, 0.75f, true)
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
    private val bossReplyCallbacks = mutableMapOf<String, (String, Int) -> Unit>()

    fun setAccountEventCallbacks(
        accountId: String,
        onIdentityDetected: (String) -> Unit,
        onSessionStatus: (vmState: String?, vmName: String?, expired: Boolean) -> Unit,
        onIncomingMessage: (String) -> Unit,
        onApprovalsUpdated: (Int) -> Unit,
        onScheduledTasksUpdated: (List<String>) -> Unit,
        // Tahap 1 — Boss only; ignored for Muse workers.
        onBossReplyFull: (String, Int) -> Unit = { _, _ -> }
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
        runCatching {
            webView.resumeTimers()
            webView.onResume()
        }
    }

    fun triggerWebAction(accountId: String, testId: String): Boolean {
        val webView = cachedWebViews[accountId] ?: return false
        ensureWebViewAwake(webView)
        val safeId = JSONObject.quote(testId)
        webView.post {
            webView.evaluateJavascript(
                "(function(){var el=document.querySelector('[data-testid='+$safeId+']');if(el){el.click();return true;}return false;})()",
                null
            )
        }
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
     * as 'SENT', 'SENT_ENTER_FALLBACK', 'NO_INPUT' or 'NO_WEBVIEW'.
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
        ensureWebViewAwake(webView)
        val promptJson = JSONObject.quote(text)
        val js = if (isBoss) GEMINI_SEND_JS.replace("__PROMPT_JSON__", promptJson)
        else MUSE_SEND_JS.replace("__PROMPT_JSON__", promptJson)
        webView.post {
            webView.evaluateJavascript(js) { raw ->
                onResult(decodeJsString(raw))
            }
        }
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
        ensureWebViewAwake(webView)
        val js = if (isBoss) GEMINI_LAST_REPLY_JS else MUSE_LAST_REPLY_JS
        webView.post {
            webView.evaluateJavascript(js) { raw ->
                onResult(decodeJsString(raw))
            }
        }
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
        ensureWebViewAwake(webView)
        val js = if (isBoss) GEMINI_IS_GENERATING_JS else MUSE_IS_GENERATING_JS
        webView.post {
            webView.evaluateJavascript(js) { raw ->
                // QC round 2 item 22: only an explicit "false"
                // means "not generating". A null callback (page
                // not ready, JS error) or any other value is
                // unknown, and unknown must be treated as
                // generating — otherwise the wait loop would take
                // a half-written reply as finished.
                onResult(raw?.trim() != "false")
            }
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
        ensureWebViewAwake(webView)
        val js = if (isBoss) GEMINI_COMPOSER_READY_JS else MUSE_COMPOSER_READY_JS
        webView.post {
            webView.evaluateJavascript(js) { raw ->
                onResult(raw?.trim() == "true")
            }
        }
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
            existing.post {
                existing.resumeTimers()
                existing.onResume()
                existing.requestLayout()
                existing.invalidate()
                if (existing.url.isNullOrBlank() || existing.url == "about:blank") {
                    existing.loadUrl(account.targetUrl)
                } else {
                    existing.evaluateJavascript("window.__museSyncUsageNow && window.__museSyncUsageNow(false)", null)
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
                    (v as? WebView)?.onPause()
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

                override fun onPageFinished(view: WebView?, url: String?) {
                    super.onPageFinished(view, url)
                    if (view == null || url.isNullOrBlank()) return
                    // Tahap 1 — Boss: Gemini observer only on gemini.google.com.
                    if (account.isBoss && url.contains("gemini.google.com", ignoreCase = true)) {
                        view.evaluateJavascript(GEMINI_OBSERVER_JS, null)
                    } else if (!account.isBoss && url.contains("muse.ai", ignoreCase = true)) {
                        view.evaluateJavascript(USAGE_OBSERVER_JS, null)
                    }
                }

                override fun onRenderProcessGone(
                    view: WebView?,
                    detail: RenderProcessGoneDetail?
                ): Boolean {
                    destroyWebView(account.id, clearCache = false)
                    rendererGoneCallbacks[account.id]?.invoke()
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
            if (id != exceptId) {
                runCatching { webView.onPause() }
            }
        }
    }

    fun pauseAllWebViews() {
        pauseOtherWebViews(exceptId = null)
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
        webView.resumeTimers()
        webView.onResume()
        webView.post {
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
            val victim = cachedWebViews.keys.firstOrNull { it != exceptId } ?: break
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

    fun destroyWebView(profileId: String, clearCache: Boolean = true) {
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
        val webView = cachedWebViews.remove(profileId) ?: return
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
        ensureWebViewAwake(webView)
        webView.evaluateJavascript(USAGE_OBSERVER_JS) {
            webView.evaluateJavascript("window.__museSyncUsageNow && window.__museSyncUsageNow(true)", null)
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

            val webView = cachedWebViews[accountId]
            if (webView != null) {
                webView.post {
                    usageCallbacks[accountId]?.invoke(parsed, isManual)
                }
            } else {
                usageCallbacks[accountId]?.invoke(parsed, isManual)
            }
        }

        @JavascriptInterface
        fun onSyncFailed() {
            val webView = cachedWebViews[accountId]
            if (webView != null) {
                webView.post {
                    syncFailedCallbacks[accountId]?.invoke()
                }
            } else {
                syncFailedCallbacks[accountId]?.invoke()
            }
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

        /** Tahap 1 — Boss: full Gemini reply text, called by GEMINI_OBSERVER_JS. */
        @JavascriptInterface
        fun onBossReplyFull(fullText: String, replyCount: Int) {
            val clean = fullText.trim()
            if (clean.isEmpty()) return
            postToWebView { bossReplyCallbacks[accountId]?.invoke(clean, replyCount) }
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
            val webView = cachedWebViews[accountId]
            if (webView != null) {
                webView.post(block)
            } else {
                block()
            }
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
        // Gemini (gemini.google.com) — sources: gemini-worker skill +
        // ai-roundtable / llm-god selector tables (input
        // [aria-label="Enter a prompt for Gemini"], [contenteditable]
        // [role="textbox"], div.ql-editor; send button[aria-label=
        // "Send message"]; replies model-response / .model-response-text
        // / message-content).
        // --------------------------------------------------------------

        private val MUSE_SEND_JS = """
            (function(){
              var root=document.querySelector('[data-hatch-composer-root]');
              var ed=root?root.querySelector('textarea'):null;
              if(!ed) ed=document.querySelector('textarea[aria-label="Message"]');
              if(!ed) ed=document.querySelector('[data-lexical-editor="true"]');
              if(!ed) ed=document.querySelector('textarea');
              if(!ed) return 'NO_INPUT';
              ed.focus();
              // UNVERIFIED-LIVE: if the composer is a Lexical
              // contenteditable div (NOT a textarea), the textarea
              // value setter does nothing — insert via execCommand
              // and fail loudly (NO_INPUT) if insertion fails.
              var isLexical = ed.getAttribute && ed.getAttribute('data-lexical-editor') === 'true';
              if (isLexical || ed.isContentEditable) {
                var ok=false;
                try { ok=document.execCommand('insertText', false, __PROMPT_JSON__); } catch(e) { ok=false; }
                if(!ok) return 'NO_INPUT';
                ed.dispatchEvent(new Event('input',{bubbles:true}));
                ed.dispatchEvent(new Event('change',{bubbles:true}));
              } else {
                try{
                  var setter=Object.getOwnPropertyDescriptor(window.HTMLTextAreaElement.prototype,'value').set;
                  setter.call(ed,__PROMPT_JSON__);
                }catch(e){ ed.value=__PROMPT_JSON__; }
                ed.dispatchEvent(new Event('input',{bubbles:true}));
                ed.dispatchEvent(new Event('change',{bubbles:true}));
              }
              var btn=document.querySelector('button[aria-label="Send"]');
              if(btn && !btn.disabled){ btn.click(); return 'SENT'; }
              // UNVERIFIED-LIVE: muse.ai has no stable send button in the
              // sources above; Enter is the documented submit key.
              ed.dispatchEvent(new KeyboardEvent('keydown',{key:'Enter',code:'Enter',keyCode:13,bubbles:true,cancelable:true}));
              ed.dispatchEvent(new KeyboardEvent('keyup',{key:'Enter',code:'Enter',keyCode:13,bubbles:true,cancelable:true}));
              return 'SENT_ENTER_FALLBACK';
            })()
        """.trimIndent()

        private val GEMINI_SEND_JS = """
            (function(){
              var ed=document.querySelector('[aria-label="Enter a prompt for Gemini"]')
                ||document.querySelector('[contenteditable="true"][role="textbox"]')
                ||document.querySelector('div.ql-editor[contenteditable="true"]')
                ||document.querySelector('div.ql-editor');
              if(!ed) return 'NO_INPUT';
              ed.focus();
              var inserted=false;
              try{ inserted=document.execCommand('insertText',false,__PROMPT_JSON__); }
              catch(e){ inserted=false; }
              if(!inserted){
                // execCommand failed (or returned false): do NOT claim
                // the text was sent. Report it so the caller can retry
                // or report undelivered instead of waiting 180s.
                return 'NO_INPUT';
              }
              ed.dispatchEvent(new Event('input',{bubbles:true}));
              var btn=document.querySelector('button[aria-label="Send message"]')
                ||document.querySelector('button[aria-label*="Send"]');
              if(btn && !btn.disabled){ btn.click(); return 'SENT'; }
              ed.dispatchEvent(new KeyboardEvent('keydown',{key:'Enter',code:'Enter',keyCode:13,bubbles:true,cancelable:true}));
              return 'SENT_ENTER_FALLBACK';
            })()
        """.trimIndent()

        private val MUSE_LAST_REPLY_JS = """
            (function(){
              var nodes=document.querySelectorAll('[aria-label*="Assistant message" i], [data-testid*="assistant-message" i], [data-message-item][data-message-role="assistant"]');
              if(!nodes.length) return '';
              var last=nodes[nodes.length-1];
              return last.innerText ? last.innerText.trim() : '';
            })()
        """.trimIndent()

        private val GEMINI_LAST_REPLY_JS = """
            (function(){
              var nodes=document.querySelectorAll('model-response, .model-response-text, message-content');
              if(!nodes.length) return '';
              var last=nodes[nodes.length-1];
              return last.innerText ? last.innerText.trim() : '';
            })()
        """.trimIndent()

        private val MUSE_IS_GENERATING_JS =
            "(function(){return !!document.querySelector('button[aria-label*=\"Stop\" i], [data-testid=\"hatch-composer-stop-button\"]');})()"

        // UNVERIFIED-LIVE: same composer selectors as the send JS.
        private val MUSE_COMPOSER_READY_JS =
            "(function(){var r=document.querySelector('[data-hatch-composer-root]');if(r&&r.querySelector('textarea'))return true;return !!document.querySelector('textarea[aria-label=\"Message\"], [data-lexical-editor=\"true\"], textarea');})()"

        private val GEMINI_COMPOSER_READY_JS =
            "(function(){return !!document.querySelector('[aria-label=\"Enter a prompt for Gemini\"], [contenteditable=\"true\"][role=\"textbox\"], div.ql-editor[contenteditable=\"true\"], div.ql-editor');})()"

        // UNVERIFIED-LIVE: Gemini stop-button aria-label not confirmed
        // from a live page; the courier also requires the reply text to
        // be stable across two polls, so a missed stop button alone
        // cannot mark a half-written reply as finished.
        private val GEMINI_IS_GENERATING_JS =
            "(function(){return !!document.querySelector('button[aria-label*=\"Stop\" i]');})()"

        /**
         * Tahap 1 — Gemini reply observer. Mirrors the Muse extended
         * observer pattern in USAGE_OBSERVER_JS, but only reads the
         * latest model response and reports its FULL text (not a
         * 140-char preview) to MuseContainerBridge.onBossReplyFull.
         * It fires at most once per text change, debounced 1.5s.
         *
         * It does NOT baseline away a reply that finishes quickly:
         * the 2.5s settle only delays the first emit, it never sets
         * the "last seen" text, so a reply that finished within
         * 2.5s is still emitted (once) when the page settles, and a
         * pre-existing TUGAS reply is emitted when the Boss WebView
         * opens. The last-key guard (text + response-node count)
         * prevents re-emitting the same reply repeatedly while
         * still emitting a new reply with identical text. It
         * never sends anything and never
         * forwards casual chat.
         */
        private val GEMINI_OBSERVER_JS = """
            (function() {
              if (!location.hostname || location.hostname.indexOf('gemini.google.com') === -1) return;
              if (window.__geminiBossObserverInstalled) return;
              window.__geminiBossObserverInstalled = true;
              window.__geminiBossLastKey = '';
              window.__geminiBossSettled = false;
              var timer = null;
              function maybeEmit() {
                if (!window.__geminiBossSettled) return;
                var nodes;
                try {
                  nodes = document.querySelectorAll('model-response, .model-response-text, message-content');
                } catch (e) { return; }
                if (!nodes.length) return;
                var last = nodes[nodes.length - 1];
                var text = last && last.innerText ? last.innerText.trim() : '';
                if (!text) return;
                // Key includes the response-node count so a NEW
                // reply with identical text still emits (its
                // count is higher), while re-emitting the same
                // pre-existing reply after a restart does not
                // queue twice — the app also checks the persisted
                // dismissed fingerprint for that case.
                var key = nodes.length + '\n' + text;
                if (key === window.__geminiBossLastKey) return;
                window.__geminiBossLastKey = key;
                if (window.MuseContainerBridge && window.MuseContainerBridge.onBossReplyFull) {
                  window.MuseContainerBridge.onBossReplyFull(text, nodes.length);
                }
              }
              function attachObserver() {
                // Heat fix (1.3.2-bos): observe the document
                // itself, not body. Body/html replacements are
                // childList mutations under the document, so this
                // observer survives SPA swaps by itself and the
                // old 2s setInterval re-attach wake-up is gone.
                // Emitting still happens only via the debounced
                // path (1.5s of quiet) and the 2.5s settle emit
                // below — never mid-stream.
                var target = document;
                if (!target) return;
                if (window.__geminiBossObserverTarget === target && window.__geminiBossObserver) return;
                if (window.__geminiBossObserver) { try { window.__geminiBossObserver.disconnect(); } catch (e) {} }
                var observer = new MutationObserver(function() {
                  if (timer) clearTimeout(timer);
                  timer = setTimeout(maybeEmit, 1500);
                });
                observer.observe(target, { childList: true, subtree: true, characterData: true });
                window.__geminiBossObserver = observer;
                window.__geminiBossObserverTarget = target;
              }
              setTimeout(function() {
                window.__geminiBossSettled = true;
                // Emit the pre-existing reply (e.g. a TUGAS reply
                // written before this WebView opened) once, instead
                // of baselining it away.
                maybeEmit();
              }, 2500);
              attachObserver();
            })();
        """.trimIndent()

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
