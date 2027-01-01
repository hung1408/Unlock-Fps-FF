package com.unlockfps.ff

import android.Manifest
import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.lang.ref.WeakReference
import java.net.HttpURLConnection
import java.net.URL

data class UpdateInfo(
    val version: String,
    val pageUrl: String,
    val notes: String = ""
)

object UpdateChecker {

    private const val UPDATE_CHANNEL_ID = "uf_app_update"
    private const val UPDATE_NOTIF_ID = 4301

    private val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    @Volatile
    private var cachedUpdate: UpdateInfo? = null
    @Volatile
    private var isChecking = false
    private val shownForActivityAndVersion = mutableSetOf<String>()
    private val notifiedVersions = mutableSetOf<String>()

    private var currentActivityRef: WeakReference<Activity>? = null
    private var pendingShowDialog = false
    private var currentLogRef: ((String) -> Unit)? = null
    private var currentBannerRef: ((UpdateInfo) -> Unit)? = null

    private fun readAssetTrimmed(context: Context, assetName: String): String {
        return runCatching {
            context.assets.open(assetName).bufferedReader(Charsets.UTF_8).use { it.readText() }
                .trim()
                .trim('"', '\'')
        }.getOrDefault("")
    }

    fun normalizeRepoSlug(rawInput: String): String {
        var s = rawInput.trim().trim('"', '\'')
        if (s.isBlank() || s.contains("PASTE_", ignoreCase = true)) return ""
        s = s.removeSuffix("/")
        val ghIdx = s.indexOf("github.com/", ignoreCase = true)
        if (ghIdx >= 0) {
            s = s.substring(ghIdx + "github.com/".length)
        }
        val parts = s.split("/").filter { it.isNotBlank() }
        if (parts.size < 2) return ""
        val owner = parts[0]
        val repo = parts[1].removeSuffix(".git")
        if (owner.isBlank() || repo.isBlank()) return ""
        return "$owner/$repo"
    }

    fun getRepoSlug(context: Context): String {
        val fromAsset = normalizeRepoSlug(readAssetTrimmed(context, "github_repo.txt"))
        if (fromAsset.isNotBlank()) return fromAsset
        return normalizeRepoSlug(AuthConfig.GITHUB_REPO)
    }

    private fun parseVersionParts(versionStr: String): List<Int> {
        val match = Regex("\\d+(?:\\.\\d+)*").find(versionStr.trim()) ?: return emptyList()
        return match.value.split(".").map { it.toIntOrNull() ?: 0 }
    }

    fun isNewerVersion(remoteVersion: String, localVersion: String): Boolean {
        val remoteParts = parseVersionParts(remoteVersion)
        val localParts = parseVersionParts(localVersion)
        if (remoteParts.isEmpty() || localParts.isEmpty()) return false
        val maxLen = maxOf(remoteParts.size, localParts.size)
        for (i in 0 until maxLen) {
            val r = remoteParts.getOrElse(i) { 0 }
            val l = localParts.getOrElse(i) { 0 }
            if (r != l) return r > l
        }
        return false
    }

