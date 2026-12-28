package com.sonam.magicsortagent

import android.util.Log

/** Shared state between activity, services, overlay and executor. */
object AgentBus {
    const val GAME_PACKAGE = "com.grandgames.magicsort"

    @Volatile var accessibility: AgentAccessibilityService? = null
    @Volatile var capture: CaptureService? = null
    @Volatile var running: Boolean = false
    /** Sonam explicitly armed one Level-button tap from home screen. */
    @Volatile var armedStartFromHome: Boolean = false
    /** The live executor, for relay commands (pause/resume/tap-pair/...). */
    @Volatile var executor: Executor? = null

    @Volatile var logListener: ((String) -> Unit)? = null
    private val logBuffer = ArrayDeque<String>()

    fun log(msg: String) {
        Log.i("MagicSortAgent", msg)
        synchronized(logBuffer) {
            logBuffer.addLast(msg)
            while (logBuffer.size > 200) logBuffer.removeFirst()
        }
        logListener?.invoke(msg)
        // Mirror to relay so HAL sees the same log in near real time.
        RelayClient.event("log", msg)
    }

    fun recentLog(): String = synchronized(logBuffer) { logBuffer.joinToString("\n") }
}
