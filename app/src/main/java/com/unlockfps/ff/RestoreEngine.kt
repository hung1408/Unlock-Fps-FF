package com.unlockfps.ff

import android.content.Context
import android.content.Intent
import android.graphics.BitmapFactory
import android.graphics.Rect
import android.os.ParcelFileDescriptor
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import net.lingala.zip4j.ZipFile as Zip4jFile
import net.lingala.zip4j.model.ZipParameters
import net.lingala.zip4j.model.enums.CompressionMethod
import java.io.File
import java.text.Normalizer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.ZipFile

data class OcrLineBox(val text: String, val norm: String, val bounds: Rect) {
    val cx: Int get() = bounds.centerX()
    val cy: Int get() = bounds.centerY()
}

data class BackupEntry(val tsSec: Double, val name: String, val timeStr: String)

object RestoreEngine {

    const val BACKUP_DIR = "/sdcard/MIUI/backup/AllBackup"
    const val DEFAULT_ZIP_PASSWORD = "hung1408."

    fun foldVi(input: String): String {
        val replaced = input.replace('đ', 'd').replace('Đ', 'D')
        val normalized = Normalizer.normalize(replaced, Normalizer.Form.NFKD)
            .replace(Regex("\\p{M}+"), "")
        return normalized.lowercase(Locale.ROOT).trim().replace(Regex("\\s+"), " ")
    }

    /**
     * Nếu file ZIP có đặt mật khẩu (ZipCrypto hoặc AES), tự giải nén bằng mật khẩu mặc định:
     * - Nếu bên trong là 1 file .zip con (MIUI backup ZIP) -> trả về file .zip con đó.
     * - Nếu bên trong là nội dung backup trực tiếp (descript.xml + .bak) -> đóng gói lại không mật khẩu (STORE) để Xiaomi Backup đọc được.
     * - Nếu file gốc không có mật khẩu -> giữ nguyên file gốc.
     */
    private fun prepareDecryptedZip(
        srcZip: File,
        desiredName: String,
        workDir: File,
        password: String,
        onLog: (String) -> Unit
    ): File {
        val z4 = Zip4jFile(srcZip)
        if (!z4.isEncrypted) {
            return srcZip
        }

        onLog("🔐 Phát hiện ZIP có mật khẩu — đang tự động giải nén...")
        val extractDir = File(workDir, "unzipped").apply { mkdirs() }
        z4.setPassword(password.toCharArray())
        z4.extractAll(extractDir.absolutePath)

        // Trường hợp 1: Bên trong ZIP có sẵn file .zip con (ví dụ FF_120fps.zip)
        val innerZips = extractDir.walkTopDown()
            .filter { it.isFile && it.name.lowercase(Locale.ROOT).endsWith(".zip") }
            .toList()
        if (innerZips.size == 1) {
            onLog("🔓 Đã giải nén ZIP bên trong: ${innerZips.first().name}")
            return innerZips.first()
        }

        // Trường hợp 2: Bên trong là dữ liệu MIUI backup trực tiếp (descript.xml / .bak)
        val outName = if (desiredName.lowercase(Locale.ROOT).endsWith(".zip")) desiredName else "$desiredName.zip"
        val plainZip = File(workDir, outName)
        val topChildren = extractDir.listFiles()?.toList().orEmpty()
        val payloadRoot = if (topChildren.size == 1 && topChildren.first().isDirectory &&
            !File(extractDir, "descript.xml").exists()
        ) {
            topChildren.first()
        } else {
            extractDir
        }

        val params = ZipParameters().apply {
            compressionMethod = CompressionMethod.STORE
            isEncryptFiles = false
        }
        Zip4jFile(plainZip).use { outZ4 ->
            payloadRoot.listFiles()?.forEach { child ->
                if (child.isDirectory) {
                    outZ4.addFolder(child, params)
                } else if (child.isFile) {
                    outZ4.addFile(child, params)
                }
            }
        }
        if (srcZip.lastModified() > 0L) {
            plainZip.setLastModified(srcZip.lastModified())
        }
        onLog("🔓 Đã giải nén xong dữ liệu backup: ${plainZip.name}")
        return plainZip
    }

