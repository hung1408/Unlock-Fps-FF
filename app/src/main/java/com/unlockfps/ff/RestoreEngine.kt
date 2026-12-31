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
import java.io.File
import java.text.Normalizer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

data class OcrLineBox(val text: String, val norm: String, val bounds: Rect) {
    val cx: Int get() = bounds.centerX()
    val cy: Int get() = bounds.centerY()
}

data class BackupEntry(val tsSec: Double, val name: String, val timeStr: String)

object RestoreEngine {

    const val TARGET_OS_XIAOMI = "xiaomi"
    const val TARGET_OS_REDMAGIC = "redmagic"

    const val BACKUP_DIR_XIAOMI = "/sdcard/MIUI/backup/AllBackup"
    const val BACKUP_DIR_ZBACKUP = "/sdcard/WeShare/backup/Data"
    const val ZBACKUP_PKG = "cuuca.sendfiles.Activity"
    private const val ZBACKUP_TMP_APK = "/data/local/tmp/uf_zbackup_install.apk"

    const val DEFAULT_ZIP_PASSWORD = "hung1408."

    fun foldVi(input: String): String {
        val replaced = input.replace('đ', 'd').replace('Đ', 'D')
        val normalized = Normalizer.normalize(replaced, Normalizer.Form.NFKD)
            .replace(Regex("\\p{M}+"), "")
        return normalized.lowercase(Locale.ROOT).trim().replace(Regex("\\s+"), " ")
    }

    /**
     * Giải nén toàn bộ file ZIP (có mật khẩu hoặc không mật khẩu) thành THƯ MỤC backup
     * để đẩy thẳng dạng thư mục vào:
     * - Xiaomi (HyperOS/MIUI): /sdcard/MIUI/backup/AllBackup/<tên thư mục>
     * - RedMagic (Nubia UI / Z-Backup): /sdcard/WeShare/backup/Data/<tên thư mục>
     */
    private fun prepareBackupFolder(
        srcZip: File,
        desiredName: String,
        workDir: File,
        password: String,
        onLog: (String) -> Unit
    ): Pair<String, File> {
        val z4 = Zip4jFile(srcZip)
        val extractDir = File(workDir, "unzipped").apply { mkdirs() }
        if (z4.isEncrypted) {
            onLog("Đang unlock...")
            z4.setPassword(password.toCharArray())
        } else {
            onLog("📂 Đang unlock...")
        }
        z4.extractAll(extractDir.absolutePath)

        // Loại bỏ thư mục rác macOS nếu có
        File(extractDir, "__MACOSX").takeIf { it.exists() }?.deleteRecursively()

        var contentRoot = extractDir

        // Nếu bên trong gói chỉ chứa 1 file .zip con (chưa giải nén ra dữ liệu backup) -> giải nén tiếp thành thư mục
        val topEntries = contentRoot.listFiles()?.toList().orEmpty()
        val innerZips = contentRoot.walkTopDown()
            .filter { it.isFile && it.name.lowercase(Locale.ROOT).endsWith(".zip") }
            .toList()
        val hasAnyDescript = contentRoot.walkTopDown().any {
            it.isFile && it.name.lowercase(Locale.ROOT) in setOf("descript.xml", "all_descript.xml", "select_descript.xml")
        }
        if (!hasAnyDescript && innerZips.size == 1 && topEntries.all {
                (it.isFile && it.name.lowercase(Locale.ROOT).endsWith(".zip")) || it.isDirectory
            }
        ) {
            val innerZip = innerZips.first()
            val innerDir = File(workDir, "unzipped_inner").apply { mkdirs() }
            val innerZ4 = Zip4jFile(innerZip)
            if (innerZ4.isEncrypted) {
                innerZ4.setPassword(password.toCharArray())
            }
            innerZ4.extractAll(innerDir.absolutePath)
            File(innerDir, "__MACOSX").takeIf { it.exists() }?.deleteRecursively()
            contentRoot = innerDir
        }

        // Nếu bên trong chỉ có đúng 1 thư mục con và ở ngoài không chứa descript.xml -> dùng thư mục con đó
        val rootChildren = contentRoot.listFiles()?.toList().orEmpty()
        val hasRootXml = listOf("descript.xml", "all_descript.xml", "select_descript.xml")
            .any { File(contentRoot, it).isFile }
        val payloadDir: File
        val folderName: String
        if (!hasRootXml && rootChildren.size == 1 && rootChildren.first().isDirectory) {
            payloadDir = rootChildren.first()
            folderName = payloadDir.name
        } else {
            payloadDir = contentRoot
            folderName = desiredName.replace(Regex("\\.zip$", RegexOption.IGNORE_CASE), "")
                .ifBlank { "FF_Backup" }
        }

        onLog("📁 Đã sẵn sàng unlock")
        return folderName to payloadDir
    }

    fun readDescriptXmlFromLocalDir(dir: File): String? {
        for (xn in listOf("descript.xml", "all_descript.xml", "select_descript.xml")) {
            val xf = File(dir, xn)
            if (xf.isFile) {
                return runCatching { xf.readText() }.getOrNull()
            }
        }
        val nested = dir.walkTopDown().maxDepth(3).firstOrNull { f ->
            f.isFile && f.name.lowercase(Locale.ROOT) in setOf("descript.xml", "all_descript.xml", "select_descript.xml")
        }
        return nested?.let { runCatching { it.readText() }.getOrNull() }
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

    fun scanBackupEntries(
        service: IShellService,
        backupDir: String,
        targetName: String,
        localHintXml: String?
    ): Pair<Int, BackupEntry?> {
        val raw = runCatching { service.scanBackupDir(backupDir) }.getOrDefault("")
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

    fun ocrScreen(service: IShellService, displayId: Int = 0): List<OcrLineBox> {
        val pfd = runCatching {
            if (displayId > 0) service.captureVirtualDisplayFd() else service.captureScreenFd()
        }.getOrNull() ?: return emptyList()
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
                val d = dm.groupValues[1].toIntOrNull()?.toString() ?: dm.groupValues[1]
                val m = dm.groupValues[2].toIntOrNull()?.toString() ?: dm.groupValues[2]
                val d2 = d.padStart(2, '0')
                val m2 = m.padStart(2, '0')
                val enMonths = listOf("", "jan", "feb", "mar", "apr", "may", "jun", "jul", "aug", "sep", "oct", "nov", "dec")
                val enM = enMonths.getOrNull(m.toIntOrNull() ?: 0).orEmpty()
                val patterns = buildList {
                    add(Regex("\\b0?$d\\b\\s*(?:thang|thg|th\\.?)\\s*0?$m\\b"))
                    add(Regex("\\b0?$d\\s*[/-]\\s*0?$m\\b"))
                    add(Regex("\\b0?$m\\s*[/-]\\s*0?$d\\b"))
                    add(Regex("0?$m\\s*月\\s*0?$d"))
                    add(Regex("\\b$d2\\s*thang\\s*$m2\\b"))
                    if (enM.isNotEmpty()) {
                        add(Regex("\\b$enM[a-z]*\\.?\\s+0?$d\\b"))
                        add(Regex("\\b0?$d\\s+$enM[a-z]*\\b"))
                    }
                }
                for (pat in patterns) {
                    filtered.firstOrNull { pat.containsMatchIn(it.norm) && (hm.isEmpty() || it.norm.contains(hm)) }
                        ?.let { return it }
                }
                for (pat in patterns) {
                    filtered.firstOrNull { pat.containsMatchIn(it.norm) }
                        ?.let { return it }
                }
                if (hm.isNotEmpty()) {
                    filtered.firstOrNull { it.norm.contains(hm) }?.let { return it }
                }
            }
        }
        if (keyword.isNotBlank()) {
            val kw = foldVi(keyword)
            filtered.firstOrNull { it.norm.contains(kw) }?.let { return it }
        }
        return null
    }

