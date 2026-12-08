package com.tv360.bridge

import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.os.Build
import android.os.SystemClock
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo

/**
 * Dịch vụ Trợ năng dự phòng:
 * - Tự sống sót kể cả sau khi mất điện / rút phích cắm Box.
 * - Hỗ trợ HOME, BACK, RECENTS, POWER_DIALOG, mở app vượt chặn BAL và đọc ngữ cảnh màn hình TV.
 */
class TvAccessibilityService : AccessibilityService() {

    companion object {
        private const val DEBOUNCE_MS = 500L
        private const val MAX_TRAVERSE_NODES = 25
        private const val MAX_TITLE_LENGTH = 80
        private const val SYSTEM_UI_PACKAGE = "com.android.systemui"
        private val WHITESPACE_REGEX = Regex("\\s+")

        @Volatile
        var instance: TvAccessibilityService? = null
            private set

        @Volatile
        var lastForegroundPackage: String = ""
            private set

        @Volatile
        var lastScreenTitle: String = ""
            private set

        @Volatile
        var onContextChanged: ((pkg: String, title: String) -> Unit)? = null

        @Volatile
        var onServiceStatusChanged: ((enabled: Boolean) -> Unit)? = null

        fun isEnabled(): Boolean = instance != null

        fun extractBestTitle(candidates: List<Pair<String, Boolean>>): String {
            var fallback: String? = null
            for ((rawText, preferred) in candidates) {
                val normalized = rawText.trim().replace(WHITESPACE_REGEX, " ")
                if (normalized.length < 2) continue
                val capped = if (normalized.length > MAX_TITLE_LENGTH) {
                    normalized.take(MAX_TITLE_LENGTH).trimEnd()
                } else {
                    normalized
                }
                if (capped.length < 2) continue
                if (preferred) return capped
                if (fallback == null) fallback = capped
            }
            return fallback ?: ""
        }
    }

    @Volatile
    private var lastTraverseUptimeMs: Long = -DEBOUNCE_MS

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        BridgeStateStore.update { it.copy(accessibilityReady = true) }
        BridgeStateStore.log("Trợ năng dự phòng đã sẵn sàng")
        notifyServiceStatus(true)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val pkg = event?.packageName?.toString()
        if (pkg.isNullOrBlank() || pkg == packageName || pkg == SYSTEM_UI_PACKAGE) return

        val prevPkg = lastForegroundPackage
        val prevTitle = lastScreenTitle
        val pkgChanged = pkg != prevPkg
        val nowMs = SystemClock.uptimeMillis()

        if (!pkgChanged && (nowMs - lastTraverseUptimeMs) < DEBOUNCE_MS) {
            return
        }
        lastTraverseUptimeMs = nowMs

        val root = try {
            rootInActiveWindow
        } catch (_: Throwable) {
            null
        }

        val newTitle = if (root != null) {
            val candidates = collectTitleCandidates(root)
            val extracted = extractBestTitle(candidates)
            if (pkgChanged || extracted.isNotEmpty()) extracted else prevTitle
        } else {
            if (pkgChanged) "" else prevTitle
        }

        lastForegroundPackage = pkg
        lastScreenTitle = newTitle

        if (pkg != prevPkg || newTitle != prevTitle) {
            try {
                onContextChanged?.invoke(pkg, newTitle)
            } catch (_: Throwable) {
            }
        }
    }

    override fun onInterrupt() {
        // Không cần xử lý
    }

    override fun onDestroy() {
        super.onDestroy()
        instance = null
        BridgeStateStore.update { it.copy(accessibilityReady = false) }
        notifyServiceStatus(false)
    }

    fun runGlobal(action: Int): Boolean {
        return try {
            performGlobalAction(action)
        } catch (_: Throwable) {
            false
        }
    }

    fun launchActivitySafely(intent: Intent): Boolean {
        return try {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            startActivity(intent)
            true
        } catch (_: Throwable) {
            false
        }
    }

    private fun collectTitleCandidates(root: AccessibilityNodeInfo): List<Pair<String, Boolean>> {
        val candidates = mutableListOf<Pair<String, Boolean>>()
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.addLast(root)
        var visited = 0

        try {
            while (queue.isNotEmpty()) {
                val node = queue.removeFirst()
                try {
                    if (visited >= MAX_TRAVERSE_NODES) continue
                    visited += 1

                    if (node.isPassword) continue

                    val text = node.text?.toString()?.takeIf { it.isNotBlank() }
                        ?: node.contentDescription?.toString()?.takeIf { it.isNotBlank() }
                    if (!text.isNullOrBlank()) {
                        candidates.add(text to (node.isFocused || node.isSelected))
                    }

                    val remainingBudget = MAX_TRAVERSE_NODES - visited - queue.size
                    if (remainingBudget > 0) {
                        val childCount = node.childCount
                        var enqueued = 0
                        for (i in 0 until childCount) {
                            if (enqueued >= remainingBudget) break
                            val child = node.getChild(i)
                            if (child != null) {
                                queue.addLast(child)
                                enqueued += 1
                            }
                        }
                    }
                } finally {
                    safeRecycle(node)
                }
            }
        } finally {
            while (queue.isNotEmpty()) {
                safeRecycle(queue.removeFirst())
            }
        }

        return candidates
    }

    @Suppress("DEPRECATION")
    private fun safeRecycle(node: AccessibilityNodeInfo) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            try {
                node.recycle()
            } catch (_: Throwable) {
            }
        }
    }

    private fun notifyServiceStatus(enabled: Boolean) {
        try {
            onServiceStatusChanged?.invoke(enabled)
        } catch (_: Throwable) {
        }
    }
}
