package com.candlesense.ai

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity

class MainActivity : AppCompatActivity() {

    private lateinit var statusTv: TextView

    private val screenCaptureLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK && result.data != null) {
            val svc = Intent(this, ScreenCaptureService::class.java).apply {
                putExtra(ScreenCaptureService.EXTRA_RESULT_CODE, result.resultCode)
                putExtra(ScreenCaptureService.EXTRA_DATA_INTENT, result.data)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(svc)
            } else {
                startService(svc)
            }
            statusTv.text = "લાઈવ સ્કેન ચાલુ છે! હવે Pocket Option ખોલો."
            moveTaskToBack(true)
        } else {
            statusTv.text = "Screen capture પરમિશન રદ થઈ."
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(48, 48, 48, 48)
        }

        val title = TextView(this).apply {
            text = "CandleSense AI (Native)"
            textSize = 24f
            gravity = Gravity.CENTER
        }

        statusTv = TextView(this).apply {
            text = "1) Overlay પરમિશન આપો
2) Start Live Screen Scan દબાવો
3) Pocket Option ખોલો"
            textSize = 14f
            gravity = Gravity.CENTER
            setPadding(0, 28, 0, 36)
        }

        val overlayBtn = Button(this).apply {
            text = "1. Allow Floating Overlay"
            setOnClickListener {
                if (!Settings.canDrawOverlays(this@MainActivity)) {
                    val intent = Intent(
                        Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        Uri.parse("package:$packageName")
                    )
                    startActivity(intent)
                } else {
                    Toast.makeText(this@MainActivity, "Overlay permission already enabled!", Toast.LENGTH_SHORT).show()
                }
            }
        }

        val startBtn = Button(this).apply {
            text = "2. Start Live Screen Scan"
            setOnClickListener {
                if (!Settings.canDrawOverlays(this@MainActivity)) {
                    Toast.makeText(this@MainActivity, "પહેલા Overlay પરમિશન આપો.", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                val mgr = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                screenCaptureLauncher.launch(mgr.createScreenCaptureIntent())
            }
        }

        val stopBtn = Button(this).apply {
            text = "Stop Scanner"
            setOnClickListener {
                stopService(Intent(this@MainActivity, ScreenCaptureService::class.java))
                statusTv.text = "Scanner બંધ છે."
            }
        }

        root.addView(title)
        root.addView(statusTv)
        root.addView(overlayBtn)
        root.addView(startBtn)
        root.addView(stopBtn)
        setContentView(root)
    }
}
