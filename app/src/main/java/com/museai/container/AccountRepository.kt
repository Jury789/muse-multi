package com.museai.container

import android.content.Context
import com.museai.container.ui.AccentPreset
import com.museai.container.ui.AccountStatus
import com.museai.container.ui.DailyActivityPoint
import com.museai.container.ui.MuseAccount
import com.museai.container.ui.MuseUsageQuota
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.UUID

class AccountRepository(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    // QC round 2 item 13: set when the last load found a corrupt
    // main JSON and no backup could restore it. While set,
    // saveAccounts() refuses to overwrite the main file, so a
    // Boss-only in-memory list can never wipe the workers.
    private var corruptAccountsUnrestored = false

    fun loadAccounts(): List<MuseAccount> {
        if (!prefs.contains(KEY_ACCOUNTS)) {
            val initial = listOf(
                MuseAccount(
                    id = "muse_profile_1",
                    label = "Muse 1",
                    status = AccountStatus.NEW,
                    accentId = AccentPreset.TEAL.id,
                    lastOpenedText = "Belum dibuka"
                )
            )
            val withBoss = ensureBossAccount(initial)
            saveAccounts(withBoss)
            return withBoss
        }

        val raw = prefs.getString(KEY_ACCOUNTS, null) ?: return emptyList()
        val loaded = parseAccountsJson(raw)
        if (loaded == null) {
            // Corrupt saved JSON must NOT wipe the workers: a failed
            // parse used to produce an empty list, and
            // ensureBossAccount then saved only the Boss over the
            // (corrupt) file. Keep the corrupt raw aside for manual
            // recovery, try restoring the last-good backup, and do
            // NOT save until a valid load succeeds.
            prefs.edit().putString(KEY_ACCOUNTS_CORRUPT, raw).apply()
            val restored = restoreAccountsFromBackup()
            if (restored != null) {
                // Backup held the last good list: write it back to
                // main so the next load is clean, and return it.
                val withBoss = ensureBossAccount(restored)
                corruptAccountsUnrestored = false
                saveAccounts(withBoss)
                return withBoss
            }
            corruptAccountsUnrestored = true
            return ensureBossAccount(emptyList())
        }
        // Tahap 1 — Boss: older saves (before the Boss slot) gain the
        // single Gemini Boss account on first load after the update.
        val withBoss = ensureBossAccount(loaded)
        if (withBoss.size != loaded.size) saveAccounts(withBoss)
        return withBoss
    }

    /**
     * Parse the accounts JSON. Returns null when the JSON is
     * corrupt (unparseable) — the caller must NOT treat that as
     * an empty account list. Returns an empty list for "[]".
     */
    private fun parseAccountsJson(raw: String): List<MuseAccount>? {
        return runCatching {
            val array = JSONArray(raw)
            buildList(array.length()) {
                for (i in 0 until array.length()) {
                    val obj = array.getJSONObject(i)
                    val statusName = obj.optString("status", AccountStatus.NEW.name)
                    val status = AccountStatus.entries.firstOrNull { it.name == statusName }
                        ?: AccountStatus.NEW
                    add(
                        MuseAccount(
                            id = obj.getString("id"),
                            label = obj.getString("label"),
                            status = status,
                            accentId = obj.optString("accentId", AccentPreset.TEAL.id),
                            lastOpenedText = obj.optString("lastOpenedText", "Belum dibuka"),
                            targetUrl = obj.optString("targetUrl", MuseAccount.MUSE_BASE_URL),
                            openCount = obj.optInt("openCount", 0),
                            totalSessionSeconds = obj.optLong("totalSessionSeconds", 0L),
                            lastOpenedEpochMs = obj.optLong("lastOpenedEpochMs", 0L),
                            detectedName = obj.optString("detectedName", "").takeIf { it.isNotBlank() },
                            vmState = obj.optString("vmState", "").takeIf { it.isNotBlank() },
                            vmName = obj.optString("vmName", "").takeIf { it.isNotBlank() },
                            sessionExpired = obj.optBoolean("sessionExpired", false),
                            unreadCount = obj.optInt("unreadCount", 0),
                            pendingApprovalsCount = obj.optInt("pendingApprovalsCount", 0),
                            scheduledTasks = obj.optJSONArray("scheduledTasks")?.let { arr ->
                                buildList(arr.length()) {
                                    for (j in 0 until arr.length()) {
                                        val item = arr.optString(j, "").trim()
                                        if (item.isNotEmpty()) add(item)
                                    }
                                }
                            } ?: emptyList(),
                            // Tahap 1 — Boss: also recover from the Boss id
                            // for saves written before isBoss was persisted.
                            isBoss = obj.optBoolean("isBoss", false) ||
                                obj.getString("id") == MuseAccount.BOSS_PROFILE_ID,
                            usageQuota = obj.optJSONObject("usageQuota")?.let { q ->
                                MuseUsageQuota(
                                    planName = q.optString("planName", ""),
                                    weeklyUsedPercent = if (q.has("weeklyUsedPercent") && !q.isNull("weeklyUsedPercent")) {
                                        q.optInt("weeklyUsedPercent")
                                    } else {
                                        null
                                    },
                                    weeklyResetText = q.optString("weeklyResetText", ""),
                                    additionalUsedPercent = if (q.has("additionalUsedPercent") && !q.isNull("additionalUsedPercent")) {
                                        q.optInt("additionalUsedPercent")
                                    } else {
                                        null
                                    },
                                    additionalLeftText = q.optString("additionalLeftText", ""),
                                    additionalPermanent = q.optBoolean("additionalPermanent", false),
                                    syncedAtEpochMs = q.optLong("syncedAtEpochMs", 0L),
                                    syncedAtText = q.optString("syncedAtText", "")
                                )
                            }
                        )
                    )
                }
            }
        }.getOrNull()
    }

    /**
     * QC round 2 item 13: restore the last-good accounts list from
     * the backup (written by saveAccounts() before every overwrite
     * of the main file). Returns null when there is no backup or
     * the backup itself is corrupt. Called by loadAccounts() when
     * the main JSON is corrupt, BEFORE any save overwrites it.
     */
    fun restoreAccountsFromBackup(): List<MuseAccount>? {
        val backupRaw = prefs.getString(KEY_ACCOUNTS_BACKUP, null) ?: return null
        return parseAccountsJson(backupRaw)
    }

    /**
     * Tahap 1 — Boss: exactly one Boss slot, first in the list, Gemini
     * only. Never duplicated, never a worker. Its isolated WebView
     * profile (cookies) is keyed by BOSS_PROFILE_ID, like a worker.
     */
    fun ensureBossAccount(accounts: List<MuseAccount>): List<MuseAccount> {
        if (accounts.any { it.id == MuseAccount.BOSS_PROFILE_ID }) return accounts
        val boss = MuseAccount(
            id = MuseAccount.BOSS_PROFILE_ID,
            label = "Bos — Gemini",
            status = AccountStatus.NEW,
            accentId = AccentPreset.YELLOW.id,
            lastOpenedText = "Belum dibuka",
            targetUrl = MuseAccount.GEMINI_BASE_URL,
            isBoss = true
        )
        return listOf(boss) + accounts
    }

    fun saveAccounts(accounts: List<MuseAccount>) {
        // QC round 2 item 13: if the last load was corrupt and no
        // backup could restore it, refuse to overwrite the main
        // file — the in-memory list may be Boss-only, and saving
        // it would wipe the workers for good.
        if (corruptAccountsUnrestored) return
        // Keep the last-good main JSON as the backup, so a later
        // corrupt load can restore it via restoreAccountsFromBackup().
        // Only a main file that parses cleanly is copied.
        val currentRaw = prefs.getString(KEY_ACCOUNTS, null)
        if (currentRaw != null && parseAccountsJson(currentRaw) != null) {
            prefs.edit().putString(KEY_ACCOUNTS_BACKUP, currentRaw).apply()
        }
        val array = JSONArray()
        accounts.forEach { account ->
            array.put(
                JSONObject().apply {
                    put("id", account.id)
                    put("label", account.label)
                    put("status", account.status.name)
                    put("accentId", account.accentId)
                    put("lastOpenedText", account.lastOpenedText)
                    put("targetUrl", account.targetUrl)
                    put("isBoss", account.isBoss)
                    put("openCount", account.openCount)
                    put("totalSessionSeconds", account.totalSessionSeconds)
                    put("lastOpenedEpochMs", account.lastOpenedEpochMs)
                    if (!account.detectedName.isNullOrBlank()) {
                        put("detectedName", account.detectedName)
                    }
                    if (!account.vmState.isNullOrBlank()) {
                        put("vmState", account.vmState)
                    }
                    if (!account.vmName.isNullOrBlank()) {
                        put("vmName", account.vmName)
                    }
                    put("sessionExpired", account.sessionExpired)
                    put("unreadCount", account.unreadCount)
                    put("pendingApprovalsCount", account.pendingApprovalsCount)
                    if (account.scheduledTasks.isNotEmpty()) {
                        put("scheduledTasks", JSONArray(account.scheduledTasks))
                    }
                    account.usageQuota?.let { quota ->
                        put(
                            "usageQuota",
                            JSONObject().apply {
                                put("planName", quota.planName)
                                if (quota.weeklyUsedPercent != null) {
                                    put("weeklyUsedPercent", quota.weeklyUsedPercent)
                                }
                                put("weeklyResetText", quota.weeklyResetText)
                                if (quota.additionalUsedPercent != null) {
                                    put("additionalUsedPercent", quota.additionalUsedPercent)
                                }
                                put("additionalLeftText", quota.additionalLeftText)
                                put("additionalPermanent", quota.additionalPermanent)
                                put("syncedAtEpochMs", quota.syncedAtEpochMs)
                                put("syncedAtText", quota.syncedAtText)
                            }
                        )
                    }
                }
            )
        }
        prefs.edit().putString(KEY_ACCOUNTS, array.toString()).apply()
    }

    fun recordDailyOpen() {
        val keyFormat = SimpleDateFormat("yyyy-MM-dd", Locale.US)
        val todayKey = keyFormat.format(Date())
        val map = loadDailyMap().toMutableMap()
        map[todayKey] = (map[todayKey] ?: 0) + 1

        // Retain last 14 days only
        val validKeys = recentDayKeys(14).toSet()
        val trimmed = JSONObject()
        map.filterKeys { it in validKeys }.forEach { (k, v) -> trimmed.put(k, v) }
        prefs.edit().putString(KEY_DAILY_OPENS, trimmed.toString()).apply()
    }

    fun loadRecentDailyActivity(days: Int = 7): List<DailyActivityPoint> {
        val map = loadDailyMap()
        val keyFormat = SimpleDateFormat("yyyy-MM-dd", Locale.US)
        val labelFormat = SimpleDateFormat("EE", Locale("id", "ID"))
        val cal = Calendar.getInstance()
        cal.add(Calendar.DAY_OF_YEAR, -(days - 1))

        return buildList(days) {
            repeat(days) {
                val date = cal.time
                val key = keyFormat.format(date)
                val label = labelFormat.format(date).replace(".", "").take(3)
                add(DailyActivityPoint(dayLabel = label, count = map[key] ?: 0))
                cal.add(Calendar.DAY_OF_YEAR, 1)
            }
        }
    }

    private fun loadDailyMap(): Map<String, Int> {
        val raw = prefs.getString(KEY_DAILY_OPENS, null) ?: return emptyMap()
        return runCatching {
            val obj = JSONObject(raw)
            buildMap {
                val keys = obj.keys()
                while (keys.hasNext()) {
                    val key = keys.next()
                    put(key, obj.optInt(key, 0))
                }
            }
        }.getOrDefault(emptyMap())
    }

    private fun recentDayKeys(days: Int): List<String> {
        val keyFormat = SimpleDateFormat("yyyy-MM-dd", Locale.US)
        val cal = Calendar.getInstance()
        cal.add(Calendar.DAY_OF_YEAR, -(days - 1))
        return buildList(days) {
            repeat(days) {
                add(keyFormat.format(cal.time))
                cal.add(Calendar.DAY_OF_YEAR, 1)
            }
        }
    }

    fun nextSuggestedLabel(accounts: List<MuseAccount>): String {
        val existing = accounts.map { it.label.trim().lowercase(Locale.ROOT) }.toSet()
        var index = 1
        while (existing.contains("muse $index")) {
            index++
        }
        return "Muse $index"
    }

    fun newProfileId(): String =
        "muse_${UUID.randomUUID().toString().replace("-", "").take(12)}"

    fun formatOpenedTimestamp(): String {
        val formatter = SimpleDateFormat("dd MMM, HH:mm", Locale("id", "ID"))
        return "Dibuka ${formatter.format(Date())}"
    }

    fun formatSyncTimestamp(): String {
        val formatter = SimpleDateFormat("dd MMM, HH:mm", Locale("id", "ID"))
        return formatter.format(Date())
    }

    companion object {
        private const val PREFS_NAME = "muse_multi_accounts"
        private const val KEY_ACCOUNTS = "accounts_json"
        // Last-good copy of the main file (written by saveAccounts()
        // before every overwrite). Restored by
        // restoreAccountsFromBackup() when the main file is corrupt.
        private const val KEY_ACCOUNTS_BACKUP = "accounts_json_backup_corrupt"
        // Corrupt main file, kept aside for manual recovery.
        private const val KEY_ACCOUNTS_CORRUPT = "accounts_json_corrupt"
        private const val KEY_DAILY_OPENS = "daily_opens_json"
    }
}
