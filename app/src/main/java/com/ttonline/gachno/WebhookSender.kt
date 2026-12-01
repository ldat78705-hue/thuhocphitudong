package com.ttonline.gachno

import android.content.Context
import android.os.PowerManager
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * Sends notification data to the configured webhook URL via HTTP POST.
 */
class WebhookSender {

    companion object {
        private const val TAG = "GachNo_Webhook"

        @Volatile
        private var sharedClient: OkHttpClient? = null

        @Volatile
        private var clientTimeout: Long = 0L

        private fun getClient(timeoutSeconds: Long): OkHttpClient {
            val safeTimeout = timeoutSeconds.coerceAtLeast(30L)
            val existing = sharedClient
            if (existing != null && clientTimeout == safeTimeout) return existing
            synchronized(this) {
                val check = sharedClient
                if (check != null && clientTimeout == safeTimeout) return check
                val client = OkHttpClient.Builder()
                    .connectTimeout(safeTimeout, TimeUnit.SECONDS)
                    .readTimeout(safeTimeout, TimeUnit.SECONDS)
                    .writeTimeout(safeTimeout, TimeUnit.SECONDS)
                    .retryOnConnectionFailure(true)
                    .build()
                sharedClient?.connectionPool?.evictAll()
                sharedClient = client
                clientTimeout = safeTimeout
                return client
            }
        }
    }

    data class WebhookResult(
        val success: Boolean,
        val responseCode: Int = 0,
        val errorMessage: String = "",
        val isPermanentClientError: Boolean = false
    )

    private fun buildBody(
        template: String,
        appName: String,
        packageName: String,
        title: String,
        content: String,
        deviceName: String,
        timestamp: String
    ): String {
        return template
            .replace("[title]", escapeJson(title))
            .replace("[content]", escapeJson(content))
            .replace("[app_name]", escapeJson(appName))
            .replace("[package_name]", escapeJson(packageName))
            .replace("[device_name]", escapeJson(deviceName))
            .replace("[timestamp]", escapeJson(timestamp))
    }

    private fun escapeJson(value: String): String {
        val sb = StringBuilder(value.length + 16)
        for (ch in value) {
            when (ch) {
                '\\' -> sb.append("\\\\")
                '"' -> sb.append("\\\"")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                '\b' -> sb.append("\\b")
                '\u000C' -> sb.append("\\f")
                else -> {
                    if (ch.code < 0x20) {
                        sb.append("\\u%04x".format(ch.code))
                    } else {
                        sb.append(ch)
                    }
                }
            }
        }
        return sb.toString()
    }

    private fun detectMediaType(headers: Map<String, String>): okhttp3.MediaType {
        val contentType = headers.entries
            .firstOrNull { it.key.equals("Content-Type", ignoreCase = true) }
            ?.value

        return try {
            (contentType ?: "application/json; charset=utf-8").toMediaType()
        } catch (_: Exception) {
            "application/json; charset=utf-8".toMediaType()
        }
    }

    suspend fun send(
        webhookUrl: String,
        appName: String,
        packageName: String,
        title: String,
        content: String,
        deviceName: String,
        context: Context? = null,
        timeoutSeconds: Long = 45L,
        paramsTemplate: String = """{"text": "[title] [content]"}""",
        headers: Map<String, String> = mapOf("Content-Type" to "application/json")
    ): WebhookResult = withContext(Dispatchers.IO) {
        if (webhookUrl.isBlank()) {
            return@withContext WebhookResult(false, 0, "Webhook URL is empty", isPermanentClientError = true)
        }

        var wakeLock: PowerManager.WakeLock? = null
        try {
            if (context != null) {
                val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
                wakeLock = pm.newWakeLock(
                    PowerManager.PARTIAL_WAKE_LOCK,
                    "GachNo::WebhookWakeLock"
                )
                wakeLock.acquire(75 * 1000L)
            }

            val client = getClient(timeoutSeconds)
            val sdf = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssXXX", Locale.getDefault())
            val timestamp = sdf.format(Date())

            val bodyStr = buildBody(paramsTemplate, appName, packageName, title, content, deviceName, timestamp)
            val mediaType = detectMediaType(headers)

            try {
                val requestBody = bodyStr.toRequestBody(mediaType)
                val requestBuilder = Request.Builder()
                    .url(webhookUrl)
                    .post(requestBody)
                    .addHeader("User-Agent", "GachNo/2.4")

                headers.forEach { (key, value) ->
                    if (!key.equals("Content-Type", ignoreCase = true)) {
                        requestBuilder.addHeader(key, value)
                    }
                }

                val request = requestBuilder.build()
                Log.d(TAG, "Sending webhook: $webhookUrl")

                client.newCall(request).execute().use { response ->
                    val code = response.code
                    val respText = try {
                        response.body?.string()?.take(200) ?: ""
                    } catch (_: Exception) {
                        ""
                    }

                    if (code in 200..299) {
                        Log.d(TAG, "Webhook success: HTTP $code")
                        return@withContext WebhookResult(true, code)
                    }

                    // 4xx config errors (except 408 timeout / 429 rate limit) will not resolve by retrying
                    val permanent = code in 400..499 && code != 408 && code != 429
                    val errDesc = if (respText.isNotBlank()) "HTTP $code: $respText" else "HTTP $code"
                    Log.w(TAG, "Webhook non-success: $errDesc (permanent=$permanent)")
                    return@withContext WebhookResult(false, code, errDesc, isPermanentClientError = permanent)
                }
            } catch (e: IllegalArgumentException) {
                val error = e.message ?: "Invalid URL"
                Log.e(TAG, "Webhook invalid request: $error")
                return@withContext WebhookResult(false, 0, error, isPermanentClientError = true)
            } catch (e: Exception) {
                val error = e.message ?: "Unknown network error"
                Log.e(TAG, "Webhook error: $error")
                return@withContext WebhookResult(false, 0, error, isPermanentClientError = false)
            }
        } finally {
            try {
                wakeLock?.let {
                    if (it.isHeld) it.release()
                }
            } catch (e: Exception) {
                Log.w(TAG, "WakeLock release error: ${e.message}")
            }
        }
    }
}
