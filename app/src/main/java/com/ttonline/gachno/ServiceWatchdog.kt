package com.ttonline.gachno

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.SystemClock
import android.util.Log

/**
 * Watchdog that runs every 5 minutes via AlarmManager exact alarms:
 * 1. Verifies NotifyListenerService is genuinely bound & connected
 * 2. Restarts ForegroundService (re-binding listener) if disconnected
 * 3. Triggers an active notification shade scan to recover any missed transaction
 */
class ServiceWatchdog : BroadcastReceiver() {

    companion object {
        private const val TAG = "GachNo_Watchdog"
        private const val ACTION_WATCHDOG = "com.ttonline.gachno.WATCHDOG_CHECK"
        private const val INTERVAL_MS = 5 * 60 * 1000L
        private const val REQUEST_CODE = 9999

        fun schedule(context: Context) {
            val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
            val intent = Intent(context, ServiceWatchdog::class.java).apply {
                action = ACTION_WATCHDOG
            }
            val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            } else {
                PendingIntent.FLAG_UPDATE_CURRENT
            }
            val pi = PendingIntent.getBroadcast(context, REQUEST_CODE, intent, flags)
            val triggerAt = SystemClock.elapsedRealtime() + INTERVAL_MS

            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    am.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pi)
                } else {
                    am.setExact(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pi)
                }
            } catch (e: SecurityException) {
                Log.w(TAG, "Exact alarm denied, falling back to inexact: ${e.message}")
                am.set(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pi)
            }
        }

        fun cancel(context: Context) {
            val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
            val intent = Intent(context, ServiceWatchdog::class.java).apply {
                action = ACTION_WATCHDOG
            }
            val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            } else {
                PendingIntent.FLAG_UPDATE_CURRENT
            }
            val pi = PendingIntent.getBroadcast(context, REQUEST_CODE, intent, flags)
            am.cancel(pi)
        }
    }

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION_WATCHDOG) return

        try {
            val settings = SettingsManager(context)
            if (!settings.isForwardingEnabled) return

            val scanTriggered = NotifyListenerService.requestActiveScanIfConnected()
            val listenerAlive = NotifyListenerService.isConnected && scanTriggered
            settings.saveWatchdogStatus(listenerAlive)

            if (!listenerAlive) {
                Log.w(TAG, "Listener disconnected or unresponsive — restarting ForegroundService")
                ForegroundService.start(context)
            } else {
                Log.d(TAG, "Watchdog OK — active shade scan triggered")
            }

            try {
                val statusIntent = Intent("com.ttonline.gachno.LOG_UPDATED")
                statusIntent.setPackage(context.packageName)
                context.sendBroadcast(statusIntent)
            } catch (_: Exception) {}
        } catch (e: Exception) {
            Log.e(TAG, "Watchdog error: ${e.message}", e)
        }

        schedule(context)
    }
}