    private fun httpGetText(urlStr: String, acceptHeader: String): Pair<Int, String> {
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 10000
            readTimeout = 10000
            setRequestProperty("Accept", acceptHeader)
            setRequestProperty("User-Agent", "UnlockFpsFreeFire-Android/${BuildConfig.VERSION_NAME}")
        }
        return try {
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else (conn.errorStream ?: conn.inputStream)
            val body = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            code to body
        } finally {
            conn.disconnect()
        }
    }

    private fun fetchLatestRelease(repoSlug: String): UpdateInfo? {
        // 1. Ưu tiên kiểm tra GitHub Releases (/releases/latest)
        val releaseRes = runCatching {
            httpGetText(
                "https://api.github.com/repos/$repoSlug/releases/latest",
                "application/vnd.github+json"
            )
        }.getOrNull()

        if (releaseRes != null && releaseRes.first == 200 && releaseRes.second.isNotBlank()) {
            val json = runCatching { JSONObject(releaseRes.second) }.getOrNull()
            if (json != null && !json.optBoolean("draft", false)) {
                val tag = json.optString("tag_name", "").trim()
                    .ifBlank { json.optString("name", "").trim() }
                val htmlUrl = json.optString("html_url", "").trim()
                    .ifBlank { "https://github.com/$repoSlug/releases" }
                val notes = json.optString("body", "").trim()
                if (tag.isNotBlank()) {
                    return UpdateInfo(version = tag, pageUrl = htmlUrl, notes = notes)
                }
            }
        }

        // 2. Fallback: kiểm tra file version.json trên nhánh main hoặc master (nếu chưa dùng Releases)
        for (branch in listOf("main", "master")) {
            val rawRes = runCatching {
                httpGetText(
                    "https://raw.githubusercontent.com/$repoSlug/$branch/version.json",
                    "application/json"
                )
            }.getOrNull()
            if (rawRes != null && rawRes.first == 200 && rawRes.second.isNotBlank()) {
                val json = runCatching { JSONObject(rawRes.second) }.getOrNull()
                if (json != null) {
                    val ver = json.optString("version", "").trim()
                    val url = json.optString("url", "").trim()
                        .ifBlank { "https://github.com/$repoSlug/releases" }
                    val notes = json.optString("notes", "").trim()
                    if (ver.isNotBlank()) {
                        return UpdateInfo(version = ver, pageUrl = url, notes = notes)
                    }
                }
            }
        }
        return null
    }

    fun openUpdatePage(context: Context, info: UpdateInfo) {
        runCatching {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(info.pageUrl)).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
        }.onFailure {
            Toast.makeText(context, "Không mở được GitHub: ${info.pageUrl}", Toast.LENGTH_SHORT).show()
        }
    }

    fun checkForUpdate(
        activity: Activity,
        force: Boolean = false,
        showDialog: Boolean = true,
        onLog: ((String) -> Unit)? = null,
        onUpdateAvailable: ((UpdateInfo) -> Unit)? = null
    ) {
        currentActivityRef = WeakReference(activity)
        pendingShowDialog = showDialog
        if (onLog != null) currentLogRef = onLog
        if (onUpdateAvailable != null) currentBannerRef = onUpdateAvailable

        val repoSlug = getRepoSlug(activity)
        if (repoSlug.isBlank()) return

        val ready = cachedUpdate
        if (!force && ready != null) {
            deliverResult(activity, ready, force = false, showDialog = showDialog)
            return
        }

        if (isChecking) return
        isChecking = true

        val appContext = activity.applicationContext
        scope.launch {
            val info = withContext(Dispatchers.IO) {
                fetchLatestRelease(getRepoSlug(appContext))
            }
            isChecking = false
            if (info == null) return@launch

            cachedUpdate = info
            val targetActivity = currentActivityRef?.get() ?: activity
            deliverResult(targetActivity, info, force = force, showDialog = pendingShowDialog || force)
        }
    }

    private fun ensureUpdateChannel(context: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            val channel = NotificationChannel(
                UPDATE_CHANNEL_ID,
                "Cập nhật ứng dụng",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "Thông báo nổi khi có phiên bản mới trên GitHub"
                enableVibration(true)
                lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            }
            nm.createNotificationChannel(channel)
        }
    }

    fun hasNotificationPermission(context: Context): Boolean {
        val granted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) ==
                PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
        return granted && NotificationManagerCompat.from(context).areNotificationsEnabled()
    }

    fun postUpdateNotification(context: Context, info: UpdateInfo, force: Boolean = false) {
        if (!hasNotificationPermission(context)) return
        if (!force && !notifiedVersions.add(info.version)) return
        if (force) notifiedVersions.add(info.version)

        ensureUpdateChannel(context)
        val verClean = info.version.removePrefix("v").removePrefix("V")
        val openIntent = Intent(Intent.ACTION_VIEW, Uri.parse(info.pageUrl)).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val piFlags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        val pendingIntent = PendingIntent.getActivity(context, UPDATE_NOTIF_ID, openIntent, piFlags)

        val body = buildString {
            append("Hiện tại: v${BuildConfig.VERSION_NAME} • Nhấn Update để tải trên GitHub")
            if (info.notes.isNotBlank()) {
                val trimmed = if (info.notes.length > 180) info.notes.take(180) + "..." else info.notes
                append("\n$trimmed")
            }
        }

        val notif = NotificationCompat.Builder(context, UPDATE_CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle("Đã có bản cập nhật mới: v$verClean")
            .setContentText("Hiện tại: v${BuildConfig.VERSION_NAME} • Nhấn để tải trên GitHub")
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_RECOMMENDATION)
            .setDefaults(NotificationCompat.DEFAULT_ALL)
            .setAutoCancel(true)
            .setContentIntent(pendingIntent)
            .addAction(0, "Update", pendingIntent)
            .build()

        runCatching {
            NotificationManagerCompat.from(context).notify(UPDATE_NOTIF_ID, notif)
        }
    }

    fun notifyIfUpdateCached(context: Context) {
        val info = cachedUpdate ?: return
        if (isNewerVersion(info.version, BuildConfig.VERSION_NAME)) {
            postUpdateNotification(context, info, force = false)
        }
    }

    private fun deliverResult(
        activity: Activity,
        info: UpdateInfo,
        force: Boolean,
        showDialog: Boolean
    ) {
        if (activity.isFinishing || activity.isDestroyed) return

        if (isNewerVersion(info.version, BuildConfig.VERSION_NAME)) {
            currentBannerRef?.invoke(info)
            postUpdateNotification(activity.applicationContext, info, force = force)
            val key = "${activity.javaClass.name}:${info.version}"
            if (showDialog && (force || !shownForActivityAndVersion.contains(key))) {
                showUpdateDialog(activity, info, currentLogRef)
            }
        } else if (force) {
            Toast.makeText(
                activity,
                "Bạn đang dùng phiên bản mới nhất (v${BuildConfig.VERSION_NAME}).",
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    fun showUpdateDialog(
        activity: Activity,
        info: UpdateInfo,
        onLog: ((String) -> Unit)? = null
    ) {
        if (activity.isFinishing || activity.isDestroyed) return
        val key = "${activity.javaClass.name}:${info.version}"
        val firstTimeInScreen = shownForActivityAndVersion.add(key)

        val verClean = info.version.removePrefix("v").removePrefix("V")
        if (firstTimeInScreen) {
            onLog?.invoke("🆕 Đã có bản cập nhật mới trên GitHub: v$verClean")
        }

        val msg = buildString {
            append("Đã có phiên bản mới: v$verClean\n")
            append("Phiên bản hiện tại: v${BuildConfig.VERSION_NAME}")
            if (info.notes.isNotBlank()) {
                val trimmedNotes = if (info.notes.length > 500) info.notes.take(500) + "..." else info.notes
                append("\n\nNội dung cập nhật:\n$trimmedNotes")
            }
        }

        StyledPopup.show(
            activity = activity,
            title = "Có bản cập nhật mới",
            message = msg,
            buttons = listOf(
                PopupButton(label = "Update", isPrimary = true) {
                    openUpdatePage(activity, info)
                },
                PopupButton(label = "Để sau", isPrimary = false)
            )
        )
    }
}
