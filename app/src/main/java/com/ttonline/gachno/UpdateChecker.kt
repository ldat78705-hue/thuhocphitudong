package com.ttonline.gachno

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.util.Log
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import androidx.lifecycle.lifecycleScope
import com.google.gson.Gson
import com.google.gson.annotations.SerializedName
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.TimeUnit

/**
 * Checks for app updates via GitHub Releases API and supports direct in-app APK download + install.
 */
class UpdateChecker(private val context: Context) {

    companion object {
        private const val TAG = "GachNo_Update"
        private const val GITHUB_API_URL =
            "https://api.github.com/repos/ldat78705-hue/thuhocphitudong/releases/latest"
        private const val PREF_SKIPPED_VERSION = "skipped_update_version"

        // Pending asset if user left to grant REQUEST_INSTALL_PACKAGES permission
        @Volatile
        private var pendingInstallAsset: Asset? = null
        @Volatile
        private var pendingLatestVersion: String? = null
    }

    data class GitHubRelease(
        @SerializedName("tag_name") val tagName: String,
        @SerializedName("name") val name: String,
        @SerializedName("body") val body: String,
        @SerializedName("html_url") val htmlUrl: String,
        @SerializedName("assets") val assets: List<Asset>
    )

    data class Asset(
        @SerializedName("name") val name: String,
        @SerializedName("browser_download_url") val downloadUrl: String,
        @SerializedName("size") val size: Long
    )

