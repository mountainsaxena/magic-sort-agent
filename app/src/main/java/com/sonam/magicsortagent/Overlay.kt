package com.sonam.magicsortagent

import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.view.Gravity
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout

/**
 * Floating overlay controls (v0.15, Sonam: "Add a pause, restart
 * button also in the overlay"): PAUSE/RESUME toggle + RESTART +
 * STOP kill switch, one compact row top-right — clear of the
 * bottle grid and the booster bar at the bottom.
 */
object Overlay {
    private var container: LinearLayout? = null
    private var pauseButton: Button? = null

    fun show(context: Context, onStop: () -> Unit,
             onPauseToggle: () -> Unit = {}, onRestart: () -> Unit = {}) {
        if (container != null) return
        val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        fun btn(label: String, bg: Int, onClick: () -> Unit) = Button(context).apply {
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
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(pause)
            addView(btn("↻ RESTART", Color.argb(220, 40, 130, 70)) { onRestart() })
            addView(btn("■ STOP", Color.argb(220, 180, 30, 30)) { onStop() })
        }
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply { gravity = Gravity.TOP or Gravity.END; x = 16; y = 110 }
        wm.addView(row, params)
        container = row
        pauseButton = pause
    }

    /** Reflect executor pause state on the toggle label. */
    fun setPaused(paused: Boolean) {
        pauseButton?.text = if (paused) "▶ RESUME" else "⏸ PAUSE"
    }

    fun hide(context: Context) {
        val row = container ?: return
        val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        try { wm.removeView(row) } catch (e: Exception) { /* already gone */ }
        container = null
        pauseButton = null
    }
}
