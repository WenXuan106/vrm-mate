package com.example.vrmmate

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat

/**
 * Setup screen. Flow: pick a .vrm file -> grant overlay permission -> start
 * the floating mate (runs in OverlayService so it keeps running while you
 * use other apps).
 */
class MainActivity : AppCompatActivity() {

    private var statusText: TextView? = null

    private val pickVrmLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null) {
            // Persist read access so the overlay service can reopen this file
            // later, including after a reboot / app restart.
            contentResolver.takePersistableUriPermission(
                uri, Intent.FLAG_GRANT_READ_URI_PERMISSION
            )
            getSharedPreferences("vrm_mate", MODE_PRIVATE)
                .edit().putString("model_uri", uri.toString()).apply()
            statusText?.text = "Model selected:\n$uri"
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 96, 48, 48)
        }

        statusText = TextView(this).apply {
            text = "1) Pick a .vrm/.glb/.obj/.stl file\n2) Allow overlay\n3) Start mate"
            textSize = 16f
        }
        root.addView(statusText)

        root.addView(Button(this).apply {
            text = "1. Pick 3D model file"
            setOnClickListener { pickVrmLauncher.launch(arrayOf("*/*")) }
        })

        root.addView(Button(this).apply {
            text = "2. Grant overlay permission"
            setOnClickListener {
                if (!Settings.canDrawOverlays(this@MainActivity)) {
                    startActivity(
                        Intent(
                            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                            Uri.parse("package:$packageName")
                        )
                    )
                } else {
                    statusText?.text = "Overlay permission already granted."
                }
            }
        })

        root.addView(Button(this).apply {
            text = "3. Start desktop mate"
            setOnClickListener {
                val storedUri = getSharedPreferences("vrm_mate", MODE_PRIVATE)
                    .getString("model_uri", null)
                when {
                    storedUri == null -> statusText?.text = "Pick a .vrm file first."
                    !Settings.canDrawOverlays(this@MainActivity) ->
                        statusText?.text = "Grant overlay permission first."
                    else -> {
                        if (Build.VERSION.SDK_INT >= 33) {
                            ActivityCompat.requestPermissions(
                                this@MainActivity,
                                arrayOf(android.Manifest.permission.POST_NOTIFICATIONS),
                                1001
                            )
                        }
                        val svcIntent = Intent(this@MainActivity, OverlayService::class.java)
                        svcIntent.putExtra("model_uri", storedUri)
                        startForegroundService(svcIntent)
                        statusText?.text = "Mate started — look for the floating bubble."
                    }
                }
            }
        })

        root.addView(Button(this).apply {
            text = "Stop desktop mate"
            setOnClickListener {
                stopService(Intent(this@MainActivity, OverlayService::class.java))
                statusText?.text = "Mate stopped."
            }
        })

        setContentView(root)
    }
}
