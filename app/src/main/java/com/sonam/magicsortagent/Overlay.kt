package com.sonam.magicsortagent

import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Floating overlay controls (v0.15, Sonam: "Add a pause, restart
 * button also in the overlay"): PAUSE/RESUME toggle + RESTART +
 * STOP kill switch, one compact row top-right — clear of the
 * bottle grid and the booster bar at the bottom.
 *
 * v0.61 (Dec 30, Sonam: "the UX layer over the game disappears"):
 * executor/relay stayed alive while the overlay vanished. Root
 * cause: show() early-returned whenever container != null and
 * never checked attachment — once the system/game detached the
 * window (new game activity after solve, window churn), the
 * stale non-null container meant it was never re-added, and
 * nothing logged the loss. Fix: OnAttachStateChangeListener
 * logging + a 2s watchdog that re-adds the overlay while it is
 * supposed to be shown, with every add/remove/detach/re-add
 * mirrored to the relay as overlay_* events.
 */
object Overlay {
    private var container: LinearLayout? = null
    private var pauseButton: Button? = null
    private var restartButton: Button? = null
    private var windowManager: WindowManager? = null
    private var layoutParams: WindowManager.LayoutParams? = null
    @Volatile private var stopped = false
    private var lastWatchdogState = ""
    private var appContext: Context? = null
    private var callbacks: Triple<() -> Unit, () -> Unit, () -> Unit>? = null
    @Volatile private var wantShown = false
    private val handler = Handler(Looper.getMainLooper())
    private var watchdogRunning = false

    private val watchdog = object : Runnable {
        override fun run() {
            if (!wantShown) { watchdogRunning = false; return }
            val row = container
            val loc = IntArray(2); row?.getLocationOnScreen(loc)
            val state = "attached=${row?.isAttachedToWindow} vis=${row?.visibility} " +
                "alpha=${row?.alpha} pos=${loc[0]},${loc[1]} size=${row?.width}x${row?.height} stopped=$stopped"
            if (state != lastWatchdogState) {
                lastWatchdogState = state
                RelayClient.event("overlay_watchdog", state)
            }
            if (row != null && row.isAttachedToWindow &&
                (row.visibility != View.VISIBLE || row.alpha < 0.99f)) {
                row.visibility = View.VISIBLE; row.alpha = 1f
                RelayClient.event("overlay_repaired", "visibility/alpha restored: $state")
            }
            val offscreen = row != null && row.isAttachedToWindow &&
                (row.width == 0 || row.height == 0 || loc[0] < -row.width || loc[1] < 0)
            if (row == null || !row.isAttachedToWindow || offscreen) {
                AgentBus.log("Overlay watchdog: container=" +
                    (if (row == null) "null" else "detached") +
                    " while wantShown — re-adding")
                RelayClient.event("overlay_readd",
                    "watchdog re-adding detached overlay")
                container = null; pauseButton = null; restartButton = null
                val ctx = appContext; val cb = callbacks
                if (ctx != null && cb != null)
                    showInternal(ctx, cb.first, cb.second, cb.third)
            }
            handler.postDelayed(this, 2000)
        }
    }

    fun show(context: Context, onStop: () -> Unit,
             onPauseToggle: () -> Unit = {}, onRestart: () -> Unit = {}) {
        appContext = context.applicationContext
        callbacks = Triple(onStop, onPauseToggle, onRestart)
        wantShown = true
        // v0.61: attached check, not just non-null — a detached
        // stale container must not block re-adding.
        if (container?.isAttachedToWindow == true) return
        container = null; pauseButton = null; restartButton = null
        showInternal(context, onStop, onPauseToggle, onRestart)
        if (!watchdogRunning) {
            watchdogRunning = true
            handler.postDelayed(watchdog, 2000)
        }
    }

    private fun showInternal(context: Context, onStop: () -> Unit,
                             onPauseToggle: () -> Unit,
                             onRestart: () -> Unit) {
        // v0.62: TYPE_ACCESSIBILITY_OVERLAY (via the service
        // context) sits above app windows incl. game popups;
        // TYPE_APPLICATION_OVERLAY can be buried by them.
        val svcCtx: Context? = AgentBus.accessibility
        val winCtx = svcCtx ?: context
        val wm = winCtx.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        windowManager = wm
        fun btn(label: String, bg: Int, onClick: () -> Unit) = Button(winCtx).apply {
            text = label
            textSize = 13f
            setTextColor(Color.WHITE)
            setBackgroundColor(bg)
            setPadding(18, 6, 18, 6)
            minWidth = 0
            minimumWidth = 0
            setOnClickListener { onClick() }
        }
        val pause = btn("⏸ PAUSE", Color.argb(220, 40, 90, 160)) { onPauseToggle() }
        val restartBtn = btn(if (stopped) "▶ START" else "↻ RESTART",
            Color.argb(220, 40, 130, 70)) { onRestart() }
        val row = LinearLayout(winCtx).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(pause)
            addView(restartBtn)
            addView(btn("■ STOP", Color.argb(220, 180, 30, 30)) { onStop() })
            addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
                override fun onViewAttachedToWindow(v: View) {
                    AgentBus.log("Overlay attached to window")
                    RelayClient.event("overlay_attached", "overlay attached")
                }
                override fun onViewDetachedFromWindow(v: View) {
                    AgentBus.log("Overlay DETACHED from window " +
                        "(wantShown=$wantShown)")
                    RelayClient.event("overlay_detached",
                        "overlay detached wantShown=$wantShown")
                }
            })
        }
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            if (svcCtx != null)
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
            else WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply { gravity = Gravity.TOP or Gravity.END; x = 16; y = 110 }
        try {
            wm.addView(row, params)
            container = row
            layoutParams = params
            pauseButton = pause
            restartButton = restartBtn
            AgentBus.log("Overlay shown (addView ok, type=" +
                (if (svcCtx != null) "ACCESSIBILITY" else "APPLICATION") + ")")
            RelayClient.event("overlay_shown", "overlay addView ok")
        } catch (e: Throwable) {
            // Watchdog retries in 2s while wantShown.
            AgentBus.log("Overlay addView FAILED: $e — watchdog will retry")
            RelayClient.event("overlay_add_failed", "$e")
        }
    }

    /** Reflect executor pause state on the toggle label. */
    fun setPaused(paused: Boolean) {
        pauseButton?.text = if (paused) "▶ RESUME" else "⏸ PAUSE"
    }

    /** v0.62: STOP keeps the overlay visible (relay 45802:
     *  explicit hide on user stop = "UX layer disappears").
     *  RESTART relabels to START, which re-arms the agent. */
    fun setStopped(v: Boolean) {
        stopped = v
        handler.post {
            restartButton?.text = if (v) "▶ START" else "↻ RESTART"
            if (v) pauseButton?.text = "⏸ PAUSE"
        }
        RelayClient.event("overlay_state", "stopped=$v (overlay kept visible)")
    }

    /** Overlay bounds in screen px, padded — tap guard so the
     *  agent can never tap its own STOP/PAUSE/RESTART. */
    fun containsTap(x: Float, y: Float): Boolean {
        val row = container ?: return false
        if (!row.isAttachedToWindow) return false
        val loc = IntArray(2); row.getLocationOnScreen(loc)
        val pad = 12
        return x >= loc[0] - pad && x <= loc[0] + row.width + pad &&
            y >= loc[1] - pad && y <= loc[1] + row.height + pad
    }

    /** v0.63: run [block] (a tap) with the overlay window
     *  temporarily FLAG_NOT_TOUCHABLE when the tap target lies
     *  under the overlay, restoring flags afterwards. Relay
     *  46081 (Dec 30): the v0.62 tap guard refused a popup
     *  close-X tap at (988,412) because the overlay (top-right,
     *  pos 401,292 size 663x117) covers where close Xs live,
     *  and the executor stopped instead of dismissing. Refusing
     *  is wrong when the target is legitimately under our own
     *  window: make the window touch-transparent for the one
     *  gesture — the tap still cannot hit STOP/PAUSE/RESTART —
     *  then restore. Returns null if the window could not be
     *  made non-touchable (caller must not tap). */
    fun <T> withTapThrough(x: Float, y: Float, block: () -> T): T? {
        if (!containsTap(x, y)) return block()
        val row = container ?: return block()
        val params = layoutParams ?: return null
        val wm = windowManager ?: return null
        fun setTouchable(touchable: Boolean): Boolean {
            val latch = CountDownLatch(1)
            var ok = false
            handler.post {
                try {
                    if (touchable)
                        params.flags = params.flags and
                            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
                    else
                        params.flags = params.flags or
                            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                    if (container === row && row.isAttachedToWindow)
                        wm.updateViewLayout(row, params)
                    ok = true
                } catch (e: Throwable) {
                    AgentBus.log("Overlay tap-through flag update failed: $e")
                }
                latch.countDown()
            }
            latch.await(1, TimeUnit.SECONDS)
            return ok
        }
        if (!setTouchable(false)) return null
        RelayClient.event("overlay_tap_through",
            "tap (${x.toInt()},${y.toInt()}) under overlay — " +
                "window non-touchable for this gesture")
        try {
            // Let the window manager apply the flag before the
            // gesture is dispatched.
            Thread.sleep(120)
            return block()
        } finally {
            setTouchable(true)
        }
    }

    fun hide(context: Context) {
        wantShown = false
        val row = container ?: return
        val wm = windowManager ?: context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        try { wm.removeView(row) } catch (e: Exception) { /* already gone */ }
        container = null
        layoutParams = null
        pauseButton = null
        restartButton = null
        AgentBus.log("Overlay hidden (explicit hide)")
        RelayClient.event("overlay_hidden", "explicit hide")
    }
}
