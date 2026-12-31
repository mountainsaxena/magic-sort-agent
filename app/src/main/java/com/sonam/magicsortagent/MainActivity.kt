package com.sonam.magicsortagent

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/**
 * Setup checklist + Start/Stop. Framework views only (manual APK pipeline).
 * v0.4 grant persistence: Accessibility + overlay grants persist across
 * updates (same package + signing key) and capture uses
 * AccessibilityService.takeScreenshot, so after the one-time setup
 * Start works immediately — no per-session capture consent. The
 * MediaProjection button is fallback only if screenshots fail/black.
 */
class MainActivity : Activity() {

    private lateinit var statusView: TextView
    private lateinit var fallbackButton: Button
    private lateinit var logView: TextView
    private var executor: Executor? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        CrashLog.install(applicationContext)
        RelayClient.appVersion = try {
            @Suppress("DEPRECATION")
            packageManager.getPackageInfo(packageName, 0).versionName ?: "?"
        } catch (_: Exception) { "?" }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 64, 48, 48)
        }
        root.addView(TextView(this).apply {
            text = "Magic Sort Agent v" + try {
                @Suppress("DEPRECATION")
                packageManager.getPackageInfo(packageName, 0).versionName ?: "?"
            } catch (_: Exception) { "?" }
            textSize = 26f
        })
        statusView = TextView(this).apply { textSize = 16f }
        root.addView(statusView)

        root.addView(button("1. Accessibility (tap + screenshot) — one-time, persists") {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        })
        root.addView(button("2. Overlay (PAUSE/RESTART/STOP) — one-time, persists") {
            startActivity(Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:$packageName")))
        })
        // v0.5: v0.4 run used MediaProjection consent with NO preceding
        // takeScreenshot failure in the relay log — the button was tapped
        // unnecessarily (status wording invited it). Gate it: while the
        // accessibility screenshot path is healthy the button is disabled
        // and labeled not-needed; it enables only on real failure.
        fallbackButton = button("Fallback capture consent — not needed (screenshot OK)") {
            val shot = AgentBus.accessibility?.screenshotSource
            if (shot != null && !shot.failed) {
                AgentBus.log("Fallback consent not needed: accessibility " +
                    "screenshot is the capture path (no prompt). Not launching consent.")
                refreshStatus()
                return@button
            }
            AgentBus.captureFailureReason = AgentBus.captureFailureReason
                ?: "fallback button tapped (accessibility screenshot unavailable)"
            AgentBus.log("Launching MediaProjection fallback consent: " +
                AgentBus.captureFailureReason)
            val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            @Suppress("DEPRECATION") startActivityForResult(mpm.createScreenCaptureIntent(), REQ_CAPTURE)
        }
        root.addView(fallbackButton)
        root.addView(button("Auto level transition: ON (Continue/Level/close-X only)") {
            AgentBus.log("Auto level transition is always on with Start " +
                "(v0.52): green Continue, Level button, close X only — " +
                "never Get/ad/SALE/SPIN/bottom buttons")
            refreshStatus()
        })
        root.addView(button("▶ Start solving") { startAgent() })
        root.addView(button("■ Stop (also hides overlay)") { stopAgent("mainactivity_stop") })

        logView = TextView(this).apply { textSize = 13f; text = AgentBus.recentLog() }
        val scroll = ScrollView(this)
        scroll.addView(logView)
        root.addView(scroll, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        setContentView(root)

        AgentBus.logListener = { msg ->
            runOnUiThread {
                // v0.58 crash fix: cap the log view. It previously
                // appended forever — over a long session the TextView
                // held megabytes, layout went O(n^2), and the process
                // died (OOM/ANR) with no relay trace. Keep last ~8k.
                logView.append("\n$msg")
                val len = logView.length()
                if (len > 12000) {
                    val tail = logView.text.subSequence(len - 8000, len)
                    val nl = tail.indexOf('\n')
                    logView.text = if (nl >= 0) tail.subSequence(nl + 1, tail.length) else tail
                }
                refreshStatus()
            }
        }
        // Relay: telemetry out, whitelisted commands in. Local STOP latches.
        RelayClient.commandHandler = { cmd ->
            val exec = executor ?: Executor(applicationContext).also { executor = it }
            if (cmd.type == "resume" || cmd.type == "retry-read" || cmd.type == "tap-pair") {
                showOverlay()
            }
            exec.handleRelayCommand(cmd)
        }
        RelayClient.start()
        refreshStatus()
    }

    override fun onResume() { super.onResume(); refreshStatus() }

    private fun button(label: String, onClick: () -> Unit): Button =
        Button(this).apply {
            text = label
            setOnClickListener { onClick() }
        }

    private fun refreshStatus() {
        val a11y = if (AgentBus.accessibility != null) "✓" else "✗"
        val overlay = if (Settings.canDrawOverlays(this)) "✓" else "✗"
        val shot = AgentBus.accessibility?.screenshotSource
        val capture = when {
            shot != null && !shot.failed ->
                "✓ accessibility screenshot (no prompt)"
            AgentBus.capture != null -> "✓ MediaProjection fallback"
            AgentBus.accessibility == null ->
                "… waiting for Accessibility (screenshot rides that grant)"
            else -> "✗ screenshot failed — fallback consent needed"
        }
        if (::fallbackButton.isInitialized) {
            val healthy = shot != null && !shot.failed
            fallbackButton.isEnabled = !healthy
            fallbackButton.text = if (healthy)
                "Fallback capture consent — not needed (screenshot OK)"
            else "Fallback only: screen-capture consent (screenshots failed)"
        }
        val running = if (AgentBus.running) "RUNNING" else "idle"
        statusView.text = "Accessibility $a11y   Overlay $overlay   Capture: $capture   Agent: $running\n" +
            RelayClient.statusLine() + "\n" +
            "Guardrails: taps only inside Magic Sort, never spends coins, stops on popups/divergence."
    }

    @Deprecated("framework-only shell; fine for v1")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_CAPTURE && resultCode == RESULT_OK && data != null) {
            val svc = Intent(this, CaptureService::class.java).apply {
                putExtra(CaptureService.EXTRA_RESULT_CODE, resultCode)
                putExtra(CaptureService.EXTRA_DATA, data)
            }
            startForegroundService(svc)
            AgentBus.log("Capture consent granted, service starting")
        } else if (requestCode == REQ_CAPTURE) {
            AgentBus.log("Capture consent declined")
        }
        refreshStatus()
    }

    private fun startAgent() {
        if (AgentBus.accessibility == null) { AgentBus.log("Grant Accessibility first"); return }
        if (AgentBus.frameSource() == null) {
            AgentBus.log("No capture path: " +
                (AgentBus.captureFailureReason ?: "accessibility not connected") +
                " — use the fallback capture-consent button")
            return
        }
        if (!Settings.canDrawOverlays(this)) { AgentBus.log("Grant overlay first (kill switch)"); return }
        val exec = Executor(applicationContext)
        executor = exec
        showOverlay()
        AgentBus.log("Starting — switch to Magic Sort, open a level. Overlay: PAUSE/RESUME, RESTART, STOP (tap=stop in game, long-press=stop+dismiss), ✕ dismiss. Overlay auto-hides when the game leaves the foreground.")
        // Give Sonam a few seconds to switch to the game before first capture.
        Thread {
            Thread.sleep(4000)
            exec.start()
        }.start()
        refreshStatus()
    }

    private fun showOverlay() {
        AgentBus.pausedListener = { p -> runOnUiThread { Overlay.setPaused(p) } }
        Overlay.show(applicationContext,
            onStop = { stopAgent("overlay_stop") },
            onStopLongPress = { stopAgent("longpress_stop") },
            onPauseToggle = { executor?.togglePause("overlay") },
            onRestart = {
                // v0.62: after STOP the button reads START and
                // re-arms in place (overlay never disappears).
                if (RelayClient.localStopLatch) {
                    Overlay.setStopped(false); executor?.start()
                } else executor?.restart("overlay")
            })
    }

    /** v0.64: short-tap overlay STOP stops in place (START
     *  relabel, visible only while the game is foreground).
     *  Long-press STOP and MainActivity Stop also dismiss +
     *  disarm the overlay — no watchdog resurrection until
     *  Start. Relay-logged hide reasons: longpress_stop /
     *  mainactivity_stop. */
    private fun stopAgent(source: String) {
        executor?.localStop()
        Overlay.setStopped(true)
        if (source == "longpress_stop" || source == "mainactivity_stop")
            Overlay.dismiss(source, disarm = true)
        refreshStatus()
    }

    companion object { private const val REQ_CAPTURE = 7 }
}
