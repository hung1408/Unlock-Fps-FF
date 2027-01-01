package com.unlockfps.ff

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import java.text.Normalizer
import java.util.Locale

/**
 * Dịch vụ Hỗ trợ tiếp cận TÙY CHỌN (tương tự Shizuku Next):
 * Chỉ hoạt động khi AdbPairingService.isPairingActive == true (tối đa 60 giây).
 * - Khi bật Ghép nối tự động (isAutoNavigate == true): tự cuộn tìm "Gỡ lỗi qua Wi-Fi" /
 *   "Gỡ lỗi không dây", tự bật công tắc (nếu đang tắt), tự bấm "Ghép nối thiết bị bằng mã ghép nối".
 * - Khi hộp thoại mã ghép nối hiện ra: tự đọc mã 6 số (và IP:port) rồi ghép nối & quay lại app.
 */
class AdbPairingAccessibilityService : AccessibilityService() {

    private var lastSubmittedCode: String = ""
    private var lastSubmittedMs: Long = 0L
    private var lastActionMs: Long = 0L
    private var scrollCount: Int = 0
    private var lastToggleMs: Long = 0L
    private var lastPairRowTapMs: Long = 0L
    private var lastDevRowTapMs: Long = 0L
    private var wasPairingActive: Boolean = false

    private val ipPortRegex = Regex("(\\d{1,3}(?:\\.\\d{1,3}){3}):(\\d{4,5})")
    private val sixDigitRegex = Regex("\\b(\\d{6})\\b")

