package com.andrerinas.openheadunit.utils.ota

import android.accessibilityservice.AccessibilityService
import android.os.SystemClock
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import com.andrerinas.openheadunit.utils.AppLog

/**
 * "Fiorino uzaktan kontrol": confirms the system installer dialog for an OTA install this app
 * started. Acts only while [OtaState.pending] is active (3 min) and only on whitelisted buttons of
 * the package installer (see [InstallerButtonMatcher]); it never clicks anything else.
 */
class FiorinoAccessibilityService : AccessibilityService() {
    private var lastClickAt = 0L

    override fun onServiceConnected() {
        OtaState.serviceConnected = true
        AppLog.i("OTA: accessibility service connected")
    }

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        OtaState.serviceConnected = false
        return super.onUnbind(intent)
    }

    override fun onInterrupt() {}

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null || !OtaState.pending.active) return
        if (event.packageName?.toString() !in InstallerButtonMatcher.PACKAGES) return
        val now = SystemClock.elapsedRealtime()
        if (now - lastClickAt < 600) return
        val root = try { rootInActiveWindow } catch (_: Exception) { null } ?: return
        try {
            if (root.packageName?.toString() !in InstallerButtonMatcher.PACKAGES) return
            val target = find(root, 0) ?: return
            lastClickAt = now
            val ok = target.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            AppLog.i("OTA: installer button '${target.text}' (${target.viewIdResourceName}) clicked=$ok")
        } finally {
            @Suppress("DEPRECATION") try { root.recycle() } catch (_: Exception) {}
        }
    }

    private fun find(node: AccessibilityNodeInfo, depth: Int): AccessibilityNodeInfo? {
        if (depth > 25) return null
        if (node.isEnabled && node.isClickable && InstallerButtonMatcher.matches(node.packageName, node.viewIdResourceName, node.text)) return node
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            find(child, depth + 1)?.let { return it }
        }
        return null
    }
}
