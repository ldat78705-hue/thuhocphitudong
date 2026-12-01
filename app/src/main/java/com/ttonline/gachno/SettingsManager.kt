package com.ttonline.gachno

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

/**
 * Manages all app settings via SharedPreferences (device-protected storage),
 * in-memory short-term dedup, and persistent HTTP-200-confirmed dedup history.
 */
class SettingsManager(context: Context) {

    companion object {
        private const val TAG = "GachNo_Dedup"
        private const val PREFS_NAME = "gachno_prefs"
        private const val KEY_WEBHOOK_URL = "webhook_url"
        private const val KEY_WEBHOOK_PARAMS = "webhook_params"
        private const val KEY_WEBHOOK_HEADERS = "webhook_headers"
        private const val KEY_SELECTED_APPS = "selected_apps"
        private const val KEY_FORWARDING_ENABLED = "forwarding_enabled"
        private const val KEY_LOGS = "logs"
        private const val KEY_LANGUAGE = "language"
        private const val KEY_DEVICE_NAME = "device_name"
        private const val KEY_DUPLICATE_INTERVAL = "duplicate_interval"
        private const val KEY_RETRY_TIMES = "retry_times"
        private const val KEY_REQUEST_TIMEOUT = "request_timeout"
        private const val KEY_TIMEOUT_MIGRATED_V240 = "timeout_migrated_v240"
        private const val KEY_FILTER_BANK_PROMO = "filter_bank_promo"
        private const val KEY_SENT_DEDUP_HISTORY = "sent_dedup_history"
        // Editable test fields
        private const val KEY_TEST_APP_NAME = "test_app_name"
        private const val KEY_TEST_PACKAGE = "test_package"
        private const val KEY_TEST_TITLE = "test_title"
        private const val KEY_TEST_CONTENT = "test_content"
        // Setup wizard
        private const val KEY_SETUP_COMPLETED = "setup_completed"

        private const val MAX_LOGS = 200
        private const val MAX_SENT_HISTORY = 500
        private const val SENT_HISTORY_TTL_MS = 30L * 24 * 60 * 60 * 1000L // 30 days
        private const val DEFAULT_TIMEOUT_SECONDS = 45

        const val DEFAULT_PARAMS = """{"text": "[title] [content]"}"""

        /**
         * Known Vietnamese bank & e-wallet packages to prioritize in App Filter UI.
         */
        val KNOWN_BANK_PACKAGES = setOf(
            "com.mbmobile",                  // MB Bank
            "com.VCB",                       // Vietcombank
            "com.vnpay.bidv",                // BIDV SmartBanking
            "vn.com.techcombank.bb.app",     // Techcombank Mobile
            "com.techcombank.bb.app",        // Techcombank Business
            "mobile.acb.com.vn",             // ACB ONE
            "com.vnpay.vpbankonline",        // VPBank NEO
            "com.tpb.mb.gprsandroid",        // TPBank
            "com.vietinbank.ipay",           // VietinBank iPay
            "vn.com.sacombank.ewallet",      // Sacombank Pay
            "com.sacombank.ewallet",
            "com.msb.mbanking",              // MSB mBank
            "com.vib.myvib2",                // MyVIB 2.0
            "com.vnpay.Agribank3g",          // Agribank Plus
            "com.ocb.omni",                  // OCB OMNI
            "com.shb.mbanking",              // SHB Mobile
            "com.hdbank.app",                // HDBank
            "vn.com.seabank.mb1",            // SeABank
            "com.lpb.lienviet24h",           // LPBank
            "com.eximbank.mobile",           // Eximbank EDigi
            "com.mservice.momotransfer",     // MoMo
            "vn.com.vng.zalopay"             // ZaloPay
        )

        internal val dedupCache = ConcurrentHashMap<String, Long>(64)

        private val REGEX_AMT = Regex("\\+(\\d[\\d.,]*)\\s*(?:VND|đ|dong)", RegexOption.IGNORE_CASE)
        private val REGEX_SEP = Regex("[.,]")
        private val REGEX_SD = Regex("SD[:\\s]*(\\d[\\d.,]*)\\s*(?:VND|đ|dong)", RegexOption.IGNORE_CASE)

        private val sentLock = Any()

        fun sha256Hex(input: String): String {
            return try {
                val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
                digest.joinToString("") { "%02x".format(it) }.take(32)
            } catch (_: Exception) {
                input.hashCode().toString()
            }
        }

        /**
         * Returns true if txId represents an authoritative bank transaction reference
         * (safe for 30-day persistent dedup), as opposed to a synthetic HS_* fallback.
         */
        fun isAuthoritativeBankTxnId(txId: String?): Boolean {
            if (txId.isNullOrBlank()) return false
            return txId.startsWith("VPBFT") ||
                txId.startsWith("FT") ||
                txId.startsWith("ACSP_") ||
                txId.startsWith("MGD_") ||
                txId.startsWith("GD_")
        }
    }

