package com.sonam.magicsortagent

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.view.accessibility.AccessibilityEvent

/**
 * Tap dispatch + foreground tracking. v0.64: window-state/windows-changed
 * events are received for ALL packages (packageNames restriction removed)
 * for exactly one purpose — noticing Magic Sort leaving the foreground so
 * the overlay can hide (only the active window's package name is read,
 * never other apps' content). Every tap still re-checks that the game is
 * the foreground window — the agent must never tap in another app (or on
 * a purchase sheet in another package).
 */
class AgentAccessibilityService : AccessibilityService() {

    /** v0.4 primary capture: persistent accessibility grant, no
     *  per-session MediaProjection consent prompt. */
    val screenshotSource: AccessibilityScreenshotSource by lazy {
        AccessibilityScreenshotSource(this)
    }

    override fun onServiceConnected() {
        CrashLog.install(applicationContext)
        RelayClient.appVersion = try {
            @Suppress("DEPRECATION")
            packageManager.getPackageInfo(packageName, 0).versionName ?: "?"
        } catch (_: Exception) { "?" }
        RelayClient.start()
        AgentBus.accessibility = this
        // v0.64: enforce the foreground-tracking config at runtime
        // too, so an updated APK picks it up without Sonam having
        // to re-toggle the accessibility grant.
        try {
            val info = serviceInfo
            if (info != null) {
                info.eventTypes = AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED or
                    AccessibilityEvent.TYPE_WINDOWS_CHANGED
                info.flags = info.flags or
                    AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
                info.packageNames = null
                info.notificationTimeout = 100
                serviceInfo = info
            }
        } catch (e: Throwable) {
            AgentBus.log("Accessibility serviceInfo update failed: $e")
        }
        AgentBus.log("Accessibility service connected")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // v0.64 overlay lifecycle: window/package changes tell us
        // the game entered/left the foreground. Root package is
        // the truth; event package is the fallback hint.
        if (event == null) return
        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED ||
            event.eventType == AccessibilityEvent.TYPE_WINDOWS_CHANGED) {
            Overlay.onForegroundPackage(
                foregroundPackage() ?: event.packageName?.toString())
        }
    }
    override fun onInterrupt() { /* no-op */ }

    override fun onDestroy() {
        if (AgentBus.accessibility == this) AgentBus.accessibility = null
        super.onDestroy()
    }


    /** Package of the active window, or null if unreadable. */
    fun foregroundPackage(): String? =
        try { rootInActiveWindow?.packageName?.toString() }
        catch (_: Throwable) { null }

    fun gameInForeground(): Boolean =
        foregroundPackage() == AgentBus.GAME_PACKAGE

    /** Single tap. Returns false (and taps nothing) if the game is not foreground. */
    fun tap(x: Float, y: Float, durationMs: Long = LiveCalibration.tapDurationMs, onDone: (Boolean) -> Unit) {
        if (!gameInForeground()) {
            AgentBus.log("Tap refused: game not in foreground")
            onDone(false); return
        }
        // Tiny path segment + ~95ms press: zero-length 60ms strokes (v1)
        // may not register as taps in some game engines.
        val path = Path().apply { moveTo(x, y); lineTo(x + 1f, y + 1f) }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, durationMs.coerceIn(40, 400)))
            .build()
        val ok = dispatchGesture(gesture, object : GestureResultCallback() {
            override fun onCompleted(g: GestureDescription?) = onDone(true)
            override fun onCancelled(g: GestureDescription?) = onDone(false)
        }, null)
        if (!ok) onDone(false)
    }
}
