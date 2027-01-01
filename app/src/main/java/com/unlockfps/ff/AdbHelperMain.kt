package com.unlockfps.ff

import android.os.Looper
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileOutputStream
import java.net.InetAddress
import java.net.Socket
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.system.exitProcess

/**
 * Chạy trực tiếp bằng app_process (uid=2000 com.android.shell) qua kết nối ADB Wi-Fi nội bộ.
 * Không gọi ActivityThread.bindApplication()/LoadedApk.makeApplicationInner() nên tránh hoàn toàn
 * lỗi NullPointerException của Shizuku gốc trên máy MediaTek / Android 15-17.
 */
object AdbHelperMain {

    private fun readStr(dis: DataInputStream): String {
        val len = dis.readInt()
        if (len <= 0) return ""
        val buf = ByteArray(len)
        dis.readFully(buf)
        return String(buf, Charsets.UTF_8)
    }

    private fun writeStr(dos: DataOutputStream, value: String) {
        val bytes = value.toByteArray(Charsets.UTF_8)
        dos.writeInt(bytes.size)
        if (bytes.isNotEmpty()) {
            dos.write(bytes)
        }
    }

    private fun writeFileBytes(dos: DataOutputStream, path: String) {
        val f = File(path)
        if (!f.isFile || f.length() < 256L || f.length() > 32L * 1024L * 1024L) {
            dos.writeInt(0)
            return
        }
        val bytes = runCatching { f.readBytes() }.getOrNull()
        if (bytes == null || bytes.isEmpty()) {
            dos.writeInt(0)
            return
        }
        dos.writeInt(bytes.size)
        dos.write(bytes)
    }

    @JvmStatic
    fun main(args: Array<String>) {
        if (args.size < 2) {
            System.err.println("AdbHelperMain: missing port/token")
            exitProcess(1)
        }
        val port = args[0].toIntOrNull() ?: run {
            System.err.println("AdbHelperMain: invalid port")
            exitProcess(1)
        }
        val token = args[1]

        runCatching {
            if (Looper.myLooper() == null) {
                Looper.prepareMainLooper()
            }
        }

        val impl = ShellUserService()
        var socket: Socket? = null
        try {
            socket = Socket(InetAddress.getLoopbackAddress(), port).apply {
                tcpNoDelay = true
                soTimeout = 0
            }
            val dis = DataInputStream(BufferedInputStream(socket.getInputStream(), 65536))
            val dos = DataOutputStream(BufferedOutputStream(socket.getOutputStream(), 65536))

            writeStr(dos, token)
            dos.flush()

            val authResp = readStr(dis)
            if (authResp != "AUTH_OK") {
                System.err.println("AdbHelperMain: auth rejected")
                exitProcess(2)
            }

            while (true) {
                val cmd = try {
                    readStr(dis)
                } catch (_: Exception) {
                    break
                }
                when (cmd) {
                    "PING" -> {
                        writeStr(dos, "OK")
                        dos.flush()
                    }
                    "EXEC" -> {
                        val shCmd = readStr(dis)
                        val timeoutSec = dis.readInt()
                        val out = impl.exec(shCmd, timeoutSec)
                        writeStr(dos, out)
                        dos.flush()
                    }
                    "COPY" -> {
                        val dstPath = readStr(dis)
                        val lastModifiedMs = dis.readLong()
                        val totalLen = dis.readLong()
                        val err = try {
                            val dst = File(dstPath)
                            dst.parentFile?.mkdirs()
                            FileOutputStream(dst).use { fos ->
                                val buf = ByteArray(65536)
                                var remaining = totalLen
                                while (remaining > 0L) {
                                    val want = minOf(buf.size.toLong(), remaining).toInt()
                                    val n = dis.read(buf, 0, want)
                                    if (n < 0) throw java.io.EOFException("Unexpected EOF while copying $dstPath")
                                    fos.write(buf, 0, n)
                                    remaining -= n
                                }
                            }
                            if (lastModifiedMs > 0L) {
                                dst.setLastModified(lastModifiedMs)
                                val touchT = SimpleDateFormat("yyyyMMddHHmm.ss", Locale.US).format(Date(lastModifiedMs))
                                val safeDst = dstPath.replace("\"", "\\\"")
                                impl.exec("touch -t $touchT \"$safeDst\"", 4)
                            }
                            ""
                        } catch (e: Exception) {
                            "ERR: ${e.javaClass.simpleName}: ${e.message}"
                        }
                        writeStr(dos, err)
                        dos.flush()
                    }
                    "CAP_MAIN" -> {
                        val pfd = impl.captureScreenFd()
                        runCatching { pfd?.close() }
                        writeFileBytes(dos, "/data/local/tmp/uf_ocr_screen.png")
                        dos.flush()
                    }
                    "VD_CREATE" -> {
                        val w = dis.readInt()
                        val h = dis.readInt()
                        val dpi = dis.readInt()
                        val id = impl.createVirtualDisplay(w, h, dpi)
                        dos.writeInt(id)
                        dos.flush()
                    }
                    "VD_ERR" -> {
                        writeStr(dos, impl.getLastVdError())
                        dos.flush()
                    }
                    "VD_CAP" -> {
                        val pfd = impl.captureVirtualDisplayFd()
                        runCatching { pfd?.close() }
                        writeFileBytes(dos, "/data/local/tmp/uf_ocr_vd.png")
                        dos.flush()
                    }
                    "VD_DESTROY" -> {
                        impl.destroyVirtualDisplay()
                        writeStr(dos, "OK")
                        dos.flush()
                    }
                    "SCAN" -> {
                        val dir = readStr(dis)
                        writeStr(dos, impl.scanBackupDir(dir))
                        dos.flush()
                    }
                    "DELETE" -> {
                        val path = readStr(dis)
                        dos.writeInt(impl.deletePath(path))
                        dos.flush()
                    }
                    "DESTROY" -> {
                        impl.destroyVirtualDisplay()
                        writeStr(dos, "BYE")
                        dos.flush()
                        break
                    }
                    else -> {
                        writeStr(dos, "UNKNOWN")
                        dos.flush()
                    }
                }
            }
        } catch (e: Exception) {
            System.err.println("AdbHelperMain error: ${e.javaClass.simpleName}: ${e.message}")
        } finally {
            runCatching { impl.destroyVirtualDisplay() }
            runCatching { socket?.close() }
            exitProcess(0)
        }
    }
}
