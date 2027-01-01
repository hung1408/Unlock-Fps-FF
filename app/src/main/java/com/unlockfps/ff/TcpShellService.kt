package com.unlockfps.ff

import android.content.Context
import android.os.ParcelFileDescriptor
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileOutputStream
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Proxy IShellService nội bộ nói chuyện qua loopback TCP 127.0.0.1 với AdbHelperMain (uid=2000).
 * Giúp tái sử dụng 100% RestoreEngine.kt mà không cần app Shizuku / Shizuku Next.
 */
class TcpShellService(
    private val appContext: Context,
    private val socket: Socket,
    private val dis: DataInputStream,
    private val dos: DataOutputStream,
    private val onDisconnected: () -> Unit
) : IShellService.Stub() {

    private val ioLock = Any()
    private val alive = AtomicBoolean(true)
    private val notifiedDisconnect = AtomicBoolean(false)

    private val mainCapFile = File(appContext.cacheDir, "uf_adb_main.png")
    private val vdCapFile = File(appContext.cacheDir, "uf_adb_vd.png")

    private fun readStr(): String {
        val len = dis.readInt()
        if (len <= 0) return ""
        val buf = ByteArray(len)
        dis.readFully(buf)
        return String(buf, Charsets.UTF_8)
    }

    private fun writeStr(value: String) {
        val bytes = value.toByteArray(Charsets.UTF_8)
        dos.writeInt(bytes.size)
        if (bytes.isNotEmpty()) {
            dos.write(bytes)
        }
    }

    private fun markDead() {
        alive.set(false)
        runCatching { socket.close() }
        if (notifiedDisconnect.compareAndSet(false, true)) {
            onDisconnected()
        }
    }

    fun isAlive(): Boolean = alive.get() && !socket.isClosed && socket.isConnected

    private fun readPngToPfd(cmd: String, outFile: File): ParcelFileDescriptor? {
        if (!isAlive()) return null
        return synchronized(ioLock) {
            try {
                writeStr(cmd)
                dos.flush()
                val len = dis.readInt()
                if (len <= 0) return@synchronized null
                val buf = ByteArray(len)
                dis.readFully(buf)
                FileOutputStream(outFile).use { it.write(buf) }
                ParcelFileDescriptor.open(outFile, ParcelFileDescriptor.MODE_READ_ONLY)
            } catch (_: Exception) {
                markDead()
                null
            }
        }
    }

    override fun destroy() {
        synchronized(ioLock) {
            if (alive.getAndSet(false)) {
                runCatching {
                    writeStr("DESTROY")
                    dos.flush()
                    readStr()
                }
            }
            markDead()
        }
    }

    override fun exec(command: String?, timeoutSec: Int): String {
        if (command.isNullOrBlank()) return ""
        if (!isAlive()) return "ERR: disconnected"
        return synchronized(ioLock) {
            try {
                writeStr("EXEC")
                writeStr(command)
                dos.writeInt(timeoutSec)
                dos.flush()
                readStr()
            } catch (e: Exception) {
                markDead()
                "ERR: ${e.message}"
            }
        }
    }

    override fun copyFileFd(srcFd: ParcelFileDescriptor?, dstPath: String?, lastModifiedMs: Long): String {
        if (srcFd == null || dstPath.isNullOrBlank()) return "ERR: invalid arguments"
        if (!isAlive()) return "ERR: disconnected"
        var tempFallback: File? = null
        return try {
            val statSize = runCatching { srcFd.statSize }.getOrDefault(-1L)
            val streamFile: File?
            val totalLen: Long
            if (statSize >= 0L) {
                streamFile = null
                totalLen = statSize
            } else {
                val tf = File(appContext.cacheDir, "uf_adb_tx_${System.nanoTime()}.tmp")
                tempFallback = tf
                ParcelFileDescriptor.AutoCloseInputStream(srcFd).use { inp ->
                    FileOutputStream(tf).use { out -> inp.copyTo(out, 65536) }
                }
                streamFile = tf
                totalLen = tf.length()
            }

            synchronized(ioLock) {
                try {
                    writeStr("COPY")
                    writeStr(dstPath)
                    dos.writeLong(lastModifiedMs)
                    dos.writeLong(totalLen)
                    val buf = ByteArray(65536)
                    if (streamFile != null) {
                        streamFile.inputStream().use { inp ->
                            var sent = 0L
                            while (sent < totalLen) {
                                val n = inp.read(buf)
                                if (n < 0) break
                                dos.write(buf, 0, n)
                                sent += n
                            }
                        }
                    } else {
                        ParcelFileDescriptor.AutoCloseInputStream(srcFd).use { inp ->
                            var sent = 0L
                            while (sent < totalLen) {
                                val want = minOf(buf.size.toLong(), totalLen - sent).toInt()
                                val n = inp.read(buf, 0, want)
                                if (n < 0) break
                                dos.write(buf, 0, n)
                                sent += n
                            }
                        }
                    }
                    dos.flush()
                    readStr()
                } catch (e: Exception) {
                    markDead()
                    "ERR: ${e.javaClass.simpleName}: ${e.message}"
                }
            }
        } catch (e: Exception) {
            "ERR: ${e.javaClass.simpleName}: ${e.message}"
        } finally {
            runCatching { tempFallback?.delete() }
        }
    }

    override fun captureScreenFd(): ParcelFileDescriptor? = readPngToPfd("CAP_MAIN", mainCapFile)

    override fun createVirtualDisplay(width: Int, height: Int, dpi: Int): Int {
        if (!isAlive()) return -10
        return synchronized(ioLock) {
            try {
                writeStr("VD_CREATE")
                dos.writeInt(width)
                dos.writeInt(height)
                dos.writeInt(dpi)
                dos.flush()
                dis.readInt()
            } catch (_: Exception) {
                markDead()
                -10
            }
        }
    }

    override fun getLastVdError(): String {
        if (!isAlive()) return "disconnected"
        return synchronized(ioLock) {
            try {
                writeStr("VD_ERR")
                dos.flush()
                readStr()
            } catch (e: Exception) {
                markDead()
                "ERR: ${e.message}"
            }
        }
    }

    override fun captureVirtualDisplayFd(): ParcelFileDescriptor? = readPngToPfd("VD_CAP", vdCapFile)

    override fun destroyVirtualDisplay() {
        if (!isAlive()) return
        synchronized(ioLock) {
            try {
                writeStr("VD_DESTROY")
                dos.flush()
                readStr()
            } catch (_: Exception) {
                markDead()
            }
        }
    }

    override fun scanBackupDir(backupDir: String?): String {
        if (backupDir.isNullOrBlank() || !isAlive()) return ""
        return synchronized(ioLock) {
            try {
                writeStr("SCAN")
                writeStr(backupDir)
                dos.flush()
                readStr()
            } catch (_: Exception) {
                markDead()
                ""
            }
        }
    }

    override fun deletePath(path: String?): Int {
        if (path.isNullOrBlank() || !isAlive()) return -1
        return synchronized(ioLock) {
            try {
                writeStr("DELETE")
                writeStr(path)
                dos.flush()
                dis.readInt()
            } catch (_: Exception) {
                markDead()
                -1
            }
        }
    }

    companion object {
        fun wrapConnectedSocket(
            context: Context,
            socket: Socket,
            onDisconnected: () -> Unit
        ): TcpShellService {
            val dis = DataInputStream(BufferedInputStream(socket.getInputStream(), 65536))
            val dos = DataOutputStream(BufferedOutputStream(socket.getOutputStream(), 65536))
            return TcpShellService(context.applicationContext, socket, dis, dos, onDisconnected)
        }
    }
}
