package com.ttonline.gachno

import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters

/**
 * WorkManager worker that sends webhook in background.
 * Marks durable sent keys ONLY on HTTP 200..299 and retries transient errors with bounded backoff.
 */
class SendWorker(
    context: Context,
    params: WorkerParameters
) : CoroutineWorker(context, params) {

    companion object {
        private const val TAG = "GachNo_Worker"
        const val KEY_WEBHOOK_URL = "webhook_url"
        const val KEY_APP_NAME = "app_name"
        const val KEY_PACKAGE_NAME = "package_name"
        const val KEY_TITLE = "title"
        const val KEY_CONTENT = "content"
        const val KEY_DEVICE_NAME = "device_name"
        const val KEY_PARAMS_TEMPLATE = "params_template"
        const val KEY_HEADERS_JSON = "headers_json"
        const val KEY_LOG_ID = "log_id"
        const val KEY_TIMEOUT = "timeout"
        const val KEY_MAX_RETRIES = "max_retries"
        const val KEY_SENT_KEYS = "sent_keys"
        const val KEY_RAW_HASH = "raw_hash"
        const val KEY_TX_ID = "tx_id"
    }

    override suspend fun doWork(): Result {
        val webhookUrl = inputData.getString(KEY_WEBHOOK_URL) ?: return Result.failure()
        val appName = inputData.getString(KEY_APP_NAME) ?: ""
        val packageName = inputData.getString(KEY_PACKAGE_NAME) ?: ""
        val title = inputData.getString(KEY_TITLE) ?: ""
        val content = inputData.getString(KEY_CONTENT) ?: ""
        val deviceName = inputData.getString(KEY_DEVICE_NAME) ?: ""
        val paramsTemplate = inputData.getString(KEY_PARAMS_TEMPLATE) ?: ""
        val headersJson = inputData.getString(KEY_HEADERS_JSON) ?: ""
        val logId = inputData.getLong(KEY_LOG_ID, 0L)
        val timeout = inputData.getLong(KEY_TIMEOUT, 45L).coerceAtLeast(30L)
        val maxRetries = inputData.getInt(KEY_MAX_RETRIES, 8).coerceIn(3, 12)
        val sentKeysCsv = inputData.getString(KEY_SENT_KEYS) ?: ""
        val rawHash = inputData.getString(KEY_RAW_HASH)
        val txId = inputData.getString(KEY_TX_ID)

        Log.d(TAG, "SendWorker executing for: $appName [$packageName] attempt=${runAttemptCount + 1}")

        val settings = SettingsManager(applicationContext)

        val headers = try {
            if (headersJson.isNotEmpty()) {
                val type = object : com.google.gson.reflect.TypeToken<Map<String, String>>() {}.type
                com.google.gson.Gson().fromJson<Map<String, String>>(headersJson, type) ?: settings.getHeadersMap()
            } else {
                settings.getHeadersMap()
            }
        } catch (_: Exception) {
            settings.getHeadersMap()
        }

        val sender = WebhookSender()
        val result = sender.send(
            webhookUrl = webhookUrl,
            appName = appName,
            packageName = packageName,
            title = title,
            content = content,
            deviceName = deviceName,
            context = applicationContext,
            timeoutSeconds = timeout,
            paramsTemplate = paramsTemplate,
            headers = headers
        )

        val sentKeys = sentKeysCsv.split(",").filter { it.isNotBlank() }

        if (result.success) {
            settings.markSentSuccess(sentKeys)
            settings.updateLog(logId, LogEntry.Status.SUCCESS, result.responseCode)
            Log.d(TAG, "Webhook sent successfully: HTTP ${result.responseCode}")
            notifyLogUpdated()
            return Result.success()
        }

        // Permanent 4xx config error -> don't loop forever
        if (result.isPermanentClientError) {
            settings.releaseInMemoryLock(txId, rawHash)
            settings.updateLog(logId, LogEntry.Status.FAILED, result.responseCode, result.errorMessage)
            Log.e(TAG, "Webhook permanent failure (${result.responseCode}): ${result.errorMessage}")
            notifyLogUpdated()
            return Result.failure()
        }

        // Transient error (network/timeout/5xx) -> retry up to maxRetries (~2-4 hours exponential backoff)
        if (runAttemptCount < maxRetries) {
            settings.updateLog(
                logId,
                LogEntry.Status.PENDING,
                result.responseCode,
                "Thử lại (${runAttemptCount + 1}/$maxRetries): ${result.errorMessage}"
            )
            Log.w(TAG, "Transient failure (${result.errorMessage}), scheduling retry ${runAttemptCount + 1}/$maxRetries")
            notifyLogUpdated()
            return Result.retry()
        }

        // Exhausted automated retries: mark FAILED cleanly and unlock RAM so user or Watchdog can retry manually/later
        settings.releaseInMemoryLock(txId, rawHash)
        settings.updateLog(logId, LogEntry.Status.FAILED, result.responseCode, result.errorMessage)
        Log.e(TAG, "Webhook exhausted $maxRetries retries: ${result.errorMessage}")
        notifyLogUpdated()
        return Result.failure()
    }

    private fun notifyLogUpdated() {
        try {
            val updateIntent = Intent("com.ttonline.gachno.LOG_UPDATED")
            updateIntent.setPackage(applicationContext.packageName)
            applicationContext.sendBroadcast(updateIntent)
        } catch (_: Exception) {}
    }
}
