package com.nexora.mipu

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.text.InputType
import android.view.Gravity
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat

/**
 * Sleek Native Dark-Neon Control Center for Mipu AI 24/7 Background Voice Assistant
 * Designed for Realme C53 & Xiaomi Redmi Pad 2 9.7.
 */
class MainActivity : AppCompatActivity() {

    private lateinit var statusTv: TextView
    private lateinit var toggleBtn: Button
    private lateinit var batteryBtn: Button
    private lateinit var sensitiveBtn: Button
    private lateinit var unlimitedBtn: Button
    private lateinit var logTv: TextView
    private lateinit var logScroll: ScrollView
    private lateinit var textInput: EditText

    private val stateListener: () -> Unit = {
        runOnUiThread { refreshUi() }
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun roundedBg(colorHex: String, radiusDp: Int = 18, strokeHex: String? = null): GradientDrawable {
        return GradientDrawable().apply {
            setColor(Color.parseColor(colorHex))
            cornerRadius = dp(radiusDp).toFloat()
            if (strokeHex != null) setStroke(dp(1), Color.parseColor(strokeHex))
        }
    }

    private fun gradientBg(startHex: String, endHex: String, radiusDp: Int = 18): GradientDrawable {
        return GradientDrawable(
            GradientDrawable.Orientation.LEFT_RIGHT,
            intArrayOf(Color.parseColor(startHex), Color.parseColor(endHex))
        ).apply {
            cornerRadius = dp(radiusDp).toFloat()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#080A12"))
            setPadding(dp(16), dp(14), dp(16), dp(14))
        }

        // Header Card
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = roundedBg("#131826", 22, "#26314A")
            setPadding(dp(14), dp(14), dp(14), dp(14))
        }
        val avatar = ImageView(this).apply {
            setImageResource(R.drawable.ic_mipu_launcher)
            layoutParams = LinearLayout.LayoutParams(dp(58), dp(58)).apply { marginEnd = dp(12) }
        }
        val headerText = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        headerText.addView(TextView(this).apply {
            text = "🌸 Mipu AI — Chạy Ngầm 24/7"
            textSize = 18f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
        })
        headerText.addView(TextView(this).apply {
            text = "${Build.MANUFACTURER} ${Build.MODEL} • Độc lập hoàn toàn với PC"
            textSize = 12f
            setTextColor(Color.parseColor("#22D3EE"))
        })
        statusTv = TextView(this).apply {
            text = MipuStateBus.statusText
            textSize = 12.5f
            setTextColor(Color.parseColor("#CBD5E1"))
            setPadding(0, dp(4), 0, 0)
        }
        headerText.addView(statusTv)
        header.addView(avatar)
        header.addView(headerText)
        root.addView(header, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(12)
        })

