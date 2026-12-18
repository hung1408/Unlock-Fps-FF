package com.unlockfps.ff

import android.os.ParcelFileDescriptor
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.zip.ZipFile
import kotlin.system.exitProcess

class ShellUserService : IShellService.Stub() {

    override fun destroy() {
        exitProcess(0)
    }

    override fun exec(command: String?, timeoutSec: Int): String {
        if (command.isNullOrBlank()) return ""
        return try {
            val pb = ProcessBuilder("sh", "-c", command)
            pb.redirectErrorStream(true)
            val proc = pb.start()
            val out = proc.inputStream.bufferedReader().readText()
            val finished = proc.waitFor(timeoutSec.coerceAtLeast(1).toLong(), TimeUnit.SECONDS)
            if (!finished) {
                proc.destroyForcibly()
                return "TIMEOUT"
            }
            out.trim()
        } catch (e: Exception) {
            "ERR: ${e.message}"
        }
    }

    override fun copyFileFd(srcFd: ParcelFileDescriptor?, dstPath: String?, lastModifiedMs: Long): String {
        if (srcFd == null || dstPath.isNullOrBlank()) return "ERR: invalid arguments"
        return try {
            val dst = File(dstPath)
            dst.parentFile?.mkdirs()
            ParcelFileDescriptor.AutoCloseInputStream(srcFd).use { input ->
                FileOutputStream(dst).use { output ->
                    input.copyTo(output, bufferSize = 65536)
                }
            }
            if (lastModifiedMs > 0L) {
                dst.setLastModified(lastModifiedMs)
                val touchT = SimpleDateFormat("yyyyMMddHHmm.ss", Locale.US).format(Date(lastModifiedMs))
                val safeDst = dstPath.replace("\"", "\\\"")
                exec("touch -t $touchT \"$safeDst\"", 4)
            }
            ""
        } catch (e: Exception) {
            "ERR: ${e.javaClass.simpleName}: ${e.message}"
        }
    }

    override fun captureScreenFd(): ParcelFileDescriptor? {
        val tmpPath = "/data/local/tmp/uf_ocr_screen.png"
        exec("screencap -p $tmpPath", 6)
        val f = File(tmpPath)
        if (!f.isFile || f.length() < 512) return null
        return try {
            ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY)
        } catch (_: Exception) {
            null
        }
    }

    override fun scanBackupDir(backupDir: String?): String {
        if (backupDir.isNullOrBlank()) return ""
        val dir = File(backupDir)
        val children = dir.listFiles() ?: return ""
        val lines = mutableListOf<String>()
        for (item in children) {
            var xml = ""
            if (item.isDirectory) {
                for (xn in listOf("descript.xml", "all_descript.xml", "select_descript.xml")) {
                    val xf = File(item, xn)
                    if (xf.isFile) {
                        xml = runCatching { xf.readText() }.getOrDefault("")
                        break
                    }
                }
                if (xml.isEmpty()) {
                    val nested = item.walkTopDown().maxDepth(2).firstOrNull { f ->
                        f.isFile && f.name.lowercase(Locale.ROOT) in setOf("descript.xml", "all_descript.xml", "select_descript.xml")
                    }
                    if (nested != null) {
                        xml = runCatching { nested.readText() }.getOrDefault("")
                    }
                }
            } else if (item.isFile && item.name.lowercase(Locale.ROOT).endsWith(".zip")) {
                xml = try {
                    ZipFile(item).use { zf ->
                        var found = ""
                        val entries = zf.entries()
                        while (entries.hasMoreElements()) {
                            val e = entries.nextElement()
                            val low = e.name.lowercase(Locale.ROOT)
                            if (!e.isDirectory && (low.endsWith("descript.xml") || low.endsWith("all_descript.xml"))) {
                                found = zf.getInputStream(e).bufferedReader().use { it.readText() }
                                break
                            }
                        }
                        found
                    }
                } catch (_: Exception) {
                    ""
                }
            } else {
                continue
            }
            val xmlFlat = xml.replace("\r", " ").replace("\n", " ").replace("|", " ")
            lines.add("${item.name}|${item.lastModified()}|$xmlFlat")
        }
        return lines.joinToString("\n")
    }

    override fun deletePath(path: String?): Int {
        if (path.isNullOrBlank()) return -1
        return try {
            val f = File(path)
            if (f.exists()) f.deleteRecursively()
            0
        } catch (_: Exception) {
            -2
        }
    }
}