    /**
     * Resumes direct APK download automatically after user returns from "Allow unknown apps" settings.
     */
    fun resumePendingInstallIfPermitted(activity: AppCompatActivity) {
        val asset = pendingInstallAsset ?: return
        val version = pendingLatestVersion ?: return
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O || activity.packageManager.canRequestPackageInstalls()) {
            pendingInstallAsset = null
            pendingLatestVersion = null
            downloadAndInstallApk(activity, asset, version, fallbackUrl = asset.downloadUrl)
        }
    }

    suspend fun checkForUpdate(activity: AppCompatActivity, manual: Boolean = false) {
        try {
            val release = fetchLatestRelease()
            if (release == null) {
                if (manual) {
                    withContext(Dispatchers.Main) {
                        if (!activity.isFinishing && !activity.isDestroyed) {
                            Toast.makeText(activity, activity.getString(R.string.update_check_failed), Toast.LENGTH_LONG).show()
                        }
                    }
                }
                return
            }

            val currentVersion = getCurrentVersion()
            val latestVersion = release.tagName.removePrefix("v").trim()

            Log.d(TAG, "Current: $currentVersion, Latest: $latestVersion (manual=$manual)")

            if (!isNewerVersion(latestVersion, currentVersion)) {
                if (manual) {
                    withContext(Dispatchers.Main) {
                        if (!activity.isFinishing && !activity.isDestroyed) {
                            Toast.makeText(
                                activity,
                                activity.getString(R.string.update_up_to_date, currentVersion),
                                Toast.LENGTH_LONG
                            ).show()
                        }
                    }
                }
                return
            }

            if (!manual) {
                val prefs = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                    context.createDeviceProtectedStorageContext()
                        .getSharedPreferences("gachno_prefs", Context.MODE_PRIVATE)
                } else {
                    context.getSharedPreferences("gachno_prefs", Context.MODE_PRIVATE)
                }
                val skipped = prefs.getString(PREF_SKIPPED_VERSION, "")
                if (skipped == latestVersion) {
                    return
                }
            }

            // Prefer release APK ("GachNo-vX.apk" or "app-release.apk") over debug APK
            val apkAsset = release.assets
                .filter { it.name.endsWith(".apk", ignoreCase = true) }
                .sortedWith(
                    compareByDescending<Asset> {
                        it.name.startsWith("GachNo", ignoreCase = true) && !it.name.contains("debug", ignoreCase = true)
                    }
                        .thenByDescending { it.name.contains("release", ignoreCase = true) }
                        .thenByDescending { it.name.startsWith("GachNo", ignoreCase = true) }
                )
                .firstOrNull()

            withContext(Dispatchers.Main) {
                showUpdateDialog(activity, release, apkAsset, latestVersion)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Update check failed: ${e.message}")
            if (manual) {
                withContext(Dispatchers.Main) {
                    if (!activity.isFinishing && !activity.isDestroyed) {
                        Toast.makeText(activity, activity.getString(R.string.update_check_failed), Toast.LENGTH_LONG).show()
                    }
                }
            }
        }
    }

    private suspend fun fetchLatestRelease(): GitHubRelease? = withContext(Dispatchers.IO) {
        val client = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .build()

        val request = Request.Builder()
            .url(GITHUB_API_URL)
            .addHeader("Accept", "application/vnd.github.v3+json")
            .addHeader("User-Agent", "GachNo-UpdateChecker")
            .build()

        try {
            client.newCall(request).execute().use { response ->
                if (response.isSuccessful) {
                    val body = response.body?.string()
                    if (body != null) Gson().fromJson(body, GitHubRelease::class.java) else null
                } else null
            }
        } catch (e: Exception) {
            Log.w(TAG, "Network error fetching release: ${e.message}")
            null
        }
    }

    private fun getCurrentVersion(): String {
        return try {
            val pInfo = context.packageManager.getPackageInfo(context.packageName, 0)
            pInfo.versionName ?: "0.0.0"
        } catch (_: Exception) {
            "0.0.0"
        }
    }

    private fun isNewerVersion(latest: String, current: String): Boolean {
        val cleanLatest = latest.substringBefore("-")
        val cleanCurrent = current.substringBefore("-")
        val latestParts = cleanLatest.split(".").map { it.toIntOrNull() ?: 0 }
        val currentParts = cleanCurrent.split(".").map { it.toIntOrNull() ?: 0 }

        val maxLen = maxOf(latestParts.size, currentParts.size)
        for (i in 0 until maxLen) {
            val l = latestParts.getOrElse(i) { 0 }
            val c = currentParts.getOrElse(i) { 0 }
            if (l > c) return true
            if (l < c) return false
        }
        return false
    }

    private fun showUpdateDialog(
        activity: AppCompatActivity,
        release: GitHubRelease,
        apkAsset: Asset?,
        latestVersion: String
    ) {
        if (activity.isFinishing || activity.isDestroyed) return

        val sizeText = if (apkAsset != null) {
            val sizeMB = apkAsset.size / (1024.0 * 1024.0)
            "\n\n📦 Kích thước: %.1f MB".format(sizeMB)
        } else ""

        val message = buildString {
            append("🆕 Phiên bản mới: ${release.name}\n\n")
            val changelog = release.body
                .replace(Regex("^#+\\s*", RegexOption.MULTILINE), "")
                .replace(Regex("\\*\\*(.+?)\\*\\*"), "$1")
                .trim()
            if (changelog.isNotEmpty()) {
                append(changelog)
            }
            append(sizeText)
            append("\n\nCài đặt trực tiếp trong app — giữ nguyên toàn bộ cấu hình cũ.")
        }

        AlertDialog.Builder(activity)
            .setTitle(activity.getString(R.string.update_available_title))
            .setMessage(message)
            .setCancelable(false)
            .setPositiveButton(activity.getString(R.string.update_install_now)) { _, _ ->
                if (apkAsset == null) {
                    openInBrowser(activity, release.htmlUrl)
                } else {
                    startDirectUpdate(activity, apkAsset, latestVersion, release.htmlUrl)
                }
            }
            .setNegativeButton(activity.getString(R.string.update_later), null)
            .setNeutralButton(activity.getString(R.string.update_skip)) { _, _ ->
                val skipPrefs = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                    context.createDeviceProtectedStorageContext()
                        .getSharedPreferences("gachno_prefs", Context.MODE_PRIVATE)
                } else {
                    context.getSharedPreferences("gachno_prefs", Context.MODE_PRIVATE)
                }
                skipPrefs.edit().putString(PREF_SKIPPED_VERSION, latestVersion).apply()
            }
            .show()
    }

    private fun startDirectUpdate(
        activity: AppCompatActivity,
        apkAsset: Asset,
        latestVersion: String,
        fallbackUrl: String
    ) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !activity.packageManager.canRequestPackageInstalls()) {
            pendingInstallAsset = apkAsset
            pendingLatestVersion = latestVersion
            AlertDialog.Builder(activity)
                .setTitle(activity.getString(R.string.update_perm_title))
                .setMessage(activity.getString(R.string.update_perm_message))
                .setPositiveButton(activity.getString(R.string.go_to_settings)) { _, _ ->
                    try {
                        val intent = Intent(
                            Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                            Uri.parse("package:${activity.packageName}")
                        )
                        activity.startActivity(intent)
                    } catch (_: Exception) {
                        openInBrowser(activity, apkAsset.downloadUrl)
                    }
                }
                .setNegativeButton(activity.getString(R.string.cancel)) { _, _ ->
                    pendingInstallAsset = null
                    pendingLatestVersion = null
                }
                .show()
            return
        }

        downloadAndInstallApk(activity, apkAsset, latestVersion, fallbackUrl)
    }

    private fun downloadAndInstallApk(
        activity: AppCompatActivity,
        apkAsset: Asset,
        latestVersion: String,
        fallbackUrl: String
    ) {
        if (activity.isFinishing || activity.isDestroyed) return

        val dp = activity.resources.displayMetrics.density
        val pad = (20 * dp).toInt()
        val container = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, (12 * dp).toInt())
        }
        val tvStatus = TextView(activity).apply {
            text = activity.getString(R.string.update_downloading_init)
            textSize = 14f
        }
        val progressBar = ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal).apply {
            isIndeterminate = true
            max = 100
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = (12 * dp).toInt()
            }
        }
        container.addView(tvStatus)
        container.addView(progressBar)

        var downloadJob: Job? = null
        val progressDialog = AlertDialog.Builder(activity)
            .setTitle(activity.getString(R.string.update_downloading_title, latestVersion))
            .setView(container)
            .setCancelable(false)
            .setNegativeButton(activity.getString(R.string.cancel)) { _, _ ->
                downloadJob?.cancel()
            }
            .create()
        progressDialog.show()

        downloadJob = activity.lifecycleScope.launch {
            try {
                val apkFile = withContext(Dispatchers.IO) {
                    val updatesDir = File(activity.cacheDir, "updates")
                    if (!updatesDir.exists()) updatesDir.mkdirs()
                    // Clean old downloaded APKs to keep storage tidy
                    updatesDir.listFiles()?.forEach { oldFile ->
                        if (oldFile.name.endsWith(".apk")) oldFile.delete()
                    }
                    val targetFile = File(updatesDir, "GachNo-v$latestVersion.apk")

                    val client = OkHttpClient.Builder()
                        .connectTimeout(20, TimeUnit.SECONDS)
                        .readTimeout(60, TimeUnit.SECONDS)
                        .followRedirects(true)
                        .followSslRedirects(true)
                        .build()

                    val req = Request.Builder()
                        .url(apkAsset.downloadUrl)
                        .addHeader("User-Agent", "GachNo-Updater")
                        .build()

                    client.newCall(req).execute().use { resp ->
                        if (!resp.isSuccessful) {
                            throw IllegalStateException("HTTP ${resp.code}")
                        }
                        val body = resp.body ?: throw IllegalStateException("Empty response body")
                        val totalBytes = if (body.contentLength() > 0) body.contentLength() else apkAsset.size

                        body.byteStream().use { input ->
                            FileOutputStream(targetFile).use { output ->
                                val buffer = ByteArray(16 * 1024)
                                var downloaded = 0L
                                var lastUiUpdate = 0L
                                while (true) {
                                    ensureActive()
                                    val read = input.read(buffer)
                                    if (read == -1) break
                                    output.write(buffer, 0, read)
                                    downloaded += read

                                    val now = System.currentTimeMillis()
                                    if (now - lastUiUpdate >= 120L) {
                                        lastUiUpdate = now
                                        val downloadedMB = downloaded / (1024.0 * 1024.0)
                                        val totalMB = if (totalBytes > 0) totalBytes / (1024.0 * 1024.0) else 0.0
                                        val pct = if (totalBytes > 0) ((downloaded * 100) / totalBytes).toInt().coerceIn(0, 100) else -1
                                        withContext(Dispatchers.Main) {
                                            if (!activity.isFinishing && !activity.isDestroyed && progressDialog.isShowing) {
                                                if (pct >= 0) {
                                                    progressBar.isIndeterminate = false
                                                    progressBar.progress = pct
                                                    tvStatus.text = activity.getString(
                                                        R.string.update_downloading_progress,
                                                        pct,
                                                        downloadedMB,
                                                        totalMB
                                                    )
                                                } else {
                                                    tvStatus.text = activity.getString(R.string.update_downloading_mb, downloadedMB)
                                                }
                                            }
                                        }
                                    }
                                }
                                output.flush()
                            }
                        }
                    }

                    if (!targetFile.exists() || targetFile.length() < 100_000L) {
                        throw IllegalStateException("Downloaded APK is invalid or too small")
                    }
                    targetFile
                }

                if (progressDialog.isShowing) progressDialog.dismiss()
                if (!activity.isFinishing && !activity.isDestroyed) {
                    launchApkInstaller(activity, apkFile)
                }
            } catch (e: CancellationException) {
                Log.d(TAG, "APK download cancelled")
                if (progressDialog.isShowing) progressDialog.dismiss()
            } catch (e: Exception) {
                Log.e(TAG, "Direct update download failed: ${e.message}", e)
                if (progressDialog.isShowing) progressDialog.dismiss()
                if (!activity.isFinishing && !activity.isDestroyed) {
                    AlertDialog.Builder(activity)
                        .setTitle(activity.getString(R.string.update_download_failed_title))
                        .setMessage(activity.getString(R.string.update_download_failed_msg, e.message ?: "Unknown"))
                        .setPositiveButton(activity.getString(R.string.update_open_browser)) { _, _ ->
                            openInBrowser(activity, apkAsset.downloadUrl.ifBlank { fallbackUrl })
                        }
                        .setNegativeButton(activity.getString(R.string.cancel), null)
                        .show()
                }
            }
        }
    }

    private fun launchApkInstaller(activity: AppCompatActivity, apkFile: File) {
        try {
            val apkUri = FileProvider.getUriForFile(
                activity,
                "${activity.packageName}.fileprovider",
                apkFile
            )
            val installIntent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(apkUri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            activity.startActivity(installIntent)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to launch installer: ${e.message}", e)
            Toast.makeText(activity, activity.getString(R.string.update_install_error, e.message ?: ""), Toast.LENGTH_LONG).show()
        }
    }

    private fun openInBrowser(activity: AppCompatActivity, url: String) {
        try {
            activity.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        } catch (e: Exception) {
            Log.e(TAG, "Cannot open browser: ${e.message}")
        }
    }
}
