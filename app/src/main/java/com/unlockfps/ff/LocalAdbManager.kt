package com.unlockfps.ff

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import io.github.muntashirakon.adb.AbsAdbConnectionManager
import org.conscrypt.Conscrypt
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.math.BigInteger
import java.net.InetAddress
import java.net.ServerSocket
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.Security
import java.security.Signature
import java.security.cert.Certificate
import java.security.cert.CertificateFactory
import java.security.spec.PKCS8EncodedKeySpec
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Quản lý kết nối Gỡ lỗi qua Wi-Fi nội bộ (ADB TLS 1.3 + SPAKE2) dựa trên libadb-android.
 * Tự giữ khóa RSA + chứng chỉ X.509 cục bộ, ghép nối 1 lần, các lần sau tự kết nối lại.
 */
object LocalAdbManager {

    private const val PREF_ADB = "uf_adb"
    private const val KEY_PAIRED = "paired"
    private const val FILE_PRIV_KEY = "adb_priv.pk8"
    private const val FILE_CERT = "adb_cert.der"

    @Volatile
    private var connManager: AppAdbConnManager? = null
    @Volatile
    private var helperService: TcpShellService? = null
    @Volatile
    private var helperStreamThread: Thread? = null
    @Volatile
    private var lastError: String = ""

    private val isConnecting = AtomicBoolean(false)
    private val listeners = CopyOnWriteArrayList<(TcpShellService?) -> Unit>()

    private class AppAdbConnManager(context: Context) : AbsAdbConnectionManager() {
        private val privKey: PrivateKey
        private val cert: Certificate

        init {
            runCatching {
                if (Security.getProvider("Conscrypt") == null) {
                    Security.insertProviderAt(Conscrypt.newProvider(), 1)
                }
            }
            runCatching { setApi(Build.VERSION.SDK_INT) }

            val appCtx = context.applicationContext
            val keyFile = File(appCtx.filesDir, FILE_PRIV_KEY)
            val certFile = File(appCtx.filesDir, FILE_CERT)
            val pair = loadOrGenerateKeys(keyFile, certFile)
            privKey = pair.first
            cert = pair.second
        }

        private fun derLen(len: Int): ByteArray {
            if (len < 0x80) return byteArrayOf(len.toByte())
            val out = ByteArrayOutputStream()
            var n = len
            val tmp = ByteArray(4)
            var idx = 0
            while (n > 0) {
                tmp[idx++] = (n and 0xFF).toByte()
                n = n ushr 8
            }
            out.write(0x80 or idx)
            for (i in idx - 1 downTo 0) out.write(tmp[i].toInt())
            return out.toByteArray()
        }

        private fun derTag(tag: Int, content: ByteArray): ByteArray {
            val out = ByteArrayOutputStream()
            out.write(tag)
            out.write(derLen(content.size))
            out.write(content)
            return out.toByteArray()
        }

        private fun derCat(vararg parts: ByteArray): ByteArray {
            val out = ByteArrayOutputStream()
            for (p in parts) out.write(p)
            return out.toByteArray()
        }

        private fun derSeq(vararg parts: ByteArray): ByteArray = derTag(0x30, derCat(*parts))
        private fun derSet(vararg parts: ByteArray): ByteArray = derTag(0x31, derCat(*parts))
        private fun derInt(value: BigInteger): ByteArray = derTag(0x02, value.toByteArray())
        private fun derOid(encoded: ByteArray): ByteArray = derTag(0x06, encoded)
        private fun derUtf8(s: String): ByteArray = derTag(0x0C, s.toByteArray(Charsets.UTF_8))
        private fun derNull(): ByteArray = byteArrayOf(0x05, 0x00)
        private fun derBitStr(bytes: ByteArray): ByteArray = derTag(0x03, derCat(byteArrayOf(0x00), bytes))