    private fun fold(input: String): String {
        val replaced = input.replace('đ', 'd').replace('Đ', 'D')
        return Normalizer.normalize(replaced, Normalizer.Form.NFKD)
            .replace(Regex("\\p{M}+"), "")
            .lowercase(Locale.ROOT)
            .trim()
            .replace(Regex("\\s+"), " ")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val active = AdbPairingService.isPairingActive
        if (!active) {
            wasPairingActive = false
            return
        }
        if (!wasPairingActive) {
            wasPairingActive = true
            scrollCount = 0
            lastToggleMs = 0L
            lastPairRowTapMs = 0L
            lastDevRowTapMs = 0L
        }

        val pkg = event?.packageName?.toString() ?: return
        if (pkg != "com.android.settings") return

        val root = rootInActiveWindow ?: return
        val nodes = mutableListOf<AccessibilityNodeInfo>()
        collectNodes(root, nodes, 0)
        if (nodes.isEmpty()) return

        val texts = nodes.mapNotNull { it.text?.toString()?.trim()?.takeIf { t -> t.isNotEmpty() } }
        val joined = fold(texts.joinToString(" | "))

        // 1. Ưu tiên cao nhất: Hộp thoại "Ghép nối thiết bị bằng mã ghép nối" đang hiện mã 6 số
        val isPairingCodeDialog = (joined.contains("ma ghep noi") || joined.contains("pairing code") || joined.contains("wi-fi pairing")) &&
            (ipPortRegex.containsMatchIn(joined) || texts.any { it.trim().matches(Regex("^\\d{6}$")) })
        if (isPairingCodeDialog) {
            val ipMatch = ipPortRegex.find(texts.joinToString(" "))
            val host = ipMatch?.groupValues?.getOrNull(1)
            val port = ipMatch?.groupValues?.getOrNull(2)?.toIntOrNull() ?: -1

            val code = texts.firstOrNull { it.trim().matches(Regex("^\\d{6}$")) }?.trim()
                ?: texts.firstOrNull { it.replace(" ", "").matches(Regex("^\\d{6}$")) }?.replace(" ", "")
                ?: run {
                    val noIp = texts.joinToString(" ").replace(ipPortRegex, " ")
                    sixDigitRegex.find(noIp)?.groupValues?.getOrNull(1)
                }

            if (code != null) {
                val now = System.currentTimeMillis()
                if (code != lastSubmittedCode || now - lastSubmittedMs >= 8_000L) {
                    lastSubmittedCode = code
                    lastSubmittedMs = now
                    AdbPairingService.submitPairingCode(applicationContext, code, host, port)
                }
                return
            }
        }

        if (!AdbPairingService.isAutoNavigate) return
        val now = System.currentTimeMillis()
        if (now - lastActionMs < 600L) return

        // 2. Hộp thoại xác nhận "Cho phép gỡ lỗi không dây trên mạng này?"
        val isAllowNetworkDialog = joined.contains("cho phep") &&
            (joined.contains("go loi") || joined.contains("wireless debugging") || joined.contains("mang nay")) ||
            (joined.contains("allow") && joined.contains("wireless debugging"))
        if (isAllowNetworkDialog) {
            val allowNode = nodes.firstOrNull { n ->
                val t = fold(n.text?.toString().orEmpty())
                (t == "cho phep" || t == "allow") && !t.contains("khong") && !t.contains("don't")
            }
            if (allowNode != null && clickNodeOrGesture(allowNode)) {
                lastActionMs = now
                return
            }
        }

        // 3. Đang ở màn hình "Gỡ lỗi qua Wi-Fi" / "Gỡ lỗi không dây"
        val isWirelessDebugPage = joined.contains("ghep noi thiet bi bang ma") ||
            joined.contains("pair device with pairing code") ||
            joined.contains("su dung go loi khong day") ||
            joined.contains("su dung tinh nang go loi") ||
            joined.contains("use wireless debugging")
        if (isWirelessDebugPage) {
            // Tìm nút ghép nối bằng mã (bỏ qua QR)
            val pairRow = nodes.firstOrNull { n ->
                val t = fold(n.text?.toString().orEmpty())
                (t.contains("ghep noi thiet bi bang ma") ||
                    t.contains("pair device with pairing code") ||
                    (t.contains("ma ghep noi") && !t.contains("qr"))) && !t.contains("qr")
            }
            if (pairRow != null && pairRow.isEnabled) {
                if (now - lastPairRowTapMs >= 1500L && clickNodeOrGesture(pairRow)) {
                    lastPairRowTapMs = now
                    lastActionMs = now
                    return
                }
            }

            // Nếu công tắc đang tắt -> tự bật công tắc Gỡ lỗi không dây
            val toggleNode = nodes.firstOrNull { n ->
                val cls = n.className?.toString().orEmpty()
                (cls.contains("Switch") || cls.contains("CheckBox") || n.isCheckable) && !n.isChecked
            }
            if (toggleNode != null && now - lastToggleMs >= 1800L) {
                if (clickNodeOrGesture(toggleNode)) {
                    lastToggleMs = now
                    lastActionMs = now
                    return
                }
            }
            return
        }

        // 4. Đang ở màn hình "Tùy chọn nhà phát triển" -> tìm & bấm "Gỡ lỗi qua Wi-Fi" / "Gỡ lỗi không dây"
        val devRow = nodes.firstOrNull { n ->
            val t = fold(n.text?.toString().orEmpty())
            t == "go loi khong day" ||
                t == "go loi qua wi-fi" ||
                t == "go loi qua wifi" ||
                t == "go loi wi-fi" ||
                t == "wireless debugging"
        }
        if (devRow != null) {
            if (now - lastDevRowTapMs >= 1500L && clickNodeOrGesture(devRow)) {
                lastDevRowTapMs = now
                lastActionMs = now
                return
            }
            return
        }

        val isDevOptionsPage = joined.contains("tuy chon nha phat trien") ||
            joined.contains("developer options") ||
            joined.contains("go loi usb") ||
            joined.contains("usb debugging")
        if (isDevOptionsPage && scrollCount < 14) {
            val scrollable = nodes.firstOrNull { it.isScrollable }
            if (scrollable != null) {
                scrollCount++
                lastActionMs = now
                scrollable.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
            }
        }
    }

    private fun clickNodeOrGesture(node: AccessibilityNodeInfo): Boolean {
        var cur: AccessibilityNodeInfo? = node
        var depth = 0
        while (cur != null && depth < 5) {
            if (cur.isClickable && cur.isEnabled) {
                if (cur.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                    return true
                }
            }
            cur = cur.parent
            depth++
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            val rect = Rect()
            node.getBoundsInScreen(rect)
            if (!rect.isEmpty) {
                val path = Path().apply {
                    moveTo(rect.exactCenterX(), rect.exactCenterY())
                }
                val gesture = GestureDescription.Builder()
                    .addStroke(GestureDescription.StrokeDescription(path, 0L, 80L))
                    .build()
                return dispatchGesture(gesture, null, null)
            }
        }
        return false
    }

    private fun collectNodes(node: AccessibilityNodeInfo?, out: MutableList<AccessibilityNodeInfo>, depth: Int) {
        if (node == null || depth > 16 || out.size > 160) return
        out.add(node)
        val count = node.childCount
        for (i in 0 until count) {
            collectNodes(node.getChild(i), out, depth + 1)
        }
    }

    override fun onInterrupt() {}
}