    fun readDescriptXmlFromLocalZip(zipFile: File): String? {
        return try {
            ZipFile(zipFile).use { zf ->
                val entries = zf.entries()
                while (entries.hasMoreElements()) {
                    val e = entries.nextElement()
                    val low = e.name.lowercase(Locale.ROOT)
                    if (!e.isDirectory && (low.endsWith("descript.xml") || low.endsWith("all_descript.xml"))) {
                        return zf.getInputStream(e).bufferedReader().use { it.readText() }
                    }
                }
                null
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun extractDateEpochSec(xml: String?, fallbackName: String, fileMtimeMs: Long): Double {
        if (!xml.isNullOrBlank()) {
            val m = Regex("<(?:date|backupDate)>\\s*(\\d+)\\s*</(?:date|backupDate)>", RegexOption.IGNORE_CASE)
                .find(xml)
            val raw = m?.groupValues?.getOrNull(1)?.toLongOrNull()
            if (raw != null && raw > 1_000_000_000L) {
                return if (raw > 10_000_000_000L) raw / 1000.0 else raw.toDouble()
            }
        }
        val mName = Regex("(20\\d{2})[-_./]?(0[1-9]|1[0-2])[-_./]?(0[1-9]|[12]\\d|3[01])[-_.T ]?([01]\\d|2[0-3])[-_.:]?([0-5]\\d)(?:[-_.:]?([0-5]\\d))?")
            .find(fallbackName)
        if (mName != null) {
            try {
                val yr = mName.groupValues[1].toInt()
                val mo = mName.groupValues[2].toInt()
                val dy = mName.groupValues[3].toInt()
                val hr = mName.groupValues[4].toInt()
                val mn = mName.groupValues[5].toInt()
                val sc = mName.groupValues[6].toIntOrNull() ?: 0
                val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
                val parsed = fmt.parse(String.format(Locale.US, "%04d-%02d-%02d %02d:%02d:%02d", yr, mo, dy, hr, mn, sc))
                if (parsed != null) return parsed.time / 1000.0
            } catch (_: Exception) {
            }
        }
        return if (fileMtimeMs > 0L) fileMtimeMs / 1000.0 else 0.0
    }

    private fun formatVnDate(tsSec: Double): String {
        if (tsSec <= 0.0) return "mới nhất"
        val dt = Date((tsSec * 1000.0).toLong())
        val cal = java.util.Calendar.getInstance().apply { time = dt }
        val day = cal.get(java.util.Calendar.DAY_OF_MONTH)
        val mon = cal.get(java.util.Calendar.MONTH) + 1
        val hm = SimpleDateFormat("HH:mm", Locale.US).format(dt)
        val dmy = SimpleDateFormat("dd/MM/yyyy", Locale.US).format(dt)
        return "$day Tháng $mon $hm ($dmy)"
    }

    fun scanAllBackupEntries(
        service: IShellService,
        targetName: String,
        localHintXml: String?
    ): Pair<Int, BackupEntry?> {
        val raw = runCatching { service.scanBackupDir(BACKUP_DIR) }.getOrDefault("")
        if (raw.isBlank()) return 0 to null
        val list = mutableListOf<BackupEntry>()
        for (line in raw.lines()) {
            val parts = line.split("|", limit = 3)
            if (parts.size < 2) continue
            val name = parts[0].trim()
            val mtimeMs = parts[1].trim().toLongOrNull() ?: 0L
            var xml = parts.getOrNull(2) ?: ""
            if (xml.isBlank() && name.equals(targetName, ignoreCase = true) && !localHintXml.isNullOrBlank()) {
                xml = localHintXml
            }
            val ts = extractDateEpochSec(xml, name, mtimeMs)
            list.add(BackupEntry(ts, name, formatVnDate(ts)))
        }
        if (list.isEmpty()) return 0 to null
        val sorted = list.sortedByDescending { it.tsSec }
        val cleanTarget = targetName.substringBeforeLast('.')
        val rank = sorted.indexOfFirst {
            it.name.equals(targetName, ignoreCase = true) ||
                it.name.substringBeforeLast('.').equals(cleanTarget, ignoreCase = true)
        }.let { if (it >= 0) it else 0 }
        return rank to sorted.getOrNull(rank)
    }

    fun ocrScreen(service: IShellService): List<OcrLineBox> {
        val pfd = runCatching { service.captureScreenFd() }.getOrNull() ?: return emptyList()
        val bmp = ParcelFileDescriptor.AutoCloseInputStream(pfd).use { BitmapFactory.decodeStream(it) }
            ?: return emptyList()
        val recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
        val result = mutableListOf<OcrLineBox>()
        val latch = CountDownLatch(1)
        recognizer.process(InputImage.fromBitmap(bmp, 0))
            .addOnSuccessListener { visionText ->
                for (block in visionText.textBlocks) {
                    for (line in block.lines) {
                        val rect = line.boundingBox ?: continue
                        val t = line.text.trim()
                        if (t.isNotEmpty()) {
                            result.add(OcrLineBox(t, foldVi(t), rect))
                        }
                    }
                }
                latch.countDown()
            }
            .addOnFailureListener { latch.countDown() }
        latch.await(8, TimeUnit.SECONDS)
        bmp.recycle()
        return result
    }

    private fun findOcrTarget(
        lines: List<OcrLineBox>,
        dateHint: String = "",
        keyword: String = "",
        yMin: Int = 0,
        yMax: Int = 99999
    ): OcrLineBox? {
        val filtered = lines.filter { it.cy in yMin..yMax }
        if (dateHint.isNotBlank()) {
            val cleanHint = foldVi(dateHint.replace(Regex("\\([^)]*\\)"), ""))
            val dm = Regex("(\\d{1,2})\\s+thang\\s+(\\d{1,2})").find(cleanHint)
            val hm = Regex("(\\d{1,2}:\\d{2})").find(cleanHint)?.groupValues?.getOrNull(1) ?: ""
            if (dm != null) {
                val d = dm.groupValues[1]
                val m = dm.groupValues[2]
                val pat = Regex("\\b$d\\b.*?\\bthang\\b.*?\\b$m\\b")
                filtered.firstOrNull { pat.containsMatchIn(it.norm) && (hm.isEmpty() || it.norm.contains(hm)) }
                    ?.let { return it }
                filtered.firstOrNull { pat.containsMatchIn(it.norm) }?.let { return it }
            }
        }
        if (keyword.isNotBlank()) {
            val kw = foldVi(keyword)
            filtered.firstOrNull { it.norm.contains(kw) }?.let { return it }
        }
        return null
    }

    private fun getScreenSize(service: IShellService): Pair<Int, Int> {
        val out = service.exec("wm size", 4)
        val m = Regex("(\\d+)x(\\d+)").findAll(out).lastOrNull()
        if (m != null) {
            return (m.groupValues[1].toIntOrNull() ?: 1080) to (m.groupValues[2].toIntOrNull() ?: 2400)
        }
        return 1080 to 2400
    }

    private fun drawPattern(service: IShellService, pattern: String, w: Int, h: Int, topRatio: Double) {
        val digits = pattern.filter { it in '1'..'9' }.map { it - '0' }
        if (digits.size < 2) return
        val x1 = (w * 0.14).toInt()
        val x2 = (w * 0.86).toInt()
        val y1 = (h * topRatio).toInt()
        val gridW = x2 - x1
        val cellW = gridW / 3.0
        val centers = digits.map { d ->
            val cx = (x1 + (((d - 1) % 3) + 0.5) * cellW).toInt()
            val cy = (y1 + (((d - 1) / 3) + 0.5) * cellW).toInt()
            cx to cy
        }
        val cmds = mutableListOf("input motionevent DOWN ${centers[0].first} ${centers[0].second}")
        for (i in 0 until centers.size - 1) {
            val (ax, ay) = centers[i]
            val (bx, by) = centers[i + 1]
            for (step in 1..4) {
                val ix = ax + (bx - ax) * step / 4
                val iy = ay + (by - ay) * step / 4
                cmds.add("input motionevent MOVE $ix $iy")
            }
        }
        cmds.add("input motionevent UP ${centers.last().first} ${centers.last().second}")
        service.exec(cmds.joinToString(" && "), 6)
    }

    private fun returnToUnlockApp(context: Context, service: IShellService) {
        service.exec("am force-stop com.miui.backup", 6)
        service.exec(
            "am start -n ${context.packageName}/${MainActivity::class.java.name} -f 0x30020000",
            6
        )
        runCatching {
            val back = Intent(context, MainActivity::class.java).apply {
                addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP
                )
            }
            context.startActivity(back)
        }
    }

    fun runRestoreFlow(
        context: Context,
        srcZipFile: File,
        remoteNameHint: String,
        pin: String,
        pattern: String,
        shellService: IShellService?,
        stopFlag: AtomicBoolean,
        deleteTempSrcAfter: Boolean,
        onStep: (Int, String) -> Unit,
        onProgress: (Int) -> Unit,
        onLog: (String) -> Unit
    ) {
        val workDir = File(context.cacheDir, "uf_work_${System.currentTimeMillis()}").apply { mkdirs() }
        try {
            onStep(1, "Kiểm tra & giải nén file...")
            onProgress(10)

            val readyZip = try {
                prepareDecryptedZip(
                    srcZip = srcZipFile,
                    desiredName = remoteNameHint,
                    workDir = workDir,
                    password = DEFAULT_ZIP_PASSWORD,
                    onLog = onLog
                )
            } catch (e: Exception) {
                onLog("❌ Lỗi giải nén file ZIP (kiểm tra mật khẩu '$DEFAULT_ZIP_PASSWORD'): ${e.message}")
                return
            }

            val remoteName = readyZip.name
            val localHintXml = readDescriptXmlFromLocalZip(readyZip)
            val remotePath = "$BACKUP_DIR/$remoteName"

            if (stopFlag.get()) return
            onStep(2, "Đang đẩy $remoteName vào AllBackup...")
            onProgress(25)

            if (shellService != null) {
                shellService.exec("mkdir -p \"$BACKUP_DIR\"", 5)
                val errMsg = try {
                    ParcelFileDescriptor.open(readyZip, ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
                        shellService.copyFileFd(pfd, remotePath, readyZip.lastModified())
                    }
                } catch (e: Exception) {
                    "ERR: ${e.message}"
                }
                if (errMsg.isNotEmpty()) {
                    onLog("❌ Lỗi chép file qua Shizuku ($errMsg)")
                    return
                }
            } else {
                val dir = File(BACKUP_DIR)
                if (!dir.exists()) dir.mkdirs()
                val dst = File(remotePath)
                readyZip.copyTo(dst, overwrite = true)
                if (readyZip.lastModified() > 0L) {
                    dst.setLastModified(readyZip.lastModified())
                }
            }
            onLog("✅ Đã đưa $remoteName vào $BACKUP_DIR")
            onProgress(45)

            if (shellService == null) {
                onStep(4, "Đang mở app Sao lưu & Khôi phục...")
                onProgress(100)
                onLog("ℹ️ Chưa bật Shizuku — mở app Sao lưu Xiaomi để bạn chọn khôi phục thủ công.")
                val launch = context.packageManager.getLaunchIntentForPackage("com.miui.backup")
                if (launch != null) {
                    launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    context.startActivity(launch)
                }
                return
            }

            val (rank, matchedEntry) = scanAllBackupEntries(shellService, remoteName, localHintXml)
            val timeHint = matchedEntry?.timeStr ?: "mới nhất"
            onLog("📅 Nhận diện '$remoteName' ($timeHint) tại vị trí #${rank + 1}")

            onStep(3, "Mở app Sao lưu & Khôi phục...")
            onProgress(55)
            shellService.exec(
                "am start -n com.miui.backup/.local.LocalHomeActivity || am start -a android.intent.action.MAIN -c android.intent.category.LAUNCHER -p com.miui.backup",
                6
            )
            Thread.sleep(500)

            val (w, h) = getScreenSize(shellService)
            var patternAttempts = 0
            var localHomeDone = false
            val deadline = System.currentTimeMillis() + 180_000L

            while (!stopFlag.get() && System.currentTimeMillis() < deadline) {
                val topWin = shellService.exec("dumpsys window | grep -E 'mCurrentFocus|mFocusedApp'", 4)
                if (topWin.contains("ProgressPageActivity")) {
                    break
                }
                if (listOf("ConfirmLockPattern", "ConfirmCredential", "LockPattern", "Keyguard").any { topWin.contains(it) }) {
                    if (pattern.isNotBlank()) {
                        if (patternAttempts >= 2) {
                            onLog("⚠️ Đã thử vẽ mẫu 2 lần chưa mở được khóa.")
                            return
                        }
                        patternAttempts++
                        val ratio = if (topWin.contains("Keyguard")) 0.50 else 0.39
                        onLog("🔓 Tự vẽ hình mở khóa (lần $patternAttempts)...")
                        drawPattern(shellService, pattern, w, h, ratio)
                        Thread.sleep(900)
                        continue
                    } else if (pin.isNotBlank()) {
                        onLog("🔓 Tự nhập mật khẩu / PIN...")
                        val safePass = pin.trim().replace("'", "'\"'\"'")
                        shellService.exec("input text '$safePass' && input keyevent 66", 5)
                        Thread.sleep(900)
                        continue
                    }
                }

                if (topWin.contains("LocalHomeActivity") && !localHomeDone) {
                    localHomeDone = true
                    onStep(4, "Đọc màn hình Sao lưu & Khôi phục...")
                    onProgress(65)
                    var ocr = ocrScreen(shellService)
                    var rowBox = findOcrTarget(ocr, dateHint = timeHint, yMin = (h * 0.22).toInt(), yMax = (h * 0.85).toInt())
                    if (rowBox == null) {
                        val tabBox = findOcrTarget(ocr, keyword = "khoi phuc", yMin = (h * 0.14).toInt(), yMax = (h * 0.26).toInt())
                        val tx = tabBox?.cx ?: (w * 0.73).toInt()
                        val ty = tabBox?.cy ?: (h * 0.201).toInt()
                        onLog("👆 Chạm tab 'Khôi phục' ($tx, $ty)...")
                        shellService.exec("input tap $tx $ty", 4)
                        Thread.sleep(850)
                        ocr = ocrScreen(shellService)
                        rowBox = findOcrTarget(ocr, dateHint = timeHint, yMin = (h * 0.22).toInt(), yMax = (h * 0.85).toInt())
                    }
                    if (stopFlag.get()) return

                    onStep(5, "Chọn bản backup mục tiêu...")
                    onProgress(75)
                    val rx = rowBox?.cx ?: (w * 0.50).toInt()
                    val ry = rowBox?.cy ?: (h * (0.273 + rank.coerceAtMost(4) * 0.077)).toInt()
                    onLog("👆 Chọn '${rowBox?.text ?: remoteName}' ($rx, $ry)...")
                    shellService.exec("input tap $rx $ry", 4)
                    Thread.sleep(850)
                    if (stopFlag.get()) return

                    onStep(6, "Bấm Khôi phục & chờ hoàn tất...")
                    onProgress(85)
                    val detailOcr = ocrScreen(shellService)
                    val btnBox = findOcrTarget(detailOcr, keyword = "khoi phuc", yMin = (h * 0.72).toInt(), yMax = (h * 0.99).toInt())
                    val bx = btnBox?.cx ?: (w * 0.50).toInt()
                    val by = btnBox?.cy ?: (h * 0.925).toInt()
                    onLog("👆 Chạm nút 'Khôi phục' ($bx, $by)...")
                    shellService.exec("input tap $bx $by", 4)
                    break
                }
                Thread.sleep(500)
            }

            // Chờ khôi phục xong -> xóa âm thầm file trên AllBackup -> đóng Sao lưu -> quay lại app Unlock
            val waitDeadline = System.currentTimeMillis() + 240_000L
            var sawProgress = false
            val donePhrases = listOf("hoan tat", "hoan thanh", "da khoi phuc", "thanh cong", "restore completed", "completed")
            while (!stopFlag.get() && System.currentTimeMillis() < waitDeadline) {
                val topWin = shellService.exec("dumpsys window | grep -E 'mCurrentFocus|mFocusedApp'", 4)
                if (topWin.contains("ProgressPageActivity")) {
                    sawProgress = true
                    val lines = ocrScreen(shellService)
                    val done = lines.any { ln ->
                        donePhrases.any { ln.norm.contains(it) } || Regex("\\b(xong|done|finish)\\b").containsMatchIn(ln.norm)
                    }
                    if (done) break
                } else if (sawProgress && topWin.isNotBlank()) {
                    break
                }
                Thread.sleep(400)
            }

            if (!stopFlag.get()) {
                shellService.deletePath(remotePath)
                returnToUnlockApp(context, shellService)
                onStep(7, "Hoàn tất!")
                onProgress(100)
                onLog("✅ Khôi phục hoàn tất!")
            }
        } finally {
            workDir.deleteRecursively()
            if (deleteTempSrcAfter) {
                srcZipFile.delete()
            }
        }
    }
}
