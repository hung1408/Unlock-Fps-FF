package com.unlockfps.ff

import android.Manifest
import android.animation.ValueAnimator
import android.app.ActivityManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.IBinder
import android.os.StatFs
import android.provider.OpenableColumns
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.animation.PathInterpolator
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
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

    private var shizukuShellService: IShellService? = null
    private var adbShellService: TcpShellService? = null
    private var pendingPairAfterNotifPerm = false
    private var pendingAutoNavigate = false
    private var currentTab = 0 // 0 = Trang chủ, 1 = Ghép nối
    private val tabColorAnims = mutableMapOf<Int, ValueAnimator>()

    private val shellService: IShellService?
        get() {
            val adb = adbShellService
            if (adb != null && adb.isAlive()) return adb
            val shz = shizukuShellService
            if (shz != null && runCatching { shz.asBinder().isBinderAlive }.getOrDefault(false)) return shz
            return null
        }

    private val adbStateListener: (TcpShellService?) -> Unit = { svc ->
        adbShellService = svc
        runOnUiThread {
            updateShizukuBadge()
            if (svc != null && svc.isAlive()) {
                loadDeviceInfo()
                val pendingFps = pendingStartAfterShizuku
                pendingStartAfterShizuku = null
                if (pendingFps != null && !isRunning) {
                    startUnlockFps(pendingFps)
                }
            }
        }
    }

    private val notifPermLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) {
            UpdateChecker.notifyIfUpdateCached(this)
        }
        if (pendingPairAfterNotifPerm) {
            pendingPairAfterNotifPerm = false
            launchAdbPairingFlow(autoNavigate = pendingAutoNavigate)
            pendingAutoNavigate = false
        }
    }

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
                shizukuShellService = IShellService.Stub.asInterface(binder)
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
            shizukuShellService = null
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
            shizukuShellService = null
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
        installCrashRecorder()
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        WindowInsetsControllerCompat(window, binding.root).apply {
            isAppearanceLightStatusBars = false
            isAppearanceLightNavigationBars = false
        }
        ViewCompat.setOnApplyWindowInsetsListener(binding.rootContainer) { _, windowInsets ->
            val bars = windowInsets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            binding.rootContainer.setPadding(bars.left, bars.top, bars.right, 0)
            val density = resources.displayMetrics.density
            (binding.floatingNavBar.layoutParams as? ViewGroup.MarginLayoutParams)?.let { lp ->
                lp.bottomMargin = bars.bottom + (14 * density).toInt()
                binding.floatingNavBar.layoutParams = lp
            }
            binding.scrollContent.setPadding(
                binding.scrollContent.paddingLeft,
                binding.scrollContent.paddingTop,
                binding.scrollContent.paddingRight,
                bars.bottom + (96 * density).toInt()
            )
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

        LocalAdbManager.addListener(adbStateListener)
        AdbPairingService.onStatusLog = { msg -> runOnUiThread { appendLog(msg) } }
        adbShellService = LocalAdbManager.getHelperService()

        Shizuku.addRequestPermissionResultListener(shizukuPermissionListener)
        Shizuku.addBinderReceivedListenerSticky(shizukuBinderListener)
        Shizuku.addBinderDeadListener(shizukuDeadListener)

        setupListeners()
        loadDeviceInfo()
        val appTag = if (isGlobalEdition) "Unlock Fps FF & MAX" else "Unlock Fps FreeFire VN"
        binding.tvAppVersionSub.text = "${BuildConfig.VERSION_NAME} • $appTag"
        binding.tvAppVersionSub.setOnClickListener {
            maybeRequestNotifPermission(force = true)
            appendLog("🔄 Đang kiểm tra bản cập nhật trên GitHub...")
            UpdateChecker.checkForUpdate(
                this,
                force = true,
                showDialog = true,
                onLog = { msg -> appendLog(msg) },
                onUpdateAvailable = { info -> showUpdateBanner(info) }
            )
        }
        appendLog("✅ Kích hoạt thành công")
        showLastCrashIfAny()
        if (LocalAdbManager.isPaired(this)) {
            tryAutoConnectAdb(silent = true)
        }
        syncShizukuState(autoRequestPermission = true)
        maybeRequestNotifPermission(force = false)
        UpdateChecker.checkForUpdate(
            this,
            force = false,
            showDialog = true,
            onLog = { msg -> appendLog(msg) },
            onUpdateAvailable = { info -> showUpdateBanner(info) }
        )
    }

    private fun maybeRequestNotifPermission(force: Boolean) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) return
        val prefs = getSharedPreferences("uf_prefs", MODE_PRIVATE)
        if (!force && prefs.getBoolean("asked_notif_perm", false)) return
        prefs.edit().putBoolean("asked_notif_perm", true).apply()
        notifPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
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
        adbShellService = LocalAdbManager.getHelperService()
        if (adbShellService == null && LocalAdbManager.isPaired(this)) {
            tryAutoConnectAdb(silent = true)
        }
        syncShizukuState(autoRequestPermission = true)
    }

    override fun onDestroy() {
        super.onDestroy()
        LocalAdbManager.removeListener(adbStateListener)
        AdbPairingService.onStatusLog = null
        Shizuku.removeRequestPermissionResultListener(shizukuPermissionListener)
        Shizuku.removeBinderReceivedListener(shizukuBinderListener)
        Shizuku.removeBinderDeadListener(shizukuDeadListener)
        runCatching { Shizuku.unbindUserService(userServiceArgs, serviceConnection, true) }
        LocalAdbManager.disconnectHelper()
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
            val adbAlive = adbShellService?.isAlive() == true
            val shzAlive = runCatching { Shizuku.pingBinder() }.getOrDefault(false)
            val perm = hasShizukuPermission()
            appendLog("🔍 Trạng thái: adbWifi=$adbAlive, paired=${LocalAdbManager.isPaired(this)}, shizuku=$shzAlive, perm=$perm, service=${shellService != null}")
        }

        // 2 tab dạng pill nổi: Trang chủ / Ghép nối
        binding.tabHome.setOnClickListener { switchTab(0) }
        binding.tabPairing.setOnClickListener { switchTab(1) }

        binding.btnPairAuto.setOnClickListener {
            if (isAccessibilityServiceEnabled()) {
                pendingStartAfterShizuku = null
                startAdbPairingWithPermission(autoNavigate = true)
            } else {
                showAutoPairAccessibilityDialog()
            }
        }
        binding.btnPairManual.setOnClickListener {
            pendingStartAfterShizuku = null
            startAdbPairingWithPermission(autoNavigate = false)
        }
        binding.btnPairReconnect.setOnClickListener {
            tryAutoConnectAdb(silent = false)
        }
        binding.btnOpenAccessibility.setOnClickListener {
            openAccessibilitySettings()
        }
        binding.btnOpenAppInfo.setOnClickListener {
            openAppInfoSettings()
        }
        binding.btnUseShizuku.setOnClickListener {
            val shzAlive = runCatching { Shizuku.pingBinder() }.getOrDefault(false)
            if (!shzAlive) {
                openShizukuApp()
            } else if (!hasShizukuPermission()) {
                runCatching { Shizuku.requestPermission(1001) }
                    .onFailure { appendLog("❌ Lỗi xin quyền Shizuku: ${it.message}") }
            } else {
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

    private fun animateTabTextAndIcon(
        tv: TextView,
        iv: android.widget.ImageView,
        fromColor: Int,
        toColor: Int,
        toAlpha: Float
    ) {
        val ease = PathInterpolator(0.4f, 0.0f, 0.2f, 1.0f)
        tabColorAnims[tv.id]?.cancel()
        val anim = ValueAnimator.ofArgb(fromColor, toColor).apply {
            duration = 260L
            interpolator = ease
            addUpdateListener { a ->
                val c = a.animatedValue as Int
                tv.setTextColor(c)
                iv.imageTintList = ColorStateList.valueOf(c)
            }
            start()
        }
        tabColorAnims[tv.id] = anim
        iv.animate().cancel()
        iv.animate()
            .alpha(toAlpha)
            .setDuration(260L)
            .setInterpolator(ease)
            .start()
    }

    private fun switchTab(tabIndex: Int) {
        if (currentTab == tabIndex) return
        val prevTab = currentTab
        currentTab = tabIndex
        val onHome = tabIndex == 0
        val activeColor = Color.parseColor("#C8C8C8")
        val inactiveColor = Color.parseColor("#9E9E9E")
        val ease = PathInterpolator(0.4f, 0.0f, 0.2f, 1.0f)

        // Trượt khung pill bên trong từ tab cũ sang tab mới
        val slideBlock = {
            val targetX = if (onHome) 0f else (binding.tabPairing.x - binding.tabHome.x)
            val targetW = if (onHome) binding.tabHome.width else binding.tabPairing.width
            if (targetW > 0 && binding.navActiveIndicator.layoutParams.width != targetW) {
                binding.navActiveIndicator.layoutParams = binding.navActiveIndicator.layoutParams.apply {
                    width = targetW
                }
            }
            binding.navActiveIndicator.animate().cancel()
            binding.navActiveIndicator.animate()
                .translationX(targetX)
                .setDuration(280L)
                .setInterpolator(ease)
                .start()
        }
        if (binding.tabPairing.width > 0) slideBlock() else binding.floatingNavBar.post(slideBlock)

        if (onHome) {
            animateTabTextAndIcon(binding.tvTabHome, binding.ivTabHome, inactiveColor, activeColor, 1f)
            animateTabTextAndIcon(binding.tvTabPairing, binding.ivTabPairing, activeColor, inactiveColor, 0.72f)
        } else {
            animateTabTextAndIcon(binding.tvTabHome, binding.ivTabHome, activeColor, inactiveColor, 0.72f)
            animateTabTextAndIcon(binding.tvTabPairing, binding.ivTabPairing, inactiveColor, activeColor, 1f)
            updateShizukuBadge()
        }

        // Chuyển nhẹ nội dung giữa 2 tab
        val inPanel = if (onHome) binding.panelHome else binding.panelPairing
        val outPanel = if (onHome) binding.panelPairing else binding.panelHome
        val dir = if (tabIndex > prevTab) 1f else -1f
        val offsetPx = 18f * resources.displayMetrics.density

        outPanel.animate().cancel()
        inPanel.animate().cancel()
        outPanel.visibility = View.GONE
        outPanel.alpha = 1f
        outPanel.translationX = 0f

        inPanel.visibility = View.VISIBLE
        inPanel.alpha = 0f
        inPanel.translationX = offsetPx * dir
        inPanel.animate()
            .alpha(1f)
            .translationX(0f)
            .setDuration(240L)
            .setInterpolator(ease)
            .start()

        binding.rootScroll.scrollTo(0, 0)
    }

    private fun updateShizukuBadge() {
        val adbAlive = adbShellService?.isAlive() == true
        val shzSvcAlive = shizukuShellService != null && runCatching { shizukuShellService?.asBinder()?.isBinderAlive == true }.getOrDefault(false)
        val shzBinder = runCatching { Shizuku.pingBinder() }.getOrDefault(false)
        val paired = LocalAdbManager.isPaired(this)
        val accEnabled = isAccessibilityServiceEnabled()

        when {
            adbAlive -> {
                binding.btnShizukuStatus.setBackgroundResource(R.drawable.bg_pill_green)
                binding.btnShizukuStatus.setTextColor(Color.parseColor("#86EFAC"))
                binding.btnShizukuStatus.text = "ĐÃ BẬT ADB WIFI"
                binding.tvPairStatusTitle.setTextColor(Color.parseColor("#86EFAC"))
                binding.tvPairStatusTitle.text = "Đã kết nối ADB Wi-Fi"
            }
            shzSvcAlive -> {
                binding.btnShizukuStatus.setBackgroundResource(R.drawable.bg_pill_green)
                binding.btnShizukuStatus.setTextColor(Color.parseColor("#86EFAC"))
                binding.btnShizukuStatus.text = "ĐÃ BẬT SHIZUKU"
                binding.tvPairStatusTitle.setTextColor(Color.parseColor("#86EFAC"))
                binding.tvPairStatusTitle.text = "Đã kết nối Shizuku"
            }
            LocalAdbManager.isConnectingNow() || (shzBinder && hasShizukuPermission()) -> {
                binding.btnShizukuStatus.setBackgroundResource(R.drawable.bg_pill_green)
                binding.btnShizukuStatus.setTextColor(Color.parseColor("#86EFAC"))
                binding.btnShizukuStatus.text = "ĐANG KẾT NỐI..."
                binding.tvPairStatusTitle.setTextColor(Color.parseColor("#FDE68A"))
                binding.tvPairStatusTitle.text = "Đang kết nối..."
            }
            shzBinder -> {
                binding.btnShizukuStatus.setBackgroundResource(R.drawable.bg_pill_red)
                binding.btnShizukuStatus.setTextColor(Color.parseColor("#FDE68A"))
                binding.btnShizukuStatus.text = "CẤP QUYỀN SHIZUKU"
                binding.tvPairStatusTitle.setTextColor(Color.parseColor("#FDE68A"))
                binding.tvPairStatusTitle.text = "Chưa cấp quyền Shizuku"
            }
            else -> {
                binding.btnShizukuStatus.setBackgroundResource(R.drawable.bg_pill_red)
                binding.btnShizukuStatus.setTextColor(Color.parseColor("#FCA5A5"))
                binding.btnShizukuStatus.text = "BẬT ADB WIFI"
                binding.tvPairStatusTitle.setTextColor(Color.parseColor("#FCA5A5"))
                binding.tvPairStatusTitle.text = "Chưa kết nối"
            }
        }

        val pairTxt = if (paired) "Đã ghép nối" else "Chưa ghép nối"
        val accTxt = if (accEnabled) "Đã bật" else "Chưa bật"
        binding.tvPairStatusDetail.text = "ADB Wi-Fi: $pairTxt • Hỗ trợ tiếp cận: $accTxt"
        binding.btnOpenAccessibility.text = if (accEnabled) {
            "✅ Đã bật Hỗ trợ tiếp cận (Tự động ghép nối)"
        } else {
            "Bật Hỗ trợ tiếp cận (Tự động ghép nối)"
        }
        binding.btnPairReconnect.isEnabled = paired && !adbAlive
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

    private fun installCrashRecorder() {
        val prev = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            runCatching {
                val trace = android.util.Log.getStackTraceString(throwable).take(1200)
                getSharedPreferences("uf_crash", MODE_PRIVATE).edit()
                    .putString("last_crash", "${throwable.javaClass.name}: ${throwable.message}\n$trace")
                    .commit()
            }
            prev?.uncaughtException(thread, throwable)
        }
    }

    private fun showLastCrashIfAny() {
        val crashPrefs = getSharedPreferences("uf_crash", MODE_PRIVATE)
        val last = crashPrefs.getString("last_crash", null)
        if (!last.isNullOrBlank()) {
            appendLog("❌ Lỗi crash lần trước:\n${last.take(800)}")
            crashPrefs.edit().remove("last_crash").apply()
        }
    }

    private fun tryAutoConnectAdb(silent: Boolean) {
        if (adbShellService?.isAlive() == true || LocalAdbManager.isConnectingNow()) return
        if (!silent) appendLog("⏳ Đang tự kết nối ADB Wi-Fi...")
        updateShizukuBadge()
        uiScope.launch {
            val svc = try {
                withContext(Dispatchers.IO) {
                    LocalAdbManager.autoConnectAndStartHelper(applicationContext, 5000L) { msg ->
                        runOnUiThread { appendLog(msg) }
                    }
                }
            } catch (t: Throwable) {
                runOnUiThread {
                    appendLog("⚠️ Lỗi ADB Wi-Fi: ${t.javaClass.simpleName}: ${t.message}")
                }
                null
            }
            if (svc == null && !silent) {
                val err = LocalAdbManager.getLastError()
                appendLog("⚠️ Chưa tự kết nối được ADB Wi-Fi: $err")
            }
            updateShizukuBadge()
        }
    }

    private fun openWirelessDebuggingSettings() {
        val candidates = listOf(
            Intent("android.settings.WIRELESS_DEBUGGING_SETTINGS"),
            Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS),
            Intent(Settings.ACTION_SETTINGS)
        )
        for (it in candidates) {
            it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            val ok = runCatching {
                startActivity(it)
                true
            }.getOrDefault(false)
            if (ok) return
        }
    }

    private fun isAccessibilityServiceEnabled(): Boolean {
        val enabled = Settings.Secure.getString(
            contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ) ?: return false
        val target = "$packageName/${AdbPairingAccessibilityService::class.java.name}"
        val shortTarget = "$packageName/.${AdbPairingAccessibilityService::class.java.simpleName}"
        return enabled.split(':').any { it.equals(target, ignoreCase = true) || it.equals(shortTarget, ignoreCase = true) }
    }

    private fun startAdbPairingWithPermission(autoNavigate: Boolean) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            pendingPairAfterNotifPerm = true
            pendingAutoNavigate = autoNavigate
            notifPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            return
        }
        launchAdbPairingFlow(autoNavigate = autoNavigate)
    }

    private fun launchAdbPairingFlow(autoNavigate: Boolean) {
        AdbPairingService.start(this, autoNavigate = autoNavigate)
        if (autoNavigate) {
            appendLog("⚡ Đang tự đẩy vào Gỡ lỗi Wi-Fi để tự động ghép nối...")
        } else {
            appendLog("📡 Đã bật ghép nối ADB Wi-Fi. Hãy mở 'Gỡ lỗi qua Wi-Fi' → 'Ghép nối thiết bị bằng mã ghép nối'.")
        }
        openWirelessDebuggingSettings()
    }

    private fun openAppInfoSettings() {
        runCatching {
            startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                data = Uri.parse("package:$packageName")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            })
        }
        Toast.makeText(
            this,
            "Nhấn dấu 3 chấm góc trên → 'Cho phép cài đặt bị hạn chế'",
            Toast.LENGTH_LONG
        ).show()
    }

    private fun openAccessibilitySettings() {
        runCatching {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            })
        }
        Toast.makeText(
            this,
            "Bật 'Unlock Fps — Tự động ghép nối ADB Wi-Fi'",
            Toast.LENGTH_LONG
        ).show()
    }

    private fun showAutoPairAccessibilityDialog() {
        StyledPopup.show(
            activity = this,
            title = "Ghép nối tự động",
            message = "Tính năng tự động cần bật dịch vụ Hỗ trợ tiếp cận của Unlock Fps để tự mở Gỡ lỗi Wi-Fi, bấm Ghép nối bằng mã và tự đọc mã 6 số (chỉ chạy trong tối đa 60 giây khi ghép nối).\n\n" +
                "Trên Android 13+, nếu công tắc bị mờ ('cài đặt bị hạn chế'), hãy bấm 'Thông tin app' → dấu 3 chấm → 'Cho phép cài đặt bị hạn chế'.",
            buttons = listOf(
                PopupButton(label = "Cho phép", isPrimary = true) { openAccessibilitySettings() },
                PopupButton(label = "Thông tin app", isPrimary = false) { openAppInfoSettings() },
                PopupButton(label = "Thủ công", isPrimary = false) {
                    startAdbPairingWithPermission(autoNavigate = false)
                }
            )
        )
    }

    /** Yêu cầu bật ADB Wi-Fi nội bộ (ưu tiên) hoặc Shizuku (dự phòng) trước khi chạy. */
    private fun ensureShizukuReadyForRun(fps: String): Boolean {
        if (shellService != null) return true

        val shzAlive = runCatching { Shizuku.pingBinder() }.getOrDefault(false)
        if (shzAlive && hasShizukuPermission()) {
            pendingStartAfterShizuku = fps
            appendLog("⏳ Đang kết nối dịch vụ Shizuku...")
            bindShizukuService()
            updateShizukuBadge()
            return false
        }

        pendingStartAfterShizuku = fps
        appendLog("⚠️ Chưa kết nối ADB Wi-Fi / Shizuku — chuyển sang tab Ghép nối.")
        switchTab(1)
        updateShizukuBadge()
        return false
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
        val line = "[$ts] $msg"
        binding.tvLog.append("$line\n")
        binding.logScroll.post { binding.logScroll.fullScroll(android.view.View.FOCUS_DOWN) }
        binding.tvPairLogPreview.text = line
    }

    private fun showPatternPickerDialog() {
        val density = resources.displayMetrics.density
        val boardPx = (260 * density).toInt()

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, (4 * density).toInt(), 0, (4 * density).toInt())
            gravity = Gravity.CENTER_HORIZONTAL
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

        StyledPopup.show(
            activity = this,
            title = "Hình vẽ mở khóa",
            customView = root,
            buttons = listOf(
                PopupButton(label = "Lưu", isPrimary = true) {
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
                },
                PopupButton(label = "Xóa lại", isPrimary = false, dismissOnClick = false) {
                    patternView.clearPattern()
                },
                PopupButton(label = "Hủy", isPrimary = false)
            )
        )
    }
}
