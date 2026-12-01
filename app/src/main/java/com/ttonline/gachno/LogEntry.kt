package com.ttonline.gachno

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Represents a single forwarded notification log entry.
 * Note: Newer fields are nullable so Gson deserialization of older v2.x JSON remains NPE-safe.
 */
data class LogEntry(
    val id: Long = generateId(),
    val appName: String,
    val packageName: String,
    val title: String,
    val content: String,
    val timestamp: Long = System.currentTimeMillis(),
    val status: Status = Status.PENDING,
    val responseCode: Int = 0,
    val errorMessage: String = "",
    val sentKeys: String? = null
) {
    companion object {
        private var counter = 0L

        @Synchronized
        private fun generateId(): Long {
            return System.currentTimeMillis() * 100 + (counter++ % 100)
        }
    }

    enum class Status {
        PENDING,
        SUCCESS,
        FAILED
    }

    fun getFormattedTime(): String {
        val sdf = SimpleDateFormat("HH:mm:ss dd/MM", Locale.getDefault())
        return sdf.format(Date(timestamp))
    }

    fun getStatusText(): String {
        return when (status) {
            Status.PENDING -> "⏳"
            Status.SUCCESS -> "✅"
            Status.FAILED -> "❌"
        }
    }
}