    /**
     * Tìm dòng bản backup trong danh sách "Current Device" của Z-Backup:
     * Ví dụ: "23049RAD8C(FF120fps)" -> ưu tiên khớp phần bên trong ngoặc "(...)" trùng với tên thư mục.
     */
    private fun findZBackupRow(
        lines: List<OcrLineBox>,
        folderName: String,
        yMin: Int,
        yMax: Int
    ): OcrLineBox? {
        val target = foldVi(folderName).replace(Regex("[^a-z0-9]"), "")
        if (target.isEmpty()) return null
        val rows = lines.filter { it.cy in yMin..yMax }
        val parenRegex = Regex("[(\\[{]([^)\\]}]+)[)\\]}]")

        // 1. Khớp chính xác chuỗi trong dấu ngoặc (...)
        for (ln in rows) {
            for (m in parenRegex.findAll(ln.text)) {
                val inside = foldVi(m.groupValues[1]).replace(Regex("[^a-z0-9]"), "")
                if (inside.isNotEmpty() && inside == target) {
                    return ln
                }
            }
        }
        // 2. Khớp gần đúng chuỗi trong dấu ngoặc (...)
        for (ln in rows) {
            for (m in parenRegex.findAll(ln.text)) {
                val inside = foldVi(m.groupValues[1]).replace(Regex("[^a-z0-9]"), "")
                if (inside.length >= 2 && (inside.contains(target) || target.contains(inside))) {
                    return ln
                }
            }
        }
        // 3. Dự phòng: khớp trực tiếp tên thư mục trên dòng (trường hợp OCR mất dấu ngoặc)
        if (target.length >= 3) {
            rows.firstOrNull {
                it.norm.replace(Regex("[^a-z0-9]"), "").contains(target)
            }?.let { return it }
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

    private fun getScreenDpi(service: IShellService): Int {
        val out = service.exec("wm density", 4)
        val m = Regex("(\\d+)").findAll(out).lastOrNull()
        return (m?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 440).coerceIn(160, 640)
    }

    private fun inputCmd(displayId: Int): String = if (displayId > 0) "input -d $displayId" else "input"

    private fun tapAt(service: IShellService, displayId: Int, x: Int, y: Int) {
        service.exec("${inputCmd(displayId)} tap $x $y", 4)
    }

    private fun isPkgOnMainDisplayInstead(service: IShellService, pkg: String, vdId: Int): Boolean {
        if (vdId <= 0) return false
        val focusOut = service.exec("dumpsys activity activities | grep -E 'Display #|ResumedActivity|topResumedActivity'", 5)
        if (focusOut.isBlank()) return false
        val sections = focusOut.split(Regex("(?=Display #\\d+)"))
        var onVd = false
        var onMain = false
        for (sec in sections) {
            if (!sec.contains(pkg)) continue
            val trimmed = sec.trimStart()
            if (trimmed.startsWith("Display #$vdId")) onVd = true
            else if (trimmed.startsWith("Display #0")) onMain = true
        }
        return onMain && !onVd
    }

    private val LOCK_KEYWORDS = listOf("ConfirmLockPattern", "ConfirmCredential", "LockPattern", "Keyguard")

    private fun queryTopWindows(service: IShellService, activeDisplayId: Int): Pair<String, String> {
        val activitiesOut = if (activeDisplayId > 0) {
            service.exec("dumpsys activity activities | grep -E 'Display #|ResumedActivity|topResumedActivity'", 4)
        } else {
            ""
        }
        val winOut = service.exec("dumpsys window | grep -E 'mCurrentFocus|mFocusedApp'", 4)
        return activitiesOut to winOut
    }

    private val PERM_KEYWORDS = listOf("GrantPermissions", "permissioncontroller", "PermissionActivity", "permission")

    private fun findDisplayByKeywords(activitiesOut: String, winOut: String, keywords: List<String>): Int? {
        if (activitiesOut.isNotBlank()) {
            val sections = activitiesOut.split(Regex("(?=Display #\\d+)"))
            for (sec in sections) {
                val trimmed = sec.trimStart()
                val m = Regex("^Display #(\\d+)").find(trimmed) ?: continue
                if (keywords.any { trimmed.contains(it, ignoreCase = true) }) {
                    return m.groupValues[1].toIntOrNull()
                }
            }
        }
        if (keywords.any { winOut.contains(it, ignoreCase = true) }) {
            return 0
        }
        return null
    }

    /** Xác định chính xác displayId đang hiển thị màn hình khóa/xác nhận mẫu vẽ. */
    private fun findLockDisplayId(activitiesOut: String, winOut: String): Int? =
        findDisplayByKeywords(activitiesOut, winOut, LOCK_KEYWORDS)

    private fun isKeyguardOnDisplay(activitiesOut: String, winOut: String, displayId: Int): Boolean {
        if (activitiesOut.isNotBlank()) {
            val sections = activitiesOut.split(Regex("(?=Display #\\d+)"))
            for (sec in sections) {
                val trimmed = sec.trimStart()
                if (trimmed.startsWith("Display #$displayId")) {
                    if (trimmed.contains("Keyguard")) return true
                    if (trimmed.contains("ConfirmLockPattern") || trimmed.contains("ConfirmCredential")) return false
                }
            }
        }
        return winOut.contains("Keyguard")
    }

    private fun tryCreateHiddenDisplay(
        service: IShellService,
        w: Int,
        h: Int,
        enabled: Boolean,
        onLog: (String) -> Unit
    ): Int {
        if (!enabled) return 0
        val dpi = getScreenDpi(service)
        val vdId = runCatching { service.createVirtualDisplay(w, h, dpi) }.getOrDefault(-1)
        val detail = runCatching { service.lastVdError }.getOrNull().orEmpty().trim()
        return if (vdId > 0) {
            val info = if (detail.startsWith("OK ")) ", ${detail.removePrefix("OK ").trim()}" else ""
            onLog("🖥️ Đã bật màn hình ảo (Display #$vdId$info) — giữ nguyên app Unlock trên màn hình!")
            vdId
        } else {
            val suffix = if (detail.isNotBlank()) " | $detail" else ""
            onLog("ℹ️ ROM không hỗ trợ màn hình ảo (code=$vdId$suffix) — tự chuyển sang mở trực tiếp.")
            0
        }
    }

    private fun drawPattern(service: IShellService, pattern: String, w: Int, h: Int, topRatio: Double, displayId: Int = 0): String {
        val digits = pattern.filter { it in '1'..'9' }.map { it - '0' }
        if (digits.size < 2) return ""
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
        val inp = inputCmd(displayId)
        val cmds = mutableListOf("$inp motionevent DOWN ${centers[0].first} ${centers[0].second}")
        for (i in 0 until centers.size - 1) {
            val (ax, ay) = centers[i]
            val (bx, by) = centers[i + 1]
            for (step in 1..4) {
                val ix = ax + (bx - ax) * step / 4
                val iy = ay + (by - ay) * step / 4
                cmds.add("$inp motionevent MOVE $ix $iy")
            }
        }
        cmds.add("$inp motionevent UP ${centers.last().first} ${centers.last().second}")
        return service.exec(cmds.joinToString(" && "), 12)
    }

    private fun returnToUnlockApp(context: Context, service: IShellService, backupPkgToStop: String) {
        service.exec("am force-stop $backupPkgToStop", 6)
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

    private fun isPackageInstalled(service: IShellService, pkg: String): Boolean {
        val out = service.exec("pm path $pkg", 5)
        return out.lines().any { it.trim().startsWith("package:") }
    }

    private fun findZBackupAssetApk(context: Context): String? {
        val assets = runCatching { context.assets.list("")?.toList() ?: emptyList() }.getOrDefault(emptyList())
        val exact = listOf("zbackup.apk", "Z-Backup.apk", "z-backup.apk", "ZBackup.apk", "z_backup.apk")
        exact.firstOrNull { name -> assets.any { it.equals(name, ignoreCase = true) } }?.let { wanted ->
            return assets.first { it.equals(wanted, ignoreCase = true) }
        }
        return assets.firstOrNull { fn ->
            val low = fn.lowercase(Locale.ROOT)
            low.endsWith(".apk") && (low.contains("zbackup") || low.contains("z-backup") || low.contains("z_backup") || low.contains("weshare"))
        }
    }

    /**
     * Kiểm tra Z-Backup đã cài chưa. Nếu chưa, tự lấy APK từ assets/zbackup.apk và cài qua Shizuku.
     * Trả về:
     * - true  = app đã TỰ CÀI Z-Backup (sau khi khôi phục xong sẽ gỡ cài đặt)
     * - false = Z-Backup đã có sẵn trước đó (giữ nguyên, không gỡ)
     * - null  = lỗi, không thể cài đặt Z-Backup
     */
    private fun ensureZBackupInstalled(
        context: Context,
        service: IShellService,
        workDir: File,
        onLog: (String) -> Unit
    ): Boolean? {
        if (isPackageInstalled(service, ZBACKUP_PKG)) {
            onLog("✅ Đã phát hiện Z-Backup ($ZBACKUP_PKG) cài sẵn trên máy.")
            // Đảm bảo quyền đọc ghi bộ nhớ (best-effort)
            service.exec("appops set $ZBACKUP_PKG MANAGE_EXTERNAL_STORAGE allow 2>/dev/null || true", 4)
            return false
        }

        val assetApk = findZBackupAssetApk(context)
        if (assetApk == null) {
            onLog("❌ Máy chưa cài Z-Backup và chưa có file zbackup.apk trong app/src/main/assets/!")
            return null
        }

        onLog("📦 Chưa có Z-Backup — đang cài đặt $assetApk...")
        val tmpLocalApk = File(workDir, "zbackup_install.apk")
        try {
            context.assets.open(assetApk).use { inp ->
                tmpLocalApk.outputStream().use { out -> inp.copyTo(out) }
            }
            val copyErr = ParcelFileDescriptor.open(tmpLocalApk, ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
                service.copyFileFd(pfd, ZBACKUP_TMP_APK, tmpLocalApk.lastModified())
            }
            if (copyErr.isNotEmpty()) {
                onLog("❌ Không chép được APK Z-Backup vào vùng tạm ($copyErr)")
                return null
            }

            var installOut = service.exec("pm install -r -g $ZBACKUP_TMP_APK", 90)
            if (!installOut.contains("Success", ignoreCase = true)) {
                installOut = service.exec("pm install -r $ZBACKUP_TMP_APK", 90)
            }
            service.exec("rm -f $ZBACKUP_TMP_APK", 5)

            if (!isPackageInstalled(service, ZBACKUP_PKG)) {
                onLog("❌ Cài đặt Z-Backup thất bại: $installOut")
                return null
            }

            // Tự cấp quyền truy cập bộ nhớ cho Z-Backup
            service.exec("appops set $ZBACKUP_PKG MANAGE_EXTERNAL_STORAGE allow 2>/dev/null || true", 4)
            service.exec("pm grant $ZBACKUP_PKG android.permission.READ_EXTERNAL_STORAGE 2>/dev/null || true", 4)
            service.exec("pm grant $ZBACKUP_PKG android.permission.WRITE_EXTERNAL_STORAGE 2>/dev/null || true", 4)
            onLog("✅ Đã cài đặt Z-Backup thành công.")
            return true
        } catch (e: Exception) {
            service.exec("rm -f $ZBACKUP_TMP_APK", 5)
            onLog("❌ Lỗi cài đặt Z-Backup: ${e.message}")
            return null
        } finally {
            tmpLocalApk.delete()
        }
    }

    private fun pushBackupFolder(
        payloadDir: File,
        srcZipFile: File,
        remotePath: String,
        shellService: IShellService,
        stopFlag: AtomicBoolean,
        onProgress: (Int) -> Unit,
        onLog: (String) -> Unit
    ): Boolean {
        shellService.deletePath(remotePath)
        shellService.exec("mkdir -p \"$remotePath\"", 5)

        val allDirs = payloadDir.walkTopDown().filter { it.isDirectory && it != payloadDir }.toList()
        for (d in allDirs) {
            if (stopFlag.get()) return false
            val rel = d.relativeTo(payloadDir).invariantSeparatorsPath
            val safeSub = "$remotePath/$rel".replace("\"", "\\\"")
            shellService.exec("mkdir -p \"$safeSub\"", 4)
        }

        val allFiles = payloadDir.walkTopDown().filter { it.isFile }.toList()
        val totalFiles = allFiles.size.coerceAtLeast(1)
        for ((idx, f) in allFiles.withIndex()) {
            if (stopFlag.get()) return false
            val rel = f.relativeTo(payloadDir).invariantSeparatorsPath
            val dstFilePath = "$remotePath/$rel"
            val errMsg = try {
                ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
                    shellService.copyFileFd(pfd, dstFilePath, f.lastModified())
                }
            } catch (e: Exception) {
                "ERR: ${e.message}"
            }
            if (errMsg.isNotEmpty()) {
                onLog("❌ Lỗi chép file '$rel' qua Shizuku ($errMsg)")
                return false
            }
            val pct = 25 + (((idx + 1) * 20) / totalFiles)
            onProgress(pct.coerceIn(25, 45))
        }

        val dirMtime = payloadDir.lastModified().takeIf { it > 0L } ?: srcZipFile.lastModified()
        if (dirMtime > 0L) {
            val touchT = SimpleDateFormat("yyyyMMddHHmm.ss", Locale.US).format(Date(dirMtime))
            val safeRoot = remotePath.replace("\"", "\\\"")
            shellService.exec("touch -t $touchT \"$safeRoot\"", 4)
        }
        return true
    }

    private fun isNegativeDialogText(norm: String): Boolean {
        return norm.contains("khong cho phep") ||
            norm.contains("khong dong y") ||
            norm.contains("tu choi") ||
            norm.contains("don't allow") ||
            norm.contains("dont allow") ||
            norm.contains("do not allow") ||
            norm.contains("deny") ||
            norm.contains("reject") ||
            norm.contains("decline") ||
            norm.contains("cancel") ||
            norm == "huy" ||
            norm == "khong" ||
            norm == "thoat"
    }

    private fun tryHandlePermissionDialog(topWin: String, ocr: List<OcrLineBox>, service: IShellService, h: Int, displayId: Int = 0): Boolean {
        if (ocr.isEmpty()) return false
        val allNorm = ocr.joinToString(" | ") { it.norm }
        val isPermWin = PERM_KEYWORDS.any { topWin.contains(it, ignoreCase = true) }
        val looksPermByOcr = (allNorm.contains("cho phep") && (allNorm.contains("khong") || allNorm.contains("tu choi") || allNorm.contains("chi lan nay") || allNorm.contains("trong khi dung"))) ||
            (allNorm.contains("allow") && (allNorm.contains("don't allow") || allNorm.contains("dont allow") || allNorm.contains("deny") || allNorm.contains("while using"))) ||
            allNorm.contains("cap quyen") ||
            allNorm.contains("quyen truy cap") ||
            allNorm.contains("access permission") ||
            allNorm.contains("to access ") ||
            allNorm.contains("send you notifications")
        if (!isPermWin && !looksPermByOcr) return false

        val bottomLines = ocr.filter { it.cy > (h * 0.35).toInt() }
        val safePositive = bottomLines.filter { !isNegativeDialogText(it.norm) }
        val allowBtn = safePositive.firstOrNull { ln ->
            ln.norm == "cho phep tat ca" || ln.norm == "allow all" || ln.norm == "luon cho phep" || ln.norm == "always allow"
        } ?: safePositive.firstOrNull { ln ->
            ln.norm.contains("trong khi dung") || ln.norm.contains("while using")
        } ?: safePositive.firstOrNull { ln ->
            ln.norm == "cho phep" || ln.norm == "allow" || ln.norm == "allow access"
        } ?: safePositive.firstOrNull { ln ->
            ln.norm == "chi lan nay" || ln.norm == "only this time"
        } ?: safePositive.firstOrNull { ln ->
            ln.norm == "ok" || ln.norm == "dong y" || ln.norm == "tiep tuc" || ln.norm == "continue"
        }
        if (allowBtn != null) {
            tapAt(service, displayId, allowBtn.cx, allowBtn.cy)
            return true
        }
        return false
    }

    private fun tryHandleFirstRunAgreementDialog(
        topWin: String,
        ocr: List<OcrLineBox>,
        service: IShellService,
        w: Int,
        h: Int,
        displayId: Int = 0
    ): String? {
        if (ocr.isEmpty()) return null
        val allNorm = ocr.joinToString(" | ") { it.norm }
        val isAgreementWin = listOf("Privacy", "Disclaimer", "Agreement", "Terms", "Protocol", "Guide", "Welcome")
            .any { topWin.contains(it, ignoreCase = true) }
        val looksAgreementByOcr = allNorm.contains("dieu khoan") ||
            allNorm.contains("chinh sach") ||
            allNorm.contains("quyen rieng tu") ||
            allNorm.contains("rieng tu") ||
            allNorm.contains("thoa thuan") ||
            allNorm.contains("privacy policy") ||
            allNorm.contains("user agreement") ||
            allNorm.contains("terms of") ||
            allNorm.contains("dong y va tiep tuc") ||
            allNorm.contains("agree and continue") ||
            allNorm.contains("yeu cau quyen") ||
            allNorm.contains("can cap quyen") ||
            (allNorm.contains("thoat") && allNorm.contains("dong y")) ||
            (allNorm.contains("exit") && allNorm.contains("agree")) ||
            (allNorm.contains("tu choi") && allNorm.contains("dong y")) ||
            (allNorm.contains("reject") && allNorm.contains("accept")) ||
            (allNorm.contains("disagree") && allNorm.contains("agree"))
        if (!isAgreementWin && !looksAgreementByOcr) return null

        val bottomLines = ocr.filter { it.cy > (h * 0.40).toInt() }
        val safePositive = bottomLines.filter { !isNegativeDialogText(it.norm) }
        val exactBtn = safePositive.lastOrNull { ln ->
            Regex("^(dong y va tiep tuc|agree and continue|dong y|chap nhan|accept|agree|cho phep|allow)$").matches(ln.norm)
        } ?: safePositive.lastOrNull { ln ->
            Regex("^(tiep tuc|continue|bat dau|start|da hieu|got it|xac nhan|confirm|ok)$").matches(ln.norm)
        }
        if (exactBtn != null) {
            tapAt(service, displayId, exactBtn.cx, exactBtn.cy)
            return exactBtn.text
        }
        // Trường hợp OCR gộp 2 nút trên cùng 1 dòng (VD: "Thoát   Đồng ý", "Từ chối   Đồng ý" hoặc "Cancel   Agree")
        val mergedRow = bottomLines.firstOrNull { ln ->
            (ln.norm.contains("thoat") && ln.norm.contains("dong y")) ||
                (ln.norm.contains("exit") && ln.norm.contains("agree")) ||
                (ln.norm.contains("tu choi") && ln.norm.contains("dong y")) ||
                (ln.norm.contains("khong dong y") && ln.norm.contains("dong y")) ||
                (ln.norm.contains("khong cho phep") && ln.norm.contains("cho phep")) ||
                (ln.norm.contains("reject") && ln.norm.contains("accept")) ||
                (ln.norm.contains("cancel") && (ln.norm.contains("agree") || ln.norm.contains("ok"))) ||
                (ln.norm.contains("disagree") && ln.norm.contains("agree"))
        }
        if (mergedRow != null) {
            val rx = (mergedRow.bounds.left + (mergedRow.bounds.width() * 0.78).toInt())
                .coerceIn((w * 0.58).toInt(), (w * 0.90).toInt())
            tapAt(service, displayId, rx, mergedRow.cy)
            return "nút phải (${mergedRow.text.take(24)})"
        }
        val isXiaomiPrivacy = (allNorm.contains("thoa thuan") || allNorm.contains("chinh sach")) && allNorm.contains("rieng tu")
        if (isXiaomiPrivacy) {
            val rx = (w * 0.73).toInt()
            val ry = (h * 0.92).toInt()
            tapAt(service, displayId, rx, ry)
            return "Đồng ý (mặc định)"
        }
        return null
    }

    private fun launchXiaomiBackup(service: IShellService, displayId: Int): String {
        val dispFlag = if (displayId > 0) "--display $displayId " else ""
        return service.exec(
            "am start ${dispFlag}-n com.miui.backup/.local.LocalHomeActivity || am start ${dispFlag}-a android.intent.action.MAIN -c android.intent.category.LAUNCHER -p com.miui.backup",
            6
        )
    }

    private fun launchZBackup(service: IShellService, displayId: Int) {
        if (displayId > 0) {
            service.exec("am start --display $displayId -n $ZBACKUP_PKG/com.ume.weshare.activity.NewMainActivity", 6)
        } else {
            service.exec(
                "am start -n $ZBACKUP_PKG/com.ume.weshare.activity.NewMainActivity || monkey -p $ZBACKUP_PKG -c android.intent.category.LAUNCHER 1",
                6
            )
        }
    }

    private fun runXiaomiFlow(
        context: Context,
        shellService: IShellService,
        remoteName: String,
        remotePath: String,
        localHintXml: String?,
        pin: String,
        pattern: String,
        hiddenMode: Boolean,
        stopFlag: AtomicBoolean,
        onStep: (Int, String) -> Unit,
        onProgress: (Int) -> Unit,
        onLog: (String) -> Unit
    ) {
        val (rank, matchedEntry) = scanBackupEntries(shellService, BACKUP_DIR_XIAOMI, remoteName, localHintXml)
        val timeHint = matchedEntry?.timeStr ?: "mới nhất"
        onLog("📅 Nhận diện '$remoteName' ($timeHint) tại vị trí #${rank + 1}")

        val (w, h) = getScreenSize(shellService)
        var activeDisplayId = tryCreateHiddenDisplay(shellService, w, h, hiddenMode, onLog)

        onStep(3, if (activeDisplayId > 0) "Khởi chạy Sao lưu..." else "Mở app Sao lưu & Khôi phục...")
        onProgress(55)
        // Chủ động cấp trước quyền truy cập bộ nhớ cho com.miui.backup (best-effort) để tránh kẹt ở máy chưa sao lưu lần nào
        shellService.exec(
            "appops set com.miui.backup MANAGE_EXTERNAL_STORAGE allow 2>/dev/null || true; " +
                "pm grant com.miui.backup android.permission.READ_EXTERNAL_STORAGE 2>/dev/null || true; " +
                "pm grant com.miui.backup android.permission.WRITE_EXTERNAL_STORAGE 2>/dev/null || true; " +
                "pm grant com.miui.backup android.permission.POST_NOTIFICATIONS 2>/dev/null || true",
            6
        )
        if (activeDisplayId > 0) {
            shellService.exec("am force-stop com.miui.backup", 5)
        }
        val launchOut = launchXiaomiBackup(shellService, activeDisplayId)
        if (launchOut.contains("Error", ignoreCase = true) || launchOut.contains("Exception", ignoreCase = true)) {
            onLog("⚠️ Lỗi mở Sao lưu (Display #$activeDisplayId): ${launchOut.take(160)}")
            if (activeDisplayId > 0) {
                shellService.destroyVirtualDisplay()
                activeDisplayId = 0
                launchXiaomiBackup(shellService, 0)
            }
        }
        Thread.sleep(700)

        var patternAttempts = 0
        var localHomeDone = false
        var tappedRestoreBtn = false
        var vdEmptyTicks = 0
        var missingHomeTicks = 0
        var sawProgress = false
        var restoreDone = false
        val deadline = System.currentTimeMillis() + 180_000L

        while (!stopFlag.get() && System.currentTimeMillis() < deadline) {
            if (activeDisplayId > 0 && isPkgOnMainDisplayInstead(shellService, "com.miui.backup", activeDisplayId)) {
                onLog("ℹ️ HyperOS/MIUI đưa Sao lưu lên màn hình chính — tự chuyển sang chế độ thường.")
                shellService.destroyVirtualDisplay()
                activeDisplayId = 0
            }

            val (activitiesOut, winOut) = queryTopWindows(shellService, activeDisplayId)
            val topWin = if (activitiesOut.isNotBlank()) "$activitiesOut\n$winOut" else winOut
            if (topWin.contains("ProgressPageActivity")) {
                sawProgress = true
                tappedRestoreBtn = true
                break
            }
            val lockDisplay = findLockDisplayId(activitiesOut, winOut)
            if (lockDisplay != null) {
                if (pattern.isNotBlank()) {
                    if (patternAttempts >= 2) {
                        onLog("⚠️ Đã thử vẽ mẫu 2 lần chưa mở được khóa.")
                        return
                    }
                    patternAttempts++
                    val ratio = if (isKeyguardOnDisplay(activitiesOut, winOut, lockDisplay)) 0.50 else 0.39
                    onLog("🔓 Tự vẽ hình mở khóa (lần $patternAttempts, Display #$lockDisplay, ratio=$ratio)...")
                    val drawRes = drawPattern(shellService, pattern, w, h, ratio, lockDisplay)
                    if (drawRes.isNotBlank()) {
                        onLog("⚠️ Phản hồi vẽ mẫu (Display #$lockDisplay): ${drawRes.take(180)}")
                    }
                    Thread.sleep(1500)
                    continue
                } else if (pin.isNotBlank()) {
                    onLog("🔓 Tự nhập mật khẩu / PIN (Display #$lockDisplay)...")
                    val safePass = pin.trim().replace("'", "'\"'\"'")
                    val pinRes = shellService.exec("${inputCmd(lockDisplay)} text '$safePass' && ${inputCmd(lockDisplay)} keyevent 66", 6)
                    if (pinRes.isNotBlank()) {
                        onLog("⚠️ Phản hồi nhập PIN (Display #$lockDisplay): ${pinRes.take(180)}")
                    }
                    Thread.sleep(1200)
                    continue
                }
            }

            // Kiểm tra hộp thoại xin quyền (kể cả trên Display #0 nếu hệ thống bật popup quyền ngoài màn hình ảo)
            val permDisplay = findDisplayByKeywords(activitiesOut, winOut, PERM_KEYWORDS)
            if (permDisplay != null) {
                val permOcr = ocrScreen(shellService, permDisplay)
                if (tryHandlePermissionDialog(topWin, permOcr, shellService, h, permDisplay)) {
                    onLog("🔐 Đã tự cấp quyền cho Sao lưu (Display #$permDisplay)...")
                    vdEmptyTicks = 0
                    missingHomeTicks = 0
                    Thread.sleep(800)
                    continue
                }
                val agreeLbl = tryHandleFirstRunAgreementDialog(topWin, permOcr, shellService, w, h, permDisplay)
                if (agreeLbl != null) {
                    onLog("👆 Đã đồng ý '$agreeLbl' (Display #$permDisplay)...")
                    vdEmptyTicks = 0
                    missingHomeTicks = 0
                    Thread.sleep(900)
                    continue
                }
            }

            // Kiểm tra hộp thoại điều khoản/xin quyền nằm đè bên trong LocalHomeActivity hoặc Activity khác của com.miui.backup
            val isOnBackupApp = topWin.contains("LocalHomeActivity") || topWin.contains("com.miui.backup")
            if (!localHomeDone && (isOnBackupApp || missingHomeTicks >= 2)) {
                var ocr = ocrScreen(shellService, activeDisplayId)
                if (activeDisplayId > 0 && ocr.isEmpty()) {
                    vdEmptyTicks++
                    if (vdEmptyTicks >= 5) {
                        onLog("ℹ️ Màn hình ảo bị đen/trống trên HyperOS/MIUI — chuyển sang mở trực tiếp.")
                        shellService.destroyVirtualDisplay()
                        activeDisplayId = 0
                        launchXiaomiBackup(shellService, 0)
                        Thread.sleep(700)
                    } else {
                        Thread.sleep(500)
                    }
                    continue
                }
                vdEmptyTicks = 0

                if (tryHandlePermissionDialog(topWin, ocr, shellService, h, activeDisplayId)) {
                    onLog("🔐 Đã tự cấp quyền cho Sao lưu (Display #$activeDisplayId)...")
                    missingHomeTicks = 0
                    Thread.sleep(850)
                    continue
                }
                val agreeLbl = tryHandleFirstRunAgreementDialog(topWin, ocr, shellService, w, h, activeDisplayId)
                if (agreeLbl != null) {
                    onLog("👆 Đã đồng ý điều khoản '$agreeLbl' (Display #$activeDisplayId)...")
                    missingHomeTicks = 0
                    Thread.sleep(950)
                    continue
                }

                // Dự phòng khi màn hình khóa ("Vẽ mẫu mở khóa" / "Quên mật khẩu") không khớp tên Activity trong dumpsys
                val ocrNorm = ocr.joinToString(" | ") { it.norm }
                val ocrLooksLocked = ocrNorm.contains("ve mau mo khoa") ||
                    ocrNorm.contains("draw unlock pattern") ||
                    ocrNorm.contains("draw pattern") ||
                    ocrNorm.contains("quen mat khau") ||
                    ocrNorm.contains("forgot password") ||
                    ocrNorm.contains("forgot pattern")
                if (ocrLooksLocked) {
                    if (pattern.isNotBlank()) {
                        if (patternAttempts >= 2) {
                            onLog("⚠️ Đã thử vẽ mẫu 2 lần chưa mở được khóa.")
                            return
                        }
                        patternAttempts++
                        onLog("🔓 Tự vẽ hình mở khóa theo OCR (lần $patternAttempts, Display #$activeDisplayId, ratio=0.39)...")
                        val drawRes = drawPattern(shellService, pattern, w, h, 0.39, activeDisplayId)
                        if (drawRes.isNotBlank()) {
                            onLog("⚠️ Phản hồi vẽ mẫu (Display #$activeDisplayId): ${drawRes.take(180)}")
                        }
                        missingHomeTicks = 0
                        Thread.sleep(1500)
                        continue
                    } else if (pin.isNotBlank()) {
                        onLog("🔓 Tự nhập mật khẩu / PIN theo OCR (Display #$activeDisplayId)...")
                        val safePass = pin.trim().replace("'", "'\"'\"'")
                        val pinRes = shellService.exec("${inputCmd(activeDisplayId)} text '$safePass' && ${inputCmd(activeDisplayId)} keyevent 66", 6)
                        if (pinRes.isNotBlank()) {
                            onLog("⚠️ Phản hồi nhập PIN (Display #$activeDisplayId): ${pinRes.take(180)}")
                        }
                        missingHomeTicks = 0
                        Thread.sleep(1200)
                        continue
                    } else {
                        onLog("⚠️ Phát hiện màn hình khóa ('Vẽ mẫu mở khóa') nhưng bạn chưa nhập Hình vẽ hoặc PIN trong app!")
                        return
                    }
                }

                if (!topWin.contains("LocalHomeActivity")) {
                    missingHomeTicks++
                    if (missingHomeTicks == 10) {
                        val snap = ocr.take(5).joinToString(" | ") { it.text }.take(180)
                        val winSnap = (activitiesOut.ifBlank { winOut }).replace(Regex("\\s+"), " ").take(140)
                        onLog("ℹ️ Chưa vào được màn hình chính Sao lưu (OCR: ${snap.ifBlank { "trống" }} | win=$winSnap)")
                    }
                    Thread.sleep(600)
                    continue
                }

                missingHomeTicks = 0
                localHomeDone = true
                onStep(4, "Đọc màn hình Sao lưu & Khôi phục...")
                onProgress(65)
                var listYMin = (h * 0.17).toInt()
                var rowBox = findOcrTarget(ocr, dateHint = timeHint, keyword = remoteName, yMin = listYMin, yMax = (h * 0.85).toInt())
                if (rowBox == null) {
                    val tabBox = findOcrTarget(ocr, keyword = "khoi phuc", yMin = (h * 0.10).toInt(), yMax = (h * 0.26).toInt())
                        ?: findOcrTarget(ocr, keyword = "restore", yMin = (h * 0.10).toInt(), yMax = (h * 0.26).toInt())
                    val tx = tabBox?.cx ?: (w * 0.73).toInt()
                    val ty = tabBox?.cy ?: (h * 0.201).toInt()
                    if (tabBox != null) {
                        // Dòng #1 trên HyperOS 4 (VD: y=535) nằm ngay dưới tab 'Khôi phục' (VD: y=390)
                        listYMin = (tabBox.cy + (h * 0.025).toInt()).coerceAtLeast((h * 0.16).toInt())
                    }
                    onLog("👆 Chạm tab 'Khôi phục' ($tx, $ty)...")
                    tapAt(shellService, activeDisplayId, tx, ty)
                    repeat(3) { attempt ->
                        Thread.sleep(if (attempt == 0) 1100L else 800L)
                        ocr = ocrScreen(shellService, activeDisplayId)
                        rowBox = findOcrTarget(ocr, dateHint = timeHint, keyword = remoteName, yMin = listYMin, yMax = (h * 0.85).toInt())
                        if (rowBox != null) return@repeat
                    }
                }
                if (stopFlag.get()) return

                onStep(5, "Chọn bản backup mục tiêu...")
                onProgress(75)
                if (rowBox == null) {
                    val listSample = ocr.filter { it.cy in listYMin..(h * 0.85).toInt() }
                        .take(8).joinToString(" | ") { "${it.text}@${it.cy}" }.take(220)
                    onLog("📋 Danh sách Xiaomi (chưa khớp ngày '$timeHint'): ${listSample.ifBlank { "trống" }}")
                }
                val rx = rowBox?.cx ?: (w * 0.50).toInt()
                val ry = rowBox?.cy ?: (h * (0.218 + rank.coerceAtMost(4) * 0.078)).toInt()
                val selLabel = rowBox?.text ?: "$remoteName (fallback #${rank + 1})"
                onLog("👆 Chọn '$selLabel' ($rx, $ry)...")
                tapAt(shellService, activeDisplayId, rx, ry)
                if (stopFlag.get()) return

                onStep(6, "Bấm Khôi phục & chờ hoàn tất...")
                onProgress(85)
                var detailOcr: List<OcrLineBox> = emptyList()
                var btnBox: OcrLineBox? = null
                repeat(4) { attempt ->
                    Thread.sleep(if (attempt == 0) 1200L else 850L)
                    detailOcr = ocrScreen(shellService, activeDisplayId)
                    btnBox = findOcrTarget(detailOcr, keyword = "khoi phuc", yMin = (h * 0.70).toInt(), yMax = (h * 0.99).toInt())
                        ?: findOcrTarget(detailOcr, keyword = "restore", yMin = (h * 0.70).toInt(), yMax = (h * 0.99).toInt())
                    if (btnBox != null) return@repeat
                }
                val detailSample = detailOcr.take(6).joinToString(" | ") { it.text }.take(200)
                if (btnBox == null) {
                    onLog("ℹ️ Chưa thấy nút 'Khôi phục' (OCR: ${detailSample.ifBlank { "trống" }}) — thử tọa độ mặc định.")
                } else {
                    onLog("📋 Chi tiết backup: ${detailSample.ifBlank { "trống" }}")
                }
                val bx = btnBox?.cx ?: (w * 0.50).toInt()
                val by = btnBox?.cy ?: (h * 0.925).toInt()
                onLog("👆 Chạm nút 'Khôi phục' ($bx, $by)...")
                tapAt(shellService, activeDisplayId, bx, by)
                tappedRestoreBtn = true
                Thread.sleep(1000)
                break
            } else if (!localHomeDone && !isOnBackupApp) {
                missingHomeTicks++
            }
            Thread.sleep(500)
        }

        if (stopFlag.get()) return

        if (!tappedRestoreBtn && !sawProgress) {
            val (acts, wins) = queryTopWindows(shellService, activeDisplayId)
            val snap = (acts.ifBlank { wins }).replace(Regex("\\s+"), " ").take(180)
            onLog("⚠️ Chưa bấm được nút Khôi phục trên Xiaomi (màn hình hiện tại: ${snap.ifBlank { "trống" }}).")
            return
        }

        // Chờ khôi phục thực sự hoàn tất -> xóa thư mục trên AllBackup -> đóng Sao lưu -> quay lại app Unlock
        val waitStart = System.currentTimeMillis()
        val waitDeadline = waitStart + 240_000L
        var retriedTap = false
        var goneTicks = 0
        var loggedProgressStart = sawProgress
        val donePhrases = listOf(
            "hoan tat", "hoan thanh", "da khoi phuc", "thanh cong",
            "restore completed", "restore complete", "restoration complete", "completed successfully"
        )
        val inProgressPhrases = listOf("dang khoi phuc", "restoring", "please wait", "chua hoan tat", "vui long doi")
        val percentRegex = Regex("\\b(\\d{1,3})\\s*%")

        while (!stopFlag.get() && System.currentTimeMillis() < waitDeadline) {
            val (activitiesOut, winOut) = queryTopWindows(shellService, activeDisplayId)
            val topWin = if (activitiesOut.isNotBlank()) "$activitiesOut\n$winOut" else winOut

            val lockDisplay = findLockDisplayId(activitiesOut, winOut)
            if (lockDisplay != null && (pattern.isNotBlank() || pin.isNotBlank())) {
                if (pattern.isNotBlank() && patternAttempts < 2) {
                    patternAttempts++
                    val ratio = if (isKeyguardOnDisplay(activitiesOut, winOut, lockDisplay)) 0.50 else 0.39
                    onLog("🔓 Tự vẽ hình mở khóa (lần $patternAttempts, Display #$lockDisplay, ratio=$ratio)...")
                    drawPattern(shellService, pattern, w, h, ratio, lockDisplay)
                    Thread.sleep(1500)
                    continue
                } else if (pin.isNotBlank()) {
                    onLog("🔓 Tự nhập mật khẩu / PIN (Display #$lockDisplay)...")
                    val safePass = pin.trim().replace("'", "'\"'\"'")
                    shellService.exec("${inputCmd(lockDisplay)} text '$safePass' && ${inputCmd(lockDisplay)} keyevent 66", 6)
                    Thread.sleep(1200)
                    continue
                }
            }

            val lines = ocrScreen(shellService, activeDisplayId)
            if (tryHandlePermissionDialog(topWin, lines, shellService, h, activeDisplayId)) {
                onLog("🔐 Đã tự cấp quyền trên hộp thoại Xiaomi...")
                Thread.sleep(700)
                continue
            }
            val agreeInWait = tryHandleFirstRunAgreementDialog(topWin, lines, shellService, w, h, activeDisplayId)
            if (agreeInWait != null) {
                onLog("👆 Đã đồng ý '$agreeInWait'...")
                Thread.sleep(700)
                continue
            }

            val allNorm = lines.joinToString(" | ") { it.norm }
            val hasPct = percentRegex.findAll(allNorm).mapNotNull { it.groupValues[1].toIntOrNull() }.toList()
            val stillUnder100 = hasPct.any { it in 0..99 }
            val isOnProgressActivity = topWin.contains("ProgressPageActivity")
            val looksInProgress = isOnProgressActivity || inProgressPhrases.any { allNorm.contains(it) } || hasPct.isNotEmpty()

            if (looksInProgress) {
                sawProgress = true
                goneTicks = 0
                if (!loggedProgressStart) {
                    loggedProgressStart = true
                    onLog("⏳ Đang chạy khôi phục trên Xiaomi (Display #$activeDisplayId)...")
                }
                val hasDonePhrase = donePhrases.any { allNorm.contains(it) }
                val hasFinishBtn = lines.any { ln ->
                    ln.cy > (h * 0.65).toInt() && Regex("^(hoan tat|hoan thanh|xong|done|finish|ok)$").matches(ln.norm)
                }
                val has100Done = hasPct.any { it == 100 } && (hasDonePhrase || hasFinishBtn)
                if (!stillUnder100 && !inProgressPhrases.any { allNorm.contains(it) } && (hasDonePhrase || hasFinishBtn || has100Done)) {
                    val resultSample = lines.take(8).joinToString(" | ") { it.text }.take(220)
                    onLog("📋 Kết quả Xiaomi: ${resultSample.ifBlank { "trống" }}")
                    val failPhrases = listOf(
                        "that bai", "khong the", "khong thanh cong", "khong tim thay",
                        "failed", "error", "couldn't", "could not", "0/1", "0 muc", "0 item",
                        "chua cai dat", "not installed"
                    )
                    val isFailed = failPhrases.any { allNorm.contains(it) }
                    if (hasFinishBtn) {
                        val fBtn = lines.firstOrNull { ln ->
                            ln.cy > (h * 0.65).toInt() && Regex("^(hoan tat|hoan thanh|xong|done|finish|ok)$").matches(ln.norm)
                        }
                        if (fBtn != null) {
                            onLog("👆 Chạm nút '${fBtn.text}' (${fBtn.cx}, ${fBtn.cy})...")
                            tapAt(shellService, activeDisplayId, fBtn.cx, fBtn.cy)
                            Thread.sleep(600)
                        }
                    }
                    if (isFailed) {
                        onLog("❌ Xiaomi báo khôi phục lỗi/0 mục — không đánh dấu thành công.")
                        restoreDone = false
                        break
                    }
                    restoreDone = true
                    break
                }
            } else if (sawProgress) {
                goneTicks++
                if (goneTicks >= 4) {
                    restoreDone = true
                    break
                }
            } else if (!retriedTap && System.currentTimeMillis() - waitStart > 6000L) {
                // Nếu đã bấm nhưng sau 6s vẫn chưa vào ProgressPageActivity -> thử bấm lại nút 'Khôi phục' nếu vẫn còn trên màn hình
                val retryBtn = findOcrTarget(lines, keyword = "khoi phuc", yMin = (h * 0.70).toInt(), yMax = (h * 0.99).toInt())
                    ?: findOcrTarget(lines, keyword = "restore", yMin = (h * 0.70).toInt(), yMax = (h * 0.99).toInt())
                if (retryBtn != null) {
                    onLog("👆 Thử chạm lại nút '${retryBtn.text}' (${retryBtn.cx}, ${retryBtn.cy})...")
                    tapAt(shellService, activeDisplayId, retryBtn.cx, retryBtn.cy)
                } else {
                    val sample = lines.take(6).joinToString(" | ") { it.text }.take(180)
                    onLog("ℹ️ Chưa thấy màn hình tiến trình sau 6s (OCR: ${sample.ifBlank { "trống" }}).")
                }
                retriedTap = true
            }
            Thread.sleep(600)
        }

        if (restoreDone && !stopFlag.get()) {
            Thread.sleep(800)
            shellService.deletePath(remotePath)
            if (activeDisplayId == 0) {
                returnToUnlockApp(context, shellService, "com.miui.backup")
            } else {
                shellService.exec("am force-stop com.miui.backup", 6)
            }
            onStep(7, "Hoàn tất!")
            onProgress(100)
            onLog("✅ Khôi phục hoàn tất!")
        } else if (!stopFlag.get()) {
            val (acts, wins) = queryTopWindows(shellService, activeDisplayId)
            val snap = (acts.ifBlank { wins }).replace(Regex("\\s+"), " ").take(160)
            onLog("⚠️ Chưa xác nhận được khôi phục Xiaomi hoàn tất (sawProgress=$sawProgress, win=${snap.ifBlank { "trống" }}).")
        }
    }

    private fun runRedMagicZBackupFlow(
        context: Context,
        shellService: IShellService,
        remoteName: String,
        remotePath: String,
        localHintXml: String?,
        installedZBackupByUs: Boolean,
        pin: String,
        pattern: String,
        hiddenMode: Boolean,
        stopFlag: AtomicBoolean,
        onStep: (Int, String) -> Unit,
        onProgress: (Int) -> Unit,
        onLog: (String) -> Unit
    ) {
        val (rank, matchedEntry) = scanBackupEntries(shellService, BACKUP_DIR_ZBACKUP, remoteName, localHintXml)
        val timeHint = matchedEntry?.timeStr ?: "mới nhất"
        onLog("📅 Nhận diện Z-Backup '$remoteName' ($timeHint) tại vị trí #${rank + 1}")

        val (w, h) = getScreenSize(shellService)
        var activeDisplayId = tryCreateHiddenDisplay(shellService, w, h, hiddenMode, onLog)

        onStep(3, if (activeDisplayId > 0) "Khởi chạy Z-Backup..." else "Mở app Z-Backup...")
        onProgress(55)
        shellService.exec("am force-stop $ZBACKUP_PKG", 5)
        launchZBackup(shellService, activeDisplayId)
        Thread.sleep(1000)

        var patternAttempts = 0
        var tappedHomeBackup = false
        var tappedCurrentDevice = false
        var tappedTargetRow = false
        var startRestoreTapped = false
        var listWaitCount = 0
        var vdEmptyTicks = 0
        var sawRestoreProgress = false
        var confirmPopupTapped = false
        var restoreDone = false
        val deadline = System.currentTimeMillis() + 300_000L

        val donePhrases = listOf(
            "restore completed", "restore complete", "restoration completed",
            "restoration complete", "restore successful", "restore success",
            "hoan tat", "hoan thanh", "thanh cong", "da khoi phuc"
        )

        while (!stopFlag.get() && System.currentTimeMillis() < deadline) {
            if (activeDisplayId > 0 && isPkgOnMainDisplayInstead(shellService, ZBACKUP_PKG, activeDisplayId)) {
                onLog("ℹ️ Nubia UI đưa Z-Backup lên màn hình chính — tự chuyển sang chế độ thường.")
                shellService.destroyVirtualDisplay()
                activeDisplayId = 0
            }

            val (activitiesOut, winOut) = queryTopWindows(shellService, activeDisplayId)
            val topWin = if (activitiesOut.isNotBlank()) "$activitiesOut\n$winOut" else winOut

            val lockDisplay = findLockDisplayId(activitiesOut, winOut)
            if (lockDisplay != null) {
                if (pattern.isNotBlank()) {
                    if (patternAttempts >= 2) {
                        onLog("⚠️ Đã thử vẽ mẫu 2 lần chưa mở được khóa.")
                        return
                    }
                    patternAttempts++
                    val ratio = if (isKeyguardOnDisplay(activitiesOut, winOut, lockDisplay)) 0.50 else 0.39
                    onLog("🔓 Tự vẽ hình mở khóa (lần $patternAttempts, Display #$lockDisplay, ratio=$ratio)...")
                    val drawRes = drawPattern(shellService, pattern, w, h, ratio, lockDisplay)
                    if (drawRes.isNotBlank()) {
                        onLog("⚠️ Phản hồi vẽ mẫu (Display #$lockDisplay): ${drawRes.take(180)}")
                    }
                    Thread.sleep(1500)
                    continue
                } else if (pin.isNotBlank()) {
                    onLog("🔓 Tự nhập mật khẩu / PIN (Display #$lockDisplay)...")
                    val safePass = pin.trim().replace("'", "'\"'\"'")
                    val pinRes = shellService.exec("${inputCmd(lockDisplay)} text '$safePass' && ${inputCmd(lockDisplay)} keyevent 66", 6)
                    if (pinRes.isNotBlank()) {
                        onLog("⚠️ Phản hồi nhập PIN (Display #$lockDisplay): ${pinRes.take(180)}")
                    }
                    Thread.sleep(1200)
                    continue
                }
            }

            val ocr = ocrScreen(shellService, activeDisplayId)
            if (ocr.isEmpty()) {
                if (activeDisplayId > 0) {
                    vdEmptyTicks++
                    if (vdEmptyTicks >= 6) {
                        onLog("ℹ️ Màn hình ảo bị đen/trống trên Nubia UI — chuyển sang mở Z-Backup trực tiếp.")
                        shellService.destroyVirtualDisplay()
                        activeDisplayId = 0
                        launchZBackup(shellService, 0)
                        Thread.sleep(900)
                        continue
                    }
                }
                Thread.sleep(500)
                continue
            }
            vdEmptyTicks = 0

            if (tryHandlePermissionDialog(topWin, ocr, shellService, h, activeDisplayId)) {
                onLog("🔐 Đã tự cấp quyền hiển thị trên hộp thoại...")
                Thread.sleep(700)
                continue
            }

            val allNorm = ocr.joinToString(" | ") { it.norm }

            // ─── Giai đoạn sau khi đã bấm START RESTORE: theo dõi tiến trình & hoàn tất ───
            if (startRestoreTapped) {
                val stillOnSelectItem = allNorm.contains("start restore") && allNorm.contains("select restore item")
                if (!stillOnSelectItem) {
                    if (allNorm.contains("%") || allNorm.contains("restoring") || allNorm.contains("please wait") || allNorm.contains("dang khoi phuc")) {
                        sawRestoreProgress = true
                    }
                    val hasDonePhrase = donePhrases.any { allNorm.contains(it) }
                    val hasDoneBtn = ocr.any { ln ->
                        ln.cy > (h * 0.65).toInt() && Regex("^(finish|done|ok|completed|complete|hoan tat|xong)$").matches(ln.norm)
                    }
                    val returnedToList = sawRestoreProgress && (allNorm.contains("select backup content") || allNorm.contains("backup and restore"))
                    val has100 = allNorm.contains("100%") && (hasDoneBtn || allNorm.contains("complet") || allNorm.contains("finish") || allNorm.contains("success"))
                    if (hasDonePhrase || has100 || (sawRestoreProgress && hasDoneBtn) || returnedToList) {
                        Thread.sleep(1000)
                        val finishBtn = ocr.firstOrNull { ln ->
                            ln.cy > (h * 0.65).toInt() && Regex("^(finish|done|ok|hoan tat|xong)$").matches(ln.norm)
                        }
                        if (finishBtn != null) {
                            onLog("👆 Chạm nút '${finishBtn.text}' (${finishBtn.cx}, ${finishBtn.cy})...")
                            tapAt(shellService, activeDisplayId, finishBtn.cx, finishBtn.cy)
                            Thread.sleep(500)
                        }
                        restoreDone = true
                        break
                    }
                    if (!sawRestoreProgress && !confirmPopupTapped) {
                        val confirmBtn = ocr.firstOrNull { ln ->
                            ln.cy in (h * 0.45).toInt()..(h * 0.85).toInt() &&
                                Regex("^(confirm|ok|yes|continue|dong y|xac nhan|restore)$").matches(ln.norm)
                        }
                        if (confirmBtn != null) {
                            onLog("👆 Xác nhận '${confirmBtn.text}' (${confirmBtn.cx}, ${confirmBtn.cy})...")
                            tapAt(shellService, activeDisplayId, confirmBtn.cx, confirmBtn.cy)
                            confirmPopupTapped = true
                            Thread.sleep(800)
                            continue
                        }
                    }
                }
                Thread.sleep(600)
                continue
            }

            // ─── Màn hình 4: Select restore item -> bấm START RESTORE ───
            val isSelectRestoreScreen = allNorm.contains("select restore item") ||
                ocr.any { it.cy > (h * 0.80).toInt() && it.norm.contains("start restore") }
            if (isSelectRestoreScreen) {
                val unchecked = ocr.any { it.cy in (h * 0.10).toInt()..(h * 0.28).toInt() && it.norm.contains("0/1") }
                if (unchecked) {
                    val appRow = findOcrTarget(ocr, keyword = "app", yMin = (h * 0.10).toInt(), yMax = (h * 0.26).toInt())
                    val ax = appRow?.cx ?: (w * 0.50).toInt()
                    val ay = appRow?.cy ?: (h * 0.16).toInt()
                    onLog("👆 Chọn mục 'App' ($ax, $ay)...")
                    tapAt(shellService, activeDisplayId, ax, ay)
                    Thread.sleep(600)
                    continue
                }
                onStep(6, "Bấm START RESTORE & chờ hoàn tất...")
                onProgress(85)
                val startBtn = findOcrTarget(ocr, keyword = "start restore", yMin = (h * 0.80).toInt(), yMax = h)
                val bx = startBtn?.cx ?: (w * 0.50).toInt()
                val by = startBtn?.cy ?: (h * 0.955).toInt()
                onLog("👆 Chạm nút 'START RESTORE' ($bx, $by)...")
                tapAt(shellService, activeDisplayId, bx, by)
                startRestoreTapped = true
                Thread.sleep(1000)
                continue
            }

            // ─── Màn hình 3: Current Device list -> tìm dòng có (tên thư mục) hoặc thứ tự mới nhất ───
            val isListScreen = allNorm.contains("select backup content") ||
                (ocr.any { it.cy < (h * 0.14).toInt() && it.norm.contains("current device") } && !allNorm.contains("sd card"))
            if (isListScreen && !tappedTargetRow) {
                val yMin = (h * 0.10).toInt()
                val yMax = (h * 0.84).toInt()
                val targetBox = findZBackupRow(ocr, remoteName, yMin, yMax)
                if (targetBox == null) {
                    val hasAnyRow = ocr.any {
                        it.cy in yMin..yMax && (it.norm.contains("item") || it.norm.contains("apps") || it.text.contains("("))
                    }
                    if (!hasAnyRow && listWaitCount < 5) {
                        listWaitCount++
                        Thread.sleep(700)
                        continue
                    }
                }
                onStep(5, "Chọn bản backup '$remoteName'...")
                onProgress(75)
                val rx = targetBox?.cx ?: (w * 0.50).toInt()
                val ry = targetBox?.cy ?: (h * (0.155 + rank.coerceAtMost(5) * 0.105)).toInt()
                onLog("👆 Chọn '${targetBox?.text ?: remoteName}' ($rx, $ry)...")
                tapAt(shellService, activeDisplayId, rx, ry)
                tappedTargetRow = true
                Thread.sleep(900)
                continue
            }

            // ─── Màn hình 2: Backup and Restore -> bấm Current Device ───
            val isStoragePicker = allNorm.contains("current device") &&
                (allNorm.contains("sd card") || allNorm.contains("usb storage") || allNorm.contains("device storage"))
            if (isStoragePicker && !tappedCurrentDevice) {
                onStep(4, "Mở mục Current Device...")
                onProgress(65)
                val curBox = findOcrTarget(ocr, keyword = "current device", yMin = (h * 0.10).toInt(), yMax = (h * 0.35).toInt())
                val cx = curBox?.cx ?: (w * 0.50).toInt()
                val cy = curBox?.cy ?: (h * 0.16).toInt()
                onLog("👆 Chạm 'Current Device' ($cx, $cy)...")
                tapAt(shellService, activeDisplayId, cx, cy)
                tappedCurrentDevice = true
                Thread.sleep(900)
                continue
            }

            // ─── Hộp thoại điều khoản (Z-Backup Notice) lần đầu sau khi cài mới ───
            // Phải kiểm tra TRƯỚC Màn hình 1 vì nội dung điều khoản cũng có chữ "Backup and Restore"!
            val isNoticeDialog = allNorm.contains("z-backup notice") ||
                allNorm.contains("zbackup notice") ||
                allNorm.contains("tapping accept") ||
                allNorm.contains("privacy policy") ||
                allNorm.contains("user agreement") ||
                (allNorm.contains("reject") && allNorm.contains("accept"))
            if (isNoticeDialog) {
                val exactAccept = ocr.firstOrNull { ln ->
                    ln.cy > (h * 0.55).toInt() &&
                        Regex("^(accept|agree|dong y|chap nhan|continue|ok)$").matches(ln.norm)
                }
                val mergedRow = if (exactAccept == null) {
                    ocr.firstOrNull { ln ->
                        ln.cy > (h * 0.55).toInt() &&
                            ln.norm.contains("accept") &&
                            (ln.norm.contains("reject") || ln.norm.contains("decline") || ln.norm.contains("cancel"))
                    }
                } else null
                val (ax, ay) = when {
                    exactAccept != null -> exactAccept.cx to exactAccept.cy
                    mergedRow != null -> (w * 0.73).toInt() to mergedRow.cy
                    else -> (w * 0.73).toInt() to (h * 0.92).toInt()
                }
                onLog("👆 Chạm đồng ý điều khoản Z-Backup 'ACCEPT' ($ax, $ay)...")
                tapAt(shellService, activeDisplayId, ax, ay)
                Thread.sleep(900)
                continue
            }

            // ─── Màn hình 1: Z-Backup Home -> bấm Backup and Restore ───
            val brBox = if (!tappedHomeBackup && !allNorm.contains("sd card")) {
                findOcrTarget(ocr, keyword = "backup and restore", yMin = (h * 0.55).toInt(), yMax = (h * 0.96).toInt())
            } else null
            if (brBox != null && !tappedHomeBackup) {
                onLog("👆 Chạm 'Backup and Restore' (${brBox.cx}, ${brBox.cy})...")
                tapAt(shellService, activeDisplayId, brBox.cx, brBox.cy)
                tappedHomeBackup = true
                Thread.sleep(900)
                continue
            }

            // ─── Hộp thoại đồng ý / xác nhận phụ sau khi mới cài Z-Backup ───
            val agreeBtn = ocr.firstOrNull { ln ->
                ln.cy > (h * 0.55).toInt() &&
                    Regex("^(agree|accept|continue|start|allow|confirm|dong y|chap nhan|ok)$").matches(ln.norm)
            }
            if (agreeBtn != null && !tappedHomeBackup) {
                onLog("👆 Chạm '${agreeBtn.text}' (${agreeBtn.cx}, ${agreeBtn.cy})...")
                tapAt(shellService, activeDisplayId, agreeBtn.cx, agreeBtn.cy)
                Thread.sleep(800)
                continue
            }

            Thread.sleep(500)
        }

        if (restoreDone && !stopFlag.get()) {
            shellService.exec("am force-stop $ZBACKUP_PKG", 6)
            shellService.deletePath(remotePath)
            if (installedZBackupByUs) {
                onLog("🗑️ Đang gỡ cài đặt Z-Backup...")
                shellService.exec("pm uninstall $ZBACKUP_PKG", 25)
            } else {
                onLog("ℹ️ Giữ nguyên app Z-Backup.")
            }
            if (activeDisplayId == 0) {
                returnToUnlockApp(context, shellService, ZBACKUP_PKG)
            }
            onStep(7, "Hoàn tất!")
            onProgress(100)
            onLog("✅ Khôi phục hoàn tất!")
        } else if (!stopFlag.get()) {
            onLog("⚠️ Quá thời gian chờ hoàn tất trên Z-Backup. Kiểm tra lại màn hình Z-Backup nhé.")
        }
    }

    fun runRestoreFlow(
        context: Context,
        srcZipFile: File,
        remoteNameHint: String,
        pin: String,
        pattern: String,
        targetOs: String = TARGET_OS_XIAOMI,
        hiddenMode: Boolean = true,
        shellService: IShellService?,
        stopFlag: AtomicBoolean,
        deleteTempSrcAfter: Boolean,
        onStep: (Int, String) -> Unit,
        onProgress: (Int) -> Unit,
        onLog: (String) -> Unit
    ) {
        val isRedMagic = targetOs == TARGET_OS_REDMAGIC
        val backupDir = if (isRedMagic) BACKUP_DIR_ZBACKUP else BACKUP_DIR_XIAOMI
        val workDir = File(context.cacheDir, "uf_work_${System.currentTimeMillis()}").apply { mkdirs() }

        try {
            var installedZBackupByUs = false
            if (isRedMagic) {
                if (shellService == null) {
                    onLog("❌ Chế độ Nubia UI (RedMagic / Z-Backup) yêu cầu bật và cấp quyền Shizuku!")
                    return
                }
                onStep(1, "Kiểm tra & chuẩn bị Z-Backup...")
                onProgress(5)
                val installedFlag = ensureZBackupInstalled(context, shellService, workDir, onLog)
                if (installedFlag == null) {
                    return
                }
                installedZBackupByUs = installedFlag
            }

            if (stopFlag.get()) return
            onStep(1, "Kiểm tra & giải nén file...")
            onProgress(12)

            val (remoteName, payloadDir) = try {
                prepareBackupFolder(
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

            val localHintXml = readDescriptXmlFromLocalDir(payloadDir)
            val remotePath = "$backupDir/$remoteName"

            if (stopFlag.get()) return
            onStep(2, "Đang đẩy thư mục $remoteName...")
            onProgress(25)

            if (shellService != null) {
                val pushed = pushBackupFolder(payloadDir, srcZipFile, remotePath, shellService, stopFlag, onProgress, onLog)
                if (!pushed) return
            } else {
                val targetDir = File(remotePath)
                if (targetDir.exists()) targetDir.deleteRecursively()
                targetDir.mkdirs()
                payloadDir.copyRecursively(targetDir, overwrite = true)
            }
            onLog("✅ Đã đưa thư mục $remoteName vào $backupDir")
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

            if (isRedMagic) {
                runRedMagicZBackupFlow(
                    context = context,
                    shellService = shellService,
                    remoteName = remoteName,
                    remotePath = remotePath,
                    localHintXml = localHintXml,
                    installedZBackupByUs = installedZBackupByUs,
                    pin = pin,
                    pattern = pattern,
                    hiddenMode = hiddenMode,
                    stopFlag = stopFlag,
                    onStep = onStep,
                    onProgress = onProgress,
                    onLog = onLog
                )
            } else {
                runXiaomiFlow(
                    context = context,
                    shellService = shellService,
                    remoteName = remoteName,
                    remotePath = remotePath,
                    localHintXml = localHintXml,
                    pin = pin,
                    pattern = pattern,
                    hiddenMode = hiddenMode,
                    stopFlag = stopFlag,
                    onStep = onStep,
                    onProgress = onProgress,
                    onLog = onLog
                )
            }
        } finally {
            runCatching { shellService?.destroyVirtualDisplay() }
            workDir.deleteRecursively()
            if (deleteTempSrcAfter) {
                srcZipFile.delete()
            }
        }
    }
}
