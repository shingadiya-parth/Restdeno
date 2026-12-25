package com.candlesense.ai

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.util.DisplayMetrics
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.app.NotificationCompat

/**
 * Foreground Service performing real live Android MediaProjection screen capture
 * over Pocket Option + displaying a draggable SYSTEM_ALERT_WINDOW floating overlay
 * with clickable buttons (Pause/Resume, Area, Timeframe, Close).
 */
class ScreenCaptureService : Service() {

    companion object {
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_DATA_INTENT = "data_intent"
        private const val CHANNEL_ID = "candlesense_live_scan"
        private const val NOTIF_ID = 1001
    }

    private val handler = Handler(Looper.getMainLooper())
    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var windowManager: WindowManager? = null
    private var overlayView: View? = null

    private var isScanning = true
    private var cropArea = CropArea.PORTRAIT
    private var timeframe = BinaryTimeframe.M1
    private var lastBarKey = ""
    private var emittedBarKey = ""
    private var wasChartVisible = false

    // Overlay views
    private lateinit var chartStatusTv: TextView
    private lateinit var signalTv: TextView
    private lateinit var reasonTv: TextView
    private lateinit var timerTv: TextView
    private lateinit var pauseBtn: Button
    private lateinit var areaBtn: Button
    private lateinit var tfBtn: Button

    private val scanRunnable = object : Runnable {
        override fun run() {
            if (isScanning) {
                captureAndAnalyze()
            } else {
                chartStatusTv.text = "PAUSED"
            }
            handler.postDelayed(this, 450L)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForeground(NOTIF_ID, buildNotification())

        val resultCode = intent?.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
            ?: return START_NOT_STICKY
        val dataIntent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(EXTRA_DATA_INTENT, Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(EXTRA_DATA_INTENT)
        } ?: return START_NOT_STICKY

        val mgr = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        mediaProjection = mgr.getMediaProjection(resultCode, dataIntent)?.also { proj ->
            proj.registerCallback(object : MediaProjection.Callback() {
                override fun onStop() {
                    stopSelf()
                }
            }, handler)
        }

        setupVirtualDisplay()
        showFloatingOverlay()
        handler.post(scanRunnable)
        return START_NOT_STICKY
    }

    private fun buildNotification(): Notification {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val ch = NotificationChannel(CHANNEL_ID, "Live Chart Scanner", NotificationManager.IMPORTANCE_LOW)
        nm.createNotificationChannel(ch)
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("CandleSense AI")
            .setContentText("Live Pocket Option screen scan running…")
            .setSmallIcon(android.R.drawable.ic_menu_view)
            .setOngoing(true)
            .build()
    }

    private fun setupVirtualDisplay() {
        val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        wm.defaultDisplay.getRealMetrics(metrics)

        val scale = 0.5f
        val capW = (metrics.widthPixels * scale).toInt().coerceAtLeast(360)
        val capH = (metrics.heightPixels * scale).toInt().coerceAtLeast(640)

        imageReader = ImageReader.newInstance(capW, capH, PixelFormat.RGBA_8888, 2)
        virtualDisplay = mediaProjection?.createVirtualDisplay(
            "CandleSenseCapture",
            capW,
            capH,
            metrics.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            imageReader!!.surface,
            null,
            handler
        )
    }

    private fun captureAndAnalyze() {
        val reader = imageReader ?: return
        val image = reader.acquireLatestImage() ?: return
        try {
            val plane = image.planes[0]
            val pixelStride = plane.pixelStride
            val rowStride = plane.rowStride
            val rowPadding = rowStride - pixelStride * image.width
            val bitmap = Bitmap.createBitmap(
                image.width + rowPadding / pixelStride,
                image.height,
                Bitmap.Config.ARGB_8888
            )
            bitmap.copyPixelsFromBuffer(plane.buffer)
            val cropped = Bitmap.createBitmap(bitmap, 0, 0, image.width, image.height)
            bitmap.recycle()

            val snap = CandleStrategyEngine.scan(cropped, cropArea)
            cropped.recycle()
            updateOverlay(snap)
        } catch (_: Exception) {
            // Skip malformed transient frame
        } finally {
            image.close()
        }
    }

    private fun updateOverlay(snap: ScanSnapshot) {
        val nowSec = System.currentTimeMillis() / 1000L
        val elapsed = (nowSec % timeframe.totalSec).toInt()
        val entryOpen = elapsed < timeframe.entryWindowSec
        val barKey = "${timeframe.label}:${nowSec / timeframe.totalSec}"

        if (barKey != lastBarKey) {
            lastBarKey = barKey
        }

        if (snap.chartVisible && !wasChartVisible) {
            vibrateShort()
        }
        wasChartVisible = snap.chartVisible

        if (!snap.chartVisible) {
            chartStatusTv.text = "● CHART OFF (${snap.totalBars} bars)"
            chartStatusTv.setTextColor(Color.parseColor("#FCD34D"))
            signalTv.text = "NO CHART"
            signalTv.setTextColor(Color.WHITE)
            reasonTv.text = "Area બદલો અથવા Pocket Option ખોલો"
            timerTv.text = "Area: ${cropArea.label}"
            return
        }

        val themeLabel = if (snap.isLightTheme) "Light" else "Dark"
        chartStatusTv.text = "● CHART ON · ${snap.totalBars} (${snap.greenBars}G/${snap.redBars}R) · $themeLabel"
        chartStatusTv.setTextColor(Color.parseColor("#6EE7B7"))

        if (!entryOpen) {
            val nextIn = timeframe.totalSec - elapsed
            signalTv.text = "NO TRADE"
            signalTv.setTextColor(Color.parseColor("#FCD34D"))
            reasonTv.text = "Cutoff passed — 1m30s rollover ટાળ્યું"
            timerTv.text = "NEXT SEARCH IN 00:${nextIn.toString().padStart(2, '0')}"
            return
        }

        val entryLeft = timeframe.entryWindowSec - elapsed
        timerTv.text = "ENTRY OPEN · 00:${entryLeft.toString().padStart(2, '0')}"

        if (snap.direction == "CALL" || snap.direction == "PUT") {
            signalTv.text = if (snap.direction == "CALL") "UP / CALL ↑ (${snap.confidence}%)" else "DOWN / PUT ↓ (${snap.confidence}%)"
            signalTv.setTextColor(
                Color.parseColor(if (snap.direction == "CALL") "#6EE7B7" else "#FCA5A5")
            )
            reasonTv.text = "${snap.strategyName} · ${snap.reason}"
            if (emittedBarKey != barKey) {
                emittedBarKey = barKey
                vibrateShort()
            }
        } else {
            signalTv.text = "WAIT"
            signalTv.setTextColor(Color.WHITE)
            reasonTv.text = snap.reason
        }
    }

    private fun vibrateShort() {
        try {
            val v = getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
            v.vibrate(VibrationEffect.createOneShot(180, VibrationEffect.DEFAULT_AMPLITUDE))
        } catch (_: Exception) {
        }
    }

    private fun showFloatingOverlay() {
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(28, 22, 28, 20)
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#EC0A1222"))
                cornerRadius = 32f
                setStroke(3, Color.parseColor("#38BDF8"))
            }
        }

