package com.sonam.magicsortagent

import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.view.Gravity
import android.view.WindowManager
import android.widget.Button

/** Floating STOP button — the kill switch, visible over the game. */
object Overlay {
    private var button: Button? = null

    fun show(context: Context, onStop: () -> Unit) {
        if (button != null) return
        val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val btn = Button(context).apply {
            text = "■ STOP"
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.argb(220, 180, 30, 30))
            setOnClickListener { onStop() }
        }
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply { gravity = Gravity.TOP or Gravity.END; x = 24; y = 120 }
        wm.addView(btn, params)
        button = btn
    }

    fun hide(context: Context) {
        val btn = button ?: return
        val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        try { wm.removeView(btn) } catch (e: Exception) { /* already gone */ }
        button = null
    }
}
