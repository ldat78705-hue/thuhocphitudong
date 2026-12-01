package com.ttonline.gachno

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.view.View
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import com.ttonline.gachno.databinding.ActivityMainBinding
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Main screen of GachNo app — bank notification forwarder with health monitoring and in-app updates.
 */
class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var settings: SettingsManager
    private lateinit var logAdapter: LogAdapter
    private val webhookSender = WebhookSender()
    private val updateChecker by lazy { UpdateChecker(this) }

    companion object {
        private const val REQUEST_NOTIFICATION_PERMISSION = 1001
        private const val SETUP_STEP_NOTIFICATION_PERM = 0
        private const val SETUP_STEP_BATTERY = 1
        private const val SETUP_STEP_LISTENER = 2
        private const val SETUP_STEP_DONE = 3
    }

    private var setupPendingStep = SETUP_STEP_DONE

    private val logUpdateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            refreshLogs()
            updateHealthSummary()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        settings = SettingsManager(this)
        applyLanguage(settings.language)

        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        setupUI()
        refreshLogs()

        if (settings.isForwardingEnabled) {
            ForegroundService.start(this)
            KeepAliveWorker.schedule(this)
            ServiceWatchdog.schedule(this)
        }

        if (!settings.isSetupCompleted) {
            startAutoSetup()
        }

        lifecycleScope.launch {
            updateChecker.checkForUpdate(this@MainActivity, manual = false)
        }
    }

    override fun onResume() {
        super.onResume()
        updateServiceStatus()
        updateHealthSummary()
        refreshLogs()

        val filter = IntentFilter("com.ttonline.gachno.LOG_UPDATED")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(logUpdateReceiver, filter, RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(logUpdateReceiver, filter)
        }

        if (setupPendingStep != SETUP_STEP_DONE) {
            continueSetup()
        }

        // Resume APK download automatically if user just returned from granting unknown-app permission
        updateChecker.resumePendingInstallIfPermitted(this)
    }

    override fun onPause() {
        super.onPause()
        saveTestFields()
        saveWebhookFields()
        try {
            unregisterReceiver(logUpdateReceiver)
        } catch (_: Exception) {}
    }

    private fun setupUI() {
        try {
            val versionName = packageManager.getPackageInfo(packageName, 0).versionName
            binding.tvVersion.text = " v$versionName"
        } catch (_: Exception) {}

        binding.tvWebLink.setOnClickListener {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://tt.thaydat.edu.vn")))
        }

        binding.etWebhookUrl.setText(settings.webhookUrl)
        binding.etWebhookParams.setText(settings.webhookParams)
        binding.etWebhookHeaders.setText(settings.webhookHeaders)

        binding.etWebhookUrl.setOnFocusChangeListener { _, hasFocus ->
            if (!hasFocus) {
                settings.webhookUrl = binding.etWebhookUrl.text.toString().trim()
            }
        }

        binding.switchForwarding.isChecked = settings.isForwardingEnabled
        binding.switchForwarding.setOnCheckedChangeListener { _, isChecked ->
            onForwardingToggled(isChecked)
        }

        binding.switchFilterPromo.isChecked = settings.isFilterBankPromoEnabled
        binding.switchFilterPromo.setOnCheckedChangeListener { _, isChecked ->
            settings.isFilterBankPromoEnabled = isChecked
        }

        binding.btnGrantPermission.setOnClickListener {
            openNotificationListenerSettingsWithHint()
        }

        binding.btnBatteryOptimize.setOnClickListener {
            requestDisableBatteryOptimization()
        }

        binding.btnAutoStart.setOnClickListener {
            openAutoStartSettings()
        }

        binding.btnTestNotification.setOnClickListener {
            testNotificationListener()
        }

        binding.btnCheckUpdate.setOnClickListener {
            checkForUpdateManually()
        }

        binding.btnTestWebhook.setOnClickListener {
            testWebhook()
        }

        binding.btnSelectApps.setOnClickListener {
            startActivity(Intent(this, AppFilterActivity::class.java))
        }

        binding.btnClearLogs.setOnClickListener {
            settings.clearLogs()
            refreshLogs()
            Toast.makeText(this, getString(R.string.logs_cleared), Toast.LENGTH_SHORT).show()
        }

        binding.btnLanguage.setOnClickListener {
            val newLang = if (settings.language == "vi") "en" else "vi"
            settings.language = newLang
            applyLanguage(newLang)
            recreate()
        }
        updateLanguageButton()

        logAdapter = LogAdapter(onRetryClick = { entry -> retryFailedLog(entry) })
        binding.rvLogs.layoutManager = LinearLayoutManager(this)
        binding.rvLogs.adapter = logAdapter

        updateSelectedAppsCount()
        updateHealthSummary()
        loadTestFields()

        binding.btnTestFullFlow.setOnClickListener {
            saveTestFields()
            testFullFlow()
        }
    }

    private fun checkForUpdateManually() {
        binding.btnCheckUpdate.isEnabled = false
        binding.btnCheckUpdate.text = getString(R.string.checking_update)
        lifecycleScope.launch {
            try {
                updateChecker.checkForUpdate(this@MainActivity, manual = true)
            } finally {
                binding.btnCheckUpdate.isEnabled = true
                binding.btnCheckUpdate.text = getString(R.string.btn_check_update)
            }
        }
    }

    private fun retryFailedLog(entry: LogEntry) {
        val url = binding.etWebhookUrl.text.toString().trim().ifBlank { settings.webhookUrl }
        if (url.isBlank()) {
            Toast.makeText(this, getString(R.string.enter_webhook_url), Toast.LENGTH_SHORT).show()
            return
        }
        saveWebhookFields()

        settings.updateLog(entry.id, LogEntry.Status.PENDING, 0, getString(R.string.retrying_send))
        refreshLogs()

        lifecycleScope.launch {
            val result = webhookSender.send(
                webhookUrl = url,
                appName = entry.appName,
                packageName = entry.packageName,
                title = entry.title,
                content = entry.content,
                deviceName = settings.deviceName,
                context = this@MainActivity,
                timeoutSeconds = settings.requestTimeout.toLong(),
                paramsTemplate = settings.webhookParams,
                headers = settings.getHeadersMap()
            )

            if (result.success) {
                val keys = entry.sentKeys.orEmpty().split(",").filter { it.isNotBlank() }
                if (keys.isNotEmpty()) {
                    settings.markSentSuccess(keys)
                } else {
                    settings.markSentSuccess(listOf("RAW:${SettingsManager.sha256Hex(entry.content.trim())}"))
                }
                settings.updateLog(entry.id, LogEntry.Status.SUCCESS, result.responseCode)
                Toast.makeText(this@MainActivity, getString(R.string.retry_success, result.responseCode), Toast.LENGTH_SHORT).show()
            } else {
                settings.updateLog(entry.id, LogEntry.Status.FAILED, result.responseCode, result.errorMessage)
                Toast.makeText(this@MainActivity, getString(R.string.retry_failed, result.errorMessage), Toast.LENGTH_LONG).show()
            }
            refreshLogs()
        }
    }

    private fun onForwardingToggled(isChecked: Boolean) {
        if (isChecked && !isNotificationListenerEnabled()) {
            binding.switchForwarding.setOnCheckedChangeListener(null)
            binding.switchForwarding.isChecked = false
            binding.switchForwarding.setOnCheckedChangeListener { _, checked -> onForwardingToggled(checked) }
            showEnableNotificationListenerDialog()
            return
        }
        settings.isForwardingEnabled = isChecked
        if (isChecked) {
            ForegroundService.start(this)
            KeepAliveWorker.schedule(this)
            ServiceWatchdog.schedule(this)
        } else {
            ForegroundService.stop(this)
            KeepAliveWorker.cancel(this)
            ServiceWatchdog.cancel(this)
        }
        updateServiceStatus()
        updateHealthSummary()
        binding.switchForwarding.clearFocus()
        binding.scrollView.post { binding.scrollView.scrollTo(0, 0) }
    }

    private fun updateServiceStatus() {
        val isListenerEnabled = isNotificationListenerEnabled()
        val isForwarding = settings.isForwardingEnabled

        binding.switchForwarding.setOnCheckedChangeListener(null)
        binding.switchForwarding.isChecked = isForwarding
        binding.switchForwarding.setOnCheckedChangeListener { _, isChecked -> onForwardingToggled(isChecked) }

        if (isListenerEnabled) {
            binding.tvServiceStatus.text = if (isForwarding) {
                getString(R.string.status_active)
            } else {
                getString(R.string.status_paused)
            }
            binding.tvServiceStatus.setTextColor(
                if (isForwarding) getColor(R.color.status_active) else getColor(R.color.status_paused)
            )
            binding.btnGrantPermission.text = getString(R.string.permission_granted)
            binding.btnGrantPermission.isEnabled = false
        } else {
            binding.tvServiceStatus.text = getString(R.string.status_no_permission)
            binding.tvServiceStatus.setTextColor(getColor(R.color.status_error))
            binding.btnGrantPermission.text = getString(R.string.grant_permission)
            binding.btnGrantPermission.isEnabled = true
        }
    }

    private fun updateHealthSummary() {
        val listenerPart = if (NotifyListenerService.isConnected) {
            getString(R.string.health_listener_connected)
        } else {
            getString(R.string.health_listener_disconnected)
        }

        val batteryOk = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            val pm = getSystemService(POWER_SERVICE) as PowerManager
            pm.isIgnoringBatteryOptimizations(packageName)
        } else true

        val batteryPart = if (batteryOk) getString(R.string.health_battery_ok) else getString(R.string.health_battery_warn)

        val lastCheck = settings.watchdogLastCheck
        val watchdogPart = if (lastCheck > 0) {
            val timeStr = SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(lastCheck))
            getString(R.string.health_watchdog_last, timeStr)
        } else {
            getString(R.string.health_watchdog_never)
        }

        binding.tvHealthSummary.text = "$listenerPart · $batteryPart · $watchdogPart"
        val hasWarn = (!NotifyListenerService.isConnected && settings.isForwardingEnabled) || !batteryOk
        binding.tvHealthSummary.setTextColor(getColor(if (hasWarn) R.color.status_error else R.color.text_secondary))
    }

    private fun updateSelectedAppsCount() {
        val count = settings.getSelectedApps().size
        binding.tvSelectedApps.text = if (count == 0) {
            getString(R.string.all_apps_selected)
        } else {
            getString(R.string.apps_selected_count, count)
        }
        binding.tvBankFilterWarning.visibility = if (count == 0) View.VISIBLE else View.GONE
    }

    private fun updateLanguageButton() {
        binding.btnLanguage.text = if (settings.language == "vi") "EN" else "VI"
    }

    private fun refreshLogs() {
        val logs = settings.getLogs()
        logAdapter.updateLogs(logs)
        binding.tvLogCount.text = getString(R.string.log_count, logs.size)

        if (logs.isEmpty()) {
            binding.tvEmptyLogs.visibility = View.VISIBLE
            binding.rvLogs.visibility = View.GONE
        } else {
            binding.tvEmptyLogs.visibility = View.GONE
            binding.rvLogs.visibility = View.VISIBLE
        }

        updateSelectedAppsCount()
    }

    // ==================== TEST FUNCTIONS ====================

    private fun testWebhook() {
        val url = binding.etWebhookUrl.text.toString().trim()
        if (url.isBlank()) {
            Toast.makeText(this, getString(R.string.enter_webhook_url), Toast.LENGTH_SHORT).show()
            return
        }

        settings.webhookUrl = url
        binding.btnTestWebhook.isEnabled = false
        binding.btnTestWebhook.text = getString(R.string.testing)
        saveWebhookFields()

        lifecycleScope.launch {
            val result = webhookSender.send(
                webhookUrl = url,
                appName = "GachNo Test",
                packageName = packageName,
                title = "Test Notification",
                content = "Đây là tin nhắn kiểm tra từ GachNo. This is a test message from GachNo.",
                deviceName = settings.deviceName,
                context = this@MainActivity,
                timeoutSeconds = settings.requestTimeout.toLong(),
                paramsTemplate = settings.webhookParams,
                headers = settings.getHeadersMap()
            )

            binding.btnTestWebhook.isEnabled = true
            binding.btnTestWebhook.text = getString(R.string.test_webhook)

            if (result.success) {
                Toast.makeText(this@MainActivity, getString(R.string.test_success, result.responseCode), Toast.LENGTH_LONG).show()
            } else {
                Toast.makeText(this@MainActivity, getString(R.string.test_failed, result.errorMessage), Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun testNotificationListener() {
        val isConnected = isNotificationListenerEnabled() && NotifyListenerService.isConnected
        val msg = if (isConnected) getString(R.string.test_notif_ok) else getString(R.string.test_notif_fail)
        Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
    }

    private fun testFullFlow() {
        if (!isNotificationListenerEnabled()) {
            binding.tvTestResult.visibility = View.VISIBLE
            binding.tvTestResult.text = getString(R.string.test_flow_no_permission)
            binding.tvTestResult.setTextColor(getColor(R.color.status_error))
            return
        }

        val url = binding.etWebhookUrl.text.toString().trim()
        if (url.isBlank()) {
            binding.tvTestResult.visibility = View.VISIBLE
            binding.tvTestResult.text = getString(R.string.test_flow_no_url)
            binding.tvTestResult.setTextColor(getColor(R.color.status_error))
            return
        }
        settings.webhookUrl = url
        saveWebhookFields()

        val testAppName = binding.etTestAppName.text.toString().trim().ifBlank { "MB Bank (Test)" }
        val testPackage = "com.test.app"
        val testTitle = binding.etTestTitle.text.toString().trim().ifBlank { "Thông báo giao dịch" }
        val testContent = binding.etTestContent.text.toString().trim().ifBlank {
            "TK 0123456789 +500,000 VND. SD: 1,200,000 VND. GachNo test."
        }

        binding.btnTestFullFlow.isEnabled = false
        binding.tvTestResult.visibility = View.VISIBLE
        binding.tvTestResult.text = getString(R.string.test_flow_running)
        binding.tvTestResult.setTextColor(getColor(R.color.text_secondary))

        val logEntry = LogEntry(
            appName = testAppName,
            packageName = testPackage,
            title = testTitle,
            content = testContent
        )
        settings.addLog(logEntry)

        lifecycleScope.launch {
            val result = webhookSender.send(
                webhookUrl = url,
                appName = testAppName,
                packageName = testPackage,
                title = testTitle,
                content = testContent,
                deviceName = settings.deviceName,
                context = this@MainActivity,
                timeoutSeconds = settings.requestTimeout.toLong(),
                paramsTemplate = settings.webhookParams,
                headers = settings.getHeadersMap()
            )

            binding.btnTestFullFlow.isEnabled = true

            if (result.success) {
                settings.updateLog(logEntry.id, LogEntry.Status.SUCCESS, result.responseCode)
                binding.tvTestResult.text = getString(R.string.test_flow_success, result.responseCode)
                binding.tvTestResult.setTextColor(getColor(R.color.status_active))
            } else {
                settings.updateLog(logEntry.id, LogEntry.Status.FAILED, result.responseCode, result.errorMessage)
                binding.tvTestResult.text = getString(R.string.test_flow_failed, result.errorMessage)
                binding.tvTestResult.setTextColor(getColor(R.color.status_error))
            }

            refreshLogs()
        }
    }

    // ==================== PERSISTENCE ====================

    private fun loadTestFields() {
        binding.etTestAppName.setText(settings.testAppName)
        binding.etTestTitle.setText(settings.testTitle)
        binding.etTestContent.setText(settings.testContent)
    }

    private fun saveTestFields() {
        val appName = binding.etTestAppName.text.toString().trim()
        val title = binding.etTestTitle.text.toString().trim()
        val content = binding.etTestContent.text.toString().trim()

        if (appName.isNotEmpty()) settings.testAppName = appName
        if (title.isNotEmpty()) settings.testTitle = title
        if (content.isNotEmpty()) settings.testContent = content
    }

    private fun saveWebhookFields() {
        val params = binding.etWebhookParams.text.toString().trim()
        val headers = binding.etWebhookHeaders.text.toString().trim()
        val url = binding.etWebhookUrl.text.toString().trim()

        if (url.isNotEmpty()) settings.webhookUrl = url
        if (params.isNotEmpty()) settings.webhookParams = params
        if (headers.isNotEmpty()) settings.webhookHeaders = headers
    }

    // ==================== BATTERY OPTIMIZATION ====================

    @SuppressLint("BatteryLife")
    private fun requestDisableBatteryOptimization() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            val pm = getSystemService(POWER_SERVICE) as PowerManager
            if (pm.isIgnoringBatteryOptimizations(packageName)) {
                Toast.makeText(this, getString(R.string.battery_already_disabled), Toast.LENGTH_SHORT).show()
                return
            }
            try {
                val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS)
                intent.data = Uri.parse("package:$packageName")
                startActivity(intent)
            } catch (_: Exception) {
                try {
                    startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
                } catch (_: Exception) {
                    startActivity(Intent(Settings.ACTION_SETTINGS))
                }
            }
        }
    }

    // ==================== AUTO-SETUP WIZARD ====================

    private fun startAutoSetup() {
        setupPendingStep = SETUP_STEP_NOTIFICATION_PERM
        runSetupStep()
    }

    private fun runSetupStep() {
        when (setupPendingStep) {
            SETUP_STEP_NOTIFICATION_PERM -> {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    if (ContextCompat.checkSelfPermission(this, android.Manifest.permission.POST_NOTIFICATIONS)
                        != PackageManager.PERMISSION_GRANTED
                    ) {
                        ActivityCompat.requestPermissions(
                            this,
                            arrayOf(android.Manifest.permission.POST_NOTIFICATIONS),
                            REQUEST_NOTIFICATION_PERMISSION
                        )
                        return
                    }
                }
                setupPendingStep = SETUP_STEP_BATTERY
                runSetupStep()
            }
            SETUP_STEP_BATTERY -> {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    val pm = getSystemService(POWER_SERVICE) as PowerManager
                    if (!pm.isIgnoringBatteryOptimizations(packageName)) {
                        setupPendingStep = SETUP_STEP_LISTENER
                        try {
                            val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS)
                            intent.data = Uri.parse("package:$packageName")
                            startActivity(intent)
                        } catch (_: Exception) {
                            try {
                                startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
                            } catch (_: Exception) {}
                        }
                        return
                    }
                }
                setupPendingStep = SETUP_STEP_LISTENER
                runSetupStep()
            }
            SETUP_STEP_LISTENER -> {
                if (!isNotificationListenerEnabled()) {
                    setupPendingStep = SETUP_STEP_DONE
                    val extraHint = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        "\n\n${getString(R.string.restricted_settings_hint)}"
                    } else ""
                    AlertDialog.Builder(this)
                        .setTitle(getString(R.string.permission_required))
                        .setMessage(getString(R.string.setup_listener_message) + extraHint)
                        .setCancelable(false)
                        .setPositiveButton(getString(R.string.go_to_settings)) { _, _ ->
                            openNotificationListenerSettings()
                        }
                        .show()
                    return
                }
                finishSetup()
            }
            SETUP_STEP_DONE -> {}
        }
    }

    private fun continueSetup() {
        when (setupPendingStep) {
            SETUP_STEP_LISTENER -> runSetupStep()
            SETUP_STEP_DONE -> {
                if (isNotificationListenerEnabled()) {
                    if (!settings.isSetupCompleted) finishSetup()
                } else if (!settings.isSetupCompleted) {
                    AlertDialog.Builder(this)
                        .setTitle(getString(R.string.permission_required))
                        .setMessage(getString(R.string.setup_listener_message))
                        .setPositiveButton(getString(R.string.go_to_settings)) { _, _ ->
                            openNotificationListenerSettings()
                        }
                        .setNegativeButton(getString(R.string.cancel)) { _, _ ->
                            settings.isSetupCompleted = true
                            setupPendingStep = SETUP_STEP_DONE
                        }
                        .show()
                }
            }
        }
    }

    private fun finishSetup() {
        setupPendingStep = SETUP_STEP_DONE
        settings.isSetupCompleted = true
        updateServiceStatus()
        Toast.makeText(this, getString(R.string.setup_complete), Toast.LENGTH_LONG).show()
    }

    @Suppress("DEPRECATION")
    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQUEST_NOTIFICATION_PERMISSION) {
            setupPendingStep = SETUP_STEP_BATTERY
            runSetupStep()
        }
    }

    // ==================== HELPERS ====================

    private fun isNotificationListenerEnabled(): Boolean {
        val cn = ComponentName(this, NotifyListenerService::class.java)
        val flat = Settings.Secure.getString(contentResolver, "enabled_notification_listeners")
        return flat != null && (flat.contains(cn.flattenToString()) || flat.contains(cn.flattenToShortString()))
    }

    private fun showEnableNotificationListenerDialog() {
        val extraHint = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            "\n\n${getString(R.string.restricted_settings_hint)}"
        } else ""
        AlertDialog.Builder(this)
            .setTitle(getString(R.string.permission_required))
            .setMessage(getString(R.string.permission_message) + extraHint)
            .setPositiveButton(getString(R.string.go_to_settings)) { _, _ ->
                openNotificationListenerSettings()
            }
            .setNegativeButton(getString(R.string.cancel), null)
            .show()
    }

    private fun openNotificationListenerSettingsWithHint() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && !isNotificationListenerEnabled()) {
            showEnableNotificationListenerDialog()
        } else {
            openNotificationListenerSettings()
        }
    }

    private fun openNotificationListenerSettings() {
        try {
            startActivity(Intent("android.settings.ACTION_NOTIFICATION_LISTENER_SETTINGS"))
        } catch (_: Exception) {
            startActivity(Intent(Settings.ACTION_SETTINGS))
        }
    }

    @Suppress("DEPRECATION")
    private fun applyLanguage(lang: String) {
        val locale = Locale(lang)
        Locale.setDefault(locale)
        val config = Configuration(resources.configuration)
        config.setLocale(locale)
        resources.updateConfiguration(config, resources.displayMetrics)
    }

    private fun openAutoStartSettings() {
        val intents = listOf(
            Intent().setClassName("com.huawei.systemmanager", "com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity"),
            Intent().setClassName("com.huawei.systemmanager", "com.huawei.systemmanager.optimize.process.ProtectActivity"),
            Intent().setClassName("com.huawei.systemmanager", "com.huawei.systemmanager.appcontrol.activity.StartupAppControlActivity"),
            Intent().setClassName("com.hihonor.systemmanager", "com.hihonor.systemmanager.startupmgr.ui.StartupNormalAppListActivity"),
            Intent().setClassName("com.hihonor.systemmanager", "com.hihonor.systemmanager.optimize.process.ProtectActivity"),
            Intent().setClassName("com.miui.securitycenter", "com.miui.permcenter.autostart.AutoStartManagementActivity"),
            Intent().setClassName("com.coloros.safecenter", "com.coloros.safecenter.startupapp.StartupAppListActivity"),
            Intent().setClassName("com.oppo.safe", "com.oppo.safe.permission.startup.StartupAppListActivity"),
            Intent().setClassName("com.vivo.permissionmanager", "com.vivo.permissionmanager.activity.BgStartUpManagerActivity"),
            Intent().setClassName("com.samsung.android.lool", "com.samsung.android.sm.battery.ui.BatteryActivity"),
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                data = Uri.parse("package:$packageName")
            }
        )

        for (intent in intents) {
            try {
                if (intent.resolveActivity(packageManager) != null) {
                    startActivity(intent)
                    return
                }
            } catch (_: Exception) {}
        }

        AlertDialog.Builder(this)
            .setTitle(getString(R.string.auto_start_dialog_title))
            .setMessage(getString(R.string.auto_start_dialog_msg))
            .setPositiveButton("OK", null)
            .show()
    }
}
