package com.unlockfps.ff

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.view.View
import android.widget.Toast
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

    fun getApiUrl(context: Context): String {
        val fromAsset = readAssetTrimmed(context, "auth_url.txt")
        if (fromAsset.startsWith("https://") || fromAsset.startsWith("http://")) {
            return fromAsset
        }
        return AuthConfig.AUTH_API_URL.trim().trim('"', '\'')
    }

    private fun readAssetTrimmed(context: Context, assetName: String): String {
        return runCatching {
            context.assets.open(assetName).bufferedReader(Charsets.UTF_8).use { it.readText() }
                .trim()
                .trim('"', '\'')
        }.getOrDefault("")
    }

    private fun resolveContactUrl(context: Context, assetName: String, fallback: String, isZalo: Boolean): String {
        val candidates = listOf(readAssetTrimmed(context, assetName), fallback.trim().trim('"', '\''))
        for (raw in candidates) {
            if (raw.isBlank() || raw.contains("PASTE_", ignoreCase = true)) continue
            if (raw.startsWith("https://", ignoreCase = true) || raw.startsWith("http://", ignoreCase = true)) {
                return raw
            }
            if (isZalo && raw.all { it.isDigit() || it == '+' || it == ' ' }) {
                val digits = raw.replace(" ", "")
                if (digits.length >= 8) return "https://zalo.me/$digits"
            }
            return "https://$raw"
        }
        return ""
    }

    fun getContactFacebookUrl(context: Context): String =
        resolveContactUrl(context, "contact_fb.txt", AuthConfig.ADMIN_FACEBOOK_URL, isZalo = false)

    fun getContactZaloUrl(context: Context): String =
        resolveContactUrl(context, "contact_zalo.txt", AuthConfig.ADMIN_ZALO_URL, isZalo = true)

    fun openContactUrl(context: Context, isZalo: Boolean) {
        val url = if (isZalo) getContactZaloUrl(context) else getContactFacebookUrl(context)
        val label = if (isZalo) "Zalo" else "Facebook"
        if (url.isBlank()) {
            Toast.makeText(context, "Chưa cấu hình link $label quản trị viên.", Toast.LENGTH_SHORT).show()
            return
        }
        runCatching {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
        }.onFailure {
            Toast.makeText(context, "Không mở được $label: $url", Toast.LENGTH_SHORT).show()
        }
    }

    fun bindContactButtons(context: Context, fbBtn: View, zaloBtn: View) {
        fbBtn.setOnClickListener { openContactUrl(context, isZalo = false) }
        zaloBtn.setOnClickListener { openContactUrl(context, isZalo = true) }
    }

    fun request(context: Context, action: String, username: String, password: String, deviceId: String): AuthResult {
        val baseUrl = getApiUrl(context)
        if (!baseUrl.startsWith("https://")) {
            return AuthResult(
                ok = false,
                code = "NO_URL",
                msg = "Chưa cấu hình URL Google Apps Script trong assets/auth_url.txt!"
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
                if (loc.contains("accounts.google.com")) {
                    return AuthResult(
                        ok = false,
                        code = "NOT_PUBLIC",
                        msg = "Web App chưa mở công khai! Trong Apps Script → Deploy → hãy chọn 'Ai có quyền truy cập: Bất kỳ ai (Anyone)' và dùng link /exec."
                    )
                }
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

            val trimmed = rawText.trimStart()
            if (trimmed.startsWith("<")) {
                val title = Regex("<title[^>]*>(.*?)</title>", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
                    .find(rawText)?.groupValues?.getOrNull(1)?.trim().orEmpty()
                val detail = if (title.isNotBlank()) " ($title)" else ""
                return AuthResult(
                    ok = false,
                    code = "HTML_RESP",
                    msg = "Apps Script trả về HTML$detail — kiểm tra lại link /exec và đặt quyền truy cập Web App là 'Bất kỳ ai (Anyone)'!"
                )
            }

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
