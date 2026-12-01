package com.ttonline.gachno

import android.annotation.SuppressLint
import android.app.Notification
import android.content.ComponentName
import android.content.Intent
import android.os.Build
import android.os.PowerManager
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Log
import androidx.work.BackoffPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.workDataOf
import java.lang.ref.WeakReference
import java.util.concurrent.TimeUnit

/**
 * Core notification listener service optimized for banking app notifications.
 *
 * Reliability guarantees (v2.4.0):
 * 1. Immediate immutable snapshot on binder thread + async background processing
 * 2. Durable persistent sent store checked BEFORE forwarding (prevents restart duplicates)
 * 3. Active shade scan on reconnect AND every 5 minutes via ServiceWatchdog (prevents missed transactions)
 * 4. Full ACSP/FT/VPBFT/MGD extraction + safe fail-open promo filtering
 */
@Suppress("DEPRECATION")
class NotifyListenerService : NotificationListenerService() {

    companion object {
        private const val TAG = "GachNo"

        @Volatile
        var isRunning = false
            private set

        @Volatile
        var isConnected = false
            private set

        @Volatile
        private var instanceRef: WeakReference<NotifyListenerService>? = null

        private val REGEX_FT = Regex("FT\\d{5,}")
        private val REGEX_ACSP = Regex("ACSP/\\s*([A-Za-z0-9]{4,})(?:\\s+(\\d{4,}))?")
        private val REGEX_MGD = Regex("(?:Ma GD|MGD|Ma giao dich)[:\\s]+(?!ACSP\\b)([A-Za-z0-9]{6,})", RegexOption.IGNORE_CASE)
        private val REGEX_VPBFT = Regex("VPBFT(\\d{5,})")
        private val REGEX_GD = Regex("(?:So GD|GD)[:\\s]+(\\d{6,})")
        private val REGEX_HS = Regex("HS(\\d{3,})")

        private val REGEX_AMOUNT_PLUS = Regex("\\+(\\d[\\d.,]*)\\s*(?:VND|VNĐ|đ|dong)", RegexOption.IGNORE_CASE)
        private val REGEX_AMOUNT_ANY = Regex("(\\d{4,}[\\d.,]*)\\s*(?:VND|VNĐ|đ|dong)", RegexOption.IGNORE_CASE)
        private val REGEX_AMOUNT_RAW = Regex("\\+(\\d[\\d.,]{2,})")
        private val REGEX_SD = Regex("SD[:\\s]*(\\d[\\d.,]*)\\s*(?:VND|VNĐ|đ|dong)", RegexOption.IGNORE_CASE)
        private val REGEX_SEPARATOR = Regex("[.,]")

        // Fail-open financial transaction indicators — any match passes through immediately
        private val REGEX_FINANCIAL_HINT = Regex(
            "(?:\\+\\s*\\d|\\b(?:VND|VNĐ|GD|SD|TK|FT\\d{4,}|VPBFT\\d{4,}|ACSP/|HS\\d{2,})\\b|" +
                "biến\\s*động|bien\\s*dong|số\\s*dư|so\\s*du|giao\\s*dịch|giao\\s*dich|" +
                "nhận\\s*tiền|nhan\\s*tien|chuyển\\s*khoản|chuyen\\s*khoan|học\\s*phí|hoc\\s*phi|" +
                "tài\\s*khoản|tai\\s*khoan|cộng\\s*tiền|cong\\s*tien|mã\\s*gd|ma\\s*gd)",
            RegexOption.IGNORE_CASE
        )

        /**
         * Triggers a recovery scan of currently visible notifications when the listener is connected.
         * Already-delivered notifications are skipped via persistent Sent Store; any missed ones are recovered.
         */
        fun requestActiveScanIfConnected(): Boolean {
            val inst = instanceRef?.get() ?: return false
            if (!isConnected) return false
            Thread {
                try {
                    inst.scanActiveNotifications()
                } catch (e: Exception) {
                    Log.e(TAG, "Error in scheduled active scan: ${e.message}", e)
                }
            }.start()
            return true
        }
    }

