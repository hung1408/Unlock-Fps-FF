package com.unlockfps.ff

import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.unlockfps.ff.databinding.ActivityLoginBinding
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class LoginActivity : AppCompatActivity() {

    private lateinit var binding: ActivityLoginBinding
    private val uiScope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private var isRegisterMode = false
    private var isBusy = false
    private lateinit var deviceId: String

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        binding = ActivityLoginBinding.inflate(layoutInflater)
        setContentView(binding.root)

        WindowInsetsControllerCompat(window, binding.root).apply {
            isAppearanceLightStatusBars = false
            isAppearanceLightNavigationBars = false
        }
        ViewCompat.setOnApplyWindowInsetsListener(binding.loginRootScroll) { v, windowInsets ->
            val bars = windowInsets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            windowInsets
        }

        deviceId = AuthClient.getDeviceId(this)
        binding.tvDeviceId.text = "Mã thiết bị: $deviceId • Giới hạn 2 thiết bị"

        binding.tabLogin.setOnClickListener { setMode(false) }
        binding.tabRegister.setOnClickListener { setMode(true) }
        binding.btnAuthSubmit.setOnClickListener { handleSubmit() }
        binding.btnContactFb.setOnClickListener {
            openContactUrl(AuthClient.getContactFacebookUrl(this), "Facebook")
        }
        binding.btnContactZalo.setOnClickListener {
            openContactUrl(AuthClient.getContactZaloUrl(this), "Zalo")
        }

        // Tự động kiểm tra lại phiên đăng nhập đã lưu (để khóa ngay nếu admin tắt kích hoạt)
        val saved = AuthClient.getSavedSession(this)
        if (saved != null) {
            binding.etUsername.setText(saved.first)
            binding.etPassword.setText(saved.second)
            autoVerify(saved.first, saved.second)
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        uiScope.cancel()
    }

    private fun setMode(register: Boolean) {
        if (isBusy) return
        isRegisterMode = register
        binding.tvAuthStatus.visibility = View.GONE
        binding.contactGroup.visibility = View.GONE
        if (register) {
            binding.tabRegister.setBackgroundResource(R.drawable.bg_btn_blue)
            binding.tabRegister.setTextColor(Color.WHITE)
            binding.tabLogin.setBackgroundColor(Color.TRANSPARENT)
            binding.tabLogin.setTextColor(Color.parseColor("#9CA3AF"))
            binding.confirmGroup.visibility = View.VISIBLE
            binding.btnAuthSubmit.text = "Tạo tài khoản"
        } else {
            binding.tabLogin.setBackgroundResource(R.drawable.bg_btn_blue)
            binding.tabLogin.setTextColor(Color.WHITE)
            binding.tabRegister.setBackgroundColor(Color.TRANSPARENT)
            binding.tabRegister.setTextColor(Color.parseColor("#9CA3AF"))
            binding.confirmGroup.visibility = View.GONE
            binding.btnAuthSubmit.text = "Đăng nhập"
        }
    }

    private fun showStatus(msg: String, isSuccess: Boolean = false, showContact: Boolean = false) {
        binding.tvAuthStatus.text = msg
        binding.tvAuthStatus.setTextColor(
            Color.parseColor(if (isSuccess) "#4ADE80" else "#FCA5A5")
        )
        binding.tvAuthStatus.visibility = View.VISIBLE
        if (showContact) {
            updateContactVisibility()
        } else {
            binding.contactGroup.visibility = View.GONE
        }
    }

    private fun needsAdminContact(res: AuthResult): Boolean {
        return res.code in setOf("PENDING", "NOT_ACTIVE", "DEVICE_LIMIT") ||
            res.msg.contains("quản trị viên", ignoreCase = true)
    }

    private fun updateContactVisibility() {
        val fb = AuthClient.getContactFacebookUrl(this)
        val zalo = AuthClient.getContactZaloUrl(this)
        binding.btnContactFb.visibility = if (fb.isNotBlank() || zalo.isBlank()) View.VISIBLE else View.GONE
        binding.btnContactZalo.visibility = if (zalo.isNotBlank() || fb.isBlank()) View.VISIBLE else View.GONE
        binding.contactGroup.visibility = View.VISIBLE
    }

    private fun openContactUrl(url: String, label: String) {
        if (url.isBlank()) {
            Toast.makeText(this, "Chưa cấu hình link $label quản trị viên.", Toast.LENGTH_SHORT).show()
            return
        }
        runCatching {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        }.onFailure {
            Toast.makeText(this, "Không mở được $label: $url", Toast.LENGTH_SHORT).show()
        }
    }

    private fun setBusy(busy: Boolean, label: String? = null) {
        isBusy = busy
        binding.btnAuthSubmit.isEnabled = !busy
        binding.tabLogin.isEnabled = !busy
        binding.tabRegister.isEnabled = !busy
        binding.btnAuthSubmit.text = label ?: if (isRegisterMode) "Tạo tài khoản" else "Đăng nhập"
    }

    private fun autoVerify(user: String, pass: String) {
        setBusy(true, "Đang kiểm tra tài khoản...")
        showStatus("Đang xác thực tài khoản & thiết bị...", isSuccess = true)
        uiScope.launch {
            val res = withContext(Dispatchers.IO) {
                AuthClient.request(applicationContext, "verify", user, pass, deviceId)
            }
            setBusy(false)
            if (res.ok) {
                openMain(res.username)
            } else {
                AuthClient.clearSession(this@LoginActivity)
                showStatus(res.msg, isSuccess = false, showContact = needsAdminContact(res))
            }
        }
    }

    private fun handleSubmit() {
        if (isBusy) return
        val user = binding.etUsername.text?.toString()?.trim().orEmpty()
        val pass = binding.etPassword.text?.toString().orEmpty()
        if (user.length < 3) {
            showStatus("Tên tài khoản phải từ 3 ký tự trở lên.")
            return
        }
        if (pass.length < 6) {
            showStatus("Mật khẩu phải từ 6 ký tự trở lên.")
            return
        }
        if (isRegisterMode) {
            val confirm = binding.etConfirmPassword.text?.toString().orEmpty()
            if (pass != confirm) {
                showStatus("Mật khẩu nhập lại không khớp.")
                return
            }
        }

        val action = if (isRegisterMode) "register" else "login"
        setBusy(true, if (isRegisterMode) "Đang tạo tài khoản..." else "Đang đăng nhập...")
        binding.tvAuthStatus.visibility = View.GONE
        binding.contactGroup.visibility = View.GONE

        uiScope.launch {
            val res = withContext(Dispatchers.IO) {
                AuthClient.request(applicationContext, action, user, pass, deviceId)
            }
            setBusy(false)
            if (res.ok) {
                if (isRegisterMode) {
                    setMode(false)
                    showStatus(res.msg, isSuccess = true, showContact = needsAdminContact(res))
                } else {
                    AuthClient.saveSession(this@LoginActivity, res.username.ifBlank { user }, pass)
                    openMain(res.username.ifBlank { user })
                }
            } else {
                showStatus(res.msg, isSuccess = false, showContact = needsAdminContact(res))
            }
        }
    }

    private fun openMain(username: String) {
        val intent = Intent(this, MainActivity::class.java).apply {
            putExtra("auth_username", username)
        }
        startActivity(intent)
        finish()
    }
}