        private fun derTime(date: Date): ByteArray {
            val cal = Calendar.getInstance(TimeZone.getTimeZone("UTC")).apply { time = date }
            return if (cal.get(Calendar.YEAR) >= 2050) {
                val fmt = SimpleDateFormat("yyyyMMddHHmmss'Z'", Locale.US).apply {
                    timeZone = TimeZone.getTimeZone("UTC")
                }
                derTag(0x18, fmt.format(date).toByteArray(Charsets.US_ASCII))
            } else {
                val fmt = SimpleDateFormat("yyMMddHHmmss'Z'", Locale.US).apply {
                    timeZone = TimeZone.getTimeZone("UTC")
                }
                derTag(0x17, fmt.format(date).toByteArray(Charsets.US_ASCII))
            }
        }

        private fun generateSelfSignedX509(privKey: PrivateKey, pubKeyEncoded: ByteArray, cn: String): Certificate {
            // OID sha256WithRSAEncryption = 1.2.840.113549.1.1.11
            val oidSha256Rsa = byteArrayOf(0x2A, 0x86.toByte(), 0x48, 0x86.toByte(), 0xF7.toByte(), 0x0D, 0x01, 0x01, 0x0B)
            // OID commonName = 2.5.4.3
            val oidCn = byteArrayOf(0x55, 0x04, 0x03)

            val versionV3 = derTag(0xA0, derInt(BigInteger.valueOf(2)))
            val now = System.currentTimeMillis()
            val serial = BigInteger.valueOf(now).abs().max(BigInteger.ONE)
            val sigAlg = derSeq(derOid(oidSha256Rsa), derNull())
            val rdn = derSeq(derSet(derSeq(derOid(oidCn), derUtf8(cn))))
            val validity = derSeq(
                derTime(Date(now - 86_400_000L)),
                derTime(Date(now + 3650L * 86_400_000L))
            )
            val tbs = derSeq(versionV3, derInt(serial), sigAlg, rdn, validity, rdn, pubKeyEncoded)
            val sigBytes = Signature.getInstance("SHA256withRSA").run {
                initSign(privKey)
                update(tbs)
                sign()
            }
            val certDer = derSeq(tbs, sigAlg, derBitStr(sigBytes))
            val cf = CertificateFactory.getInstance("X.509")
            return cf.generateCertificate(ByteArrayInputStream(certDer))
        }

        private fun loadOrGenerateKeys(keyFile: File, certFile: File): Pair<PrivateKey, Certificate> {
            if (keyFile.isFile && certFile.isFile) {
                runCatching {
                    val kf = KeyFactory.getInstance("RSA")
                    val pk = kf.generatePrivate(PKCS8EncodedKeySpec(keyFile.readBytes()))
                    val cf = CertificateFactory.getInstance("X.509")
                    val c = certFile.inputStream().use { cf.generateCertificate(it) }
                    return pk to c
                }
            }

            val kpg = KeyPairGenerator.getInstance("RSA")
            kpg.initialize(2048, SecureRandom())
            val kp = kpg.generateKeyPair()
            val x509 = generateSelfSignedX509(kp.private, kp.public.encoded, "UnlockFpsADB")

            keyFile.writeBytes(kp.private.encoded)
            certFile.writeBytes(x509.encoded)
            return kp.private to x509
        }

        override fun getPrivateKey(): PrivateKey = privKey
        override fun getCertificate(): Certificate = cert
        override fun getDeviceName(): String = "UnlockFps-${Build.MODEL.replace(Regex("[^A-Za-z0-9]"), "").take(12).ifBlank { "PHONE" }}"
    }

    @Synchronized
    private fun ensureManager(context: Context): AppAdbConnManager {
        val existing = connManager
        if (existing != null) return existing
        val created = AppAdbConnManager(context.applicationContext)
        connManager = created
        return created
    }

    fun addListener(cb: (TcpShellService?) -> Unit) {
        listeners.addIfAbsent(cb)
    }