    private data class NotifSnapshot(
        val packageName: String,
        val key: String,
        val id: Int,
        val tag: String?,
        val postTime: Long,
        val title: String,
        val text: String,
        val bigText: String,
        val textLines: List<String>,
        val tickerText: String?,
        val flags: Int
    )

    @Volatile
    private var _settings: SettingsManager? = null

    private fun getSettings(): SettingsManager =
        _settings ?: SettingsManager(this).also { _settings = it }

    override fun onCreate() {
        super.onCreate()
        _settings = SettingsManager(this)
        isRunning = true
        instanceRef = WeakReference(this)
        Log.d(TAG, "=== NotifyListenerService CREATED ===")
    }

    override fun onDestroy() {
        super.onDestroy()
        isRunning = false
        isConnected = false
        instanceRef = null
        Log.d(TAG, "=== NotifyListenerService DESTROYED ===")
    }

    override fun onListenerConnected() {
        super.onListenerConnected()
        isRunning = true
        isConnected = true
        instanceRef = WeakReference(this)
        Log.d(TAG, "=== Listener CONNECTED ===")

        Thread {
            try {
                Thread.sleep(2000)
                scanActiveNotifications()
            } catch (e: Exception) {
                Log.e(TAG, "Error scanning active notifications: ${e.message}", e)
            }
        }.start()
    }

