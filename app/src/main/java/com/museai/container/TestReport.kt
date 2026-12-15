package com.museai.container

/**
 * 1.3.5-bos — "Salin Laporan Tes" formatting + composer
 * diagnostics. Pure Kotlin (no Android) so the sanitisation
 * rules are unit-testable offline.
 *
 * Safety contract: a report NEVER contains passwords, cookies,
 * tokens, query strings, or chat content. URLs are reduced to
 * host + path, panel text is app-generated stage wording, and
 * session state is label + status + warm/cookie booleans only.
 */

/** Safe snapshot of the last composer-ready attempt. */
data class ComposerDiagnostic(
    /** Profile label, e.g. "Bos — Gemini" (app-generated). */
    val profileLabel: String,
    /** Sanitised host + path, never a query string. */
    val hostPath: String = "",
    val readyState: String = "",
    val visibility: String = "",
    /** Null when unknown (JS never answered). */
    val composerFound: Boolean? = null,
    val composerTag: String = "",
    val attempts: Int = 0,
    /** False when evaluateJavascript never called back. */
    val jsAnswered: Boolean = true,
    /** Native WebView state at capture time. */
    val attached: Boolean? = null,
    val webViewWidth: Int = 0,
    val webViewHeight: Int = 0,
    val viewportWidth: Int = 0,
    val viewportHeight: Int = 0
) {
    fun reportLines(): List<String> = listOf(
        "Profil: $profileLabel",
        "URL (host+path): ${hostPath.ifBlank { "-" }}",
        "readyState: ${readyState.ifBlank { "-" }}" +
            " • visibility: ${visibility.ifBlank { "-" }}",
        "Composer terdeteksi: " + when (composerFound) {
            true -> "ya" + if (composerTag.isNotBlank()) " ($composerTag)" else ""
            false -> "tidak"
            null -> "tidak diketahui (JS tidak menjawab)"
        },
        "Percobaan terakhir: $attempts kali" +
            " • JS menjawab: ${if (jsAnswered) "ya" else "tidak"}",
        "WebView attached: " + when (attached) {
            true -> "ya"
            false -> "tidak"
            null -> "-"
        } + " • ukuran WebView: ${webViewWidth}x$webViewHeight" +
            " • viewport: ${viewportWidth}x$viewportHeight"
    )
}

object TestReport {

    /**
     * Reduce a URL to host + path. Strips scheme, userinfo,
     * port, query and fragment so tokens in a link can never
     * reach the clipboard. Non-http(s) or blank input becomes
     * "-". Path is length-capped.
     */
    fun sanitizeUrl(url: String?): String {
        val raw = url?.trim().orEmpty()
        if (raw.isEmpty()) return "-"
        val schemeEnd = raw.indexOf("://")
        if (schemeEnd <= 0) return "-"
        val scheme = raw.substring(0, schemeEnd).lowercase()
        if (scheme != "https" && scheme != "http") return "-"
        var rest = raw.substring(schemeEnd + 3)
        // Drop fragment and query first: everything after ? or #.
        rest = rest.substringBefore('#').substringBefore('?')
        if (rest.isEmpty()) return "-"
        val slash = rest.indexOf('/')
        var authority = if (slash >= 0) rest.substring(0, slash) else rest
        val path = if (slash >= 0) rest.substring(slash) else ""
        // Strip userinfo (user:pass@) and port.
        authority = authority.substringAfterLast('@')
        authority = authority.substringBefore(':')
        if (authority.isBlank() || authority.contains(' ')) return "-"
        val cleanPath = path.split('/').joinToString("/") { segment ->
            if (isTokenLikeSegment(segment)) "[disembunyikan]" else segment
        }.take(100)
        return (authority.lowercase() + cleanPath).take(140)
    }

