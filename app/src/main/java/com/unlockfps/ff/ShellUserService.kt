package com.unlockfps.ff

import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.concurrent.TimeUnit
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

    override fun copyFile(srcPath: String?, dstPath: String?, lastModifiedMs: Long): Int {
        if (srcPath.isNullOrBlank() || dstPath.isNullOrBlank()) return -1
        return try {
            val src = File(srcPath)
            val dst = File(dstPath)
            dst.parentFile?.mkdirs()
            FileInputStream(src).use { input ->
                FileOutputStream(dst).use { output ->
                    input.copyTo(output, bufferSize = 65536)
                }
            }
            if (lastModifiedMs > 0L) {
                dst.setLastModified(lastModifiedMs)
            }
            0
        } catch (_: Exception) {
            -2
        }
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
