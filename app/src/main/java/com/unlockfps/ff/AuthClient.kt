package com.unlockfps.ff

import android.annotation.SuppressLint
import android.content.Context
import android.os.Build
import android.provider.Settings
import org.json.JSONObject
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

data class AuthResult(
    val ok: Boolean,
    val code: String,
    val msg: String,
    val username: String = "",
    val devicesUsed: Int = 0
)

object AuthClient {

    private const val PREF_AUTH = "uf_auth"

    @SuppressLint("HardwareIds")
    fun getDeviceId(context: Context): String {
        val rawId = runCatching {
            Settings.Secure.getString(context.contentResolver, Settings.Secure.ANDROID_ID)
        }.getOrNull().orEmpty()
        val seed = if (rawId.isNotBlank()) rawId else "${Build.BOARD}:${Build.DEVICE}:${Build.MODEL}"
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(seed.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
            .take(10)
        val modelTag = Build.MODEL.replace(Regex("[^A-Za-z0-9]"), "").take(12).ifBlank { "PHONE" }
        return "AND-$modelTag-$digest"
    }

    fun request(action: String, username: String, password: String, deviceId: String): AuthResult {
        val baseUrl = AuthConfig.AUTH_API_URL.trim()
        if (!baseUrl.startsWith("https://")) {
            return AuthResult(
                ok = false,
                code = "NO_URL",
                msg = "Chưa cấu hình URL Google Apps Script trong AuthConfig.kt!"
            )
        }

        return try {
            val payload = JSONObject().apply {
                put("action", action)
                put("username", username.trim())
                put("password", password)
                put("device_id", deviceId)
            }.toString()

            var conn = (URL(baseUrl).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                instanceFollowRedirects = false
                connectTimeout = 15000
                readTimeout = 15000
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
                setRequestProperty("Accept", "application/json")
            }

            OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use {
                it.write(payload)
                it.flush()
            }

            var status = conn.responseCode
            var hops = 0
            while (status in listOf(301, 302, 303, 307, 308) && hops < 5) {
                val loc = conn.getHeaderField("Location") ?: break
                conn.disconnect()
                conn = (URL(loc).openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    instanceFollowRedirects = false
                    connectTimeout = 15000
                    readTimeout = 15000
                    setRequestProperty("Accept", "application/json")
                }
                status = conn.responseCode
                hops++
            }

            val stream = if (status in 200..299) conn.inputStream else (conn.errorStream ?: conn.inputStream)
            val rawText = stream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            conn.disconnect()

            val json = JSONObject(rawText)
            AuthResult(
                ok = json.optBoolean("ok", false),
                code = json.optString("code", ""),
                msg = json.optString("msg", "Lỗi không xác định"),
                username = json.optString("username", username.trim()),
                devicesUsed = json.optInt("devices_used", 0)
            )
        } catch (e: Exception) {
            AuthResult(
                ok = false,
                code = "NET_ERR",
                msg = "Không kết nối được máy chủ: ${e.message}"
            )
        }
    }

    fun saveSession(context: Context, username: String, password: String) {
        context.getSharedPreferences(PREF_AUTH, Context.MODE_PRIVATE).edit()
            .putString("username", username.trim())
            .putString("password", password)
            .apply()
    }

    fun getSavedSession(context: Context): Pair<String, String>? {
        val prefs = context.getSharedPreferences(PREF_AUTH, Context.MODE_PRIVATE)
        val u = prefs.getString("username", null)?.trim()
        val p = prefs.getString("password", null)
        return if (!u.isNullOrBlank() && !p.isNullOrEmpty()) u to p else null
    }

    fun clearSession(context: Context) {
        context.getSharedPreferences(PREF_AUTH, Context.MODE_PRIVATE).edit().clear().apply()
    }
}
