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

    // Đặt true ở bản Global (Free Fire & Free Fire Max), false ở bản Free Fire VN
    private val isGlobalEdition = false
    private var selectedOs: String = RestoreEngine.TARGET_OS_XIAOMI
    private var selectedGame: String = "ff" // "ff" hoặc "ffmax" (chỉ dùng khi isGlobalEdition = true)
    private var hiddenRestore: Boolean = true

    private var shellService: IShellService? = null
    private val userServiceArgs by lazy {
        Shizuku.UserServiceArgs(
            ComponentName(BuildConfig.APPLICATION_ID, ShellUserService::class.java.name)
        )
            .daemon(false)
            .processNameSuffix("shell_service")
            .debuggable(BuildConfig.DEBUG)
            .version(6)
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

        val brandLow = "${Build.BRAND} ${Build.MANUFACTURER} ${Build.MODEL}".lowercase(Locale.ROOT)
        val defaultOs = if (brandLow.contains("nubia") || brandLow.contains("redmagic") || brandLow.contains("zte")) {
            RestoreEngine.TARGET_OS_REDMAGIC
        } else {
            RestoreEngine.TARGET_OS_XIAOMI
        }
        selectedOs = prefs.getString("target_os", defaultOs) ?: defaultOs
        selectedGame = prefs.getString("target_game", "ff") ?: "ff"
        hiddenRestore = true
        binding.cbHiddenRestore.isChecked = true
        binding.cbHiddenRestore.visibility = android.view.View.GONE
        binding.gameSelectorGroup.visibility = if (isGlobalEdition) android.view.View.VISIBLE else android.view.View.GONE
        updateSelectionUi()

        Shizuku.addRequestPermissionResultListener(shizukuPermissionListener)
        Shizuku.addBinderReceivedListenerSticky(shizukuBinderListener)
        Shizuku.addBinderDeadListener(shizukuDeadListener)

        setupListeners()
        loadDeviceInfo()
        val appTag = if (isGlobalEdition) "Unlock Fps FF & MAX" else "Unlock Fps FreeFire VN"
        binding.tvAppVersionSub.text = "${BuildConfig.VERSION_NAME} • $appTag"
        binding.tvAppVersionSub.setOnClickListener {
            appendLog("🔄 Đang kiểm tra bản cập nhật trên GitHub...")
            UpdateChecker.checkForUpdate(
                this,
                force = true,
                showDialog = true,
                onLog = { msg -> appendLog(msg) },
                onUpdateAvailable = { info -> showUpdateBanner(info) }
            )
        }
        appendLog("Ứng dụng khởi động — $appTag v${BuildConfig.VERSION_NAME}")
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
        binding.tvUpdateSub.text = "Hiện tại: v${BuildConfig.VERSION_NAME} • Nhấn Update để tải trên GitHub"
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

        binding.btnOsXiaomi.setOnClickListener {
            if (isRunning) return@setOnClickListener
            selectedOs = RestoreEngine.TARGET_OS_XIAOMI
            getSharedPreferences("uf_prefs", MODE_PRIVATE).edit().putString("target_os", selectedOs).apply()
            updateSelectionUi()
            appendLog("📱 Đã chọn chế độ: HyperOS/MIUI (Xiaomi Backup)")
        }
        binding.btnOsRedMagic.setOnClickListener {
            if (isRunning) return@setOnClickListener
            selectedOs = RestoreEngine.TARGET_OS_REDMAGIC
            getSharedPreferences("uf_prefs", MODE_PRIVATE).edit().putString("target_os", selectedOs).apply()
            updateSelectionUi()
            appendLog("📱 Đã chọn chế độ: Nubia UI (RedMagic Z-Backup)")
        }
        binding.btnGameFF.setOnClickListener {
            if (isRunning) return@setOnClickListener
            selectedGame = "ff"
            getSharedPreferences("uf_prefs", MODE_PRIVATE).edit().putString("target_game", selectedGame).apply()
            updateSelectionUi()
            appendLog("🎮 Đã chọn game: Free Fire")
        }
        binding.btnGameFFMax.setOnClickListener {
            if (isRunning) return@setOnClickListener
            selectedGame = "ffmax"
            getSharedPreferences("uf_prefs", MODE_PRIVATE).edit().putString("target_game", selectedGame).apply()
            updateSelectionUi()
            appendLog("🎮 Đã chọn game: Free Fire Max")
        }
        binding.cbHiddenRestore.setOnCheckedChangeListener { _, isChecked ->
            hiddenRestore = isChecked
            getSharedPreferences("uf_prefs", MODE_PRIVATE).edit().putBoolean("hidden_restore", isChecked).apply()
            appendLog(
                if (isChecked) "🖥️ Đã bật chạy trên màn hình ảo (thử nghiệm)."
                else "📱 Đã tắt màn hình ảo — sẽ mở app sao lưu trực tiếp."
            )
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

    private fun updateSelectionUi() {
        val isRedMagic = selectedOs == RestoreEngine.TARGET_OS_REDMAGIC
        if (isRedMagic) {
            binding.btnOsRedMagic.setBackgroundResource(R.drawable.bg_btn_blue)
            binding.btnOsRedMagic.setTextColor(Color.WHITE)
            binding.btnOsXiaomi.setBackgroundColor(Color.TRANSPARENT)
            binding.btnOsXiaomi.setTextColor(Color.parseColor("#9CA3AF"))
        } else {
            binding.btnOsXiaomi.setBackgroundResource(R.drawable.bg_btn_blue)
            binding.btnOsXiaomi.setTextColor(Color.WHITE)
            binding.btnOsRedMagic.setBackgroundColor(Color.TRANSPARENT)
            binding.btnOsRedMagic.setTextColor(Color.parseColor("#9CA3AF"))
        }

        if (isGlobalEdition) {
            val isMax = selectedGame == "ffmax"
            if (isMax) {
                binding.btnGameFFMax.setBackgroundResource(R.drawable.bg_btn_blue)
                binding.btnGameFFMax.setTextColor(Color.WHITE)
                binding.btnGameFF.setBackgroundColor(Color.TRANSPARENT)
                binding.btnGameFF.setTextColor(Color.parseColor("#9CA3AF"))
                binding.tvGameCardTitle.text = "Free Fire Max"
            } else {
                binding.btnGameFF.setBackgroundResource(R.drawable.bg_btn_blue)
                binding.btnGameFF.setTextColor(Color.WHITE)
                binding.btnGameFFMax.setBackgroundColor(Color.TRANSPARENT)
                binding.btnGameFFMax.setTextColor(Color.parseColor("#9CA3AF"))
                binding.tvGameCardTitle.text = "Free Fire"
            }
        } else {
            binding.tvGameCardTitle.text = "Free Fire VN"
        }
    }

    private fun currentZipStorageKey(fps: String): String {
        val osTag = if (selectedOs == RestoreEngine.TARGET_OS_REDMAGIC) "rm" else "xm"
        val gameTag = if (isGlobalEdition) selectedGame else "vn"
        return "fps_${osTag}_${gameTag}_$fps"
    }

    private fun resolveFpsZip(fps: String): Pair<File, Boolean>? {
        val isRm = selectedOs == RestoreEngine.TARGET_OS_REDMAGIC
        val osPrefix = if (isRm) "rm" else "xm"
        val isMax = isGlobalEdition && selectedGame == "ffmax"

        val candidates: List<String> = when {
            isGlobalEdition && isMax -> listOf(
                "${osPrefix}_ffmax_${fps}fps.zip",
                "${osPrefix}_ff_max_${fps}fps.zip",
                "${osPrefix}_max_${fps}fps.zip",
                "${osPrefix}_ffmax_${fps}.zip",
                "${osPrefix}_max_${fps}.zip"
            )
            isGlobalEdition && !isMax -> listOf(
                "${osPrefix}_ff_${fps}fps.zip",
                "${osPrefix}_${fps}fps.zip",
                "${osPrefix}_ff_${fps}.zip",
                "${osPrefix}_${fps}.zip"
            )
            isRm -> listOf(
                "rm_${fps}fps.zip",
                "rm_ff_${fps}fps.zip",
                "rm_${fps}.zip",
                "redmagic_${fps}fps.zip",
                "nubia_${fps}fps.zip"
            )
            else -> listOf(
                "xm_${fps}fps.zip",
                "xm_ff_${fps}fps.zip",
                "xm_${fps}.zip",
                "${fps}fps.zip",
                "FFVN_${fps}fps.zip",
                "FF_${fps}fps.zip",
                "Unlock_${fps}FPS.zip"
            )
        }

        // 1. Ưu tiên file ZIP (kể cả đặt mật khẩu) đóng gói sẵn trong assets/
        val assetList = runCatching { assets.list("")?.toList() ?: emptyList() }.getOrDefault(emptyList())
        val matchedAsset = candidates.firstNotNullOfOrNull { cand ->
            assetList.firstOrNull { it.equals(cand, ignoreCase = true) }
        } ?: assetList.firstOrNull { fn ->
            val low = fn.lowercase(Locale.ROOT)
            if (!low.endsWith(".zip") || !low.contains(fps)) return@firstOrNull false
            val looksRm = low.startsWith("rm_") || low.startsWith("rm-") || low.contains("redmagic") || low.contains("nubia")
            val looksMax = low.contains("ffmax") || low.contains("ff_max") || low.contains("_max") || low.contains("-max")
            if (isRm && !looksRm) return@firstOrNull false
            if (!isRm && looksRm) return@firstOrNull false
            if (isGlobalEdition && isMax && !looksMax) return@firstOrNull false
            if (isGlobalEdition && !isMax && looksMax) return@firstOrNull false
            true
        }

        if (matchedAsset != null) {
            val tmpAssetCopy = File(cacheDir, "asset_${System.currentTimeMillis()}_$matchedAsset")
            assets.open(matchedAsset).use { inp ->
                tmpAssetCopy.outputStream().use { out -> inp.copyTo(out) }
            }
            return tmpAssetCopy to true
        }

        // 2. File đã chọn từ bộ nhớ máy trước đó (tách riêng theo OS + Game + FPS)
        val savedDir = File(filesDir, currentZipStorageKey(fps))
        savedDir.listFiles()?.firstOrNull { it.isFile && it.name.endsWith(".zip", true) }?.let {
            return it to false
        }
        return null
    }

    private fun savePickedZip(fps: String, uri: Uri): File? {
        return try {
            val osPrefix = if (selectedOs == RestoreEngine.TARGET_OS_REDMAGIC) "rm" else "xm"
            var fileName = "${osPrefix}_${fps}fps.zip"
            var lastMod = 0L
            contentResolver.query(uri, null, null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    val idxName = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (idxName >= 0) fileName = c.getString(idxName) ?: fileName
                    val idxMod = c.getColumnIndex(android.provider.DocumentsContract.Document.COLUMN_LAST_MODIFIED)
                    if (idxMod >= 0) lastMod = c.getLong(idxMod)
                }
            }
            val dir = File(filesDir, currentZipStorageKey(fps)).apply {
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

        val osLabel = if (selectedOs == RestoreEngine.TARGET_OS_REDMAGIC) "Nubia UI (Z-Backup)" else "HyperOS/MIUI"
        val gameLabel = if (isGlobalEdition) (if (selectedGame == "ffmax") "FF Max" else "FF") else "FF VN"
        val resolved = resolveFpsZip(fps)
        if (resolved == null || !resolved.first.isFile) {
            pendingFpsPick = fps
            appendLog("📂 Chưa có file $osLabel • $gameLabel ${fps}FPS — hãy chọn file .zip trong bộ nhớ máy...")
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
        appendLog("🚀 Bắt đầu Unlock $gameLabel ${fps}FPS [$osLabel]: $displayName")

        val activeOs = selectedOs
        val useHiddenMode = hiddenRestore
        uiScope.launch {
            withContext(Dispatchers.IO) {
                RestoreEngine.runRestoreFlow(
                    context = applicationContext,
                    srcZipFile = zipFile,
                    remoteNameHint = displayName,
                    pin = pin,
                    pattern = pattern,
                    targetOs = activeOs,
                    hiddenMode = useHiddenMode,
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
        binding.btnOsXiaomi.isEnabled = enabled
        binding.btnOsRedMagic.isEnabled = enabled
        binding.btnGameFF.isEnabled = enabled
        binding.btnGameFFMax.isEnabled = enabled
        binding.cbHiddenRestore.isEnabled = enabled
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
