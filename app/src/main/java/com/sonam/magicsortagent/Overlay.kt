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
 * STOP kill switch + ✕ dismiss, one compact row top-right —
 * clear of the bottle grid and the booster bar at the bottom.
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
 *
 * v0.64 (Dec 30, Sonam: overlay "refuses to die" after exiting
 * the game and stopping): v0.62 overshot — STOP kept the
 * overlay, hide() had NO callers, wantShown stayed true
 * forever, the watchdog re-added unconditionally, and the
 * accessibility config only listened to the game package, so
 * leaving the game was never even observed. Lifecycle now:
 * the overlay is visible only while Magic Sort is foreground
 * (plus a short grace after Start so Sonam can switch apps).
 * Game background/exit hides it (reason=game_background,
 * debounced 1.2s, SystemUI shade exempt); it reappears on
 * return only if the agent is running (or armed/starting —
 * not after an overlay STOP). ✕ dismisses it in place
 * (reason=user_dismiss_x; agent state untouched — if the
 * agent is still running it returns next time the game comes
 * to the foreground, otherwise Start brings it back).
 * Long-press STOP stops AND dismisses (reason=longpress_stop);
 * Stop in MainActivity stops and hides (reason=
 * mainactivity_stop). Short-tap overlay STOP still stops in
 * place with START relabel, but only while the game stays
 * foreground. The watchdog respects dismissed/background/
 * disarmed state and never resurrects past those gates.
 * Every hide is relay-logged as overlay_hidden reason=<...>.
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
    private data class Callbacks(
        val onStop: () -> Unit,
        val onPauseToggle: () -> Unit,
        val onRestart: () -> Unit,
        val onStopLongPress: () -> Unit)
    private var callbacks: Callbacks? = null
    /** Armed: Start was pressed and no disarming stop since. */
    @Volatile private var wantShown = false
    /** ✕/long-press/MainActivity-stop latch: watchdog must not
     *  re-add while set. Cleared by Start, or by a game
     *  background cycle while the agent is still running. */
    @Volatile private var dismissed = false
    @Volatile private var gameForeground = false
    /** After Start from MainActivity the game is not foreground
     *  yet; don't background-hide during the switch-over. */
    @Volatile private var graceUntilMs = 0L
    @Volatile private var notGameSinceMs = 0L
    /** v0.68: window intentionally removed for a tap-through
     *  gesture; watchdog must not re-add until it finishes. */
    @Volatile private var tapThroughInProgress = false
    private var debouncePending = false
    private val handler = Handler(Looper.getMainLooper())
    private var watchdogRunning = false

    private fun shouldBeVisible(): Boolean =
        wantShown && !dismissed &&
            (gameForeground || System.currentTimeMillis() < graceUntilMs)

    /** Reappearance gate on game foreground: agent running, or
     *  armed/starting/paused/stuck (stopped=false). After an
     *  overlay STOP the overlay stays gone until Start. */
    private fun canResurrect(): Boolean = AgentBus.running || !stopped

    private val watchdog = object : Runnable {
        override fun run() {
            if (!wantShown) { watchdogRunning = false; return }
            // Poll foreground as a fallback: even if accessibility
            // window events are stale/missing, rootInActiveWindow
            // tells us the game left (null/other package).
            evaluateForeground("watchdog")
            val row = container
            val loc = IntArray(2); row?.getLocationOnScreen(loc)
            val state = "attached=${row?.isAttachedToWindow} vis=${row?.visibility} " +
                "alpha=${row?.alpha} pos=${loc[0]},${loc[1]} size=${row?.width}x${row?.height} " +
                "stopped=$stopped dismissed=$dismissed gameFg=$gameForeground " +
                "running=${AgentBus.running}"
            if (state != lastWatchdogState) {
                lastWatchdogState = state
                RelayClient.event("overlay_watchdog", state)
            }
            if (shouldBeVisible()) {
                if (row != null && row.isAttachedToWindow &&
                    (row.visibility != View.VISIBLE || row.alpha < 0.99f)) {
                    row.visibility = View.VISIBLE; row.alpha = 1f
                    RelayClient.event("overlay_repaired",
                        "visibility/alpha restored: $state")
                }
                val offscreen = row != null && row.isAttachedToWindow &&
                    (row.width == 0 || row.height == 0 ||
                        loc[0] < -row.width || loc[1] < 0)
                if ((row == null || !row.isAttachedToWindow || offscreen) &&
                    canResurrect() && !tapThroughInProgress) {
                    AgentBus.log("Overlay watchdog: container=" +
                        (if (row == null) "null" else "detached") +
                        " while game foreground/armed — re-adding")
                    RelayClient.event("overlay_readd",
                        "watchdog re-adding detached overlay")
                    container = null; pauseButton = null; restartButton = null
                    val ctx = appContext; val cb = callbacks
                    if (ctx != null && cb != null) showInternal(ctx, cb)
                }
            }
            // else: dismissed / game background / stopped-after-
            // exit — watchdog deliberately does NOT resurrect.
            handler.postDelayed(this, 2000)
        }
    }

    fun show(context: Context, onStop: () -> Unit,
             onPauseToggle: () -> Unit = {}, onRestart: () -> Unit = {},
             onStopLongPress: () -> Unit = onStop) {
        appContext = context.applicationContext
        val cb = Callbacks(onStop, onPauseToggle, onRestart, onStopLongPress)
        callbacks = cb
        // Start (or relay resume) is the explicit re-arm: it
        // clears any ✕/stop dismissal.
        wantShown = true
        dismissed = false
        stopped = false
        val fg = AgentBus.accessibility?.gameInForeground() == true
        gameForeground = fg
        notGameSinceMs = if (fg) 0L else System.currentTimeMillis()
        graceUntilMs = if (fg) 0L else System.currentTimeMillis() + 15_000
        handler.post {
            if (container?.isAttachedToWindow == true) {
                restartButton?.text = "↻ RESTART"
            } else {
                container = null; pauseButton = null; restartButton = null
                showInternal(context, cb)
            }
            if (!watchdogRunning) {
                watchdogRunning = true
                handler.postDelayed(watchdog, 2000)
            }
        }
    }

    /** Accessibility window/package change hook (also polled by
     *  the watchdog). [hintPackage] is the event package; the
     *  active-window root package is the truth when available. */
    fun onForegroundPackage(hintPackage: String?) {
        handler.post { evaluateForeground("a11y_event", hintPackage) }
    }

    private fun evaluateForeground(source: String, hintPackage: String? = null) {
        if (!wantShown) return
        val pkg = AgentBus.accessibility?.foregroundPackage() ?: hintPackage
        // Notification shade / system dialogs are transient, not
        // "exited the game".
        if (pkg == "com.android.systemui") return
        val now = System.currentTimeMillis()
        if (pkg == AgentBus.GAME_PACKAGE) {
            val wasBackground = !gameForeground
            gameForeground = true
            notGameSinceMs = 0L
            graceUntilMs = 0L
            if (wasBackground && container?.isAttachedToWindow != true &&
                !dismissed && canResurrect()) {
                val ctx = appContext; val cb = callbacks
                if (ctx != null && cb != null) {
                    AgentBus.log("Overlay reappearing: game foreground " +
                        "with agent running/armed ($source)")
                    RelayClient.event("overlay_reshown",
                        "reason=game_foreground running=${AgentBus.running}")
                    container = null; pauseButton = null; restartButton = null
                    showInternal(ctx, cb)
                }
            }
        } else {
            if (notGameSinceMs == 0L) {
                notGameSinceMs = now
                if (!debouncePending) {
                    debouncePending = true
                    handler.postDelayed({
                        debouncePending = false
                        evaluateForeground("debounce")
                    }, 1300)
                }
            }
            gameForeground = false
            // Sustained non-game foreground past the Start grace
            // = game exited/backgrounded (or user in another app).
            if (now >= graceUntilMs && now - notGameSinceMs >= 1200) {
                if (dismissed && AgentBus.running) {
                    // ✕ while running: dismissal lasts for this
                    // foreground session only; returning to the
                    // game with the agent running brings it back.
                    dismissed = false
                    AgentBus.log("Overlay dismissal cleared: game " +
                        "backgrounded while agent running — will " +
                        "reappear on game foreground")
                }
                if (container != null) hideInternal("game_background")
            }
        }
    }

    private fun showInternal(context: Context, cb: Callbacks) {
        // v0.62: TYPE_ACCESSIBILITY_OVERLAY (via the service
        // context) sits above app windows incl. game popups;
        // TYPE_APPLICATION_OVERLAY can be buried by them.
        val svcCtx: Context? = AgentBus.accessibility
        val winCtx = svcCtx ?: context
        val wm = winCtx.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        windowManager = wm
        fun btn(label: String, bg: Int,
                onLongClick: (() -> Unit)? = null,
                onClick: () -> Unit) = Button(winCtx).apply {
            text = label
            textSize = 13f
            setTextColor(Color.WHITE)
            setBackgroundColor(bg)
            setPadding(18, 6, 18, 6)
            minWidth = 0
            minimumWidth = 0
            setOnClickListener { onClick() }
            if (onLongClick != null) setOnLongClickListener {
                onLongClick(); true
            }
        }
        val pause = btn("⏸ PAUSE", Color.argb(220, 40, 90, 160)) { cb.onPauseToggle() }
        val restartBtn = btn(if (stopped) "▶ START" else "↻ RESTART",
            Color.argb(220, 40, 130, 70)) { cb.onRestart() }
        val row = LinearLayout(winCtx).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(pause)
            addView(restartBtn)
            // Short tap: stop in place (START relabel, visible
            // while game foreground). Long-press: stop + dismiss.
            addView(btn("■ STOP", Color.argb(220, 180, 30, 30),
                onClick = { cb.onStop() },
                onLongClick = { cb.onStopLongPress() }))
            // ✕: dismiss overlay only (agent state untouched).
            addView(btn("✕", Color.argb(220, 70, 70, 70)) {
                dismiss("user_dismiss_x", disarm = false)
            })
            addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
                override fun onViewAttachedToWindow(v: View) {
                    AgentBus.log("Overlay attached to window")
                    RelayClient.event("overlay_attached", "overlay attached")
                }
                override fun onViewDetachedFromWindow(v: View) {
                    AgentBus.log("Overlay DETACHED from window " +
                        "(wantShown=$wantShown dismissed=$dismissed " +
                        "gameFg=$gameForeground)")
                    RelayClient.event("overlay_detached",
                        "overlay detached wantShown=$wantShown " +
                            "dismissed=$dismissed gameFg=$gameForeground")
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
            // Watchdog retries in 2s while it should be visible.
            AgentBus.log("Overlay addView FAILED: $e — watchdog will retry")
            RelayClient.event("overlay_add_failed", "$e")
        }
    }

    /** Reflect executor pause state on the toggle label. */
    fun setPaused(paused: Boolean) {
        pauseButton?.text = if (paused) "▶ RESUME" else "⏸ PAUSE"
    }

    /** Short-tap overlay STOP (v0.62, narrowed v0.64): keep the
     *  overlay with START relabel ONLY while the game stays
     *  foreground; leaving the game hides it and it does not
     *  resurrect on return until Start is pressed. */
    fun setStopped(v: Boolean) {
        stopped = v
        handler.post {
            restartButton?.text = if (v) "▶ START" else "↻ RESTART"
            if (v) pauseButton?.text = "⏸ PAUSE"
        }
        RelayClient.event("overlay_state",
            "stopped=$v (overlay kept only while game foreground)")
    }

    /** Overlay bounds in screen px, padded — tap guard so the
     *  agent can never tap its own STOP/PAUSE/RESTART/✕. */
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
        // v0.68 (relay 58273-58372, Jan 1): FLAG_NOT_TOUCHABLE
        // alone did NOT stop the accessibility gesture hitting
        // STOP — close-X at (910,352) sits on the STOP button,
        // and every start was followed ~1s later by the user-
        // stop latch. Remove the window entirely for the one
        // gesture, then re-add it. No window = no self-tap.
        fun setAttached(attach: Boolean): Boolean {
            val latch = CountDownLatch(1)
            var ok = false
            handler.post {
                try {
                    if (attach) {
                        if (container === row && !row.isAttachedToWindow)
                            wm.addView(row, params)
                    } else {
                        if (row.isAttachedToWindow) wm.removeView(row)
                    }
                    ok = true
                } catch (e: Throwable) {
                    AgentBus.log("Overlay tap-through attach=$attach failed: $e")
                }
                latch.countDown()
            }
            latch.await(1, TimeUnit.SECONDS)
            return ok
        }
        tapThroughInProgress = true
        if (!setAttached(false)) { tapThroughInProgress = false; return null }
        RelayClient.event("overlay_tap_through",
            "tap (${x.toInt()},${y.toInt()}) under overlay — " +
                "window removed for this gesture (v0.68)")
        try {
            Thread.sleep(200)
            return block()
        } finally {
            // Re-add unless dismissed/hidden meanwhile.
            if (container === row && wantShown && !dismissed)
                setAttached(true)
            tapThroughInProgress = false
        }
    }

    /** Dismiss + hide with a relay-logged reason. [disarm]=true
     *  (long-press STOP, MainActivity Stop) also disarms, so
     *  nothing — watchdog or game foreground — brings the
     *  overlay back until Start. ✕ keeps it armed. */
    fun dismiss(reason: String, disarm: Boolean) {
        dismissed = true
        if (disarm) wantShown = false
        handler.post { hideInternal(reason) }
    }

    fun hide(context: Context, reason: String = "mainactivity_stop") {
        dismiss(reason, disarm = true)
    }

    /** Main-thread only. Logs even if already removed, so the
     *  relay always carries the hide reason. */
    private fun hideInternal(reason: String) {
        val row = container
        val wasAttached = row?.isAttachedToWindow == true
        if (row != null) {
            val wm = windowManager
                ?: appContext?.getSystemService(Context.WINDOW_SERVICE)
                    as? WindowManager
            try { wm?.removeView(row) } catch (e: Exception) { /* already gone */ }
        }
        container = null
        layoutParams = null
        pauseButton = null
        restartButton = null
        AgentBus.log("Overlay hidden reason=$reason " +
            "(wasAttached=$wasAttached dismissed=$dismissed " +
            "wantShown=$wantShown running=${AgentBus.running} stopped=$stopped)")
        RelayClient.event("overlay_hidden",
            "reason=$reason wasAttached=$wasAttached dismissed=$dismissed " +
                "wantShown=$wantShown running=${AgentBus.running} stopped=$stopped")
    }
}
