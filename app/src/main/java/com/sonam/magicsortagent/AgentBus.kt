package com.sonam.magicsortagent

import android.util.Log

/** Shared state between activity, services, overlay and executor. */
object AgentBus {
    const val GAME_PACKAGE = "com.grandgames.magicsort"

    @Volatile var accessibility: AgentAccessibilityService? = null
    /** MediaProjection fallback capture (per-session consent; v0.4 fallback only). */
    @Volatile var capture: CaptureService? = null
    @Volatile var captureFailureReason: String? = null

    /** Primary frame source: accessibility screenshot (persistent grant,
     *  no consent prompt). Falls back to MediaProjection only if the
     *  screenshot path failed (black frames / repeated errors). */
    fun frameSource(): FrameSource? {
        val shot = accessibility?.screenshotSource
        if (shot != null && !shot.failed) return shot
        return capture
    }
    @Volatile var running: Boolean = false
    /** Legacy arm flag (pre-v0.52); auto level transition is
     *  always on with Start, this is no longer consulted. */
    @Volatile var armedStartFromHome: Boolean = false
    /** The live executor, for relay commands (pause/resume/tap-pair/...). */
    @Volatile var executor: Executor? = null

    @Volatile var logListener: ((String) -> Unit)? = null
    /** Overlay PAUSE/RESUME label sync (v0.15). */
    @Volatile var pausedListener: ((Boolean) -> Unit)? = null
    private val logBuffer = ArrayDeque<String>()

    fun log(msg: String) {
        Log.i("MagicSortAgent", msg)
        synchronized(logBuffer) {
            logBuffer.addLast(msg)
            while (logBuffer.size > 200) logBuffer.removeFirst()
        }
        try { logListener?.invoke(msg) } catch (_: Throwable) { } // v0.60: UI listener must never kill executor
        // Mirror to relay so HAL sees the same log in near real time.
        RelayClient.event("log", msg)
    }

    fun recentLog(): String = synchronized(logBuffer) { logBuffer.joinToString("\n") }
}