    /**
     * Minor 7 (+ QC tahap 3): a token-like path segment
     * (signed-URL path token, hex id, JWT, base64 blob,
     * key=value pair, percent-encoded secret) must never reach
     * the clipboard or the monitor panel, while useful short
     * segments and readable file names stay visible. Query/
     * fragment are already stripped; this covers secrets
     * carried in the path itself. Privacy wins over
     * readability for anything long and mixed.
     */
    fun isTokenLikeSegment(segment: String): Boolean {
        if (segment.isEmpty()) return false
        // key=value carried in the path (sig=..., token=...):
        // a value of any real length is a secret, whatever the
        // total segment length.
        val eq = segment.indexOf('=')
        if (eq > 0 && segment.length - eq - 1 >= 8) return true
        // JWT shape: three dot-separated blobs.
        if (segment.length >= 24 && segment.count { it == '.' } >= 2 &&
            segment.all { it.isLetterOrDigit() || it in "-_." }
        ) {
            return true
        }
        // Percent-encoded payload: readable slugs are not
        // percent-encoded, encoded blobs usually are secrets.
        if (segment.length >= 20 && segment.contains('%')) return true
        val core = segment.substringBeforeLast('.', segment)
        // Long pure-digit id (account/object id in the path).
        if (core.length >= 16 && core.all { it.isDigit() }) return true
        if (core.length < 20) return false
        // Base64/base64url alphabet incl. '+' '/' substitutes
        // and '=' padding, plus the usual token punctuation.
        if (!core.all { it.isLetterOrDigit() || it in "-_~.+%=@" }) {
            return false
        }
        val hasDigit = core.any { it.isDigit() }
        val hasLetter = core.any { it.isLetter() }
        val hasUpper = core.any { it.isUpperCase() }
        val hasLower = core.any { it.isLowerCase() }
        if (core.length >= 40) {
            // A long plain hyphenated file name without digits
            // or capitals stays readable; anything else that
            // long is treated as a token.
            val readableSlug = !hasDigit && !hasUpper &&
                core.all { it.isLowerCase() || it == '-' }
            return !readableSlug
        }
        // 20-39 chars: mixed alphanumeric, or mixed-case blob
        // with token punctuation, is a token/id. A lowercase
        // hyphenated slug without digits stays visible.
        if (hasDigit && hasLetter) return true
        if (hasUpper && hasLower && core.any { it in "-_~.+%=@" }) {
            return true
        }
        return false
    }

    /**
     * Minor 8: one session line for the report, including the
     * sessionExpired flag when it is active.
     */
    fun sessionLine(
        label: String,
        statusLabel: String,
        warm: Boolean,
        hasCookie: Boolean,
        sessionExpired: Boolean
    ): String = buildString {
        append("$label: $statusLabel, ")
        append(if (warm) "hangat" else "tidak hangat")
        append(", ")
        append(if (hasCookie) "cookie tersimpan" else "cookie belum terdeteksi")
        if (sessionExpired) append(", sesi kedaluwarsa (sessionExpired)")
    }

    /**
     * Honest, specific panel wording when the composer cannot
     * be found. Never blames Ambri, never claims anything was
     * sent: every branch states the prompt was NOT sent.
     */
    fun composerFailureMessage(
        profileLabel: String,
        isBoss: Boolean,
        diagnostic: ComposerDiagnostic?,
        rendererGone: Boolean = false
    ): String {
        val where = if (isBoss) "Gemini" else profileLabel
        val hostPath = diagnostic?.hostPath?.takeIf { it.isNotBlank() && it != "-" }
        val host = hostPath?.substringBefore('/') ?: ""
        return when {
            rendererGone ->
                "Halaman $where mati di tengah jalan (renderer " +
                    "WebView berhenti). " +
                    "Perintah belum terkirim — tap Lihat profil " +
                    "untuk membuka ulang halamannya, lalu coba lagi. " +
                    "Tap Salin Laporan Tes bila masih gagal."
            diagnostic != null && !diagnostic.jsAnswered ->
                "Halaman $where tidak menjawab pemeriksaan kotak chat" +
                    (hostPath?.let { " di $it" } ?: "") +
                    ". Perintah belum terkirim — tap Lihat profil untuk " +
                    "memastikan halamannya terbuka, lalu coba lagi. " +
                    "Tap Salin Laporan Tes bila masih gagal."
            host == "accounts.google.com" ->
                // Minor 6: name the actual profile; a worker
                // redirected to Google login is not "Gemini".
                "$where teralihkan ke halaman login Google " +
                    "($hostPath), jadi kotak chat tidak ada. Perintah " +
                    "belum terkirim — tap Lihat profil, selesaikan " +
                    "login, lalu kirim lagi."
            isBoss && host.isNotEmpty() &&
                host != "gemini.google.com" &&
                !host.endsWith(".gemini.google.com") ->
                "Profil Bos sedang membuka $hostPath, bukan halaman " +
                    "chat Gemini, jadi kotak chat tidak terdeteksi. " +
                    "Perintah belum terkirim — tap Lihat profil untuk " +
                    "kembali ke chat Gemini, lalu coba lagi."
            !isBoss && host.isNotEmpty() &&
                host != "muse.ai" && !host.endsWith(".muse.ai") ->
                "$profileLabel sedang membuka $hostPath, bukan " +
                    "halaman chat Muse, jadi kotak chat tidak " +
                    "terdeteksi. Perintah belum terkirim — tap " +
                    "Lihat profil untuk kembali ke chat Muse, " +
                    "lalu coba lagi."
            diagnostic?.readyState == "loading" ->
                "Halaman $where masih memuat" +
                    (hostPath?.let { " ($it)" } ?: "") +
                    " dan kotak chat belum muncul. Perintah belum " +
                    "terkirim — tunggu sebentar, lalu coba lagi."
            else ->
                "Kotak chat $where tidak terdeteksi" +
                    (hostPath?.let { " di $it" } ?: "") +
                    (diagnostic?.readyState?.takeIf { it.isNotBlank() }
                        ?.let { " (halaman $it)" } ?: "") +
                    ". Perintah belum terkirim — tap Lihat profil " +
                    "untuk cek halamannya, lalu coba lagi. Tap Salin " +
                    "Laporan Tes bila masih gagal."
        }
    }

