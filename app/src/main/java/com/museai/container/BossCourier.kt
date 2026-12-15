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
    val deterministicFailure: Boolean = false,
    /**
     * QC1-4: the send may have landed but no worker reply
     * was received (ambiguous send, cancel before the
     * wait, renderer death, still generating past the
     * wait). Such a result is "delivered" for queue
     * clearing, but its text is an app note, never code —
     * it must never be chained as a handoff payload.
     */
    val ambiguousSend: Boolean = false,
    /**
     * QC1-4: courier run that produced this result
     * (0 = legacy/unknown). A handoff only chains a
     * result from the SAME run, so a stashed result from
     * an older project can never leak into a render task.
     */
    val runId: Long = 0L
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

    /**
     * QC1-3: canonical reply text, native side. The page
     * JS extracts reply text with ONE layout-independent
     * walker (DoorKnockJs dkCanonicalText) on every path —
     * observer emit, native snapshot, door-knock snapshot,
     * last-reply read — instead of innerText on the hosted
     * page vs textContent when detached, which produced
     * different hashes/identities for the same reply and
     * re-queued verdicts after a clear. This mild native
     * normalisation (line endings, nbsp, trailing spaces)
     * is applied on top so any residual extraction variant
     * hashes identically. Code indentation is preserved:
     * lines are never trimmed on the left and inner
     * spacing is untouched. QC2 M2: blank-line runs are
     * NOT collapsed here — the page walker already
     * collapses non-PRE blanks, so a 3+ newline run in
     * page text is PRE code blank lines, and collapsing
     * it native-side would re-break the code (and split
     * the page/native evidence hash).
     */
    fun canonicalReplyText(text: String): String =
        text.replace("\r\n", "\n")
            .replace('\r', '\n')
            .replace('\u00A0', ' ')
            .lines()
            .joinToString("\n") { it.trimEnd() }
            .trim()

    /** Outcome of a handoff decision, for panel/log/summary. */
    data class HandoffResult(
        /** Effective task text to send. */
        val text: String,
        /** True when a Muse 1 payload was appended. */
        val chained: Boolean,
        /** True when the payload had to be cut to fit. */
        val truncated: Boolean,
        /** Chars of the source result before any cut. */
        val sourceChars: Int,
        /** Chars of payload actually appended. */
        val includedChars: Int,
        /**
         * Machine-readable reason: CHAINED, CHAINED_TRUNCATED,
         * NOT_RENDER_TASK, NO_MUSE1_THIS_RUN.
         */
        val reason: String,
        /** Human warning for panel/log/Gemini, or "". */
        val warning: String
    )

    /**
     * 1.4.1-bos fair division chaining, QC1-4 hardened:
     * Muse 2's render-only task needs Muse 1's complete
     * HTML code, but Gemini wrote both tasks before Muse 1
     * replied, so the code cannot be inside Muse 2's task
     * text. The courier appends Muse 1's result — ONLY
     * Muse 1, ONLY from this same run ([currentRunId]),
     * ONLY a real delivered reply (never an ambiguous-send
     * note, never a stashed older project, never Muse 2's
     * own earlier result attached to a Muse 1 revision).
     * Ordinary tasks are sent exactly as Gemini wrote them.
     *
     * Size: the whole effective task is bounded by
     * [MAX_CHAINED_TASK_CHARS]. An over-long Muse 1 reply
     * first shrinks to its code block / HTML document; if
     * it still does not fit, the cut is explicit — a
     * warning marker in the task text telling Muse 2 the
     * code is incomplete, plus [HandoffResult.warning] for
     * the panel, the courier log and the Gemini summary.
     * Head+tail truncation is never applied silently to
     * HTML again (it produced broken code with no signal).
     */
    /**
     * True for a Muse 2 render task asking for Muse 1
     * code. QC2 minor: paraphrase-tolerant (Gemini does
     * not always use the template wording), but ONLY for
     * Muse 2 — a Muse 1 task mentioning render/code is
     * never a handoff target. Needs BOTH a render verb
     * and a Muse 1 code reference, so an ordinary Muse 2
     * task that merely mentions rendering its own work
     * does not chain.
     */
    fun isRenderHandoffTask(task: CourierTask): Boolean {
        if (normalizeLabel(task.targetLabel) != "muse2") {
            return false
        }
        val lower = task.taskText.lowercase()
        val renderVerb = lower.contains("me-render") ||
            lower.contains("merender") ||
            lower.contains("render saja") ||
            lower.contains("renderkan") ||
            lower.contains("render kode") ||
            lower.contains("render html") ||
            lower.contains("render animasi") ||
            lower.contains("jadikan mp4") ||
            lower.contains("jadi mp4") ||
            lower.contains("ekspor mp4") ||
            lower.contains("export mp4") ||
            lower.contains("render ke mp4") ||
            lower.contains("render menjadi")
        val muse1CodeRef = lower.contains("muse 1") ||
            lower.contains("muse1")
        val codeRef = lower.contains("kode") ||
            lower.contains("html") ||
            lower.contains("hasil muse")
        return renderVerb && muse1CodeRef && codeRef
    }

    /**
     * QC2 M3: chars of embedded code that count as "the
     * code is already in the task". A complete HTML
     * animation is far longer than this; a short example
     * snippet Gemini included for reference is not.
     */
    const val EMBEDDED_CODE_MIN_CHARS = 1200

    /**
     * True when the task text itself already carries the
     * complete code (long fenced block or HTML document
     * span) — the legitimate REVISI shape where Gemini
     * pastes Muse 1's HTML into the single Muse 2
     * revision task (BossTemplates QC instruction). Such
     * a task must not be rejected as NO_MUSE1_THIS_RUN.
     *
     * QC3 M-1: length alone is not code. The template
     * render task carries the final naskah/storyboard for
     * sync-checking, often fenced and >= 1200 chars; that
     * prose used to count as "embedded code" and silently
     * blocked chaining Muse 1's real code from this run.
     * A candidate only counts when it also LOOKS like
     * HTML/code ([looksLikeCode]). Every candidate is
     * checked (all fenced blocks plus the unfenced HTML
     * span), so a small example fence can no longer hide
     * a large unfenced HTML document behind it.
     */
    fun hasEmbeddedCode(taskText: String): Boolean =
        codePayloadCandidates(taskText).any { payload ->
            payload.length >= EMBEDDED_CODE_MIN_CHARS &&
                looksLikeCode(payload)
        }

    /**
     * QC3 M-1: does this payload look like HTML/code, as
     * opposed to naskah/storyboard prose? Needs two
     * independent code signals (tags, JS keywords, DOM/
     * canvas APIs, code punctuation, CSS rules), or one
     * unmistakable HTML document marker pair. Prose with
     * dialogue, timestamps and colons hits at most one.
     */
    private fun looksLikeCode(payload: String): Boolean {
        val lower = payload.lowercase()
        // Unmistakable HTML document shape.
        if ((lower.contains("<!doctype html") ||
                lower.contains("<html")) &&
            lower.contains("</html>")
        ) {
            return true
        }
        var signals = 0
        // Several HTML tags (open or close).
        if (Regex("""</?[a-z][a-z0-9-]*(\s[^>]*)?>""")
                .findAll(lower).count() >= 3
        ) {
            signals++
        }
        // JS declarations / functions, more than a mention.
        if (Regex(
                """\b(function|const|let|var|return|class)\b"""
            ).findAll(lower).count() >= 2
        ) {
            signals++
        }
        // DOM / canvas / animation APIs or arrow functions.
        if (lower.contains("document.") ||
            lower.contains("window.") ||
            lower.contains("getcontext") ||
            lower.contains("requestanimationframe") ||
            lower.contains("addeventlistener") ||
            payload.contains("=>")
        ) {
            signals++
        }
        // Lines ending like code statements/blocks.
        if (payload.lines().count { line ->
                val trimmed = line.trimEnd()
                trimmed.endsWith(";") ||
                    trimmed.endsWith("{") ||
                    trimmed.endsWith("}")
            } >= 3
        ) {
            signals++
        }
        // CSS rule shape: selector { prop: value; } or
        // several known properties.
        if (Regex("""[.#][\w-]+\s*\{""").containsMatchIn(payload) ||
            Regex(
                """\b(width|height|background|color|""" +
                    """font-size|position|margin|padding)\s*:"""
            ).findAll(lower).count() >= 2
        ) {
            signals++
        }
        return signals >= 2
    }

    /**
     * QC2 M3: hard bound for EVERY effective task text,
     * whatever path produced it (plain 70k task, embedded
     * code, chained payload + notes). Over-long text is
     * cut with an explicit marker, never silently.
     */
    private fun boundTaskText(
        text: String,
        marker: String
    ): Pair<String, Boolean> {
        if (text.length <= MAX_CHAINED_TASK_CHARS) {
            return text to false
        }
        val keep = (MAX_CHAINED_TASK_CHARS -
            marker.length).coerceAtLeast(0)
        return text.take(keep) + marker to true
    }

    private val TASK_TRUNCATED_MARKER =
        "\n\n⚠ TUGAS TERPOTONG OLEH KURIR: isi tugas " +
            "asli melebihi batas kirim " +
            "$MAX_CHAINED_TASK_CHARS karakter dan " +
            "dipotong di sini. Bagian yang hilang TIDAK " +
            "ikut — laporkan ke Gemini bahwa tugas " +
            "terpotong dan minta dipecah lebih kecil."

    /**
     * QC1 minor: Muse 1 before Muse 2. When one queue
     * holds both a Muse 1 task and a Muse 2 render-handoff
     * task, Muse 1 runs first (stable within each group),
     * whatever order Gemini wrote — otherwise the render
     * task can never receive the code from this run.
     * Queues without that pair keep Gemini's order exactly.
     */
    fun orderTasksForHandoff(
        tasks: List<CourierTask>
    ): List<CourierTask> {
        val hasRender = tasks.any { isRenderHandoffTask(it) }
        val hasMuse1 = tasks.any {
            normalizeLabel(it.targetLabel) == "muse1"
        }
        if (!hasRender || !hasMuse1) return tasks
        return tasks.sortedBy { task ->
            when {
                normalizeLabel(task.targetLabel) == "muse1" -> 0
                isRenderHandoffTask(task) -> 2
                else -> 1
            }
        }
    }

    fun chainedHandoff(
        task: CourierTask,
        priorResults: List<CourierResult>,
        currentRunId: Long = 0L
    ): HandoffResult {
        if (!isRenderHandoffTask(task)) {
            // QC2 M3: even a plain task is hard-bounded;
            // a 70k Gemini task used to sail past 65k.
            val (bounded, wasCut) = boundTaskText(
                task.taskText, TASK_TRUNCATED_MARKER
            )
            return HandoffResult(
                text = bounded,
                chained = false,
                truncated = wasCut,
                sourceChars = task.taskText.length,
                includedChars = bounded.length,
                reason = if (wasCut) {
                    "NOT_RENDER_TASK_TRUNCATED"
                } else {
                    "NOT_RENDER_TASK"
                },
                warning = if (wasCut) {
                    "Tugas ${task.targetLabel} terpotong " +
                        "kurir: asli " +
                        "${task.taskText.length} karakter, " +
                        "batas total " +
                        "$MAX_CHAINED_TASK_CHARS."
                } else {
                    ""
                }
            )
        }
        // QC3 M-1: this run's Muse 1 source wins first.
        // The template render task legitimately carries
        // the naskah/storyboard (often a long fence), and
        // checking "embedded code" before the source let
        // that prose silently block chaining. Embedded
        // code is only consulted below, when there is NO
        // Muse 1 source from this run.
        val source = priorResults.lastOrNull { result ->
            result.delivered &&
                !result.ambiguousSend &&
                result.resultText.isNotBlank() &&
                normalizeLabel(result.task.targetLabel) ==
                "muse1" &&
                // Same run only. runId 0 = legacy result;
                // it only chains when the caller also has
                // no run id (unit tests / old stash shape),
                // never into a numbered live run.
                result.runId == currentRunId
        }
        if (source == null) {
            if (hasEmbeddedCode(task.taskText)) {
                // QC2 M3 + QC3 M-1: legitimate revision
                // shape — no Muse 1 result this run, but
                // Gemini pasted the complete HTML/code
                // into this Muse 2 task itself. No
                // warning, no duplicate payload appended.
                // Still hard-bounded with explicit marker.
                val (bounded, wasCut) = boundTaskText(
                    task.taskText, TASK_TRUNCATED_MARKER
                )
                return HandoffResult(
                    text = bounded,
                    chained = false,
                    truncated = wasCut,
                    sourceChars = task.taskText.length,
                    includedChars = bounded.length,
                    reason = if (wasCut) {
                        "EMBEDDED_CODE_TRUNCATED"
                    } else {
                        "EMBEDDED_CODE"
                    },
                    warning = if (wasCut) {
                        "Tugas render Muse 2 berisi kode " +
                            "tertanam tapi terpotong kurir: " +
                            "asli ${task.taskText.length} " +
                            "karakter, batas total " +
                            "$MAX_CHAINED_TASK_CHARS. Muse 2 " +
                            "diinstruksikan melapor, bukan " +
                            "render kode rusak."
                    } else {
                        ""
                    }
                )
            }
            val warning = "Tugas render Muse 2 tidak " +
                "mendapat kode Muse 1 dari run ini " +
                "(Muse 1 belum jalan di run ini, hasilnya " +
                "ambigu, atau urutan tugas terbalik). " +
                "Muse 2 harus melaporkan kode tidak ada, " +
                "bukan ngoding sendiri."
            val (bounded, wasCut) = boundTaskText(
                task.taskText +
                    "\n\nCATATAN KURIR: " + warning,
                TASK_TRUNCATED_MARKER
            )
            return HandoffResult(
                text = bounded,
                chained = false,
                truncated = wasCut,
                sourceChars = task.taskText.length,
                includedChars = bounded.length,
                reason = "NO_MUSE1_THIS_RUN",
                warning = warning
            )
        }
        val header = "\n\nKODE/HASIL DARI MUSE 1 RUN INI " +
            "(diteruskan kurir, ini bahan render kamu; " +
            "pakai persis, jangan ngoding ulang):\n"
        val budget = (MAX_CHAINED_TASK_CHARS -
            task.taskText.length - header.length)
            .coerceAtLeast(0)
        val full = source.resultText.trim()
        var payload = full
        var extracted = false
        if (payload.length > budget) {
            extractCodePayload(full)?.let { code ->
                if (code.length < payload.length) {
                    payload = code
                    extracted = true
                }
            }
        }
        var truncated = false
        var marker = ""
        if (payload.length > budget) {
            truncated = true
            marker = "\n\n⚠ KODE TERPOTONG OLEH KURIR: " +
                "hasil Muse 1 asli ${full.length} karakter, " +
                "yang diteruskan hanya sebagian karena " +
                "batas kirim. Kode ini TIDAK UTUH — jangan " +
                "render, laporkan ke Gemini bahwa kode " +
                "Muse 1 terpotong dan minta tugas kode " +
                "dipecah lebih kecil."
            val keep = (budget - marker.length)
                .coerceAtLeast(0)
            payload = payload.take(keep)
        }
        var extractNote = if (extracted && !truncated) {
            "\n\nCATATAN KURIR: balasan Muse 1 terlalu " +
                "panjang untuk diteruskan utuh; yang " +
                "diteruskan hanya blok kodenya " +
                "(${payload.length} dari ${full.length} " +
                "karakter). Storyboard/teks lain Muse 1 " +
                "tidak ikut."
        } else {
            ""
        }
        // QC2 M3: the extract note itself counts toward
        // the 65k total. Never shave the code tail to fit
        // a note (silent code damage): drop the note
        // instead — the panel/summary warning still tells
        // Gemini only the code block was forwarded.
        val totalWithNote = task.taskText.length +
            header.length + payload.length +
            marker.length + extractNote.length
        if (totalWithNote > MAX_CHAINED_TASK_CHARS) {
            extractNote = ""
        }
        // QC3 B1: bound FIRST — the warning below reads
        // boundCut, which used to be declared after the
        // warning (compile error). Warning precedence is
        // unchanged: payload truncation (code incomplete)
        // outranks a total-bound cut, which outranks the
        // extracted-code-block note.
        val (boundedText, boundCut) = boundTaskText(
            task.taskText + header + payload +
                marker + extractNote,
            TASK_TRUNCATED_MARKER
        )
        val warning = when {
            truncated -> "Kode Muse 1 terpotong saat " +
                "diteruskan ke Muse 2 (asli " +
                "${full.length} karakter, batas total " +
                "$MAX_CHAINED_TASK_CHARS). Muse 2 " +
                "diinstruksikan melapor, bukan render " +
                "kode rusak."
            boundCut -> "Tugas render Muse 2 terpotong " +
                "kurir pada batas total " +
                "$MAX_CHAINED_TASK_CHARS karakter."
            extracted -> "Balasan Muse 1 diteruskan ke " +
                "Muse 2 hanya blok kodenya " +
                "(${payload.length}/${full.length} " +
                "karakter) supaya muat batas kirim."
            else -> ""
        }
        return HandoffResult(
            text = boundedText,
            chained = true,
            truncated = truncated || boundCut,
            sourceChars = full.length,
            includedChars = payload.length,
            reason = if (truncated || boundCut) {
                "CHAINED_TRUNCATED"
            } else {
                "CHAINED"
            },
            warning = warning
        )
    }

    /**
     * Every code-payload candidate in [text]: each fenced
     * block plus the unfenced HTML document span, if any.
     * QC3 M-1: candidates are collected side by side —
     * the old fenced-first extraction let a small example
     * fence hide a large unfenced HTML document, and let
     * a long fenced storyboard pose as the code payload.
     */
    private fun codePayloadCandidates(
        text: String
    ): List<String> {
        val candidates = Regex(
            "```[a-zA-Z0-9_-]*\\n(.*?)```",
            RegexOption.DOT_MATCHES_ALL
        ).findAll(text)
            .map { it.groupValues[1].trim() }
            .filter { it.isNotBlank() }
            .toMutableList()
        val lower = text.lowercase()
        val start = lower.indexOf("<!doctype html")
            .takeIf { it >= 0 } ?: lower.indexOf("<html")
        if (start >= 0) {
            val end = lower.lastIndexOf("</html>")
            if (end > start) {
                candidates += text.substring(
                    start, end + 7
                ).trim()
            }
        }
        return candidates
    }

    /**
     * Payload used to shrink an over-long Muse 1 reply
     * before any explicit truncation: the largest
     * candidate that looks like code, else the largest
     * candidate at all (legacy behaviour for replies
     * whose code shape the heuristic does not recognise),
     * else null.
     */
    private fun extractCodePayload(text: String): String? {
        val candidates = codePayloadCandidates(text)
        return candidates
            .filter { looksLikeCode(it) }
            .maxByOrNull { it.length }
            ?: candidates.maxByOrNull { it.length }
    }

    /** String-only wrapper kept for existing callers/tests. */
    fun chainedTaskText(
        task: CourierTask,
        priorResults: List<CourierResult>,
        currentRunId: Long = 0L
    ): String = chainedHandoff(
        task, priorResults, currentRunId
    ).text

    /** Cap for one chained handoff payload in a task send. */
    const val MAX_HANDOFF_CHARS = 60_000

    /**
     * QC1-4 total bound: task text + header + payload +
     * markers never exceed this, however long Gemini's
     * task or Muse 1's reply is.
     */
    const val MAX_CHAINED_TASK_CHARS = 65_000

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
    fun buildSummary(
        results: List<CourierResult>,
        warnings: List<String> = emptyList()
    ): String {
        if (results.isEmpty() && warnings.isEmpty()) {
            return "Tidak ada tugas yang dijalankan."
        }
        return buildString {
            appendLine("Hasil dari para pekerja:")
            // QC1-4: handoff problems (truncated code,
            // missing Muse 1 result) are told to Gemini
            // explicitly, never left for it to guess from
            // a broken render.
            warnings.filter { it.isNotBlank() }
                .distinct()
                .forEach { warning ->
                    appendLine()
                    appendLine("⚠ CATATAN KURIR: $warning")
                }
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
