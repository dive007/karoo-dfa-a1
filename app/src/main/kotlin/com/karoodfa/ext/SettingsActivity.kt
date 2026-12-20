package com.karoodfa.ext

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.widget.*
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.*
import java.util.Locale

class SettingsActivity : Activity() {

    companion object {
        const val PREFS_NAME = "karoo_dfa_prefs"
        const val KEY_POLAR_ID = "polar_device_id"
        const val DEFAULT_POLAR_ID = ""
        private const val REQUEST_CODE_PERMS = 4201

        fun requiredPermissions(): Array<String> =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
            } else {
                arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
            }
    }

    private lateinit var permBanner: TextView
    private lateinit var liveBox: TextView
    private lateinit var h10Input: EditText
    private lateinit var statusLine: TextView
    private val uiScope = CoroutineScope(Dispatchers.Main + SupervisorJob())

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        DiagLogger.init(this)

        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val currentId = prefs.getString(KEY_POLAR_ID, DEFAULT_POLAR_ID) ?: DEFAULT_POLAR_ID

        val scroll = ScrollView(this).apply { setBackgroundColor(Color.parseColor("#F5F6F8")) }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(32, 24, 32, 32)
        }

        val header = TextView(this).apply {
            text = "Karoo DFA a1 v${BuildConfig.VERSION_NAME}"
            textSize = 20f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.parseColor("#2C3E6B"))
            setPadding(24, 24, 24, 24)
            gravity = Gravity.CENTER
        }
        root.addView(header)

        permBanner = TextView(this).apply {
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(20, 16, 20, 16)
            visibility = View.GONE
            setOnClickListener { openPermSettings() }
        }
        root.addView(permBanner)

        liveBox = TextView(this).apply {
            textSize = 14f
            setTextColor(Color.parseColor("#1E293B"))
            setBackgroundColor(Color.WHITE)
            setPadding(22, 18, 22, 18)
            text = "Waiting for Polar H10/H9..."
        }
        root.addView(spacer(12))
        root.addView(liveBox)

        root.addView(spacer(14))
        root.addView(TextView(this).apply {
            text = "Polar H10 / H9 BLE ID (empty = Auto-Scan)"
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#334155"))
        })

        h10Input = EditText(this).apply {
            setText(currentId)
            hint = "e.g. A1B2C3D4"
            setSingleLine(true)
            textSize = 15f
        }
        root.addView(h10Input)

        val btnRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val saveBtn = Button(this).apply {
            text = "Save"
            setOnClickListener {
                val id = h10Input.text.toString().trim().uppercase()
                prefs.edit().putString(KEY_POLAR_ID, id).apply()
                KarooDfaExtension.instance?.ensurePolarConnected(forceReconnect = true)
                statusLine.text = "Saved & reconnecting: ${id.ifEmpty { "Auto-Scan" }}"
            }
        }
        val resetBtn = Button(this).apply {
            text = "HRV Reset"
            setOnClickListener {
                KarooDfaExtension.instance?.hrv?.reset()
                statusLine.text = "2-minute HRV buffer cleared."
            }
        }
        val clearLogBtn = Button(this).apply {
            text = "Clear Log"
            setOnClickListener {
                DiagLogger.clear("Settings UI")
                statusLine.text = "ble_log.txt cleared."
            }
        }
        btnRow.addView(saveBtn)
        btnRow.addView(resetBtn)
        btnRow.addView(clearLogBtn)
        root.addView(btnRow)

        statusLine = TextView(this).apply {
            textSize = 12f
            setTextColor(Color.parseColor("#475569"))
            setPadding(0, 10, 0, 0)
            text = "Log file: /sdcard/Android/data/com.karoodfa.ext/files/ble_log.txt"
        }
        root.addView(statusLine)

        scroll.addView(root)
        setContentView(scroll)

        ensurePermissions()
        startLiveRefresh()
    }

    private fun startLiveRefresh() {
        uiScope.launch {
            while (isActive) {
                val ext = KarooDfaExtension.instance
                val polar = ext?.polar
                val hrv = ext?.hrv
                val a1 = if (hrv != null && !hrv.dfaAlpha1.isNaN()) String.format(Locale.US, "%.2f", hrv.dfaAlpha1) else "--"
                val rf = if (hrv != null && !hrv.respirationRate.isNaN()) String.format(Locale.US, "%.0f /min", hrv.respirationRate) else "--"
                val art = if (hrv != null) String.format(Locale.US, "%.1f %%", hrv.artifactPct) else "--"
                val rmssd = if (hrv != null && hrv.rmssd > 0) String.format(Locale.US, "%.0f ms", hrv.rmssd) else "--"
                val hr = polar?.lastHr ?: 0
                val bat = if ((polar?.h10Battery ?: -1) >= 0) "${polar?.h10Battery} %" else "--"
                val st = polar?.lastStatus ?: "Extension inactive (pair sensor in Karoo)"
                val fitInfo = if (ext?.fitActive == true) "active (${ext.fitRecordsWritten} s)" else "ready"
                val logKb = String.format(Locale.US, "%.1f KB", DiagLogger.logSizeKb())

                liveBox.text = buildString {
                    append("Status: $st\n")
                    append("HR: $hr bpm  |  Battery: $bat\n")
                    append("DFA a1: $a1  |  Resp Rate: $rf\n")
                    append("Artifacts: $art  |  RMSSD: $rmssd\n")
                    append("Window: ${hrv?.windowFillSec ?: 0}s (${hrv?.validBeatCount ?: 0} beats)\n")
                    append("FIT Writer: $fitInfo  |  Log: $logKb\n")
                    append("Last Warn/Err: ${DiagLogger.lastWarnOrError}")
                }
                delay(1500)
            }
        }
    }

    override fun onResume() {
        super.onResume()
        updatePermBanner()
    }

    override fun onDestroy() {
        uiScope.cancel()
        super.onDestroy()
    }

    private fun hasAllPermissions(): Boolean =
        requiredPermissions().all { ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED }

    private fun ensurePermissions() {
        if (!hasAllPermissions()) {
            ActivityCompat.requestPermissions(this, requiredPermissions(), REQUEST_CODE_PERMS)
        }
        updatePermBanner()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        updatePermBanner()
    }

    private fun updatePermBanner() {
        if (hasAllPermissions()) {
            permBanner.visibility = View.GONE
        } else {
            permBanner.visibility = View.VISIBLE
            permBanner.text = "Bluetooth permission missing - tap to enable"
            permBanner.setTextColor(Color.parseColor("#721C24"))
            permBanner.setBackgroundColor(Color.parseColor("#F8D7DA"))
        }
    }

    private fun openPermSettings() {
        runCatching {
            startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null)))
        }
    }

    private fun spacer(dp: Int): View = View(this).apply {
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            (dp * resources.displayMetrics.density).toInt()
        )
    }
}