    private val prefs: SharedPreferences = run {
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.N) {
            val deviceContext = context.createDeviceProtectedStorageContext()
            deviceContext.moveSharedPreferencesFrom(context, PREFS_NAME)
            deviceContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        } else {
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        }
    }
    private val gson = Gson()

    // --- Webhook URL ---
    var webhookUrl: String
        get() = prefs.getString(KEY_WEBHOOK_URL, "") ?: ""
        set(value) = prefs.edit().putString(KEY_WEBHOOK_URL, value).apply()

    // --- Webhook Params (body template with placeholders) ---
    var webhookParams: String
        get() = prefs.getString(KEY_WEBHOOK_PARAMS, DEFAULT_PARAMS) ?: DEFAULT_PARAMS
        set(value) = prefs.edit().putString(KEY_WEBHOOK_PARAMS, value).apply()

    // --- Webhook Headers (key:value pairs, one per line) ---
    var webhookHeaders: String
        get() = prefs.getString(KEY_WEBHOOK_HEADERS, "Content-Type: application/json") ?: "Content-Type: application/json"
        set(value) = prefs.edit().putString(KEY_WEBHOOK_HEADERS, value).apply()

    // --- Device Name ---
    var deviceName: String
        get() = prefs.getString(KEY_DEVICE_NAME, android.os.Build.MODEL) ?: android.os.Build.MODEL
        set(value) = prefs.edit().putString(KEY_DEVICE_NAME, value).apply()

    // --- Forwarding Toggle ---
    var isForwardingEnabled: Boolean
        get() = prefs.getBoolean(KEY_FORWARDING_ENABLED, false)
        set(value) = prefs.edit().putBoolean(KEY_FORWARDING_ENABLED, value).apply()

    // --- Bank Promo Notification Filter ---
    var isFilterBankPromoEnabled: Boolean
        get() = prefs.getBoolean(KEY_FILTER_BANK_PROMO, true)
        set(value) = prefs.edit().putBoolean(KEY_FILTER_BANK_PROMO, value).apply()

    // --- Setup Wizard ---
    var isSetupCompleted: Boolean
        get() = prefs.getBoolean(KEY_SETUP_COMPLETED, false)
        set(value) = prefs.edit().putBoolean(KEY_SETUP_COMPLETED, value).apply()

    // --- Language ---
    var language: String
        get() = prefs.getString(KEY_LANGUAGE, "vi") ?: "vi"
        set(value) = prefs.edit().putString(KEY_LANGUAGE, value).apply()

    // --- Duplicate Filter Interval (seconds for generic non-bank fallback) ---
    var duplicateInterval: Int
        get() {
            val v = prefs.getInt(KEY_DUPLICATE_INTERVAL, 5)
            if (v == 30) {
                duplicateInterval = 5
                return 5
            }
            return v
        }
        set(value) = prefs.edit().putInt(KEY_DUPLICATE_INTERVAL, value).apply()

    // --- Retry Times ---
    var retryTimes: Int
        get() = prefs.getInt(KEY_RETRY_TIMES, 8)
        set(value) = prefs.edit().putInt(KEY_RETRY_TIMES, value).apply()

    // --- Request Timeout (seconds) — synced above server SLL 30s timeout ---
    var requestTimeout: Int
        get() {
            val current = prefs.getInt(KEY_REQUEST_TIMEOUT, DEFAULT_TIMEOUT_SECONDS)
            if (!prefs.getBoolean(KEY_TIMEOUT_MIGRATED_V240, false)) {
                prefs.edit().putBoolean(KEY_TIMEOUT_MIGRATED_V240, true).apply()
                if (current <= 15) {
                    requestTimeout = DEFAULT_TIMEOUT_SECONDS
                    return DEFAULT_TIMEOUT_SECONDS
                }
            }
            return current.coerceAtLeast(30)
        }
        set(value) = prefs.edit().putInt(KEY_REQUEST_TIMEOUT, value).apply()

    // --- Editable Test Fields (saved for reuse) ---
    var testAppName: String
        get() = prefs.getString(KEY_TEST_APP_NAME, "MB Bank (Test)") ?: "MB Bank (Test)"
        set(value) = prefs.edit().putString(KEY_TEST_APP_NAME, value).apply()

    var testPackage: String
        get() = prefs.getString(KEY_TEST_PACKAGE, "com.mbmobile") ?: "com.mbmobile"
        set(value) = prefs.edit().putString(KEY_TEST_PACKAGE, value).apply()

    var testTitle: String
        get() = prefs.getString(KEY_TEST_TITLE, "Thông báo giao dịch") ?: "Thông báo giao dịch"
        set(value) = prefs.edit().putString(KEY_TEST_TITLE, value).apply()

    var testContent: String
        get() = prefs.getString(
            KEY_TEST_CONTENT,
            "TK 0123456789 +500,000 VND lúc 15:30 15/06/2026. SD: 1,200,000 VND. GachNo test."
        ) ?: ""
        set(value) = prefs.edit().putString(KEY_TEST_CONTENT, value).apply()

    // --- Selected Apps (package names) ---
    fun getSelectedApps(): Set<String> {
        val json = prefs.getString(KEY_SELECTED_APPS, "[]") ?: "[]"
        val type = object : TypeToken<Set<String>>() {}.type
        return try {
            gson.fromJson(json, type) ?: emptySet()
        } catch (_: Exception) {
            emptySet()
        }
    }

    fun setSelectedApps(apps: Set<String>) {
        prefs.edit().putString(KEY_SELECTED_APPS, gson.toJson(apps)).apply()
    }

    fun isAppSelected(packageName: String): Boolean {
        val selectedApps = getSelectedApps()
        return selectedApps.isEmpty() || selectedApps.contains(packageName)
    }

    // ==================== PERSISTENT SENT DEDUP STORE ====================

    private fun loadSentHistoryLocked(): MutableMap<String, Long> {
        val json = prefs.getString(KEY_SENT_DEDUP_HISTORY, "{}") ?: "{}"
        val type = object : TypeToken<MutableMap<String, Long>>() {}.type
        val map: MutableMap<String, Long> = try {
            gson.fromJson(json, type) ?: mutableMapOf()
        } catch (_: Exception) {
            mutableMapOf()
        }
        val cutoff = System.currentTimeMillis() - SENT_HISTORY_TTL_MS
        val iterator = map.entries.iterator()
        while (iterator.hasNext()) {
            if (iterator.next().value < cutoff) iterator.remove()
        }
        return map
    }

    private fun saveSentHistoryLocked(map: MutableMap<String, Long>) {
        if (map.size > MAX_SENT_HISTORY) {
            val toKeep = map.entries
                .sortedByDescending { it.value }
                .take(MAX_SENT_HISTORY)
            val trimmed = LinkedHashMap<String, Long>(toKeep.size)
            for (e in toKeep) trimmed[e.key] = e.value
            prefs.edit().putString(KEY_SENT_DEDUP_HISTORY, gson.toJson(trimmed)).apply()
        } else {
            prefs.edit().putString(KEY_SENT_DEDUP_HISTORY, gson.toJson(map)).apply()
        }
    }

    /**
     * Checks whether any of the durable dedup keys (`RAW:...`, `BANK:...`)
     * have ALREADY been acknowledged with HTTP 200 by the webhook server.
     * Survives app restarts, OEM kills, and Watchdog scans without ever dropping unsent items.
     */
    fun isAlreadySent(keys: List<String>): Boolean {
        if (keys.isEmpty()) return false
        synchronized(sentLock) {
            val map = loadSentHistoryLocked()
            val now = System.currentTimeMillis()
            return keys.any { key ->
                val ts = map[key]
                ts != null && (now - ts) <= SENT_HISTORY_TTL_MS
            }
        }
    }

    /**
     * Marks dedup keys as durably delivered ONLY after server returns HTTP 200..299.
     */
    fun markSentSuccess(keys: List<String>) {
        if (keys.isEmpty()) return
        synchronized(sentLock) {
            val map = loadSentHistoryLocked()
            val now = System.currentTimeMillis()
            var changed = false
            for (k in keys) {
                if (k.isNotBlank()) {
                    map[k] = now
                    changed = true
                }
            }
            if (changed) {
                saveSentHistoryLocked(map)
            }
        }
    }

    /**
     * Clears short-term in-memory dedup lock if a delivery permanently failed,
     * allowing manual retry or recovery scans to re-attempt.
     */
    fun releaseInMemoryLock(transactionId: String?, rawContentKey: String? = null) {
        if (!transactionId.isNullOrBlank()) {
            dedupCache.remove("TX:$transactionId")
        }
        if (!rawContentKey.isNullOrBlank()) {
            dedupCache.remove("RAW:$rawContentKey")
        }
    }

    // ==================== SHORT-TERM IN-MEMORY DEDUP ====================

    fun isDuplicate(
        packageName: String,
        title: String,
        content: String,
        notifKey: String,
        postTime: Long,
        transactionId: String? = null,
        rawHash: String? = null
    ): Boolean {
        val now = System.currentTimeMillis()
        val intervalMs = duplicateInterval.coerceAtLeast(1) * 1000L
        val txIntervalMs = 24 * 60 * 60 * 1000L

        // Evict only expired or oldest entries — never wipe all TX history indiscriminately
        val expiredKeys = dedupCache.entries
            .filter { entry ->
                val ttl = when {
                    entry.key.startsWith("TX:") -> {
                        val idPart = entry.key.removePrefix("TX:")
                        if (isAuthoritativeBankTxnId(idPart) || idPart.removePrefix("HS_").count { it == '_' } >= 2) txIntervalMs else 60_000L
                    }
                    entry.key.startsWith("RAW:") -> 60_000L
                    else -> intervalMs
                }
                (now - entry.value) > ttl
            }
            .map { it.key }
        expiredKeys.forEach { dedupCache.remove(it) }

        if (dedupCache.size > 1000) {
            val oldest = dedupCache.entries.sortedBy { it.value }.take(dedupCache.size - 800)
            oldest.forEach { dedupCache.remove(it.key) }
        }

        // Priority 0: Exact raw content hash in flight within short window (60s)
        if (!rawHash.isNullOrBlank()) {
            val rawCacheKey = "RAW:$rawHash"
            val existingRaw = dedupCache.putIfAbsent(rawCacheKey, now)
            if (existingRaw != null) {
                val age = now - existingRaw
                if (age <= 60_000L) {
                    Log.w(TAG, "<<< DUPLICATE in-flight by rawHash=$rawHash age=${age}ms")
                    return true
                } else {
                    dedupCache[rawCacheKey] = now
                }
            }
        }

        // Priority 1: TransactionId-based dedup (always active regardless of duplicateInterval)
        if (!transactionId.isNullOrEmpty()) {
            val txPrefix = "TX:"
            val txKey = "$txPrefix$transactionId"
            val effectiveTxTtl = if (isAuthoritativeBankTxnId(transactionId) || transactionId.removePrefix("HS_").count { it == '_' } >= 2) {
                txIntervalMs
            } else {
                60_000L
            }

            val existingTimestamp = dedupCache.putIfAbsent(txKey, now)
            if (existingTimestamp != null) {
                val age = now - existingTimestamp
                if (age <= effectiveTxTtl) {
                    Log.w(TAG, "<<< DUPLICATE by TransactionId EXACT: txId=$transactionId age=${age}ms")
                    return true
                } else {
                    dedupCache[txKey] = now
                    Log.d(TAG, ">>> Expired TX entry refreshed: $transactionId")
                    return false
                }
            }

            // Step 2: PREFIX match for FT codes (InboxStyle truncation protection)
            if (transactionId.startsWith("FT") || transactionId.startsWith("VPBFT")) {
                val prefixEntry = dedupCache.entries.firstOrNull { entry ->
                    if (entry.key == txKey) return@firstOrNull false
                    if (!entry.key.startsWith(txPrefix)) return@firstOrNull false
                    val existingTxId = entry.key.substringAfter(txPrefix)
                    if (!existingTxId.startsWith("FT") && !existingTxId.startsWith("VPBFT")) return@firstOrNull false
                    existingTxId.startsWith(transactionId) || transactionId.startsWith(existingTxId)
                }

                if (prefixEntry != null && (now - prefixEntry.value) <= txIntervalMs) {
                    Log.w(TAG, "<<< DUPLICATE by FT prefix: new=$transactionId existing=${prefixEntry.key}")
                    if (txKey.length > prefixEntry.key.length) {
                        dedupCache.remove(prefixEntry.key)
                    } else {
                        dedupCache.remove(txKey)
                    }
                    return true
                }
            }

            // Step 3: HS match (InboxStyle truncated line vs bigText)
            if (transactionId.startsWith("HS_")) {
                val hsEntry = dedupCache.entries.firstOrNull { entry ->
                    if (entry.key == txKey) return@firstOrNull false
                    if (!entry.key.startsWith(txPrefix)) return@firstOrNull false
                    val existingTxId = entry.key.substringAfter(txPrefix)
                    if (!existingTxId.startsWith("HS_")) return@firstOrNull false

                    val shorter = if (transactionId.length <= existingTxId.length) transactionId else existingTxId
                    val longer = if (transactionId.length <= existingTxId.length) existingTxId else transactionId
                    val shorterHasAmount = shorter.removePrefix("HS_").indexOf('_') >= 0
                    shorterHasAmount && (longer.startsWith(shorter + "_") || transactionId == existingTxId)
                }

                if (hsEntry != null && (now - hsEntry.value) <= effectiveTxTtl) {
                    Log.w(TAG, "<<< DUPLICATE by HS number: new=$transactionId existing=${hsEntry.key}")
                    if (txKey.length > hsEntry.key.length) {
                        dedupCache.remove(hsEntry.key)
                    } else {
                        dedupCache.remove(txKey)
                    }
                    return true
                }
            }

            return false
        }

        // If user set duplicateInterval == 0, still protect Priority 0 & 1 above, only skip generic fallback
        if (duplicateInterval <= 0) return false

        // Priority 2: Amount + time cross-app dedup (skip InboxStyle lines)
        val isInboxLine = notifKey.contains(":LINE:")
        if (!isInboxLine) {
            val amountMatch = REGEX_AMT.find(content) ?: REGEX_AMT.find(title)
            if (amountMatch != null) {
                val amountClean = amountMatch.groupValues[1].replace(REGEX_SEP, "")
                if (amountClean.length >= 4) {
                    val sdMatch = REGEX_SD.find(content) ?: REGEX_SD.find(title)
                    val sdSuffix = if (sdMatch != null) "_${sdMatch.groupValues[1].replace(REGEX_SEP, "")}" else ""
                    val amtKey = "AMT:$amountClean$sdSuffix"
                    val amtExisting = dedupCache.putIfAbsent(amtKey, now)
                    if (amtExisting != null) {
                        val age = now - amtExisting
                        if (age <= 5_000L) {
                            Log.w(TAG, "<<< DUPLICATE by amount+time: amount=$amountClean age=${age}ms")
                            return true
                        } else {
                            dedupCache[amtKey] = now
                        }
                    }
                }
            }
        }

        // Priority 3: Full string fingerprint
        val fingerprint = "$packageName|$notifKey|$title|$content|${postTime / 1000}"
        val existingTimestamp = dedupCache.putIfAbsent(fingerprint, now)
        if (existingTimestamp != null) {
            val age = now - existingTimestamp
            if (age <= intervalMs) {
                Log.w(TAG, "<<< DUPLICATE by fingerprint: pkg=$packageName age=${age}ms")
                return true
            } else {
                dedupCache[fingerprint] = now
                return false
            }
        }

        return false
    }

    /**
     * Parse webhook headers string into a Map ("Key: Value", one per line).
     */
    fun getHeadersMap(): Map<String, String> {
        val headersStr = webhookHeaders
        if (headersStr.isBlank()) return emptyMap()
        return headersStr.lines()
            .filter { it.contains(":") }
            .associate {
                val parts = it.split(":", limit = 2)
                parts[0].trim() to parts[1].trim()
            }
    }

    // --- Logs ---
    private val logLock = Any()

    fun getLogs(): MutableList<LogEntry> {
        val json = prefs.getString(KEY_LOGS, "[]") ?: "[]"
        val type = object : TypeToken<MutableList<LogEntry>>() {}.type
        return try {
            gson.fromJson(json, type) ?: mutableListOf()
        } catch (_: Exception) {
            mutableListOf()
        }
    }

    fun addLog(entry: LogEntry) = synchronized(logLock) {
        val logs = getLogs()
        logs.add(0, entry)
        while (logs.size > MAX_LOGS) {
            logs.removeAt(logs.size - 1)
        }
        prefs.edit().putString(KEY_LOGS, gson.toJson(logs)).apply()
    }

    fun updateLog(id: Long, status: LogEntry.Status, responseCode: Int = 0, errorMessage: String = "") = synchronized(logLock) {
        val logs = getLogs()
        val index = logs.indexOfFirst { it.id == id }
        if (index >= 0) {
            logs[index] = logs[index].copy(
                status = status,
                responseCode = responseCode,
                errorMessage = errorMessage
            )
            prefs.edit().putString(KEY_LOGS, gson.toJson(logs)).apply()
        }
    }

    fun clearLogs() = synchronized(logLock) {
        prefs.edit().putString(KEY_LOGS, "[]").apply()
    }

    // === Watchdog health status ===
    fun saveWatchdogStatus(listenerAlive: Boolean) {
        prefs.edit()
            .putLong("watchdog_last_check", System.currentTimeMillis())
            .putBoolean("watchdog_listener_alive", listenerAlive)
            .apply()
    }

    val watchdogLastCheck: Long
        get() = prefs.getLong("watchdog_last_check", 0)

    val watchdogListenerAlive: Boolean
        get() = prefs.getBoolean("watchdog_listener_alive", false)
}