    fun removeListener(cb: (TcpShellService?) -> Unit) {
        listeners.remove(cb)
    }

    private fun notifyListeners(svc: TcpShellService?) {
        for (cb in listeners) {
            runCatching { cb(svc) }
        }
    }

    fun getHelperService(): TcpShellService? {
        val svc = helperService
        return if (svc != null && svc.isAlive()) svc else null
    }

    fun getLastError(): String = lastError

    fun isPaired(context: Context): Boolean =
        context.getSharedPreferences(PREF_ADB, Context.MODE_PRIVATE).getBoolean(KEY_PAIRED, false)

    private fun setPaired(context: Context, value: Boolean) {
        context.getSharedPreferences(PREF_ADB, Context.MODE_PRIVATE).edit()
            .putBoolean(KEY_PAIRED, value)
            .apply()
    }

    fun isConnectingNow(): Boolean = isConnecting.get()

    /** Nếu đã được cấp WRITE_SECURE_SETTINGS sau lần kết nối đầu, tự bật công tắc Gỡ lỗi Wi-Fi. */
    fun tryEnableWirelessAdb(context: Context): Boolean {
        val granted = context.checkSelfPermission(android.Manifest.permission.WRITE_SECURE_SETTINGS) ==
            PackageManager.PERMISSION_GRANTED
        if (!granted) return false
        return runCatching {
            Settings.Global.putInt(context.contentResolver, "adb_wifi_enabled", 1)
            true
        }.getOrDefault(false)
    }

    fun pair(context: Context, host: String, port: Int, pairingCode: String): Boolean {
        lastError = ""
        return try {
            val mgr = ensureManager(context)
            val ok = mgr.pair(host, port, pairingCode.trim())
            if (ok) {
                setPaired(context, true)
            } else {
                lastError = "Mã ghép nối không đúng hoặc cổng $port đã hết hạn."
            }
            ok
        } catch (t: Throwable) {
            lastError = "${t.javaClass.simpleName}: ${t.message}"
            false
        }
    }

    fun autoConnectAndStartHelper(
        context: Context,
        timeoutMs: Long = 5000L,
        onLog: ((String) -> Unit)? = null
    ): TcpShellService? {
        getHelperService()?.let { return it }
        if (!isConnecting.compareAndSet(false, true)) return null
        lastError = ""
        return try {
            tryEnableWirelessAdb(context)
            val mgr = ensureManager(context)
            val ok = try {
                mgr.autoConnect(context.applicationContext, timeoutMs)
            } catch (t: Throwable) {
                lastError = "${t.javaClass.simpleName}: ${t.message}"
                false
            }
            if (!ok) {
                if (lastError.isBlank()) lastError = "Chưa tìm thấy cổng Gỡ lỗi qua Wi-Fi."
                return null
            }
            setPaired(context, true)
            startHelperOverCurrentConnection(context, mgr, onLog)
        } catch (t: Throwable) {
            lastError = "${t.javaClass.simpleName}: ${t.message}"
            null
        } finally {
            isConnecting.set(false)
        }
    }

    fun connectAndStartHelper(
        context: Context,
        host: String,
        port: Int,
        onLog: ((String) -> Unit)? = null
    ): TcpShellService? {
        getHelperService()?.let { return it }
        if (!isConnecting.compareAndSet(false, true)) return null
        lastError = ""
        return try {
            val mgr = ensureManager(context)
            val ok = try {
                mgr.connect(host, port)
            } catch (t: Throwable) {
                lastError = "${t.javaClass.simpleName}: ${t.message}"
                false
            }
            if (!ok) {
                if (lastError.isBlank()) lastError = "Không kết nối được $host:$port"
                return null
            }
            setPaired(context, true)
            startHelperOverCurrentConnection(context, mgr, onLog)
        } catch (t: Throwable) {
            lastError = "${t.javaClass.simpleName}: ${t.message}"
            null
        } finally {
            isConnecting.set(false)
        }
    }

