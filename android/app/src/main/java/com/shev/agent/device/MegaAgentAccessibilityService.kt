package com.shev.agent.device

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.os.Build
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import java.util.concurrent.atomic.AtomicReference

/**
 * User-enabled bridge for assistive UI automation. Android requires the device
 * owner to enable this service explicitly in system Settings.
 */
class MegaAgentAccessibilityService : AccessibilityService() {
    override fun onServiceConnected() {
        super.onServiceConnected()
        active.set(this)
        getSharedPreferences(PREFS, MODE_PRIVATE).edit()
            .putBoolean(KEY_ENABLED, true)
            .putString(KEY_LAST_PACKAGE, rootInActiveWindow?.packageName?.toString().orEmpty())
            .apply()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        getSharedPreferences(PREFS, MODE_PRIVATE).edit()
            .putString(KEY_LAST_PACKAGE, event.packageName?.toString().orEmpty())
            .putLong(KEY_LAST_EVENT_AT, System.currentTimeMillis())
            .apply()
    }

    override fun onInterrupt() = Unit

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        active.compareAndSet(this, null)
        getSharedPreferences(PREFS, MODE_PRIVATE).edit().putBoolean(KEY_ENABLED, false).apply()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        active.compareAndSet(this, null)
        getSharedPreferences(PREFS, MODE_PRIVATE).edit().putBoolean(KEY_ENABLED, false).apply()
        super.onDestroy()
    }

    fun visibleUiSnapshot(maxNodes: Int = 120): List<String> {
        val root = rootInActiveWindow ?: return emptyList()
        val output = ArrayList<String>()
        collectVisibleText(root, output, maxNodes.coerceIn(1, 300))
        return output
    }

    fun tap(x: Float, y: Float): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return false
        val metrics = resources.displayMetrics
        if (x < 0f || y < 0f || x >= metrics.widthPixels || y >= metrics.heightPixels) return false
        val path = Path().apply { moveTo(x, y) }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, 80))
            .build()
        return dispatchGesture(gesture, null, null)
    }

    fun swipe(startX: Float, startY: Float, endX: Float, endY: Float, durationMs: Long = 350L): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return false
        if (durationMs !in 80L..2_000L) return false
        val metrics = resources.displayMetrics
        if (listOf(startX, startY, endX, endY).any { it < 0f } ||
            startX >= metrics.widthPixels || endX >= metrics.widthPixels ||
            startY >= metrics.heightPixels || endY >= metrics.heightPixels) return false
        val path = Path().apply {
            moveTo(startX, startY)
            lineTo(endX, endY)
        }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, durationMs))
            .build()
        return dispatchGesture(gesture, null, null)
    }

    fun typeText(text: String): Boolean {
        if (text.length > 2_000) return false
        val root = rootInActiveWindow ?: return false
        var focused: AccessibilityNodeInfo? = null
        return try {
            focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: return false
            if (!focused.isVisibleToUser || !focused.isEnabled || !focused.isFocusable) return false
            focused.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, android.os.Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
            })
        } finally {
            focused?.recycle()
            root.recycle()
        }
    }

    fun global(action: Int): Boolean = performGlobalAction(action)

    fun clickVisibleText(query: String): Boolean {
        val normalized = query.trim()
        if (normalized.isEmpty() || normalized.length > 120) return false
        val root = rootInActiveWindow ?: return false
        val matches = root.findAccessibilityNodeInfosByText(normalized).orEmpty()
        for (node in matches) {
            try {
                if (node.isVisibleToUser && node.isEnabled && node.isClickable &&
                    node.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
                var parent = node.parent
                var depth = 0
                while (parent != null && depth++ < 6) {
                    val clickable = parent.isVisibleToUser && parent.isEnabled && parent.isClickable
                    val clicked = clickable && parent.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                    val next = parent.parent
                    parent.recycle()
                    if (clicked) return true
                    parent = next
                }
            } finally {
                node.recycle()
            }
        }
        return false
    }

    private fun collectVisibleText(
        node: AccessibilityNodeInfo,
        output: MutableList<String>,
        limit: Int
    ) {
        if (output.size >= limit) return
        val text = sequenceOf(node.text, node.contentDescription)
            .mapNotNull { it?.toString()?.trim()?.takeIf(String::isNotBlank) }
            .distinct()
            .joinToString(" | ")
        if (text.isNotBlank()) output.add(text.take(500))
        for (index in 0 until node.childCount) {
            if (output.size >= limit) break
            node.getChild(index)?.let { child ->
                try { collectVisibleText(child, output, limit) } finally { child.recycle() }
            }
        }
    }

    companion object {
        private const val PREFS = "megaagent_device_bridge"
        private const val KEY_ENABLED = "accessibility_enabled"
        private const val KEY_LAST_PACKAGE = "last_package"
        private const val KEY_LAST_EVENT_AT = "last_event_at"
        private val active = AtomicReference<MegaAgentAccessibilityService?>()

        fun isEnabled(): Boolean = active.get() != null
        fun snapshot(maxNodes: Int = 120): List<String> = active.get()?.visibleUiSnapshot(maxNodes).orEmpty()
        fun tap(x: Float, y: Float): Boolean = active.get()?.tap(x, y) ?: false
        fun swipe(startX: Float, startY: Float, endX: Float, endY: Float, durationMs: Long = 350L): Boolean =
            active.get()?.swipe(startX, startY, endX, endY, durationMs) ?: false
        fun typeText(text: String): Boolean = active.get()?.typeText(text) ?: false
        fun back(): Boolean = active.get()?.global(AccessibilityService.GLOBAL_ACTION_BACK) ?: false
        fun home(): Boolean = active.get()?.global(AccessibilityService.GLOBAL_ACTION_HOME) ?: false
        fun recents(): Boolean = active.get()?.global(AccessibilityService.GLOBAL_ACTION_RECENTS) ?: false
        fun clickText(query: String): Boolean = active.get()?.clickVisibleText(query) ?: false
    }
}
