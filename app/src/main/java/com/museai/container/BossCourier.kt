package com.museai.container

import java.security.MessageDigest

/**
 * Tahap 2 — Boss courier: pure parsing / summary logic, no Android
 * dependencies, so it can be reasoned about (and unit-tested) without
 * a WebView.
 *
 * Contract with Gemini (Boss preset instruction):
 *   "Kamu bos. Jangan kerjakan sendiri. Bagi tugas ke Muse 1 dan Muse 2,
 *    jawab hanya dengan format TUGAS."
 *
 * Task format the courier parses from a Gemini reply (tolerant):
 *   TUGAS: [isi tugas] | UNTUK: [Muse 1 / Muse 2]
 * Also accepted: a bullet/number/heading/bold prefix, UNTUK on its
 * own line or without the '|' separator, "| UNTUK: <label>" at the
 * end of ANY continuation line (Gemini puts it at the end of a long
 * final paragraph — live bug 2026-12-13), and task text that
 * continues on the following lines until the next TUGAS line or
 * the end of the reply.
 *
 * Rules:
 * - Casual Gemini chat with no TUGAS line is NOT forwarded (empty list).
 * - Tasks are forwarded one at a time, in the order Gemini wrote them.
 * - A task whose UNTUK label matches no worker is reported as
 *   "pekerja tidak ditemukan" instead of being sent to the wrong worker.
 */
data class CourierTask(
    /** The task text, without the "TUGAS:" prefix. */
    val taskText: String,
    /** The worker label as Gemini wrote it, e.g. "Muse 1". */
    val targetLabel: String
)

data class CourierResult(
    val task: CourierTask,
    /** Full reply text from the worker, or an error note. */
    val resultText: String,
    /** False when the target worker did not exist or the send failed. */
    val delivered: Boolean,
    /** True when retrying can never help (unknown worker): clear pending. */
    val deterministicFailure: Boolean = false
)

object BossCourier {

    /** Max chars of one worker reply inside the summary (enforced here). */
    const val SUMMARY_MAX_CHARS = 12000

    /**
     * Normalise a worker label for matching: "Muse 1", "muse1",
     * "MUSE  1", "Muse 1." and "Muse 1 (bagian riset)" -> "muse1".
     * Parenthetical remarks and trailing punctuation are stripped.
     */
    fun normalizeLabel(label: String): String {
        var clean = label.trim().lowercase()
        // Strip parenthetical remarks: "Muse 1 (bagian riset)" -> "Muse 1".
        clean = clean.replace(Regex("\\([^)]*\\)"), "")
        clean = clean.trim()
        // Strip trailing punctuation: "Muse 1." / "Muse 1," -> "Muse 1".
        clean = clean.trimEnd('.', ',', ';', ':')
        clean = clean.replace("\\s+".toRegex(), "")
        return clean
    }

    /**
     * Normalise task TEXT for the dedupe key: case + whitespace
     * only. QC round 2 N5: do NOT strip (...) remarks from the
     * text — "Hitung pacing (4000 pohon)" and "Hitung pacing
     * (5000 pohon)" are different tasks and must not share a key.
     * Parenthesis stripping lives only in normalizeLabel (labels).
     */
    fun normalizeTaskText(text: String): String =
        text.trim().lowercase().replace("\\s+".toRegex(), " ")

    /** Stable key for dedupe / "already run" guard: normalised text + label. */
    fun taskKey(task: CourierTask): String =
        normalizeTaskText(task.taskText) + "|" + normalizeLabel(task.targetLabel)

    /**
     * How many dismissed Boss-reply fingerprints are remembered.
     * Bounded so the persisted list cannot grow forever; the oldest
     * dismissal is forgotten first (re-opening a very old Gemini
     * chat whose dismissal was evicted could re-queue its tasks).
     */
    const val MAX_DISMISSED_REPLY_FINGERPRINTS = 50

