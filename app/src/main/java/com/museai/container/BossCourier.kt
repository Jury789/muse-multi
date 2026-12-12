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
 * Also accepted: a bullet prefix (-, •, *), UNTUK on its own line or
 * without the '|' separator, and task text that continues on the
 * following lines until the next TUGAS line or the end of the reply.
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
    val delivered: Boolean
)

object BossCourier {

    /** Max chars of one worker reply inside the summary (enforced here). */
    const val SUMMARY_MAX_CHARS = 4000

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

    /** True when this reply was not dismissed via "Hapus antrean". */
    fun shouldQueueReply(
        fingerprint: String,
        dismissedFingerprints: Collection<String>
    ): Boolean = fingerprint !in dismissedFingerprints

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

    private fun stripBullet(line: String): String {
        var s = line.trim()
        if (s.startsWith("- ") || s.startsWith("* ") || s.startsWith("• ")) {
            s = s.substring(2).trim()
        } else if (s.startsWith("-") || s.startsWith("*") || s.startsWith("•")) {
            s = s.substring(1).trim()
        }
        // A separator line: "| UNTUK: Muse 1" (UNTUK on its own line).
        if (s.startsWith("|")) s = s.substring(1).trim()
        return s
    }

    /**
     * Parse TUGAS lines out of a Gemini reply. Returns an empty list
     * for casual chat (no TUGAS line) — the caller must not forward
     * anything in that case.
     *
     * Line-based (not a single-line regex) so multi-line task text
     * works: lines after a TUGAS line belong to that task until the
     * next TUGAS line or the end of the reply. UNTUK may sit on the
     * same line (with or without '|') or on its own following line.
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

        for (rawLine in replyText.lines()) {
            val line = stripBullet(rawLine)
            val tugasMatch = Regex(
                """(?i)^TUGAS\s*:\s*(.*)$"""
            ).find(line)
            if (tugasMatch != null) {
                flush()
                val rest = tugasMatch.groupValues[1].trim()
                // UNTUK on the same line. Colon-less UNTUK is
                // only accepted after a '|' ("| UNTUK Muse 1") —
                // a bare "untuk" inside the task text (e.g.
                // "Hitung pacing untuk Muse 1 dan Muse 2") must
                // NOT be mistaken for the target marker.
                val untukMatch = Regex(
                    """(?i)(?:\|\s*UNTUK\s*:?\s*|UNTUK\s*:\s*)(.+?)\s*$"""
                ).find(rest)
                if (untukMatch != null) {
                    currentText = StringBuilder(
                        rest.substring(0, untukMatch.range.first).trim()
                    )
                    currentTarget = untukMatch.groupValues[1].trim()
                } else {
                    currentText = StringBuilder(rest)
                    currentTarget = null
                }
                continue
            }
            // UNTUK on its own line: the colon stays required
            // here. A colon-less "UNTUK Muse 2" on its own line
            // cannot be told apart from an Indonesian continuation
            // line starting with "untuk" ("untuk 4000, 5000 dan
            // 6961 pohon"), which must stay part of the task text.
            // Colon-less UNTUK is accepted after '|' on the same
            // line (see above) instead.
            val untukMatch = Regex("""(?i)^UNTUK\s*:\s*(.+?)\s*$""").find(line)
            if (untukMatch != null && currentText != null) {
                currentTarget = untukMatch.groupValues[1].trim()
                continue
            }
            // Continuation line of the current task (multi-line task text).
            if (currentText != null) {
                if (line.isNotBlank()) {
                    if (currentText!!.isNotEmpty()) currentText!!.append(' ')
                    currentText!!.append(line.trim())
                }
            }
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
                } else {
                    appendLine("— ${result.task.targetLabel}: GAGAL — $reply")
                }
            }
        }.trim()
    }

    /** Cap a worker reply inside the summary so one long reply cannot flood Gemini. */
    fun truncateForSummary(text: String, maxChars: Int = SUMMARY_MAX_CHARS): String {
        val clean = text.trim()
        return if (clean.length <= maxChars) clean
        else clean.take(maxChars) + "\n…(dipotong, balasan lengkap ada di chat pekerja)"
    }
}