    override fun onListenerDisconnected() {
        isRunning = false
        isConnected = false
        Log.w(TAG, "=== Listener DISCONNECTED - requesting rebind ===")

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            requestRebind(ComponentName(this, NotifyListenerService::class.java))
        }
    }

    private fun scanActiveNotifications() {
        val settings = getSettings()
        if (!settings.isForwardingEnabled || settings.webhookUrl.isBlank()) return
        try {
            val activeNotifs = getActiveNotifications() ?: return
            val selectedApps = settings.getSelectedApps()

            var scanned = 0
            for (sbn in activeNotifs) {
                val pkg = sbn.packageName ?: continue
                if (pkg == packageName) continue
                if (pkg == "android" || pkg == "com.android.systemui") continue
                if (selectedApps.isNotEmpty() && !selectedApps.contains(pkg)) continue

                val notification = sbn.notification ?: continue
                val extras = notification.extras ?: continue

                scanned++
                val snapshot = NotifSnapshot(
                    packageName = pkg,
                    key = sbn.key ?: "",
                    id = sbn.id,
                    tag = sbn.tag,
                    postTime = sbn.postTime,
                    title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString() ?: "",
                    text = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString() ?: "",
                    bigText = extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString() ?: "",
                    textLines = extras.getCharSequenceArray(Notification.EXTRA_TEXT_LINES)
                        ?.mapNotNull { it?.toString() }
                        ?.filter { it.isNotEmpty() }
                        ?: emptyList(),
                    tickerText = notification.tickerText?.toString(),
                    flags = notification.flags
                )
                processSnapshot(snapshot)
            }
            Log.d(TAG, "=== Scanned $scanned active notifications ===")
        } catch (e: SecurityException) {
            Log.w(TAG, "Cannot access active notifications: ${e.message}")
        } catch (e: Exception) {
            Log.e(TAG, "Error in scanActiveNotifications: ${e.message}", e)
        }
    }

    @SuppressLint("DiscouragedPrivateApi")
    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        if (sbn == null) return

        val snapshot = try {
            val notification = sbn.notification ?: return
            val extras = notification.extras ?: return
            NotifSnapshot(
                packageName = sbn.packageName ?: return,
                key = sbn.key ?: "",
                id = sbn.id,
                tag = sbn.tag,
                postTime = sbn.postTime,
                title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString() ?: "",
                text = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString() ?: "",
                bigText = extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString() ?: "",
                textLines = extras.getCharSequenceArray(Notification.EXTRA_TEXT_LINES)
                    ?.mapNotNull { it?.toString() }
                    ?.filter { it.isNotEmpty() }
                    ?: emptyList(),
                tickerText = notification.tickerText?.toString(),
                flags = notification.flags
            )
        } catch (e: Exception) {
            Log.e(TAG, "Error creating snapshot: ${e.message}", e)
            return
        }

        Log.d(TAG, ">>> NOTIF from: ${snapshot.packageName} key=${snapshot.key} textLines=${snapshot.textLines.size}")

        Thread {
            var wakeLock: PowerManager.WakeLock? = null
            try {
                val pm = getSystemService(POWER_SERVICE) as PowerManager
                wakeLock = pm.newWakeLock(
                    PowerManager.PARTIAL_WAKE_LOCK,
                    "GachNo:NotifProcessing:${snapshot.id}"
                )
                wakeLock.acquire(30_000)
                processSnapshot(snapshot)
            } catch (e: Exception) {
                Log.e(TAG, "Error processing notification: ${e.message}", e)
            } finally {
                try { if (wakeLock?.isHeld == true) wakeLock.release() } catch (_: Exception) {}
            }
        }.start()
    }

    private fun processSnapshot(snap: NotifSnapshot) {
        val settings = getSettings()
        val packageName = snap.packageName

        if (!settings.isForwardingEnabled) return
        val webhookUrl = settings.webhookUrl
        if (webhookUrl.isBlank()) return
        if (packageName == this.packageName) return
        if (packageName == "android" || packageName == "com.android.systemui") return
        if (!settings.isAppSelected(packageName)) return

        var text = snap.text
        if (snap.bigText.isNotEmpty()) {
            text = snap.bigText
        }
        if (text.isEmpty() && snap.tickerText != null) {
            text = snap.tickerText
        }

        // Handle InboxStyle multi-transaction notifications
        if (snap.textLines.isNotEmpty()) {
            for (i in snap.textLines.indices) {
                val line = snap.textLines[i]
                forwardFromSnapshot(
                    snap, packageName, snap.title, line, webhookUrl,
                    isInboxStyleLine = true, inboxLineIndex = i
                )
            }
            if (text.isNotEmpty()) {
                forwardFromSnapshot(snap, packageName, snap.title, text, webhookUrl)
            }
            return
        }

        if (snap.title.isEmpty() && text.isEmpty()) return

        // Skip empty Android group summary wrappers (e.g., "3 thông báo mới") that have no financial data
        val isGroupSummary = (snap.flags and Notification.FLAG_GROUP_SUMMARY) != 0
        if (isGroupSummary && !REGEX_FINANCIAL_HINT.containsMatchIn("${snap.title} $text")) {
            Log.d(TAG, "<<< SKIP empty group summary: '${snap.title}'")
            return
        }

        forwardFromSnapshot(snap, packageName, snap.title, text, webhookUrl)
    }

    private fun forwardFromSnapshot(
        snap: NotifSnapshot,
        packageName: String,
        title: String,
        content: String,
        webhookUrl: String,
        isInboxStyleLine: Boolean = false,
        inboxLineIndex: Int = -1
    ) {
        val settings = getSettings()
        val fullText = if (isInboxStyleLine) content else "$title $content"

        // Safe promo filter: only drops obvious non-transaction messages (ads, OTP, reminders)
        if (settings.isFilterBankPromoEnabled && !REGEX_FINANCIAL_HINT.containsMatchIn(fullText)) {
            Log.d(TAG, "<<< SKIP non-financial notification: '${fullText.take(60)}'")
            return
        }

        val transactionId = extractTransactionId(fullText)
        val webhookContent = if (!isInboxStyleLine && REGEX_AMOUNT_PLUS.find(content) == null && title.isNotBlank()) {
            "$title | $content"
        } else {
            content
        }

        val rawHash = SettingsManager.sha256Hex(webhookContent.trim())
        val combinedRawHash = if (title.isNotBlank() && webhookContent != "$title $content") {
            SettingsManager.sha256Hex("$title $webhookContent".trim())
        } else {
            rawHash
        }

        // Durable dedup keys — checked against HTTP-200-confirmed storage ONLY
        val durableKeys = buildList {
            add("RAW:$rawHash")
            if (combinedRawHash != rawHash) add("RAW:$combinedRawHash")
            if (SettingsManager.isAuthoritativeBankTxnId(transactionId)) {
                add("BANK:$transactionId")
            }
        }

        if (settings.isAlreadySent(durableKeys)) {
            Log.d(TAG, "<<< SKIP already-sent (durable store): txId=$transactionId hash=$rawHash")
            return
        }

        // Register HS alias BEFORE RAM dedup check to prevent push/SMS race
        if (transactionId != null && !transactionId.startsWith("HS_")) {
            val hsAlias = extractHsAlias(fullText)
            if (hsAlias != null) {
                val aliasKey = "TX:$hsAlias"
                val now = System.currentTimeMillis()
                val existingAlias = SettingsManager.dedupCache.putIfAbsent(aliasKey, now)
                if (existingAlias != null && (now - existingAlias) <= 5_000L) {
                    Log.w(TAG, "<<< SKIP reverse-alias EXACT: txId=$transactionId hsAlias=$hsAlias")
                    return
                }
                val prefixHit = SettingsManager.dedupCache.entries.firstOrNull { entry ->
                    if (entry.key == aliasKey) return@firstOrNull false
                    if (!entry.key.startsWith("TX:HS_")) return@firstOrNull false
                    val existTxId = entry.key.substringAfter("TX:")
                    val shorter = if (hsAlias.length <= existTxId.length) hsAlias else existTxId
                    val longer = if (hsAlias.length <= existTxId.length) existTxId else hsAlias
                    val shorterHasAmount = shorter.removePrefix("HS_").indexOf('_') >= 0
                    (now - entry.value) <= 5_000L && shorterHasAmount && (longer.startsWith(shorter + "_") || hsAlias == existTxId)
                }
                if (prefixHit != null) {
                    Log.w(TAG, "<<< SKIP reverse-alias PREFIX: txId=$transactionId hsAlias=$hsAlias")
                    return
                }
            }
        }

        val notifKey = if (inboxLineIndex >= 0) "${snap.key}:LINE:$inboxLineIndex" else snap.key
        if (settings.isDuplicate(packageName, title, content, notifKey, snap.postTime, transactionId, rawHash)) {
            return
        }

        val appName = try {
            val appInfo = packageManager.getApplicationInfo(packageName, 0)
            packageManager.getApplicationLabel(appInfo).toString()
        } catch (_: Exception) {
            packageName
        }

        val sentKeysCsv = durableKeys.joinToString(",")
        val logEntry = LogEntry(
            appName = appName,
            packageName = packageName,
            title = title,
            content = webhookContent,
            sentKeys = sentKeysCsv
        )
        settings.addLog(logEntry)

        val headersString = com.google.gson.Gson().toJson(settings.getHeadersMap())
        val constraints = androidx.work.Constraints.Builder()
            .setRequiredNetworkType(androidx.work.NetworkType.CONNECTED)
            .build()

        val safeContent = if (webhookContent.length > 4000) webhookContent.take(4000) else webhookContent
        val safeTemplate = settings.webhookParams.let { if (it.length > 2000) it.take(2000) else it }

        val workRequest = OneTimeWorkRequestBuilder<SendWorker>()
            .setConstraints(constraints)
            .setInputData(
                workDataOf(
                    SendWorker.KEY_WEBHOOK_URL to webhookUrl,
                    SendWorker.KEY_APP_NAME to appName,
                    SendWorker.KEY_PACKAGE_NAME to packageName,
                    SendWorker.KEY_TITLE to title,
                    SendWorker.KEY_CONTENT to safeContent,
                    SendWorker.KEY_DEVICE_NAME to settings.deviceName,
                    SendWorker.KEY_PARAMS_TEMPLATE to safeTemplate,
                    SendWorker.KEY_HEADERS_JSON to headersString,
                    SendWorker.KEY_LOG_ID to logEntry.id,
                    SendWorker.KEY_TIMEOUT to settings.requestTimeout.toLong(),
                    SendWorker.KEY_MAX_RETRIES to settings.retryTimes,
                    SendWorker.KEY_SENT_KEYS to sentKeysCsv,
                    SendWorker.KEY_RAW_HASH to rawHash,
                    SendWorker.KEY_TX_ID to (transactionId ?: "")
                )
            )
            .setBackoffCriteria(
                BackoffPolicy.EXPONENTIAL,
                30,
                TimeUnit.SECONDS
            )
            .build()

        val uniqueName = if (SettingsManager.isAuthoritativeBankTxnId(transactionId)) {
            "BANK_$transactionId"
        } else {
            "MSG_$rawHash"
        }
        WorkManager.getInstance(applicationContext).enqueueUniqueWork(
            uniqueName,
            ExistingWorkPolicy.KEEP,
            workRequest
        )
        Log.d(TAG, ">>> Enqueued unique work: $uniqueName (txId=$transactionId)")

        try {
            val updateIntent = Intent("com.ttonline.gachno.LOG_UPDATED")
            updateIntent.setPackage(this.packageName)
            sendBroadcast(updateIntent)
        } catch (_: Exception) {}
    }

    private fun extractTransactionId(text: String): String? {
        val vpbMatch = REGEX_VPBFT.find(text)
        if (vpbMatch != null) return "VPBFT${vpbMatch.groupValues[1]}"

        val ftMatch = REGEX_FT.find(text)
        if (ftMatch != null) return ftMatch.value

        val acspMatch = REGEX_ACSP.find(text)
        if (acspMatch != null) {
            val p1 = acspMatch.groupValues[1].uppercase()
            val p2 = acspMatch.groupValues.getOrNull(2).orEmpty().uppercase()
            return if (p2.isNotEmpty()) "ACSP_${p1}_$p2" else "ACSP_$p1"
        }

        val mgdMatch = REGEX_MGD.find(text)
        if (mgdMatch != null) return "MGD_${mgdMatch.groupValues[1].uppercase()}"

        val gdMatch = REGEX_GD.find(text)
        if (gdMatch != null) return "GD_${gdMatch.groupValues[1]}"

        val hsMatch = REGEX_HS.find(text)
        if (hsMatch != null) {
            val hsCode = hsMatch.groupValues[1]
            val amountMatch = REGEX_AMOUNT_PLUS.find(text)
                ?: REGEX_AMOUNT_ANY.find(text)
                ?: REGEX_AMOUNT_RAW.find(text)
            val amount = amountMatch?.groupValues?.get(1)?.replace(REGEX_SEPARATOR, "") ?: ""
            val sdMatch = REGEX_SD.find(text)
            val sd = sdMatch?.groupValues?.get(1)?.replace(REGEX_SEPARATOR, "") ?: ""
            return when {
                amount.isNotEmpty() && sd.isNotEmpty() -> "HS_${hsCode}_${amount}_$sd"
                amount.isNotEmpty() -> "HS_${hsCode}_$amount"
                else -> "HS_$hsCode"
            }
        }

        return null
    }

    private fun extractHsAlias(text: String): String? {
        val hsMatch = REGEX_HS.find(text) ?: return null
        val hsCode = hsMatch.groupValues[1]
        val amountMatch = REGEX_AMOUNT_PLUS.find(text)
            ?: REGEX_AMOUNT_ANY.find(text)
            ?: REGEX_AMOUNT_RAW.find(text)
        val amount = amountMatch?.groupValues?.get(1)?.replace(REGEX_SEPARATOR, "") ?: ""
        val sdMatch = REGEX_SD.find(text)
        val sd = sdMatch?.groupValues?.get(1)?.replace(REGEX_SEPARATOR, "") ?: ""
        return when {
            amount.isNotEmpty() && sd.isNotEmpty() -> "HS_${hsCode}_${amount}_$sd"
            amount.isNotEmpty() -> "HS_${hsCode}_$amount"
            else -> "HS_$hsCode"
        }
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        // No-op
    }
}
