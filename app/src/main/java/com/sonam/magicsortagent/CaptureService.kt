package com.sonam.magicsortagent

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.IBinder
import android.util.DisplayMetrics
import android.view.WindowManager

/**
 * MediaProjection screen capture. Keeps the latest frame as a Bitmap the
 * executor can grab on demand. Foreground service (mediaProjection type),
 * started only from MainActivity after the user grants capture consent.
 */
class CaptureService : Service(), FrameSource {
    override val description: String = "MediaProjection fallback (per-session consent)"

    private var projection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var reader: ImageReader? = null

    @Volatile private var latestFrame: Bitmap? = null
    /** Monotonic frame counter + timestamp: executor waits for a NEW frame
     *  after tapping so it never verifies against a stale pre-pour frame
     *  (v1 divergence suspect). */
    @Volatile override var frameSeq: Long = 0; private set
    @Volatile var frameTimeMs: Long = 0; private set
    @Volatile var frameWidth = 0; private set
    @Volatile var frameHeight = 0; private set

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val resultCode = intent?.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
            ?: Activity.RESULT_CANCELED
        val data: Intent? = intent?.getParcelableExtra(EXTRA_DATA)
        if (resultCode != Activity.RESULT_OK || data == null) {
            AgentBus.log("Capture start refused: no consent data")
            stopSelf(); return START_NOT_STICKY
        }
        startForeground(NOTIF_ID, buildNotification())

        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val proj = mpm.getMediaProjection(resultCode, data)
        projection = proj
        proj.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() { AgentBus.log("MediaProjection stopped by system") }
        }, null)

        val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION") wm.defaultDisplay.getRealMetrics(metrics)
        frameWidth = metrics.widthPixels; frameHeight = metrics.heightPixels

        val r = ImageReader.newInstance(frameWidth, frameHeight, PixelFormat.RGBA_8888, 2)
        reader = r
        r.setOnImageAvailableListener({ rd ->
            val image = rd.acquireLatestImage() ?: return@setOnImageAvailableListener
            try {
                val plane = image.planes[0]
                val rowPadding = plane.rowStride - plane.pixelStride * frameWidth
                val bmp = Bitmap.createBitmap(
                    frameWidth + rowPadding / plane.pixelStride, frameHeight, Bitmap.Config.ARGB_8888)
                bmp.copyPixelsFromBuffer(plane.buffer)
                latestFrame = if (rowPadding == 0) bmp
                    else Bitmap.createBitmap(bmp, 0, 0, frameWidth, frameHeight)
                frameSeq++; frameTimeMs = System.currentTimeMillis()
            } catch (e: Exception) {
                AgentBus.log("Frame grab error: ${e.message}")
            } finally { image.close() }
        }, null)

        virtualDisplay = proj.createVirtualDisplay(
            "magic-sort-agent", frameWidth, frameHeight, metrics.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, r.surface, null, null)
        AgentBus.capture = this
        AgentBus.log("Capture source active: MediaProjection FALLBACK " +
            "${frameWidth}x$frameHeight (reason: " +
            (AgentBus.captureFailureReason ?: "fallback button tapped") + ")")
        return START_NOT_STICKY
    }

    /** Latest frame copy, or null if none yet. Caller may keep/mutate it. */
    override fun grabFrame(fresh: Boolean): Bitmap? = latestFrame?.copy(Bitmap.Config.ARGB_8888, false)

    /** Wait until a frame newer than [afterSeq] arrives (or timeout).
     *  Returns true if a fresh frame arrived. Static screens may not
     *  produce frames; caller proceeds with latest and logs staleness. */
    override fun waitForNewFrame(afterSeq: Long, timeoutMs: Long): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (frameSeq > afterSeq) return true
            Thread.sleep(60)
        }
        return frameSeq > afterSeq
    }

    override fun onDestroy() {
        if (AgentBus.capture == this) AgentBus.capture = null
        virtualDisplay?.release(); reader?.close(); projection?.stop()
        super.onDestroy()
    }

    private fun buildNotification(): Notification {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(NotificationChannel(
            CHANNEL, "Magic Sort Agent", NotificationManager.IMPORTANCE_LOW))
        return Notification.Builder(this, CHANNEL)
            .setContentTitle("Magic Sort Agent")
            .setContentText("Screen capture active for board reading")
            .setSmallIcon(android.R.drawable.ic_menu_compass)
            .build()
    }

    companion object {
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_DATA = "data"
        private const val CHANNEL = "magic-sort-agent"
        private const val NOTIF_ID = 42
    }
}
