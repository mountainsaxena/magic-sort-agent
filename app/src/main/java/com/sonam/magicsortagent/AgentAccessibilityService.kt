package com.sonam.magicsortagent

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.view.accessibility.AccessibilityEvent

/**
 * Tap dispatch only. Config limits events to com.grandgames.magicsort, and
 * every tap re-checks that the game is the foreground window — the agent
 * must never tap in another app (or on a purchase sheet in another package).
 */
class AgentAccessibilityService : AccessibilityService() {

    /** v0.4 primary capture: persistent accessibility grant, no
     *  per-session MediaProjection consent prompt. */
    val screenshotSource: AccessibilityScreenshotSource by lazy {
        AccessibilityScreenshotSource(this)
    }

    override fun onServiceConnected() {
        AgentBus.accessibility = this
        AgentBus.log("Accessibility service connected")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) { /* no-op */ }
    override fun onInterrupt() { /* no-op */ }

    override fun onDestroy() {
        if (AgentBus.accessibility == this) AgentBus.accessibility = null
        super.onDestroy()
    }

    /** v0.31 extreme rescue: Android BACK once to dismiss the
     *  No-Available-Moves popup (which replaces the booster
     *  panel with Play On buttons the agent never taps), so the
     *  undo/reshuffle/+bottle panel below the board becomes
     *  reachable. Game-foreground checked like every tap; the
     *  executor verifies the resulting screen and stops if the
     *  popup persists or the level exits to home. */
    fun pressBack(): Boolean {
        if (!gameInForeground()) {
            AgentBus.log("Back refused: game not in foreground")
            return false
        }
        return performGlobalAction(GLOBAL_ACTION_BACK)
    }

    fun gameInForeground(): Boolean {
        val pkg = rootInActiveWindow?.packageName?.toString()
        return pkg == AgentBus.GAME_PACKAGE
    }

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
