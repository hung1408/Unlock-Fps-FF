package com.unlockfps.ff

import android.content.Context
import android.content.ContextWrapper
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.Process
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.zip.ZipFile
import kotlin.system.exitProcess

class ShellUserService : IShellService.Stub() {

    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var vdThread: HandlerThread? = null
    private var vdWidth = 0
    private var vdHeight = 0
    private var lastVdError = ""
    private val vdPngPath = "/data/local/tmp/uf_ocr_vd.png"

    override fun getLastVdError(): String = lastVdError

    override fun destroy() {
        destroyVirtualDisplay()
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

    private fun makeOwnerContextWrapper(base: Context, ownerPkg: String): Context {
        return object : ContextWrapper(base) {
            override fun getPackageName(): String = ownerPkg
            override fun getOpPackageName(): String = ownerPkg
        }
    }

    private fun obtainDisplayManager(ctx: Context, isWrapped: Boolean): DisplayManager? {
        if (!isWrapped) {
            return ctx.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
        }
        return runCatching {
            val ctor = DisplayManager::class.java.getDeclaredConstructor(Context::class.java)
            ctor.isAccessible = true
            ctor.newInstance(ctx)
        }.getOrNull() ?: (ctx.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager)
    }

    private fun resolveShellContext(): Pair<Context, Boolean>? {
        return try {
            val uid = Process.myUid()
            val ownerPkg = if (uid == 2000) "com.android.shell" else "android"
            val atClass = Class.forName("android.app.ActivityThread")

            // Không trả về currentApplication() nếu packageName không khớp với UID hiện tại
            // (trên Shizuku UserService, currentApplication() thường mang tên package app client).
            val curApp = runCatching {
                atClass.getMethod("currentApplication").invoke(null) as? Context
            }.getOrNull()
            if (curApp != null && curApp.packageName == ownerPkg) {
                return curApp to false
            }

            var at = runCatching {
                atClass.getMethod("currentActivityThread").invoke(null)
            }.getOrNull()
            if (at == null) {
                if (Looper.myLooper() == null) {
                    runCatching { Looper.prepareMainLooper() }
                }
                at = atClass.getMethod("systemMain").invoke(null)
            }
            val sysCtx = (runCatching {
                atClass.getMethod("getSystemContext").invoke(at) as? Context
            }.getOrNull()) ?: curApp ?: run {
                lastVdError = "uid=$uid: getSystemContext=null"
                return null
            }

            if (sysCtx.packageName == ownerPkg) {
                return sysCtx to false
            }

            val pkgCtx = runCatching {
                sysCtx.createPackageContext(ownerPkg, Context.CONTEXT_IGNORE_SECURITY)
            }.getOrElse { ex ->
                lastVdError = "createPkgCtx($ownerPkg) err=${ex.javaClass.simpleName}:${ex.message}"
                null
            }
            if (pkgCtx != null && pkgCtx.packageName == ownerPkg) {
                return pkgCtx to false
            }

            // Fallback: bọc Context để báo đúng packageName/opPackageName của UID thực tế
            makeOwnerContextWrapper(sysCtx, ownerPkg) to true
        } catch (e: Exception) {
            lastVdError = "resolveCtx err=${e.javaClass.simpleName}:${e.message}"
            null
        }
    }

    @Synchronized
    override fun createVirtualDisplay(width: Int, height: Int, dpi: Int): Int {
        destroyVirtualDisplay()
        lastVdError = ""
        val uid = Process.myUid()
        val w = width.coerceIn(540, 1440)
        val h = height.coerceIn(960, 3200)
        val d = dpi.coerceIn(160, 640)

        return try {
            val (ctx, isWrapped) = resolveShellContext() ?: return -1
            val ctxPkg = runCatching { ctx.packageName }.getOrDefault("?")
            val dm = obtainDisplayManager(ctx, isWrapped) ?: run {
                lastVdError = "uid=$uid pkg=$ctxPkg wrapped=$isWrapped: DISPLAY_SERVICE=null"
                return -2
            }

            val ht = HandlerThread("uf_vd_capture").apply { start() }
            vdThread = ht
            val handler = Handler(ht.looper)

            val reader = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 2)
            imageReader = reader
            vdWidth = w
            vdHeight = h
            File(vdPngPath).delete()

            // Flag bit values from AOSP DisplayManager:
            // PUBLIC=1, PRESENTATION=2, OWN_CONTENT_ONLY=8, SUPPORTS_TOUCH=64,
            // DESTROY_CONTENT_ON_REMOVAL=256, TRUSTED=1024, OWN_FOCUS=16384, STEAL_TOP_FOCUS_DISABLED=65536
            val flagCandidates = listOf(
                1 or 2 or 8 or 64 or 256 or 1024 or 16384 or 65536,
                1 or 8 or 64 or 256 or 1024 or 16384 or 65536,
                1 or 8 or 64 or 256 or 1024 or 16384,
                1 or 8 or 64 or 256 or 1024,
                1 or 8 or 64 or 256,
                1 or 2 or 8,
                1 or 8
            )

            var created: VirtualDisplay? = null
            var usedFlags = 0
            var firstErr = ""
            var lastErr = ""
            for (flags in flagCandidates) {
                val res = runCatching {
                    dm.createVirtualDisplay("uf_hidden_restore", w, h, d, reader.surface, flags, null, handler)
                }
                created = res.getOrNull()
                if (created != null) {
                    usedFlags = flags
                    break
                }
                val ex = res.exceptionOrNull()
                if (ex != null) {
                    val msg = "flags=$flags ${ex.javaClass.simpleName}: ${ex.message}"
                    if (firstErr.isEmpty()) firstErr = msg
                    lastErr = msg
                }
            }

            if (created == null) {
                val ctxNote = if (lastVdError.isNotBlank()) "[$lastVdError] " else ""
                val errSummary = if (firstErr.isNotBlank() && firstErr != lastErr) {
                    "$firstErr || $lastErr"
                } else {
                    lastErr.ifBlank { "returned null" }
                }
                destroyVirtualDisplay()
                lastVdError = "uid=$uid pkg=$ctxPkg wrapped=$isWrapped $ctxNote$errSummary".take(360)
                return -3
            }

            virtualDisplay = created
            val dispId = created.display?.displayId ?: -4
            if (dispId <= 0) {
                destroyVirtualDisplay()
                lastVdError = "uid=$uid pkg=$ctxPkg displayId=$dispId"
                return -4
            }
            lastVdError = "OK flags=$usedFlags pkg=$ctxPkg"
            dispId
        } catch (e: Exception) {
            destroyVirtualDisplay()
            lastVdError = "uid=$uid ${e.javaClass.simpleName}: ${e.message}".take(260)
            -5
        }
    }