    /**
     * Fingerprint of one whole Boss (Gemini) reply: SHA-256 hex of
     * the reply with case folded and every whitespace run collapsed
     * to one space, plus [replyCount] — how many model-response
     * nodes the page held when this reply was emitted. The Gemini
     * observer re-emits the pre-existing last reply when the Boss
     * WebView opens, so "Hapus antrean" remembers the fingerprint
     * of the reply whose tasks were cleared; that exact reply
     * (same text, same position in the chat) never queues again,
     * even after an app restart. A genuinely new reply queues
     * normally: different text changes the hash, and even a new
     * reply whose text is identical to the cleared one sits at a
     * higher [replyCount], so its fingerprint differs.
     * Residual: an identical first reply in a brand-new Gemini
     * chat can share text AND count with a cleared reply from
     * another chat, and a page that lazy-loads older responses
     * could report a different count for the same reply.
     */
    fun replyFingerprint(replyText: String, replyCount: Int = 0): String {
        val normalised = replyText.trim().lowercase()
            .replace("\\s+".toRegex(), " ") + "\n#count=" + replyCount
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(normalised.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    /**
     * True when this reply was not dismissed via "Hapus
     * antrean". QC3 Major3: dismissed fingerprints persisted
     * by 1.3.9-bos and earlier are the bare
     * [replyFingerprint] (text+count hash, no "@identity"
     * suffix — that suffix arrived with the 1.4.0 identity
     * de-duplication), so an exact-match check against the
     * new "hash@identity" fingerprint never matched a
     * legacy dismissal and the cleared reply re-queued
     * after the upgrade. The legacy form (everything before
     * '@') is therefore checked too. A genuinely new reply
     * still queues: different text or a higher replyCount
     * changes the hash itself, identity or not.
     */
    fun shouldQueueReply(
        fingerprint: String,
        dismissedFingerprints: Collection<String>
    ): Boolean = fingerprint !in dismissedFingerprints &&
        fingerprint.substringBefore('@') !in dismissedFingerprints

    /**
     * Merge newly dismissed fingerprints into the remembered list:
     * de-duplicated, oldest first, capped at [max] entries (the
     * oldest dismissals fall off first).
     */
    fun mergeDismissedFingerprints(
        existing: List<String>,
        newlyDismissed: Collection<String>,
        max: Int = MAX_DISMISSED_REPLY_FINGERPRINTS
    ): List<String> {
        val combined = (existing + newlyDismissed)
            .filter { it.isNotBlank() }
        // Keep the LAST occurrence so re-dismissing an old reply
        // refreshes its recency instead of letting it be evicted.
        val merged = combined.filterIndexed { index, fingerprint ->
            combined.lastIndexOf(fingerprint) == index
        }
        return if (merged.size <= max) merged else merged.takeLast(max)
    }

    // A worker label at the very end of a line: "Muse 1",
    // "Muse 1 (bagian riset)", "Muse 2." or a short renamed label.
    private const val LABEL_PATTERN =
        """(?:Muse\s*\d+(?:\s*\([^)]*\))?|[A-Za-z][A-Za-z0-9_-]*(?:\s+[A-Za-z0-9_-]+){0,3})"""

    // "| UNTUK: Muse 2" / "| UNTUK Muse 2" at the end of a line.
    // The '|' is required for the colon-less form so ordinary
    // Indonesian "...untuk Muse 1 dan Muse 2" is never a marker.
    private val PIPE_UNTUK_AT_END = Regex(
        """(?i)^(.*?)\|\s*(?:\*\*|__)?UNTUK(?:\s*:\s*(?:\*\*|__)?|(?:\*\*|__)?\s*:?\s*)(\*\*|__)?($LABEL_PATTERN)\s*[.,;:]?\s*(\*\*|__)?\s*(?:[—–-]\s*.*)?$"""
    )

    // "UNTUK: Muse 2" at the end of a line (own line or after
    // task text). The colon is required here for the same reason.
    private val COLON_UNTUK_AT_END = Regex(
        """(?i)^(.*?)(?:^|\s)(?:\*\*|__)?UNTUK(?:\s*:\s*(?:\*\*|__)?|(?:\*\*|__)\s*:)\s*(\*\*|__)?($LABEL_PATTERN)\s*[.,;:]?\s*(\*\*|__)?\s*(?:[—–-]\s*.*)?$"""
    )

    private val TUGAS_LINE = Regex(
        """(?i)^(?:#{1,6}\s*)?(?:[-*•+>]\s*)?(?:\*\*|__)?(?:\d+[.)]\s*)?(?:\*\*|__)?TUGAS(?:\s*:\s*(?:\*\*|__)?|(?:\*\*|__)\s*:)\s*(.*)$"""
    )

    /**
     * If [text] ends with an UNTUK marker, return the task text
     * before the marker paired with the target label; else null.
     * The marker is stripped from the task text. Only a marker at
     * the very end of the line counts, so code or prose that
     * merely mentions UNTUK mid-line is left untouched.
     */
    // Colon-less UNTUK alone on a line: label restricted to
    // "Muse <n>" so an ordinary continuation line like
    // "untuk pacing" can never become a target.
    private val OWN_LINE_UNTUK = Regex(
        """(?i)^(?:\|\s*)?(?:\*\*|__)?UNTUK(?:\*\*|__)?\s+(?:\*\*|__)?(Muse\s*\d+(?:\s*\([^)]*\))?)(?:\*\*|__)?\s*[.,;:]?\s*$"""
    )

    private fun extractUntukMarker(text: String): Pair<String, String>? {
        val line = text.trim()
        OWN_LINE_UNTUK.find(line)?.let { match ->
            val label = match.groupValues[1].trim()
                .trim('*', '_').trimEnd('.', ',', ';', ':').trim()
            if (label.isNotEmpty()) return "" to label
        }
        for (regex in listOf(PIPE_UNTUK_AT_END, COLON_UNTUK_AT_END)) {
            val match = regex.find(line) ?: continue
            val prefix = match.groupValues[1].trim().trimEnd('|').trim()
            val label = match.groupValues[3].trim()
                .trim('*', '_').trimEnd('.', ',', ';', ':').trim()
            if (label.isNotEmpty()) return prefix to label
        }
        return null
    }

    /**
     * Parse TUGAS lines out of a Gemini reply. Returns an empty list
     * for casual chat (no TUGAS line) — the caller must not forward
     * anything in that case.
     *
     * Line-based (not a single-line regex) so multi-line task text
     * works: lines after a TUGAS line belong to that task until the
     * next TUGAS line or the end of the reply. UNTUK may sit on the
     * TUGAS line, on its own following line, or at the end of any
     * continuation line — Gemini's long motion-graphic tasks end
     * with "...balas dengan link hasilnya. | UNTUK: Muse 2" as the
     * last sentence of a long paragraph (live bug 2026-12-13: the
     * old parser only accepted UNTUK on the TUGAS line or alone,
     * so those tasks had no target and were dropped).
     */
    fun parseTasks(replyText: String): List<CourierTask> {
        if (replyText.isBlank()) return emptyList()
        val tasks = mutableListOf<CourierTask>()
        var currentText: StringBuilder? = null
        var currentTarget: String? = null

        fun flush() {
            val text = currentText?.toString()?.trim().orEmpty()
            val target = currentTarget?.trim().orEmpty()
            if (text.isNotEmpty() && target.isNotEmpty()) {
                tasks += CourierTask(taskText = text, targetLabel = target)
            }
            currentText = null
            currentTarget = null
        }

        fun appendContinuation(text: String) {
            val builder = currentText ?: return
            // Preserve line breaks: Gemini puts example code in
            // the task for Muse 2 to imitate, and flattening it
            // to one line lets a // comment swallow the rest.
            val clean = text.trimEnd()
            if (clean.isBlank()) {
                if (builder.isNotEmpty()) builder.append("\n")
                return
            }
            if (builder.isNotEmpty() && !builder.endsWith("\n")) {
                builder.append("\n")
            }
            builder.append(clean)
        }

        for (rawLine in replyText.replace('\u00A0', ' ').lines()) {
            val line = rawLine.trim()
            val tugasMatch = TUGAS_LINE.find(line)
            if (tugasMatch != null) {
                flush()
                val rest = tugasMatch.groupValues[1].trim()
                val marker = extractUntukMarker(rest)
                if (marker != null) {
                    currentText = StringBuilder(marker.first)
                    currentTarget = marker.second
                } else {
                    currentText = StringBuilder(rest)
                    currentTarget = null
                }
                continue
            }
            if (currentText == null) continue
            // Once the target is known the task is complete: the
            // UNTUK marker ends it. Later lines (Gemini closing
            // prose, an example marker) must neither retarget the
            // task to another worker nor pollute its text.
            if (currentTarget != null) continue
            // Continuation line: it may END with the UNTUK marker
            // (own line, "| UNTUK: Muse 1", or the last sentence
            // of a long paragraph). Strip the marker, keep the
            // text before it as part of the task.
            val marker = extractUntukMarker(line)
            if (marker != null) {
                appendContinuation(marker.first)
                currentTarget = marker.second
                continue
            }
            appendContinuation(rawLine.replace('\u00A0', ' '))
        }
        flush()
        return tasks
    }

    /** Find the worker account label matching a task's UNTUK label, or null. */
    fun resolveWorker(task: CourierTask, workerLabels: List<String>): String? {
        val wanted = normalizeLabel(task.targetLabel)
        return workerLabels.firstOrNull { normalizeLabel(it) == wanted }
    }

    /**
     * One combined message sent back to the Gemini WebView after all
     * workers replied, so Gemini can QC / summarise / ask for revisions.
     * Each worker reply is truncated internally to SUMMARY_MAX_CHARS.
     */
    fun buildSummary(results: List<CourierResult>): String {
        if (results.isEmpty()) return "Tidak ada tugas yang dijalankan."
        return buildString {
            appendLine("Hasil dari para pekerja:")
            results.forEach { result ->
                appendLine()
                val reply = truncateForSummary(result.resultText)
                if (result.delivered) {
                    appendLine("— ${result.task.targetLabel}: $reply")
                    // Never let truncation eat the result link:
                    // Gemini QC/LOLOS needs the exact MP4 URL.
                    extractResultUrls(result.resultText).forEach { url ->
                        if (!reply.contains(url)) {
                            appendLine("Link hasil: $url")
                        }
                    }
                } else {
                    appendLine("— ${result.task.targetLabel}: GAGAL — $reply")
                }
            }
        }.trim()
    }

    private val RESULT_URL_REGEX = Regex(
        """https?://[^\s<>"'\])}]+""",
        RegexOption.IGNORE_CASE
    )

    /**
     * Extract result URLs (MP4/WebM/download first) from a worker
     * reply for the home monitor panel button. Only http/https,
     * de-duplicated, capped, and internal/login URLs filtered
     * out so Ambri is never sent to a sign-in page by mistake.
     */
    fun extractResultUrls(text: String, maxUrls: Int = 3): List<String> {
        if (text.isBlank() || maxUrls <= 0) return emptyList()
        val urls = RESULT_URL_REGEX.findAll(text)
            .map {
                it.value.trimEnd('.', ',', ';', ':', '!', '?', '*', '`')
            }
            .filter { url ->
                val lower = url.lowercase()
                val host = lower
                    .substringAfter("://")
                    .substringBefore("/")
                    .substringBefore("?")
                host.isNotBlank() && host.contains(".") &&
                    !host.contains("@") &&
                    host != "localhost" &&
                    !host.startsWith("127.") &&
                    !host.startsWith("192.168.") &&
                    !host.startsWith("10.") &&
                    !Regex("^172\\.(1[6-9]|2\\d|3[01])\\.")
                        .containsMatchIn(host) &&
                    host != "accounts.google.com" &&
                    host != "gemini.google.com" &&
                    !lower.contains("/login") &&
                    !lower.contains("/signin") &&
                    !lower.contains("/auth/") &&
                    !lower.contains("/auth?") &&
                    !lower.endsWith("/auth") &&
                    lower != "https://muse.ai" &&
                    lower != "https://muse.ai/" &&
                    lower != "http://muse.ai" &&
                    lower != "http://muse.ai/"
            }
            .distinct()
            .toList()
        val priority = urls.sortedByDescending { url ->
            val lower = url.lowercase()
            when {
                lower.contains(".mp4") -> 3
                lower.contains(".webm") -> 2
                lower.contains("download") || lower.contains("unduh") -> 1
                else -> 0
            }
        }
        return priority.take(maxUrls)
    }

    /** Human duration for the courier monitor panel: "45 dtk", "3 mnt 05 dtk". */
    fun formatDuration(totalSeconds: Long): String {
        val seconds = totalSeconds.coerceAtLeast(0L)
        return when {
            seconds < 60L -> "$seconds dtk"
            seconds < 3600L -> "${seconds / 60} mnt ${"%02d".format(seconds % 60)} dtk"
            else -> "${seconds / 3600} jam ${"%02d".format((seconds % 3600) / 60)} mnt"
        }
    }

    /**
     * Cap a worker reply inside the summary, preserving head AND
     * tail: the MP4 link + QC packet usually sit at the END, so
     * head-only truncation lost them (live REVISI 2026-12-15).
     */
    fun truncateForSummary(text: String, maxChars: Int = SUMMARY_MAX_CHARS): String {
        val clean = text.trim()
        if (clean.length <= maxChars) return clean
        val marker = "\n…(tengah dipotong, awal+akhir dipertahankan)…\n"
        val keep = (maxChars - marker.length).coerceAtLeast(0)
        val head = keep / 3
        val tail = keep - head
        return clean.take(head) + marker + clean.takeLast(tail)
    }
}
