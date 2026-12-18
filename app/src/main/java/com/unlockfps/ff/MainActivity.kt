package com.unlockfps.ff

import android.app.ActivityManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.IBinder
import android.os.StatFs
import android.provider.OpenableColumns
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.widget.doAfterTextChanged
import com.unlockfps.ff.databinding.ActivityMainBinding
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import rikka.shizuku.Shizuku
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private val uiScope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private val stopFlag = AtomicBoolean(false)
    private var isRunning = false
    private var pendingFpsPick: String? = null
    private var pendingStartAfterShizuku: String? = null
    private var autoRequestedShizuku = false
    private var savedPattern: String = ""

    private var shellService: IShellService? = null
    private val userServiceArgs by lazy {
        Shizuku.UserServiceArgs(
            ComponentName(BuildConfig.APPLICATION_ID, ShellUserService::class.java.name)
        )
            .daemon(false)
            .processNameSuffix("shell_service")
            .debuggable(BuildConfig.DEBUG)
            .version(2)
    }

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            if (binder != null && binder.pingBinder()) {
                shellService = IShellService.Stub.asInterface(binder)
                runOnUiThread {
                    updateShizukuBadge()
                    loadDeviceInfo()
                    appendLog("✅ Đã kết nối dịch vụ Shizuku.")
                    val pendingFps = pendingStartAfterShizuku
                    pendingStartAfterShizuku = null
                    if (pendingFps != null && !isRunning) {
                        startUnlockFps(pendingFps)
                    }
                }
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            shellService = null
            runOnUiThread { updateShizukuBadge() }
        }
    }

    private val shizukuPermissionListener = Shizuku.OnRequestPermissionResultListener { _, grantResult ->
        if (grantResult == PackageManager.PERMISSION_GRANTED) {
            appendLog("✅ Đã được cấp quyền Shizuku, đang kết nối dịch vụ...")
            bindShizukuService()
        } else {
            pendingStartAfterShizuku = null
            appendLog("⚠️ Bạn đã từ chối quyền Shizuku.")
        }
        updateShizukuBadge()
    }

    private val shizukuBinderListener = Shizuku.OnBinderReceivedListener {
        runOnUiThread {
            appendLog("🔌 Đã nhận tín hiệu Shizuku.")
            syncShizukuState(autoRequestPermission = true)
        }
    }

    private val shizukuDeadListener = Shizuku.OnBinderDeadListener {
        runOnUiThread {
            shellService = null
            appendLog("⚠️ Kết nối Shizuku đã ngắt.")
            updateShizukuBadge()
        }
    }

    private val pickZipLauncher = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val fps = pendingFpsPick ?: return@registerForActivityResult
        pendingFpsPick = null
        if (uri == null) return@registerForActivityResult
        uiScope.launch {
            val copied = withContext(Dispatchers.IO) { savePickedZip(fps, uri) }
            if (copied != null) {
                appendLog("📦 Đã lưu file Unlock ${fps}FPS: ${copied.name}")
                startUnlockFps(fps)
            } else {
                appendLog("❌ Không đọc được file ZIP đã chọn.")
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        WindowInsetsControllerCompat(window, binding.root).apply {
            isAppearanceLightStatusBars = false
            isAppearanceLightNavigationBars = false
        }
        ViewCompat.setOnApplyWindowInsetsListener(binding.rootScroll) { v, windowInsets ->
            val bars = windowInsets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            windowInsets
        }

        // Bảo vệ màn hình chính: phải có phiên đăng nhập hợp lệ
        val savedSession = AuthClient.getSavedSession(this)
        if (savedSession == null) {
            startActivity(Intent(this, LoginActivity::class.java))
            finish()
            return
        }
        val activeUser = intent.getStringExtra("auth_username") ?: savedSession.first
        binding.btnLogout.text = "👤 $activeUser • Đăng xuất"
        binding.btnLogout.setOnClickListener {
            AuthClient.clearSession(this)
            startActivity(Intent(this, LoginActivity::class.java))
            finish()
        }
        AuthClient.bindContactButtons(
            this,
            binding.contactBar.btnContactFb,
            binding.contactBar.btnContactZalo
        )

        // Khôi phục Mật khẩu/PIN & Hình vẽ đã lưu
        val prefs = getSharedPreferences("uf_prefs", MODE_PRIVATE)
        binding.etPin.setText(prefs.getString("pin", ""))
        savedPattern = prefs.getString("pattern", "").orEmpty()

        Shizuku.addRequestPermissionResultListener(shizukuPermissionListener)
        Shizuku.addBinderReceivedListenerSticky(shizukuBinderListener)
        Shizuku.addBinderDeadListener(shizukuDeadListener)

        setupListeners()
        loadDeviceInfo()
        binding.tvAppVersionSub.text = "${BuildConfig.VERSION_NAME} • Unlock Fps FreeFire"
        binding.tvAppVersionSub.setOnClickListener {
            appendLog("🔄 Đang kiểm tra bản cập nhật...")
            UpdateChecker.checkForUpdate(
                this,
                force = true,
                showDialog = true,
                onLog = { msg -> appendLog(msg) },
                onUpdateAvailable = { info -> showUpdateBanner(info) }
            )
        }
        appendLog("Ứng dụng khởi động — Unlock Fps FreeFire v${BuildConfig.VERSION_NAME}")
        syncShizukuState(autoRequestPermission = true)
        UpdateChecker.checkForUpdate(
            this,
            force = false,
            showDialog = true,
            onLog = { msg -> appendLog(msg) },
            onUpdateAvailable = { info -> showUpdateBanner(info) }
        )
    }

    private fun showUpdateBanner(info: UpdateInfo) {
        val verClean = info.version.removePrefix("v").removePrefix("V")
        binding.tvUpdateTitle.text = "🆕 Đã có bản mới: v$verClean"
        binding.tvUpdateSub.text = "Hiện tại: v${BuildConfig.VERSION_NAME} • Nhấn Update để tải"
        binding.updateBannerCard.visibility = android.view.View.VISIBLE
        binding.btnBannerUpdate.setOnClickListener {
            UpdateChecker.openUpdatePage(this, info)
        }
        binding.updateBannerCard.setOnClickListener {
            UpdateChecker.showUpdateDialog(this, info) { msg -> appendLog(msg) }
        }
    }

    override fun onResume() {
        super.onResume()
        syncShizukuState(autoRequestPermission = true)
    }

    override fun onDestroy() {
        super.onDestroy()
        Shizuku.removeRequestPermissionResultListener(shizukuPermissionListener)
        Shizuku.removeBinderReceivedListener(shizukuBinderListener)
        Shizuku.removeBinderDeadListener(shizukuDeadListener)
        runCatching { Shizuku.unbindUserService(userServiceArgs, serviceConnection, true) }
        uiScope.cancel()
    }

    private fun syncShizukuState(autoRequestPermission: Boolean) {
        val alive = runCatching { Shizuku.pingBinder() }.getOrDefault(false)
        if (alive) {
            if (hasShizukuPermission()) {
                if (shellService == null) bindShizukuService()
            } else if (autoRequestPermission && !autoRequestedShizuku) {
                autoRequestedShizuku = true
                runCatching { Shizuku.requestPermission(1001) }
                    .onFailure { appendLog("❌ Lỗi xin quyền Shizuku: ${it.message}") }
            }
        }
        updateShizukuBadge()
    }

    private fun setupListeners() {
        binding.btnShizukuStatus.setOnClickListener {
            val alive = runCatching { Shizuku.pingBinder() }.getOrDefault(false)
            val perm = hasShizukuPermission()
            appendLog("🔍 Kiểm tra Shizuku: binder=$alive, perm=$perm, service=${shellService != null}")
            if (!alive) {
                openShizukuApp()
                return@setOnClickListener
            }
            if (!perm) {
                runCatching { Shizuku.requestPermission(1001) }
                    .onFailure { appendLog("❌ Lỗi xin quyền Shizuku: ${it.message}") }
            } else if (shellService == null || shellService?.asBinder()?.isBinderAlive != true) {
                bindShizukuService()
            }
        }

        binding.btnRun120.setOnClickListener { startUnlockFps("120") }
        binding.btnRun144.setOnClickListener { startUnlockFps("144") }
        binding.btnPatternPicker.setOnClickListener { showPatternPickerDialog() }
        binding.etPin.doAfterTextChanged { text ->
            if (binding.etPin.hasFocus() && !text.isNullOrEmpty() && savedPattern.isNotEmpty()) {
                savedPattern = ""
                getSharedPreferences("uf_prefs", MODE_PRIVATE).edit()
                    .putString("pattern", "")
                    .apply()
            }
        }

        binding.btnStop.setOnClickListener {
            stopFlag.set(true)
            appendLog("⏹️ Đã gửi yêu cầu dừng...")
        }

        binding.btnCopyLog.setOnClickListener {
            val cb = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cb.setPrimaryClip(ClipData.newPlainText("log", binding.tvLog.text))
            Toast.makeText(this, "Đã copy nhật ký", Toast.LENGTH_SHORT).show()
        }

        binding.btnClearLog.setOnClickListener {
            binding.tvLog.text = ""
        }
    }

    private fun hasShizukuPermission(): Boolean {
        return try {
            if (!Shizuku.pingBinder()) return false
            if (Shizuku.isPreV11()) return true
            Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        } catch (_: Exception) {
            false
        }
    }

    private fun bindShizukuService() {
        try {
            if (Shizuku.pingBinder() && hasShizukuPermission()) {
                Shizuku.bindUserService(userServiceArgs, serviceConnection)
            }
        } catch (e: Exception) {
            appendLog("❌ Không gắn được Shizuku UserService: ${e.message}")
        }
    }

    private fun updateShizukuBadge() {
        val alive = runCatching { Shizuku.pingBinder() }.getOrDefault(false)
        when {
            shellService != null -> {
                binding.btnShizukuStatus.setBackgroundResource(R.drawable.bg_pill_green)
                binding.btnShizukuStatus.setTextColor(Color.parseColor("#86EFAC"))
                binding.btnShizukuStatus.text = "ĐÃ BẬT SHIZUKU"
            }
            alive && hasShizukuPermission() -> {
                binding.btnShizukuStatus.setBackgroundResource(R.drawable.bg_pill_green)
                binding.btnShizukuStatus.setTextColor(Color.parseColor("#86EFAC"))
                binding.btnShizukuStatus.text = "ĐANG KẾT NỐI..."
            }
            alive -> {
                binding.btnShizukuStatus.setBackgroundResource(R.drawable.bg_pill_red)
                binding.btnShizukuStatus.setTextColor(Color.parseColor("#FDE68A"))
                binding.btnShizukuStatus.text = "CẤP QUYỀN SHIZUKU"
            }
            else -> {
                binding.btnShizukuStatus.setBackgroundResource(R.drawable.bg_pill_red)
                binding.btnShizukuStatus.setTextColor(Color.parseColor("#FCA5A5"))
                binding.btnShizukuStatus.text = "CHƯA BẬT SHIZUKU"
            }
        }
    }

    private fun loadDeviceInfo() {
        uiScope.launch {
            val info = withContext(Dispatchers.IO) { readDeviceInfo() }
            binding.tvMarketName.text = info["market"] ?: Build.MODEL
            binding.tvModel.text = Build.MODEL
            binding.tvAndroid.text = "${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT})"
            binding.tvRom.text = info["rom"] ?: Build.DISPLAY
            binding.tvChip.text = info["chip"] ?: Build.HARDWARE
            binding.tvRamRom.text = info["ram_rom"] ?: "—"
            binding.tvBattery.text = info["battery"] ?: "—"
        }
    }

    private fun readDeviceInfo(): Map<String, String> {
        val out = mutableMapOf<String, String>()
        val am = getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val memInfo = ActivityManager.MemoryInfo()
        am.getMemoryInfo(memInfo)
        val ramGb = ((memInfo.totalMem / (1024.0 * 1024.0 * 1024.0)) + 0.5).toInt()

        val stat = StatFs(Environment.getDataDirectory().path)
        val totalRom = stat.totalBytes / (1024L * 1024L * 1024L)
        val availRom = stat.availableBytes / (1024L * 1024L * 1024L)
        out["ram_rom"] = "${ramGb}GB / ${availRom}G / ${totalRom}G"

        val bat = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = bat?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val temp = (bat?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) ?: 0) / 10.0
        out["battery"] = if (level >= 0) "$level% • ${String.format(Locale.US, "%.1f°C", temp)}" else "—"

        val svc = shellService
        if (svc != null) {
            val mk = svc.exec("getprop ro.product.marketname", 2).ifBlank {
                svc.exec("getprop ro.product.vendor.marketname", 2)
            }
            val inc = svc.exec("getprop ro.build.version.incremental", 2)
            val soc = svc.exec("getprop ro.soc.model", 2).ifBlank {
                svc.exec("getprop ro.board.platform", 2)
            }
            if (mk.isNotBlank()) out["market"] = mk
            if (inc.isNotBlank()) out["rom"] = inc
            if (soc.isNotBlank()) out["chip"] = soc
        } else {
            out["market"] = "${Build.BRAND.replaceFirstChar { it.uppercase() }} ${Build.MODEL}"
        }
        return out
    }

    private fun resolveFpsZip(fps: String): Pair<File, Boolean>? {
        val candidates = if (fps == "120") {
            listOf("120fps.zip", "FFVN_120fps.zip", "FF_120fps.zip", "Unlock_120FPS.zip")
        } else {
            listOf("144fps.zip", "FFVN_144fps.zip", "FF_144fps.zip", "Unlock_144FPS.zip")
        }

        // 1. Ưu tiên file ZIP (kể cả đặt mật khẩu) đóng gói sẵn trong assets/
        val assetList = runCatching { assets.list("")?.toList() ?: emptyList() }.getOrDefault(emptyList())
        val matchedAsset = candidates.firstOrNull { assetList.contains(it) }
            ?: assetList.firstOrNull { it.lowercase(Locale.ROOT).endsWith(".zip") && it.contains(fps) }

        if (matchedAsset != null) {
            val tmpAssetCopy = File(cacheDir, "asset_${System.currentTimeMillis()}_$matchedAsset")
            assets.open(matchedAsset).use { inp ->
                tmpAssetCopy.outputStream().use { out -> inp.copyTo(out) }
            }
            return tmpAssetCopy to true
        }

        // 2. File đã chọn từ bộ nhớ máy trước đó
        val savedDir = File(filesDir, "fps_$fps")
        savedDir.listFiles()?.firstOrNull { it.isFile && it.name.endsWith(".zip", true) }?.let {
            return it to false
        }
        return null
    }

    private fun savePickedZip(fps: String, uri: Uri): File? {
        return try {
            var fileName = "FF_${fps}fps.zip"
            var lastMod = 0L
            contentResolver.query(uri, null, null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    val idxName = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (idxName >= 0) fileName = c.getString(idxName) ?: fileName
                    val idxMod = c.getColumnIndex(android.provider.DocumentsContract.Document.COLUMN_LAST_MODIFIED)
                    if (idxMod >= 0) lastMod = c.getLong(idxMod)
                }
            }
            val dir = File(filesDir, "fps_$fps").apply {
                if (exists()) deleteRecursively()
                mkdirs()
            }
            val outFile = File(dir, fileName)
            contentResolver.openInputStream(uri)?.use { inp ->
                outFile.outputStream().use { out -> inp.copyTo(out) }
            }
            if (lastMod > 0L) outFile.setLastModified(lastMod)
            outFile
        } catch (_: Exception) {
            null
        }
    }

    private fun openShizukuApp() {
        val launchShizuku = packageManager.getLaunchIntentForPackage("moe.shizuku.privileged.api")
        if (launchShizuku != null) {
            appendLog("ℹ️ Chưa nhận được Shizuku — đang mở app Shizuku để bạn bật/khởi chạy...")
            startActivity(launchShizuku)
        } else {
            appendLog("⚠️ Không tìm thấy app Shizuku trên máy.")
            Toast.makeText(this, "Hãy cài & bật Shizuku trên máy trước khi chạy", Toast.LENGTH_SHORT).show()
        }
    }

    /** Yêu cầu bật & cấp quyền Shizuku trước khi đọc/giải nén file ZIP. */
    private fun ensureShizukuReadyForRun(fps: String): Boolean {
        val alive = runCatching { Shizuku.pingBinder() }.getOrDefault(false)
        if (!alive) {
            pendingStartAfterShizuku = null
            appendLog("⚠️ Cần bật & cấp quyền Shizuku trước khi chạy!")
            AlertDialog.Builder(this)
                .setTitle("Yêu cầu quyền Shizuku")
                .setMessage("Bạn cần bật dịch vụ Shizuku và cấp quyền trước khi Unlock ${fps}FPS.")
                .setPositiveButton("Mở Shizuku") { _, _ -> openShizukuApp() }
                .setNegativeButton("Đóng", null)
                .show()
            updateShizukuBadge()
            return false
        }
        if (!hasShizukuPermission()) {
            pendingStartAfterShizuku = fps
            appendLog("🔐 Đang yêu cầu cấp quyền Shizuku...")
            runCatching { Shizuku.requestPermission(1001) }
                .onFailure {
                    pendingStartAfterShizuku = null
                    appendLog("❌ Lỗi xin quyền Shizuku: ${it.message}")
                }
            updateShizukuBadge()
            return false
        }
        val svc = shellService
        if (svc == null || !svc.asBinder().isBinderAlive) {
            shellService = null
            pendingStartAfterShizuku = fps
            appendLog("⏳ Đang kết nối dịch vụ Shizuku...")
            bindShizukuService()
            updateShizukuBadge()
            return false
        }
        return true
    }

    private fun startUnlockFps(fps: String) {
        if (isRunning) {
            Toast.makeText(this, "Đang xử lý, vui lòng chờ...", Toast.LENGTH_SHORT).show()
            return
        }

        // Bắt buộc có quyền & kết nối Shizuku TRƯỚC khi giải nén / thao tác file ZIP
        if (!ensureShizukuReadyForRun(fps)) {
            return
        }

        val resolved = resolveFpsZip(fps)
        if (resolved == null || !resolved.first.isFile) {
            pendingFpsPick = fps
            appendLog("📂 Chưa có file $fps FPS — hãy chọn file .zip trong bộ nhớ máy...")
            pickZipLauncher.launch(arrayOf("application/zip", "application/octet-stream", "*/*"))
            return
        }
        val (zipFile, deleteTempSrcAfter) = resolved
        val displayName = zipFile.name.replace(Regex("^asset_\\d+_"), "")

        isRunning = true
        stopFlag.set(false)
        setButtonsEnabled(false)
        val pin = binding.etPin.text?.toString() ?: ""
        val pattern = savedPattern
        getSharedPreferences("uf_prefs", MODE_PRIVATE).edit()
            .putString("pin", pin)
            .putString("pattern", pattern)
            .apply()
        appendLog("🚀 Bắt đầu Unlock ${fps}FPS: $displayName")

        uiScope.launch {
            withContext(Dispatchers.IO) {
                RestoreEngine.runRestoreFlow(
                    context = applicationContext,
                    srcZipFile = zipFile,
                    remoteNameHint = displayName,
                    pin = pin,
                    pattern = pattern,
                    shellService = shellService,
                    stopFlag = stopFlag,
                    deleteTempSrcAfter = deleteTempSrcAfter,
                    onStep = { step, label ->
                        runOnUiThread {
                            binding.tvStepSummary.text = "Bước $step/7: $label"
                        }
                    },
                    onProgress = { pct ->
                        runOnUiThread { binding.progressBar.progress = pct }
                    },
                    onLog = { msg ->
                        runOnUiThread { appendLog(msg) }
                    }
                )
            }
            isRunning = false
            setButtonsEnabled(true)
        }
    }

    private fun setButtonsEnabled(enabled: Boolean) {
        binding.btnRun120.isEnabled = enabled
        binding.btnRun144.isEnabled = enabled
        binding.btnStop.isEnabled = !enabled
    }

    private fun appendLog(msg: String) {
        val ts = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
        binding.tvLog.append("[$ts] $msg\n")
        binding.logScroll.post { binding.logScroll.fullScroll(android.view.View.FOCUS_DOWN) }
    }

    private fun showPatternPickerDialog() {
        val density = resources.displayMetrics.density
        val padH = (20 * density).toInt()
        val padV = (16 * density).toInt()
        val boardPx = (260 * density).toInt()

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(padH, padV, padH, (8 * density).toInt())
            gravity = Gravity.CENTER_HORIZONTAL
            setBackgroundColor(Color.parseColor("#16161B"))
        }

        val currentPat = savedPattern
        val seqTv = TextView(this).apply {
            text = if (currentPat.isBlank()) {
                "Vuốt nối các chấm như màn hình khóa"
            } else {
                "Thứ tự: ${currentPat.toCharArray().joinToString(" → ")}"
            }
            textSize = 13f
            setTextColor(Color.parseColor("#60A5FA"))
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, (10 * density).toInt())
        }
        root.addView(seqTv)

        val patternView = PatternLockView(this).apply {
            setInitialPattern(currentPat)
            onPatternChanged = { pat ->
                seqTv.text = if (pat.isBlank()) {
                    "Vuốt nối các chấm như màn hình khóa"
                } else {
                    "Thứ tự: ${pat.toCharArray().joinToString(" → ")}"
                }
            }
        }
        root.addView(patternView, LinearLayout.LayoutParams(boardPx, boardPx))

        val dialog = AlertDialog.Builder(this)
            .setTitle("Hình vẽ mở khóa")
            .setView(root)
            .setNeutralButton("Xóa lại", null)
            .setNegativeButton("Hủy", null)
            .setPositiveButton("Lưu") { _, _ ->
                val pat = patternView.getPatternString()
                savedPattern = pat
                val prefsEdit = getSharedPreferences("uf_prefs", MODE_PRIVATE).edit()
                    .putString("pattern", pat)
                if (pat.isNotBlank()) {
                    binding.etPin.setText("")
                    prefsEdit.putString("pin", "")
                    appendLog("🔒 Đã lưu hình vẽ mở khóa (${pat.length} điểm).")
                } else {
                    appendLog("🔓 Đã xóa hình vẽ mở khóa.")
                }
                prefsEdit.apply()
            }
            .create()

        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL)?.setOnClickListener {
                patternView.clearPattern()
            }
        }
        dialog.show()
    }
}