        // Master 24/7 Background Start/Stop Button
        toggleBtn = Button(this).apply {
            text = "🎙️ BẬT MIPU CHẠY NGẦM 24/7"
            textSize = 14.5f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
            background = gradientBg("#7C5CFC", "#22D3EE", 20)
            setPadding(dp(16), dp(14), dp(16), dp(14))
            setOnClickListener { handleMasterToggle() }
        }
        root.addView(toggleBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(10)
        })

        // Quick Action Row 1: Wake Now + Sensitive + Unlimited
        val row1 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            weightSum = 3f
        }
        val wakeNowBtn = makeSmallBtn("✨ Nói ngay") {
            if (!hasMicPermission()) {
                requestNeededPermissions()
            } else {
                val i = Intent(this, MipuBackgroundService::class.java).setAction(MipuBackgroundService.ACTION_WAKE_NOW)
                ContextCompat.startForegroundService(this, i)
            }
        }
        sensitiveBtn = makeSmallBtn("👂 Giọng nhỏ: BẬT") {
            MipuStateBus.ultraSensitive = !MipuStateBus.ultraSensitive
            refreshUi()
            Toast.makeText(
                this,
                if (MipuStateBus.ultraSensitive) "Đã bật chế độ nghe siêu nhạy giọng nói nhỏ!" else "Đã về độ nhạy tiêu chuẩn",
                Toast.LENGTH_SHORT
            ).show()
        }
        unlimitedBtn = makeSmallBtn("♾️ Liên tục: 3p") {
            MipuStateBus.alwaysChatMode = !MipuStateBus.alwaysChatMode
            refreshUi()
            Toast.makeText(
                this,
                if (MipuStateBus.alwaysChatMode) "Đã bật giao tiếp liên tục KHÔNG GIỚI HẠN!" else "Trở về chế độ liên tục 3 phút",
                Toast.LENGTH_SHORT
            ).show()
        }
        row1.addView(wakeNowBtn, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(6) })
        row1.addView(sensitiveBtn, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(6) })
        row1.addView(unlimitedBtn, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        root.addView(row1, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(8)
        })

        // Background Optimization Row 2 (Crucial for Realme C53 & Xiaomi Redmi Pad 2 9.7!)
        val row2 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            weightSum = 2f
        }
        batteryBtn = makeSmallBtn("🔋 Tắt tiết kiệm pin") { requestIgnoreBatteryOptimization() }
        val autostartBtn = makeSmallBtn("🚀 Tự chạy (Realme/Xiaomi)") { openAutostartSettings() }
        row2.addView(batteryBtn, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(6) })
        row2.addView(autostartBtn, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        root.addView(row2, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(10)
        })

        // Live Mipu Activity Log Box
        val logContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedBg("#101422", 20, "#232C44")
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }
        logContainer.addView(TextView(this).apply {
            text = "NHẬT KÝ HOẠT ĐỘNG MIPU (THỜI GIAN THỰC)"
            textSize = 10.5f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#67E8F9"))
            setPadding(0, 0, 0, dp(6))
        })
        logScroll = ScrollView(this)
        logTv = TextView(this).apply {
            text = MipuStateBus.getLogsText()
            textSize = 12.5f
            setTextColor(Color.parseColor("#E2E8F0"))
            setLineSpacing(dp(3).toFloat(), 1f)
        }
        logScroll.addView(logTv)
        logContainer.addView(logScroll, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        root.addView(logContainer, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f).apply {
            bottomMargin = dp(10)
        })

        // Bottom Text Chat Bar
        val inputRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        textInput = EditText(this).apply {
            hint = "Nhắn hoặc thử: Mở Zalo, Bật đèn pin, Mấy giờ..."
            setHintTextColor(Color.parseColor("#64748B"))
            setTextColor(Color.WHITE)
            textSize = 13.5f
            inputType = InputType.TYPE_CLASS_TEXT
            background = roundedBg("#161C2E", 20, "#2A3550")
            setPadding(dp(14), dp(10), dp(14), dp(10))
        }
        val sendBtn = Button(this).apply {
            text = "➤"
            textSize = 16f
            setTextColor(Color.WHITE)
            background = gradientBg("#7C5CFC", "#22D3EE", 20)
            setOnClickListener {
                val q = textInput.text.toString().trim()
                if (q.isNotEmpty()) {
                    textInput.setText("")
                    if (!hasMicPermission()) {
                        requestNeededPermissions()
                    } else {
                        val i = Intent(this@MainActivity, MipuBackgroundService::class.java).apply {
                            action = MipuBackgroundService.ACTION_TEXT_QUERY
                            putExtra(MipuBackgroundService.EXTRA_TEXT, q)
                        }
                        ContextCompat.startForegroundService(this@MainActivity, i)
                    }
                }
            }
        }
        inputRow.addView(textInput, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(8) })
        inputRow.addView(sendBtn, LinearLayout.LayoutParams(dp(48), dp(44)))
        root.addView(inputRow, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))

        setContentView(root)
        MipuStateBus.addListener(stateListener)
        refreshUi()
    }

    private fun makeSmallBtn(label: String, onClick: () -> Unit): Button {
        return Button(this).apply {
            text = label
            textSize = 11.5f
            isAllCaps = false
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#E2E8F0"))
            background = roundedBg("#161C2E", 14, "#2A3550")
            setPadding(dp(8), dp(10), dp(8), dp(10))
            setOnClickListener { onClick() }
        }
    }

    private fun hasMicPermission(): Boolean {
        return ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
    }

    private fun requestNeededPermissions() {
        val perms = ArrayList<String>()
        if (!hasMicPermission()) perms.add(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            perms.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (perms.isNotEmpty()) {
            ActivityCompat.requestPermissions(this, perms.toTypedArray(), 1001)
        }
    }

    private fun handleMasterToggle() {
        if (MipuStateBus.isRunning) {
            val stopIntent = Intent(this, MipuBackgroundService::class.java).setAction(MipuBackgroundService.ACTION_STOP)
            startService(stopIntent)
        } else {
            if (!hasMicPermission()) {
                requestNeededPermissions()
                Toast.makeText(this, "Vui lòng cấp quyền Micro để Mipu chạy ngầm 24/7!", Toast.LENGTH_LONG).show()
                return
            }
            val startIntent = Intent(this, MipuBackgroundService::class.java).setAction(MipuBackgroundService.ACTION_START)
            ContextCompat.startForegroundService(this, startIntent)
        }
    }

    private fun requestIgnoreBatteryOptimization() {
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            if (pm.isIgnoringBatteryOptimizations(packageName)) {
                Toast.makeText(this, "✅ Đã tắt giới hạn pin cho Mipu rồi!", Toast.LENGTH_SHORT).show()
                return
            }
            val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                data = Uri.parse("package:$packageName")
            }
            startActivity(intent)
        } catch (_: Exception) {
            openAppDetailsSettings()
        }
    }

    private fun openAutostartSettings() {
        // Tailored OEM Autostart / Background Launch intents for Xiaomi HyperOS/MIUI & Realme UI/ColorOS!
        val oemIntents = listOf(
            Intent().setComponent(ComponentName("com.miui.securitycenter", "com.miui.permcenter.autostart.AutoStartManagementActivity")),
            Intent().setComponent(ComponentName("com.coloros.safecenter", "com.coloros.safecenter.permission.startup.StartupAppListActivity")),
            Intent().setComponent(ComponentName("com.oplus.safecenter", "com.oplus.safecenter.permission.startup.StartupAppListActivity")),
            Intent().setComponent(ComponentName("com.coloros.safecenter", "com.coloros.safecenter.startupapp.StartupAppListActivity"))
        )
        for (i in oemIntents) {
            try {
                startActivity(i)
                Toast.makeText(this, "Hãy bật cho phép Tự khởi động / Chạy ngầm cho Mipu AI!", Toast.LENGTH_LONG).show()
                return
            } catch (_: Exception) {}
        }
        openAppDetailsSettings()
    }

    private fun openAppDetailsSettings() {
        try {
            val i = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                data = Uri.parse("package:$packageName")
            }
            startActivity(i)
            Toast.makeText(this, "Vào mục Pin → chọn Không hạn chế (Unrestricted) cho Mipu AI nhé!", Toast.LENGTH_LONG).show()
        } catch (_: Exception) {}
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 1001 && hasMicPermission()) {
            val startIntent = Intent(this, MipuBackgroundService::class.java).setAction(MipuBackgroundService.ACTION_START)
            ContextCompat.startForegroundService(this, startIntent)
        }
    }

    private fun refreshUi() {
        statusTv.text = MipuStateBus.statusText
        if (MipuStateBus.isRunning) {
            toggleBtn.text = "⏹️ ĐANG CHẠY NGẦM 24/7 (BẤM ĐỂ TẠM DỪNG)"
            toggleBtn.background = gradientBg("#059669", "#0891B2", 20)
        } else {
            toggleBtn.text = "🎙️ BẬT MIPU CHẠY NGẦM 24/7"
            toggleBtn.background = gradientBg("#7C5CFC", "#22D3EE", 20)
        }
        sensitiveBtn.text = if (MipuStateBus.ultraSensitive) "👂 Giọng nhỏ: BẬT" else "👂 Giọng nhỏ: THƯỜNG"
        unlimitedBtn.text = if (MipuStateBus.alwaysChatMode) "♾️ Liên tục: MÃI" else "♾️ Liên tục: 3p"
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        batteryBtn.text = if (pm.isIgnoringBatteryOptimizations(packageName)) "✅ Pin: Không giới hạn" else "🔋 Tắt tiết kiệm pin"
        logTv.text = MipuStateBus.getLogsText()
        logScroll.post { logScroll.fullScroll(ScrollView.FOCUS_DOWN) }
    }

    override fun onResume() {
        super.onResume()
        refreshUi()
    }

    override fun onDestroy() {
        MipuStateBus.removeListener(stateListener)
        super.onDestroy()
    }
}