    @Synchronized
    override fun captureVirtualDisplayFd(): ParcelFileDescriptor? {
        val reader = imageReader ?: return null
        val pngFile = File(vdPngPath)
        var img: android.media.Image? = null
        try {
            img = reader.acquireLatestImage()
            if (img != null) {
                val plane = img.planes.getOrNull(0)
                if (plane != null && plane.pixelStride > 0) {
                    val buf = plane.buffer
                    buf.rewind()
                    val pixelStride = plane.pixelStride
                    val rowStride = plane.rowStride
                    val rowPadding = rowStride - pixelStride * vdWidth
                    val paddedWidth = (vdWidth + (rowPadding / pixelStride)).coerceAtLeast(vdWidth)
                    val rawBmp = Bitmap.createBitmap(paddedWidth, vdHeight, Bitmap.Config.ARGB_8888)
                    rawBmp.copyPixelsFromBuffer(buf)
                    val finalBmp = if (paddedWidth != vdWidth) {
                        Bitmap.createBitmap(rawBmp, 0, 0, vdWidth, vdHeight).also { rawBmp.recycle() }
                    } else {
                        rawBmp
                    }
                    FileOutputStream(pngFile).use { fos ->
                        finalBmp.compress(Bitmap.CompressFormat.PNG, 90, fos)
                    }
                    finalBmp.recycle()
                }
            }
        } catch (_: Exception) {
            // Fall back to last cached frame if available
        } finally {
            runCatching { img?.close() }
        }

        if (!pngFile.isFile || pngFile.length() < 256) return null
        return try {
            ParcelFileDescriptor.open(pngFile, ParcelFileDescriptor.MODE_READ_ONLY)
        } catch (_: Exception) {
            null
        }
    }

    @Synchronized
    override fun destroyVirtualDisplay() {
        runCatching { virtualDisplay?.release() }
        virtualDisplay = null
        runCatching { imageReader?.close() }
        imageReader = null
        runCatching { vdThread?.quitSafely() }
        vdThread = null
        vdWidth = 0
        vdHeight = 0
        runCatching { File(vdPngPath).delete() }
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
