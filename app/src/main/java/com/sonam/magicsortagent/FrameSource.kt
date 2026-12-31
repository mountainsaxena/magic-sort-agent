package com.sonam.magicsortagent

import android.graphics.Bitmap
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.Display
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Frame capture abstraction (v0.4 grant persistence).
 *
 * Primary: AccessibilityService.takeScreenshot() (API 30+). The
 * accessibility grant is PERSISTENT across app updates (same package +
 * same signing key), so Sonam never re-grants capture per session —
 * MediaProjection consent, by Android design, cannot persist and was
 * the one prompt every Start. MediaProjection (CaptureService) remains
 * as fallback only if takeScreenshot fails or returns black frames
 * (e.g. a FLAG_SECURE surface).
 *
 * takeScreenshot is rate-limited by the system (interval errors);
 * executor pace is seconds per move, so a >=650ms minimum interval with
 * a cached latest frame is ample. Screenshots are taken ONLY while the
 * game is foreground — never of other apps.
 */
interface FrameSource {
    fun grabFrame(fresh: Boolean = false): Bitmap?
    val frameSeq: Long
    fun waitForNewFrame(afterSeq: Long, timeoutMs: Long): Boolean
    val description: String
}

class AccessibilityScreenshotSource(
    private val service: AgentAccessibilityService
) : FrameSource {

    @Volatile override var frameSeq: Long = 0; private set
    @Volatile private var latest: Bitmap? = null
    @Volatile private var lastShotMs: Long = 0
    @Volatile var failed: Boolean = false; private set
    private var blackStreak = 0
    private var errorStreak = 0
    private var loggedActive = false

    override val description: String
        get() = if (failed) "accessibility screenshot (FAILED, fallback needed)"
                else "accessibility screenshot (persistent grant, no consent prompt)"

    @Synchronized
    override fun grabFrame(fresh: Boolean): Bitmap? {
        if (failed) return null
        if (Build.VERSION.SDK_INT < 30) {
            failed = true
            AgentBus.captureFailureReason =
                "takeScreenshot needs API 30+ (device API ${Build.VERSION.SDK_INT})"
            return null
        }
        if (!service.gameInForeground()) return null // never screenshot other apps
        val now = System.currentTimeMillis()
        val waitMs = MIN_INTERVAL_MS - (now - lastShotMs)
        if (waitMs > 0 && latest != null && !fresh) {
            // Rate-limit guard: serve cached frame inside the interval.
            // v0.65: fresh=true waits out the remainder instead — a
            // cached frame after a tap is the pre-tap board, and the
            // old fixed 700ms settle sleeps existed only to outlast
            // this cache. Waiting the exact remainder (usually ~0,
            // board reading already took >650ms) is strictly faster.
            return latest?.copy(Bitmap.Config.ARGB_8888, false)
        }
        if (waitMs > 0) Thread.sleep(waitMs)
        lastShotMs = System.currentTimeMillis()

        val latch = CountDownLatch(1)
        var result: Bitmap? = null
        var error: Int? = null
        val mainExecutor = java.util.concurrent.Executor { r ->
            Handler(Looper.getMainLooper()).post(r)
        }
        try {
            service.takeScreenshot(
                Display.DEFAULT_DISPLAY, mainExecutor,
                object : android.accessibilityservice.AccessibilityService.TakeScreenshotCallback {
                    override fun onSuccess(
                        screenshot: android.accessibilityservice.AccessibilityService.ScreenshotResult
                    ) {
                        try {
                            val hw = Bitmap.wrapHardwareBuffer(
                                screenshot.hardwareBuffer, screenshot.colorSpace)
                            result = hw?.copy(Bitmap.Config.ARGB_8888, false)
                            hw?.recycle()
                        } catch (e: Exception) {
                            AgentBus.log("Screenshot convert error: ${e.message}")
                        } finally {
                            try { screenshot.hardwareBuffer.close() } catch (_: Exception) {}
                            latch.countDown()
                        }
                    }
                    override fun onFailure(errorCode: Int) {
                        error = errorCode
                        latch.countDown()
                    }
                })
        } catch (e: Exception) {
            AgentBus.log("takeScreenshot threw: ${e.message}")
            error = -1; latch.countDown()
        }
        latch.await(4, TimeUnit.SECONDS)

        val bmp = result
        if (bmp == null) {
            errorStreak++
            AgentBus.log("takeScreenshot failed (error=$error, streak=$errorStreak)")
            if (errorStreak >= 3) {
                failed = true
                AgentBus.captureFailureReason =
                    "accessibility screenshot failing (error=$error) — use fallback capture grant"
                AgentBus.log("Accessibility screenshot marked failed; MediaProjection fallback needed")
                RelayClient.event("agent_stuck",
                    "accessibility screenshot failed error=$error; fallback capture consent needed")
            }
            return latest?.copy(Bitmap.Config.ARGB_8888, false)
        }
        errorStreak = 0
        if (isMostlyBlack(bmp.width, bmp.height) { x, y -> bmp.getPixel(x, y) }) {
            blackStreak++
            AgentBus.log("Screenshot frame mostly black (streak=$blackStreak) — secure surface?")
            if (blackStreak >= 2) {
                failed = true
                AgentBus.captureFailureReason =
                    "accessibility screenshots are black (secure surface?) — use fallback capture grant"
                RelayClient.event("agent_stuck",
                    "accessibility screenshots black x$blackStreak; fallback capture consent needed")
            }
            bmp.recycle()
            return null
        }
        blackStreak = 0
        if (!loggedActive) {
            loggedActive = true
            AgentBus.log("Capture source active: accessibility screenshot " +
                "(persistent grant, no consent prompt)")
        }
        val old = latest
        latest = bmp
        if (old != null && old !== bmp) old.recycle()
        frameSeq++
        return bmp.copy(Bitmap.Config.ARGB_8888, false)
    }

    override fun waitForNewFrame(afterSeq: Long, timeoutMs: Long): Boolean {
        // On-demand capture: a fresh grab after the rate-limit interval IS
        // the new frame. Executor already slept through pour animation.
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (frameSeq > afterSeq) return true
            val f = grabFrame()
            f?.recycle() // v0.59: discarded ~10MB copy every 150ms poll
            if (f != null && frameSeq > afterSeq) return true
            Thread.sleep(150)
        }
        return frameSeq > afterSeq
    }

    companion object { const val MIN_INTERVAL_MS = 650L }
}