    /**
     * Full clipboard report. All inputs are app state already
     * reduced to safe values by the caller; result links are
     * sanitised here again so a raw link can never slip through.
     */
    fun format(
        versionName: String,
        timeText: String,
        sessions: List<String>,
        queueCount: Int,
        completedCount: Int,
        stashedSummaryCount: Int,
        panelStage: String?,
        panelMessage: String?,
        panelDurationSeconds: Long?,
        panelRunning: Boolean,
        lastError: String?,
        resultLinks: List<String>,
        diagnostic: ComposerDiagnostic?,
        diagnosticAgeSeconds: Long? = null,
        // 1.3.6-bos: per-profile work status + pending approval
        // summary (profile, site, offered actions only — never
        // the card body, which can quote chat content).
        workStatusLines: List<String> = emptyList(),
        approvalLines: List<String> = emptyList(),
        // 1.3.7-bos: structured courier event log (stage codes
        // + app-generated wording only, never chat content).
        courierLogLines: List<String> = emptyList(),
        // 1.4.0-bos: door-knock event log (clock, profile,
        // event kind, wait state only — never chat content).
        doorKnockLogLines: List<String> = emptyList(),
        progressPercent: Int? = null,
        // 1.4.1-bos: last Gemini verdict (LOLOS/REVISI/
        // DITAHAN + short reason + queue remaining) and
        // always-on Boss observer state. Pre-sanitised by
        // BossObserverLogic; never chat content.
        verdictLine: String? = null,
        observerLine: String? = null
    ): String = buildString {
        appendLine("Laporan Tes Muse Multi")
        appendLine("Versi: $versionName")
        appendLine("Waktu: $timeText")
        appendLine()
        appendLine("Status sesi:")
        if (sessions.isEmpty()) {
            appendLine("- (tidak ada profil)")
        } else {
            sessions.forEach { appendLine("- $it") }
        }
        appendLine()
        appendLine("Status kerja profil:")
        if (workStatusLines.isEmpty()) {
            appendLine("- (tidak ada profil)")
        } else {
            workStatusLines.forEach { appendLine("- $it") }
        }
        appendLine("Kartu izin menunggu:")
        if (approvalLines.isEmpty()) {
            appendLine("- (tidak ada)")
        } else {
            approvalLines.forEach { appendLine("- $it") }
        }
        appendLine()
        appendLine("Antrean tugas Bos: $queueCount")
        if (verdictLine != null) {
            appendLine(verdictLine)
        }
        if (observerLine != null) {
            appendLine(observerLine)
        }
        appendLine("Tugas selesai tersimpan: $completedCount")
        appendLine("Ringkasan tersimpan: $stashedSummaryCount")
        appendLine()
        appendLine("Panel terakhir:")
        if (panelStage == null) {
            appendLine("- (belum ada panel kurir/pengiriman)")
        } else {
            appendLine("- Tahap: $panelStage" +
                if (panelRunning) " (berjalan)" else " (selesai)")
            appendLine("- Pesan: ${panelMessage?.ifBlank { "-" } ?: "-"}")
            appendLine(
                "- Durasi: " + (panelDurationSeconds?.let { "${it} detik" } ?: "-")
            )
        }
        appendLine("Error terakhir: ${lastError?.ifBlank { "-" } ?: "-"}")
        if (progressPercent != null) {
            appendLine("Progres tahap: $progressPercent%")
        }
        appendLine()
        appendLine("Log kurir terakhir:")
        if (courierLogLines.isEmpty()) {
            appendLine("- (belum ada log kurir)")
        } else {
            courierLogLines.forEach { appendLine("- $it") }
        }
        appendLine()
        appendLine("Log ketukan pintu (waktu, profil, event, state):")
        if (doorKnockLogLines.isEmpty()) {
            appendLine("- (belum ada ketukan tercatat)")
        } else {
            DoorKnockLogic.boundedKnockLog(doorKnockLogLines)
                .forEach { appendLine("- $it") }
        }
        appendLine()
        appendLine("Link hasil terekstrak (host+path, query disembunyikan):")
        if (resultLinks.isEmpty()) {
            appendLine("- (tidak ada)")
        } else {
            resultLinks.forEach { appendLine("- ${sanitizeUrl(it)}") }
        }
        appendLine()
        appendLine(
            "Diagnostik composer terakhir:" +
                (diagnosticAgeSeconds?.let { " (dicatat $it detik lalu)" } ?: "")
        )
        if (diagnostic == null) {
            appendLine("- (belum ada percobaan composer tercatat)")
        } else {
            diagnostic.reportLines().forEach { appendLine("- $it") }
        }
        appendLine()
        append("Catatan: laporan ini tidak berisi password, cookie, " +
            "token, atau isi chat.")
    }
}
