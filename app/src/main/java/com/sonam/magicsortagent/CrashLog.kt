package com.sonam.magicsortagent

import android.content.Context
import android.util.Log
import java.io.File

/**
 * v0.58: uncaught-crash reporting. Dec 30 crash left no relay trace:
 * process died, app idle on reopen, nothing in the log. Install a
 * default handler that (1) writes the stack to filesDir/crash.log,
 * (2) synchronously posts it to the relay (async queue won't flush
 * while dying), then (3) delegates to the previous handler so the
 * process still terminates normally. On next launch, MainActivity
 * surfaces any stored crash via AgentBus/relay once.
 */
object CrashLog {
    @Volatile private var installed = false

    fun install(context: Context) {
        if (installed) return
        installed = true
        // Surface previous crash, if any, then clear it.
        try {
            val f = File(context.filesDir, "crash.log")
            if (f.exists()) {
                val text = f.readText().take(3500)
                f.delete()
                AgentBus.log("Previous crash report:\n$text")
                RelayClient.event("agent_crash", "previous crash:\n$text")
            }
        } catch (_: Throwable) { }

        val prev = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, e ->
            try {
                val report = "CRASH thread=${thread.name} " +
                    "${e.javaClass.name}: ${e.message}\n" +
                    e.stackTraceToString().take(3000)
                Log.e("MagicSortAgent", report)
                try {
                    File(context.filesDir, "crash.log").writeText(report)
                } catch (_: Throwable) { }
                RelayClient.postCrashSync(report)
            } catch (_: Throwable) { }
            prev?.uncaughtException(thread, e)
        }
    }
}