    private fun randomTokenHex(): String {
        val bytes = ByteArray(24)
        SecureRandom().nextBytes(bytes)
        return bytes.joinToString("") { "%02x".format(it) }
    }

    private fun readLenStr(dis: DataInputStream): String {
        val len = dis.readInt()
        if (len <= 0) return ""
        val buf = ByteArray(len)
        dis.readFully(buf)
        return String(buf, Charsets.UTF_8)
    }

    private fun writeLenStr(dos: DataOutputStream, value: String) {
        val bytes = value.toByteArray(Charsets.UTF_8)
        dos.writeInt(bytes.size)
        if (bytes.isNotEmpty()) dos.write(bytes)
    }

    private fun startHelperOverCurrentConnection(
        context: Context,
        mgr: AppAdbConnManager,
        onLog: ((String) -> Unit)?
    ): TcpShellService? {
        val appCtx = context.applicationContext
        val server = ServerSocket(0, 1, InetAddress.getLoopbackAddress())
        server.soTimeout = 10_000
        val port = server.localPort
        val token = randomTokenHex()
        val pkg = appCtx.packageName

        val launchCmd = "pm grant $pkg android.permission.WRITE_SECURE_SETTINGS 2>/dev/null || true; " +
            "APK=$(pm path $pkg | head -n1 | sed 's/^package://'); " +
            "exec env CLASSPATH=\"\$APK\" /system/bin/app_process /system/bin --nice-name=uf_adb_helper com.unlockfps.ff.AdbHelperMain $port $token"

        val streamErrBuf = StringBuilder()
        return try {
            val stream = mgr.openStream("shell:$launchCmd")
            val readerThread = Thread({
                runCatching {
                    stream.openInputStream().bufferedReader(Charsets.UTF_8).use { br ->
                        while (true) {
                            val line = br.readLine() ?: break
                            if (line.isNotBlank() && streamErrBuf.length < 400) {
                                synchronized(streamErrBuf) {
                                    streamErrBuf.append(line).append(' ')
                                }
                            }
                        }
                    }
                }
            }, "uf_adb_helper_stream").apply { isDaemon = true; start() }
            helperStreamThread = readerThread

            val client = server.accept().apply {
                tcpNoDelay = true
                soTimeout = 0
            }
            server.close()

            val dis = DataInputStream(BufferedInputStream(client.getInputStream(), 65536))
            val dos = DataOutputStream(BufferedOutputStream(client.getOutputStream(), 65536))
            val gotToken = readLenStr(dis)
            if (!MessageDigest.isEqual(gotToken.toByteArray(Charsets.UTF_8), token.toByteArray(Charsets.UTF_8))) {
                client.close()
                lastError = "Token xác thực helper không khớp."
                return null
            }
            writeLenStr(dos, "AUTH_OK")
            dos.flush()

            val proxy = TcpShellService(appCtx, client, dis, dos) {
                helperService = null
                notifyListeners(null)
            }
            helperService = proxy
            notifyListeners(proxy)
            onLog?.invoke("✅ Đã kết nối ADB Wi-Fi nội bộ.")
            proxy
        } catch (e: Exception) {
            runCatching { server.close() }
            val helperLog = synchronized(streamErrBuf) { streamErrBuf.toString().trim() }
            val extra = if (helperLog.isNotEmpty()) " | out=${helperLog.take(180)}" else ""
            lastError = "${e.javaClass.simpleName}: ${e.message}$extra"
            onLog?.invoke("⚠️ Chưa khởi chạy được helper ADB Wi-Fi: $lastError")
            null
        }
    }

    fun disconnectHelper() {
        val old = helperService
        helperService = null
        runCatching { old?.destroy() }
        helperStreamThread = null
        runCatching { connManager?.close() }
        notifyListeners(null)
    }
}