        chartStatusTv = TextView(this).apply {
            text = "● CHART OFF (0 bars)"
            textSize = 11f
            typeface = Typeface.MONOSPACE
            setTextColor(Color.parseColor("#FCD34D"))
        }

        signalTv = TextView(this).apply {
            text = "LIVE READY"
            textSize = 20f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
        }

        reasonTv = TextView(this).apply {
            text = "Pocket Option open કરો"
            textSize = 11f
            setTextColor(Color.parseColor("#CBD5E1"))
        }

        timerTv = TextView(this).apply {
            text = "TF: ${timeframe.label}"
            textSize = 11f
            typeface = Typeface.MONOSPACE
            setTextColor(Color.parseColor("#93C5FD"))
        }

        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, 12, 0, 0)
        }

        pauseBtn = makeMiniBtn("Pause") {
            isScanning = !isScanning
            pauseBtn.text = if (isScanning) "Pause" else "Resume"
        }
        areaBtn = makeMiniBtn(cropArea.label) {
            cropArea = cropArea.next()
            areaBtn.text = cropArea.label
        }
        tfBtn = makeMiniBtn(timeframe.label) {
            timeframe = timeframe.next()
            tfBtn.text = timeframe.label
        }
        val closeBtn = makeMiniBtn("×") { stopSelf() }

        btnRow.addView(pauseBtn)
        btnRow.addView(areaBtn)
        btnRow.addView(tfBtn)
        btnRow.addView(closeBtn)

        root.addView(chartStatusTv)
        root.addView(signalTv)
        root.addView(reasonTv)
        root.addView(timerTv)
        root.addView(btnRow)

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.END
            x = 20
            y = 180
        }

        // Allow dragging the overlay anywhere over Pocket Option
        var startX = 0
        var startY = 0
        var touchX = 0f
        var touchY = 0f
        root.setOnTouchListener { _, ev ->
            when (ev.action) {
                MotionEvent.ACTION_DOWN -> {
                    startX = params.x
                    startY = params.y
                    touchX = ev.rawX
                    touchY = ev.rawY
                    false
                }
                MotionEvent.ACTION_MOVE -> {
                    params.x = startX - (ev.rawX - touchX).toInt()
                    params.y = startY + (ev.rawY - touchY).toInt()
                    windowManager?.updateViewLayout(root, params)
                    true
                }
                else -> false
            }
        }

        overlayView = root
        windowManager?.addView(root, params)
    }

    private fun makeMiniBtn(label: String, onClick: () -> Unit): Button {
        return Button(this).apply {
            text = label
            textSize = 11f
            isAllCaps = false
            setTextColor(Color.WHITE)
            setPadding(16, 4, 16, 4)
            setOnClickListener { onClick() }
        }
    }

    override fun onDestroy() {
        handler.removeCallbacks(scanRunnable)
        overlayView?.let { windowManager?.removeView(it) }
        overlayView = null
        virtualDisplay?.release()
        imageReader?.close()
        mediaProjection?.stop()
        super.onDestroy()
    }
}
