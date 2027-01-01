package com.unlockfps.ff

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.RemoteInput
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Foreground Service hiển thị thông báo có ô nhập mã ghép nối 6 số (giống Shizuku),
 * lắng nghe mDNS _adb-tls-pairing._tcp / _adb-tls-connect._tcp, và hỗ trợ chế độ
 * tự động (isAutoNavigate) để AccessibilityService tự mở Gỡ lỗi Wi-Fi & đọc mã 6 số.
 */
class AdbPairingService : Service() {

    companion object {
        private const val CHANNEL_ID = "uf_adb_pairing"
        private const val NOTIF_ID = 4201
        private const val KEY_CODE = "adb_pairing_code"
        private const val AUTO_TIMEOUT_MS = 60_000L

        const val ACTION_START = "com.unlockfps.ff.ADB_PAIR_START"
        const val ACTION_STOP = "com.unlockfps.ff.ADB_PAIR_STOP"
        const val ACTION_REPLY = "com.unlockfps.ff.ADB_PAIR_REPLY"
        const val ACTION_AUTO_CODE = "com.unlockfps.ff.ADB_PAIR_AUTO_CODE"

        const val EXTRA_CODE = "code"
        const val EXTRA_HOST = "host"
        const val EXTRA_PORT = "port"
        const val EXTRA_AUTO_NAVIGATE = "auto_navigate"

        @Volatile
        var isPairingActive: Boolean = false
            private set

        @Volatile
        var isAutoNavigate: Boolean = false
            private set

        @Volatile
        var discoveredPairHost: String = "127.0.0.1"
            private set

        @Volatile
        var discoveredPairPort: Int = -1
            private set

        @Volatile
        var discoveredConnectHost: String = "127.0.0.1"
            private set

        @Volatile
        var discoveredConnectPort: Int = -1
            private set

        var onStatusLog: ((String) -> Unit)? = null

        fun start(context: Context, autoNavigate: Boolean = false) {
            val intent = Intent(context, AdbPairingService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_AUTO_NAVIGATE, autoNavigate)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stop(context: Context) {
            context.startService(Intent(context, AdbPairingService::class.java).apply {
                action = ACTION_STOP
            })
        }

        fun submitPairingCode(context: Context, code: String, fallbackHost: String? = null, fallbackPort: Int = -1) {
            val clean = code.filter { it.isDigit() }
            if (clean.length != 6) return
            val intent = Intent(context, AdbPairingService::class.java).apply {
                action = ACTION_AUTO_CODE
                putExtra(EXTRA_CODE, clean)
                if (!fallbackHost.isNullOrBlank()) putExtra(EXTRA_HOST, fallbackHost)
                if (fallbackPort > 0) putExtra(EXTRA_PORT, fallbackPort)
            }
            runCatching { context.startService(intent) }
        }
    }

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val pairingInFlight = AtomicBoolean(false)
    private var pairMdns: AdbMdnsDiscovery? = null
    private var connectMdns: AdbMdnsDiscovery? = null
    private var timeoutJob: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                cleanupAndStop()
                return START_NOT_STICKY
            }
            ACTION_REPLY -> {
                val bundle = RemoteInput.getResultsFromIntent(intent)
                val code = bundle?.getCharSequence(KEY_CODE)?.toString().orEmpty().filter { it.isDigit() }
                if (code.length == 6) {
                    performPair(code, discoveredPairHost, discoveredPairPort)
                } else {
                    updateNotification("Mã ghép nối phải gồm đúng 6 chữ số.", allowReply = true)
                }
                return START_NOT_STICKY
            }
            ACTION_AUTO_CODE -> {
                val code = intent.getStringExtra(EXTRA_CODE).orEmpty().filter { it.isDigit() }
                val fHost = intent.getStringExtra(EXTRA_HOST)?.takeIf { it.isNotBlank() } ?: discoveredPairHost
                val fPort = intent.getIntExtra(EXTRA_PORT, -1).takeIf { it > 0 } ?: discoveredPairPort
                if (code.length == 6) {
                    performPair(code, fHost, fPort)
                }
                return START_NOT_STICKY
            }
            else -> {
                isPairingActive = true
                isAutoNavigate = intent?.getBooleanExtra(EXTRA_AUTO_NAVIGATE, false) == true
                discoveredPairPort = -1
                discoveredConnectPort = -1
                val hint = if (isAutoNavigate) {
                    "Đang tự động mở Gỡ lỗi Wi-Fi & ghép nối..."
                } else {
                    "Mở Gỡ lỗi qua Wi-Fi → Ghép nối bằng mã ghép nối"
                }
                val notif = buildNotification(hint, allowReply = true)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
                } else {
                    startForeground(NOTIF_ID, notif)
                }
                startMdns()
                scheduleTimeout()
                onStatusLog?.invoke(
                    if (isAutoNavigate) "⚡ Đang tự động ghép nối ADB Wi-Fi..."
                    else "📡 Đang tìm cổng Gỡ lỗi qua Wi-Fi..."
                )
            }
        }
        return START_NOT_STICKY
    }

    private fun scheduleTimeout() {
        timeoutJob?.cancel()
        timeoutJob = scope.launch {
            delay(AUTO_TIMEOUT_MS)
            if (isPairingActive && !pairingInFlight.get()) {
                onStatusLog?.invoke("⏱️ Hết 60 giây chờ ghép nối ADB Wi-Fi.")
                cleanupAndStop()
            }
        }
    }

    private fun startMdns() {
        pairMdns?.stop()
        connectMdns?.stop()
        pairMdns = AdbMdnsDiscovery(
            this,
            AdbMdnsDiscovery.SERVICE_PAIRING,
            onFound = { host, port ->
                discoveredPairHost = host
                discoveredPairPort = port
                updateNotification("Đã tìm thấy cổng $port — nhập mã 6 số tại đây", allowReply = true)
                onStatusLog?.invoke("📡 Đã thấy cổng ghép nối ADB Wi-Fi: $host:$port")
            },
            onLost = {
                discoveredPairPort = -1
            }
        ).also { it.start() }

        connectMdns = AdbMdnsDiscovery(
            this,
            AdbMdnsDiscovery.SERVICE_CONNECT,
            onFound = { host, port ->
                discoveredConnectHost = host
                discoveredConnectPort = port
            }
        ).also { it.start() }
    }

    private fun performPair(code: String, host: String, port: Int) {
        if (!pairingInFlight.compareAndSet(false, true)) return
        isAutoNavigate = false
        updateNotification("Đang ghép nối với mã $code...", allowReply = false)
        scope.launch {
            try {
                var targetHost = host
                var targetPort = port
                if (targetPort <= 0) {
                    repeat(20) {
                        if (discoveredPairPort > 0) {
                            targetHost = discoveredPairHost
                            targetPort = discoveredPairPort
                            return@repeat
                        }
                        delay(250)
                    }
                }
                if (targetPort <= 0) {
                    updateNotification("Chưa tìm thấy cổng ghép nối. Hãy mở lại hộp thoại mã 6 số.", allowReply = true)
                    onStatusLog?.invoke("⚠️ Chưa tìm thấy cổng ghép nối mDNS.")
                    return@launch
                }

                val ok = LocalAdbManager.pair(applicationContext, targetHost, targetPort, code)
                if (!ok) {
                    val err = LocalAdbManager.getLastError()
                    updateNotification("Ghép nối thất bại ($err). Thử nhập lại mã mới.", allowReply = true)
                    onStatusLog?.invoke("❌ Ghép nối ADB Wi-Fi thất bại: $err")
                    return@launch
                }

                updateNotification("Ghép nối thành công! Đang kết nối dịch vụ...", allowReply = false)
                onStatusLog?.invoke("✅ Ghép nối ADB Wi-Fi thành công! Đang kết nối...")
                delay(500)

                val svc = if (discoveredConnectPort > 0) {
                    LocalAdbManager.connectAndStartHelper(applicationContext, discoveredConnectHost, discoveredConnectPort) { msg ->
                        onStatusLog?.invoke(msg)
                    }
                } else {
                    LocalAdbManager.autoConnectAndStartHelper(applicationContext, 6000L) { msg ->
                        onStatusLog?.invoke(msg)
                    }
                }
                if (svc != null) {
                    updateNotification("Đã kết nối ADB Wi-Fi thành công!", allowReply = false)
                    runCatching {
                        startActivity(Intent(applicationContext, MainActivity::class.java).apply {
                            addFlags(
                                Intent.FLAG_ACTIVITY_NEW_TASK or
                                    Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or
                                    Intent.FLAG_ACTIVITY_SINGLE_TOP
                            )
                        })
                    }
                    delay(800)
                    cleanupAndStop()
                } else {
                    val err = LocalAdbManager.getLastError()
                    updateNotification("Đã ghép nối nhưng chưa kết nối được ($err).", allowReply = false)
                    onStatusLog?.invoke("⚠️ Đã ghép nối nhưng chưa kết nối được: $err")
                }
            } finally {
                pairingInFlight.set(false)
            }
        }
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val ch = NotificationChannel(
                CHANNEL_ID,
                "Ghép nối ADB Wi-Fi",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "Nhập mã ghép nối 6 số Gỡ lỗi qua Wi-Fi"
                setShowBadge(false)
            }
            nm.createNotificationChannel(ch)
        }
    }

    private fun updateNotification(text: String, allowReply: Boolean) {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIF_ID, buildNotification(text, allowReply))
    }

    private fun buildNotification(text: String, allowReply: Boolean): Notification {
        val openAppPi = PendingIntent.getActivity(
            this,
            10,
            Intent(this, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopPi = PendingIntent.getService(
            this,
            11,
            Intent(this, AdbPairingService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setContentTitle("Unlock Fps — Ghép nối ADB Wi-Fi")
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setContentIntent(openAppPi)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .addAction(0, "Đóng", stopPi)

        if (allowReply) {
            val remoteInput = RemoteInput.Builder(KEY_CODE)
                .setLabel("Nhập mã ghép nối 6 số")
                .build()
            val replyIntent = Intent(this, AdbPairingService::class.java).apply {
                action = ACTION_REPLY
            }
            val replyFlags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
            } else {
                PendingIntent.FLAG_UPDATE_CURRENT
            }
            val replyPi = PendingIntent.getService(this, 12, replyIntent, replyFlags)
            val replyAction = NotificationCompat.Action.Builder(
                0,
                "Nhập mã 6 số",
                replyPi
            ).addRemoteInput(remoteInput).build()
            builder.addAction(replyAction)
        }
        return builder.build()
    }

    private fun cleanupAndStop() {
        isPairingActive = false
        isAutoNavigate = false
        timeoutJob?.cancel()
        pairMdns?.stop()
        connectMdns?.stop()
        pairMdns = null
        connectMdns = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        isPairingActive = false
        isAutoNavigate = false
        timeoutJob?.cancel()
        pairMdns?.stop()
        connectMdns?.stop()
        scope.cancel()
        super.onDestroy()
    }
}
