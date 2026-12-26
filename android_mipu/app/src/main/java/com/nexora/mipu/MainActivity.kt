package com.nexora.mipu

import android.Manifest
import android.content.ComponentName
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.PowerManager
import android.provider.MediaStore
import android.provider.Settings
import android.util.Base64
import android.view.View
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.Gravity
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat

/**
 * Native Dark-Neon Control Center for Mipu AI 24/7 Background Voice Assistant
 * with integrated Live Microphone VU Meter, Speakerphone Controls, Volume Slider & Hardware Self-Tests.
 * Designed for Realme C53 & Xiaomi Redmi Pad 2 9.7.
 */
class MainActivity : AppCompatActivity() {

    private lateinit var statusTv: TextView
    private lateinit var locationWeatherTv: TextView
    private lateinit var audioRouteTv: TextView
    private lateinit var micMeterBar: ProgressBar
    private lateinit var micLevelTv: TextView
    private lateinit var volLabelTv: TextView
    private lateinit var volSeekBar: SeekBar
    private lateinit var toggleBtn: Button
    private lateinit var autoPermWizardBtn: Button
    private lateinit var modeBannerBtn: Button
    private lateinit var speakerRouteBtn: Button
    private lateinit var overlayBtn: Button
    private lateinit var callPermBtn: Button
    private lateinit var batteryBtn: Button
    private lateinit var directKeyBtn: Button
    private lateinit var sensitiveBtn: Button
    private lateinit var unlimitedBtn: Button
    private lateinit var alarmStatusTv: TextView
    private lateinit var alarmDismissNotifBtn: Button
    private lateinit var alarmStopAwakeBtn: Button
    private lateinit var appCountTv: TextView
    private lateinit var logTv: TextView
    private lateinit var logScroll: ScrollView
    private lateinit var textInput: EditText
    private lateinit var appLauncher: MipuAppLauncher
    private lateinit var alarmMgr: MipuAlarmManager
    private lateinit var contactCaller: MipuContactCaller
    private lateinit var locationWeather: MipuLocationWeather

    private val stateListener: () -> Unit = {
        runOnUiThread { refreshUi() }
    }
    private val levelListener: (Int) -> Unit = { lvl ->
        runOnUiThread {
            micMeterBar.progress = lvl
            micLevelTv.text = if (lvl > 0) "$lvl%" else "Im lặng"
        }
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
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        }

        val audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        appLauncher = MipuAppLauncher(this)
        alarmMgr = MipuAlarmManager(this)
        contactCaller = MipuContactCaller(this)
        locationWeather = MipuLocationWeather(this)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#080A12"))
            setPadding(dp(14), dp(12), dp(14), dp(12))
        }

        // 1. Header Card
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = roundedBg("#131826", 20, "#26314A")
            setPadding(dp(12), dp(12), dp(12), dp(12))
        }
        val avatar = ImageView(this).apply {
            setImageResource(R.drawable.ic_mipu_launcher)
            layoutParams = LinearLayout.LayoutParams(dp(54), dp(54)).apply { marginEnd = dp(12) }
        }
        val headerText = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        headerText.addView(TextView(this).apply {
            text = "🌸 Mipu AI — Micro & Loa 24/7"
            textSize = 17f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
        })
        headerText.addView(TextView(this).apply {
            text = "${Build.MANUFACTURER} ${Build.MODEL} • Chạy ngầm độc lập"
            textSize = 11.5f
            setTextColor(Color.parseColor("#22D3EE"))
        })
        statusTv = TextView(this).apply {
            text = MipuStateBus.statusText
            textSize = 12f
            setTextColor(Color.parseColor("#CBD5E1"))
            setPadding(0, dp(3), 0, 0)
        }
        headerText.addView(statusTv)
        header.addView(avatar)
        header.addView(headerText)
        root.addView(header, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(8)
        })

        // 1.5 Live GPS Location & Real-Time Weather Banner + 1-Tap Refresh
        val locCard = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = roundedBg("#0F1A2C", 16, "#1E40AF")
            setPadding(dp(11), dp(8), dp(10), dp(8))
        }
        locationWeatherTv = TextView(this).apply {
            text = "${MipuStateBus.currentLocationText}\n${MipuStateBus.currentWeatherText}"
            textSize = 11.5f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#BAE6FD"))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val refreshLocBtn = makeSmallBtn("🔄 Vị trí") { refreshLiveLocationNow() }
        locCard.addView(locationWeatherTv)
        locCard.addView(refreshLocBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        root.addView(locCard, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(8)
        })

        // 2. Master 24/7 Background Start/Stop Button + 1-Tap Full Auto-Open Permission Wizard!
        toggleBtn = Button(this).apply {
            text = "🎙️ BẬT MIPU CHẠY NGẦM 24/7"
            textSize = 14f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
            background = gradientBg("#7C5CFC", "#22D3EE", 18)
            setPadding(dp(14), dp(12), dp(14), dp(12))
            setOnClickListener { handleMasterToggle() }
        }
        root.addView(toggleBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(6)
        })

        autoPermWizardBtn = Button(this).apply {
            text = "⚡ CẤP ĐỦ QUYỀN MỞ APP TỰ ĐỘNG (1 LẦN)"
            textSize = 12.5f
            isAllCaps = false
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
            background = gradientBg("#D97706", "#EA580C", 16)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            setOnClickListener { runAutoPermissionWizard() }
        }
        root.addView(autoPermWizardBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(6)
        })

        // Live Mode Action Pill (Meeting Recorder Stop+Summarize / Sleep Sound Stop / Active Voice Game)
        modeBannerBtn = Button(this).apply {
            visibility = View.GONE
            textSize = 12f
            isAllCaps = false
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
            background = gradientBg("#DC2626", "#991B1B", 14)
            setPadding(dp(12), dp(8), dp(12), dp(8))
            setOnClickListener {
                when {
                    MipuStateBus.meetingRecording -> {
                        startService(Intent(this@MainActivity, MipuBackgroundService::class.java).setAction(MipuBackgroundService.ACTION_STOP_MEETING_SUMMARY))
                        Toast.makeText(this@MainActivity, "Đang dừng ghi âm & tóm tắt AI...", Toast.LENGTH_SHORT).show()
                    }
                    MipuStateBus.sleepSoundText.isNotEmpty() -> {
                        startService(Intent(this@MainActivity, MipuBackgroundService::class.java).setAction(MipuBackgroundService.ACTION_STOP_SLEEP_SOUND))
                    }
                    MipuStateBus.activeGameText.isNotEmpty() -> {
                        val i = Intent(this@MainActivity, MipuBackgroundService::class.java).apply {
                            action = MipuBackgroundService.ACTION_TEXT_QUERY
                            putExtra(MipuBackgroundService.EXTRA_TEXT, "Dừng chơi")
                        }
                        startService(i)
                    }
                }
            }
        }
        root.addView(modeBannerBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(8)
        })

        // 3. Dedicated Phone Microphone & Speaker Hardware Control Card!
        val audioCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedBg("#121728", 18, "#1E3A5F")
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }
        val audioHeader = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        audioRouteTv = TextView(this).apply {
            text = MipuStateBus.audioDeviceInfo
            textSize = 12f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#67E8F9"))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        micLevelTv = TextView(this).apply {
            text = "Im lặng"
            textSize = 11f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#34D399"))
        }
        audioHeader.addView(audioRouteTv)
        audioHeader.addView(micLevelTv)
        audioCard.addView(audioHeader, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(6)
        })

        // Live Mic VU Level Bar
        micMeterBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progress = 0
            progressTintList = ColorStateList.valueOf(Color.parseColor("#22D3EE"))
            progressBackgroundTintList = ColorStateList.valueOf(Color.parseColor("#1E293B"))
        }
        audioCard.addView(micMeterBar, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(8)).apply {
            bottomMargin = dp(8)
        })

        // Speaker Volume Slider synced with Phone Media Speaker
        val volRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val maxVol = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
        val curVol = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
        volLabelTv = TextView(this).apply {
            text = "🔊 Loa: ${(curVol * 100) / maxVol}%"
            textSize = 11.5f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#E2E8F0"))
            layoutParams = LinearLayout.LayoutParams(dp(86), LinearLayout.LayoutParams.WRAP_CONTENT)
        }
        volSeekBar = SeekBar(this).apply {
            max = maxVol
            progress = curVol
            progressTintList = ColorStateList.valueOf(Color.parseColor("#7C5CFC"))
            thumbTintList = ColorStateList.valueOf(Color.parseColor("#22D3EE"))
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                    volLabelTv.text = "🔊 Loa: ${(p * 100) / maxVol}%"
                    if (fromUser) {
                        audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, p, 0)
                    }
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        }
        volRow.addView(volLabelTv)
        volRow.addView(volSeekBar, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        audioCard.addView(volRow, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(8)
        })

        // Mic & Speaker Test + Routing Buttons
        val audioBtnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            weightSum = 3f
        }
        val testSpeakerBtn = makeSmallBtn("🔊 Thử Loa") {
            val i = Intent(this, MipuBackgroundService::class.java).setAction(MipuBackgroundService.ACTION_TEST_SPEAKER)
            startService(i)
        }
        val testMicBtn = makeSmallBtn("🎙️ Thử Mic+Loa") {
            if (!hasMicPermission()) {
                requestNeededPermissions()
            } else {
                val i = Intent(this, MipuBackgroundService::class.java).setAction(MipuBackgroundService.ACTION_TEST_MIC)
                startService(i)
            }
        }
        speakerRouteBtn = makeSmallBtn("📢 Loa ngoài: BẬT") {
            MipuStateBus.forceSpeakerphone = !MipuStateBus.forceSpeakerphone
            refreshUi()
            Toast.makeText(
                this,
                if (MipuStateBus.forceSpeakerphone) "Ưu tiên phát ra Loa ngoài điện thoại!" else "Tự động theo Tai nghe / Bluetooth",
                Toast.LENGTH_SHORT
            ).show()
        }
        audioBtnRow.addView(testSpeakerBtn, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(5) })
        audioBtnRow.addView(testMicBtn, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(5) })
        audioBtnRow.addView(speakerRouteBtn, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        audioCard.addView(audioBtnRow)
        root.addView(audioCard, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(8)
        })

        // 4. Quick Voice Modes Row
        val row1 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            weightSum = 3f
        }
        val wakeNowBtn = makeSmallBtn("✨ Nói ngay") {
            if (!hasMicPermission()) requestNeededPermissions()
            else ContextCompat.startForegroundService(this, Intent(this, MipuBackgroundService::class.java).setAction(MipuBackgroundService.ACTION_WAKE_NOW))
        }
        sensitiveBtn = makeSmallBtn("👂 Giọng nhỏ: BẬT") {
            MipuStateBus.ultraSensitive = !MipuStateBus.ultraSensitive
            refreshUi()
        }
        unlimitedBtn = makeSmallBtn("♾️ Liên tục: 3p") {
            MipuStateBus.alwaysChatMode = !MipuStateBus.alwaysChatMode
            refreshUi()
        }
        row1.addView(wakeNowBtn, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(5) })
        row1.addView(sensitiveBtn, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(5) })
        row1.addView(unlimitedBtn, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        root.addView(row1, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(6)
        })

        // 5. Realme / Xiaomi Background Keep-Alive, Overlay, Contacts/Call & Zero-Server Key Row
        val row2 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            weightSum = 4f
        }
        overlayBtn = makeSmallBtn("🪟 Mở App ngầm") { requestOverlayPermission() }
        callPermBtn = makeSmallBtn("📞 Gọi & Danh bạ") { requestCallAndContactsPermissions() }
        batteryBtn = makeSmallBtn("🔋 Pin") { requestIgnoreBatteryOptimization() }
        directKeyBtn = makeSmallBtn("🔑 0-Server") { showDirectKeyDialog() }
        row2.addView(overlayBtn, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(3) })
        row2.addView(callPermBtn, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(3) })
        row2.addView(batteryBtn, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(3) })
        row2.addView(directKeyBtn, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        root.addView(row2, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(5)
        })
        val autostartRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val autostartBtn = makeSmallBtn("🚀 Cài đặt Tự chạy & Cửa sổ nền (Realme / Xiaomi)") { openAutostartSettings() }
        autostartRow.addView(autostartBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        root.addView(autostartRow, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(6)
        })

        // 5.2 Smart Wake-Up Alarm Control Card!
        val alarmCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedBg("#181326", 16, "#4C1D95")
            setPadding(dp(10), dp(8), dp(10), dp(8))
        }
        alarmStatusTv = TextView(this).apply {
            text = "⏰ Báo thức thông minh: ${MipuStateBus.nextAlarmText}"
            textSize = 11.5f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#FDE68A"))
            setPadding(0, 0, 0, dp(5))
        }
        alarmCard.addView(alarmStatusTv)
        val alarmRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            weightSum = 3f
        }
        val testAlarmBtn = makeSmallBtn("⏰ Thử 10 giây") {
            if (!hasMicPermission()) {
                requestNeededPermissions()
            } else {
                ContextCompat.startForegroundService(
                    this,
                    Intent(this, MipuBackgroundService::class.java).setAction(MipuBackgroundService.ACTION_TEST_ALARM_10S)
                )
                Toast.makeText(this, "⏰ Đã hẹn báo thức thử sau 10 giây! Đợi chuông reo rồi vuốt tắt thông báo nhé!", Toast.LENGTH_LONG).show()
            }
        }
        alarmDismissNotifBtn = makeSmallBtn("🔕 Tắt thông báo") {
            startService(Intent(this, MipuBackgroundService::class.java).setAction(MipuBackgroundService.ACTION_ALARM_NOTIF_DISMISSED))
        }
        alarmStopAwakeBtn = makeSmallBtn("✅ Dậy rồi / Hủy") {
            if (MipuStateBus.isAlarmActive) {
                startService(Intent(this, MipuBackgroundService::class.java).setAction(MipuBackgroundService.ACTION_ALARM_STOP_AWAKE))
            } else {
                startService(Intent(this, MipuBackgroundService::class.java).setAction(MipuBackgroundService.ACTION_CANCEL_ALARM))
                Toast.makeText(this, "Đã hủy lịch báo thức!", Toast.LENGTH_SHORT).show()
            }
        }
        alarmRow.addView(testAlarmBtn, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(4) })
        alarmRow.addView(alarmDismissNotifBtn, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(4) })
        alarmRow.addView(alarmStopAwakeBtn, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        alarmCard.addView(alarmRow)
        root.addView(alarmCard, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(6)
        })

        // 5.5 Quick Phone App Launcher Test Bar (shows 100% of installed Android apps + Searchable Full App List!)
        val quickAppsBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedBg("#111626", 16, "#24304C")
            setPadding(dp(10), dp(7), dp(10), dp(8))
        }
        val appHeaderRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        appCountTv = TextView(this).apply {
            text = "📱 Đang quét toàn bộ ứng dụng trên máy..."
            textSize = 11f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#A78BFA"))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val allAppsBtn = makeSmallBtn("📋 Xem tất cả App") { showAllInstalledAppsDialog() }
        appHeaderRow.addView(appCountTv)
        appHeaderRow.addView(allAppsBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        quickAppsBox.addView(appHeaderRow, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(5)
        })
        val quickRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            weightSum = 5f
        }
        listOf("Zalo" to "💬 Zalo", "TikTok" to "🎵 TikTok", "YouTube" to "▶️ YT", "Facebook" to "📘 FB", "Camera" to "📸 Cam").forEachIndexed { idx, (target, label) ->
            val b = makeSmallBtn(label) {
                val res = appLauncher.launchApp(target)
                if (!res.opened) {
                    Toast.makeText(this, "Không tìm thấy $target trên máy", Toast.LENGTH_SHORT).show()
                }
            }
            quickRow.addView(b, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                if (idx < 4) marginEnd = dp(4)
            })
        }
        quickAppsBox.addView(quickRow)
        root.addView(quickAppsBox, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(8)
        })
        refreshInstalledAppCount()

        // 6. Live Mipu Activity Log Box
        val logContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedBg("#101422", 18, "#232C44")
            setPadding(dp(12), dp(8), dp(12), dp(8))
        }
        logContainer.addView(TextView(this).apply {
            text = "NHẬT KÝ MICRO & LOA MIPU (THỜI GIAN THỰC)"
            textSize = 10f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#67E8F9"))
            setPadding(0, 0, 0, dp(4))
        })
        logScroll = ScrollView(this)
        logTv = TextView(this).apply {
            text = MipuStateBus.getLogsText()
            textSize = 12f
            setTextColor(Color.parseColor("#E2E8F0"))
            setLineSpacing(dp(2).toFloat(), 1f)
        }
        logScroll.addView(logTv)
        logContainer.addView(logScroll, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        root.addView(logContainer, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f).apply {
            bottomMargin = dp(8)
        })

        // 7. Bottom Text Chat Bar
        val inputRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        textInput = EditText(this).apply {
            hint = "Nhắn hoặc thử: Mở Zalo, Bật đèn pin, Tăng âm lượng..."
            setHintTextColor(Color.parseColor("#64748B"))
            setTextColor(Color.WHITE)
            textSize = 13f
            inputType = InputType.TYPE_CLASS_TEXT
            background = roundedBg("#161C2E", 18, "#2A3550")
            setPadding(dp(12), dp(9), dp(12), dp(9))
        }
        val sendBtn = Button(this).apply {
            text = "➤"
            textSize = 16f
            setTextColor(Color.WHITE)
            background = gradientBg("#7C5CFC", "#22D3EE", 18)
            setOnClickListener {
                val q = textInput.text.toString().trim()
                if (q.isNotEmpty()) {
                    textInput.setText("")
                    if (!hasMicPermission()) requestNeededPermissions()
                    else {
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
        inputRow.addView(sendBtn, LinearLayout.LayoutParams(dp(46), dp(42)))
        root.addView(inputRow, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))

        setContentView(root)
        MipuStateBus.addListener(stateListener)
        MipuStateBus.addLevelListener(levelListener)
        refreshUi()
        refreshLiveLocationNow(silent = true)
    }

    private fun refreshLiveLocationNow(silent: Boolean = false) {
        if (!silent) {
            if (!locationWeather.isDeviceLocationEnabled()) {
                try {
                    startActivity(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS))
                    Toast.makeText(this, "Hãy bật công tắc Vị trí (GPS) để Mipu định vị chính xác từng con đường nhé!", Toast.LENGTH_LONG).show()
                } catch (_: Exception) {}
                return
            }
            MipuStateBus.currentLocationText = "📍 Đang dò sóng GPS chính xác..."
            refreshUi()
        }
        Thread {
            val (loc, wx) = locationWeather.refreshLocationAndWeather(forceLocation = true, preferGpsOverPin = !silent)
            runOnUiThread {
                refreshUi()
                if (!silent) {
                    val msg = if (loc != null && wx != null) {
                        "📍 ${loc.displayAddress} (${loc.source}) • ${wx.tempDisplay}°C ${wx.descriptionVi}"
                    } else if (loc != null) {
                        "📍 Đã cập nhật: ${loc.displayAddress}"
                    } else {
                        "Hãy cấp quyền Vị trí GPS và bật Vị trí trên máy để Mipu định vị chính xác nhé!"
                    }
                    Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
                }
            }
        }.start()
    }

    /** One-tap guided wizard: grants ALL missing permissions in exact order so Mipu opens apps 100% automatically! */
    private fun runAutoPermissionWizard() {
        // Step 1: Request ALL Android runtime permissions together in ONE prompt chain
        val missingRuntime = ArrayList<String>()
        if (!hasMicPermission()) missingRuntime.add(Manifest.permission.RECORD_AUDIO)
        if (!locationWeather.hasLocationPermission()) {
            missingRuntime.add(Manifest.permission.ACCESS_FINE_LOCATION)
            missingRuntime.add(Manifest.permission.ACCESS_COARSE_LOCATION)
        }
        if (!contactCaller.hasContactsPermission()) missingRuntime.add(Manifest.permission.READ_CONTACTS)
        if (!contactCaller.hasCallPermission()) missingRuntime.add(Manifest.permission.CALL_PHONE)
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            missingRuntime.add(Manifest.permission.CAMERA)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            missingRuntime.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (missingRuntime.isNotEmpty()) {
            ActivityCompat.requestPermissions(this, missingRuntime.toTypedArray(), 1003)
            return
        }

        // Step 1.5: Background Location ("Cho phép mọi lúc") on Android 10+ so GPS auto-updates whenever user moves!
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
            locationWeather.hasLocationPermission() &&
            !locationWeather.hasBackgroundLocationPermission()
        ) {
            Toast.makeText(
                this,
                "Hãy chọn 'Luôn cho phép' (Allow all the time) cho Vị trí để mỗi lần bạn đi tới đâu Mipu tự cập nhật vị trí & nhiệt độ ngay!",
                Toast.LENGTH_LONG
            ).show()
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.ACCESS_BACKGROUND_LOCATION), 1004)
            return
        }

        // Step 2: SYSTEM_ALERT_WINDOW (Display over other apps -> required to open apps from background!)
        val hasOverlay = try { Settings.canDrawOverlays(this) } catch (_: Exception) { true }
        if (!hasOverlay) {
            requestOverlayPermission()
            return
        }

        // Step 3: Battery Optimization Exemption (keeps Mipu running 24/7 on Realme & Xiaomi!)
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        if (!pm.isIgnoringBatteryOptimizations(packageName)) {
            requestIgnoreBatteryOptimization()
            return
        }

        // Step 4: Accessibility Service (Mipu Auto-Open -> Messenger/Zalo/FB/IG/TikTok + Screen Vision + Home/Lock!)
        if (!MipuAutoOpenService.isRunning()) {
            try {
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                Toast.makeText(
                    this,
                    "Bước 4: Chọn 'Ứng dụng đã tải xuống' -> bật 'Mipu AI — Mở Ứng Dụng Tự Động' để tự nhắn tin, thả tim, bình luận & nhìn màn hình!",
                    Toast.LENGTH_LONG
                ).show()
            } catch (_: Exception) {}
            return
        }

        // Step 5: Notification Listener (Auto-read & voice-reply Zalo, Messenger & SMS!)
        if (!MipuNotificationListenerService.isConnected()) {
            try {
                startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
                Toast.makeText(
                    this,
                    "Bước 5: Bật 'Mipu AI — Tự Đọc & Trả Lời Tin Nhắn' để tự đọc Zalo/Messenger/SMS đến và nhắn lại bằng giọng nói!",
                    Toast.LENGTH_LONG
                ).show()
            } catch (_: Exception) {}
            return
        }

        // Step 6: Write Settings (Screen Brightness control!)
        val canWrite = try { Settings.System.canWrite(this) } catch (_: Exception) { true }
        if (!canWrite) {
            try {
                startActivity(Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS, Uri.parse("package:$packageName")))
                Toast.makeText(this, "Bước cuối: Bật 'Cho phép sửa đổi cài đặt hệ thống' để Mipu tự chỉnh độ sáng màn hình!", Toast.LENGTH_LONG).show()
            } catch (_: Exception) {}
            return
        }

        Toast.makeText(this, "✅ Tuyệt vời! Mipu Jarvis v3.0 đã có ĐỦ 100% quyền tự động!", Toast.LENGTH_LONG).show()
    }

    private fun makeSmallBtn(label: String, onClick: () -> Unit): Button {
        return Button(this).apply {
            text = label
            textSize = 11f
            isAllCaps = false
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#E2E8F0"))
            background = roundedBg("#161C2E", 13, "#2A3550")
            setPadding(dp(6), dp(9), dp(6), dp(9))
            setOnClickListener { onClick() }
        }
    }

    private fun hasMicPermission(): Boolean {
        return ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
    }

    private fun requestCallAndContactsPermissions() {
        val needed = ArrayList<String>()
        if (!contactCaller.hasContactsPermission()) needed.add(Manifest.permission.READ_CONTACTS)
        if (!contactCaller.hasCallPermission()) needed.add(Manifest.permission.CALL_PHONE)
        if (needed.isEmpty()) {
            val cnt = contactCaller.loadContacts(true).size
            Toast.makeText(this, "✅ Đã bật quyền Gọi điện tự động & Danh bạ ($cnt liên hệ)! Nói \"Gọi cho [tên]\" để gọi ngay!", Toast.LENGTH_LONG).show()
            refreshUi()
        } else {
            ActivityCompat.requestPermissions(this, needed.toTypedArray(), 1002)
        }
    }

    private fun requestNeededPermissions() {
        val perms = ArrayList<String>()
        if (!hasMicPermission()) perms.add(Manifest.permission.RECORD_AUDIO)
        if (!locationWeather.hasLocationPermission()) {
            perms.add(Manifest.permission.ACCESS_FINE_LOCATION)
            perms.add(Manifest.permission.ACCESS_COARSE_LOCATION)
        }
        if (!contactCaller.hasContactsPermission()) perms.add(Manifest.permission.READ_CONTACTS)
        if (!contactCaller.hasCallPermission()) perms.add(Manifest.permission.CALL_PHONE)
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
            startService(Intent(this, MipuBackgroundService::class.java).setAction(MipuBackgroundService.ACTION_STOP))
        } else {
            if (!hasMicPermission()) {
                requestNeededPermissions()
                Toast.makeText(this, "Vui lòng cấp quyền Micro để Mipu chạy ngầm 24/7!", Toast.LENGTH_LONG).show()
                return
            }
            ContextCompat.startForegroundService(this, Intent(this, MipuBackgroundService::class.java).setAction(MipuBackgroundService.ACTION_START))
        }
    }

    private fun refreshInstalledAppCount() {
        Thread {
            val apps = appLauncher.getAllInstalledApps(force = true)
            runOnUiThread {
                appCountTv.text = "📱 Đã nhận diện ${apps.size} ứng dụng trên máy!"
            }
        }.start()
    }

    private fun showAllInstalledAppsDialog() {
        val allApps = appLauncher.getAllInstalledApps(force = true)
        var filtered = allApps.toMutableList()

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(8))
        }
        val searchBox = EditText(this).apply {
            hint = "Tìm trong ${allApps.size} ứng dụng (VD: Zalo, Bank, Game...)"
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }
        val listView = ListView(this)
        val adapter = ArrayAdapter(this, android.R.layout.simple_list_item_1, filtered.map { "${it.label}  (${it.packageName})" }.toMutableList())
        listView.adapter = adapter

        searchBox.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                val q = appLauncher.stripAccents(s?.toString() ?: "")
                val qc = q.replace(" ", "")
                filtered = if (q.isEmpty()) {
                    allApps.toMutableList()
                } else {
                    allApps.filter {
                        it.norm.contains(q) || it.compact.contains(qc) || it.packageName.lowercase().contains(qc)
                    }.toMutableList()
                }
                adapter.clear()
                adapter.addAll(filtered.map { "${it.label}  (${it.packageName})" })
                adapter.notifyDataSetChanged()
            }
        })

        container.addView(searchBox, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(8)
        })
        container.addView(listView, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(360)))

        val dialog = AlertDialog.Builder(this)
            .setTitle("📱 Tất cả ${allApps.size} ứng dụng Mipu mở được")
            .setView(container)
            .setNegativeButton("Đóng", null)
            .create()

        listView.setOnItemClickListener { _, _, position, _ ->
            val picked = filtered.getOrNull(position) ?: return@setOnItemClickListener
            dialog.dismiss()
            val res = appLauncher.launchInstalledDirectly(picked)
            if (!res.opened) {
                Toast.makeText(this, "Không mở được ${picked.label}", Toast.LENGTH_SHORT).show()
            }
        }
        dialog.show()
    }

    private fun showDirectKeyDialog() {
        val prefs = getSharedPreferences(MipuBackgroundService.PREFS_NAME, Context.MODE_PRIVATE)
        val existing = prefs.getString(MipuBrain.PREF_DIRECT_GEMINI_KEY, "") ?: ""
        val input = EditText(this).apply {
            hint = "Dán Gemini API Key (tùy chọn — giúp chạy không cần cả server Cloud!)"
            setText(existing)
            setPadding(dp(16), dp(12), dp(16), dp(12))
        }
        AlertDialog.Builder(this)
            .setTitle("🔑 API Key Gemini trực tiếp (0-Server)")
            .setMessage("Mipu đã chạy sẵn qua Cloud 24/7 khi tắt server máy tính. Nếu muốn Mipu gọi thẳng Google Gemini ngay cả khi tắt mọi server, dán Gemini Key vào đây:")
            .setView(input)
            .setPositiveButton("Lưu Key") { _, _ ->
                val v = input.text.toString().trim()
                prefs.edit().putString(MipuBrain.PREF_DIRECT_GEMINI_KEY, v).apply()
                refreshUi()
                Toast.makeText(
                    this,
                    if (v.length >= 20) "✅ Đã bật chế độ gọi AI trực tiếp 0-Server!" else "Đã quay về chế độ Cloud 24/7 mặc định",
                    Toast.LENGTH_LONG
                ).show()
            }
            .setNegativeButton("Đóng", null)
            .show()
    }

    private fun requestOverlayPermission() {
        try {
            if (Settings.canDrawOverlays(this)) {
                Toast.makeText(this, "✅ Đã bật quyền mở App từ nền rồi! Mipu có thể mở Zalo/TikTok/YouTube bất cứ lúc nào!", Toast.LENGTH_SHORT).show()
                return
            }
            val intent = Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))
            startActivity(intent)
            Toast.makeText(this, "Hãy bật 'Cho phép hiển thị trên ứng dụng khác' cho Mipu AI để mở app khi chạy ngầm!", Toast.LENGTH_LONG).show()
        } catch (_: Exception) {
            openAppDetailsSettings()
        }
    }

    private fun requestIgnoreBatteryOptimization() {
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            if (pm.isIgnoringBatteryOptimizations(packageName)) {
                Toast.makeText(this, "✅ Đã tắt giới hạn pin cho Mipu rồi!", Toast.LENGTH_SHORT).show()
                return
            }
            startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                data = Uri.parse("package:$packageName")
            })
        } catch (_: Exception) {
            openAppDetailsSettings()
        }
    }

    private fun openAutostartSettings() {
        // On Xiaomi HyperOS/MIUI, open App Permissions editor first so user can enable BOTH Autostart & Background Pop-up!
        if (Build.MANUFACTURER.equals("xiaomi", true) || Build.MANUFACTURER.equals("redmi", true)) {
            try {
                val miuiPerm = Intent("miui.intent.action.APP_PERM_EDITOR").apply {
                    setClassName("com.miui.securitycenter", "com.miui.permcenter.permissions.PermissionsEditorActivity")
                    putExtra("extra_pkgname", packageName)
                }
                startActivity(miuiPerm)
                Toast.makeText(this, "Xiaomi: Hãy bật 'Hiển thị cửa sổ bật lên khi chạy nền' & 'Tự khởi chạy' cho Mipu AI!", Toast.LENGTH_LONG).show()
                return
            } catch (_: Exception) {}
        }
        val oemIntents = listOf(
            Intent().setComponent(ComponentName("com.miui.securitycenter", "com.miui.permcenter.autostart.AutoStartManagementActivity")),
            Intent().setComponent(ComponentName("com.coloros.safecenter", "com.coloros.safecenter.permission.startup.StartupAppListActivity")),
            Intent().setComponent(ComponentName("com.oplus.safecenter", "com.oplus.safecenter.permission.startup.StartupAppListActivity")),
            Intent().setComponent(ComponentName("com.coloros.safecenter", "com.coloros.safecenter.startupapp.StartupAppListActivity"))
        )
        for (i in oemIntents) {
            try {
                startActivity(i)
                Toast.makeText(this, "Hãy bật cho phép Tự khởi động / Chạy nền cho Mipu AI!", Toast.LENGTH_LONG).show()
                return
            } catch (_: Exception) {}
        }
        openAppDetailsSettings()
    }

    private fun openAppDetailsSettings() {
        try {
            startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                data = Uri.parse("package:$packageName")
            })
            Toast.makeText(this, "Vào mục Pin → chọn Không hạn chế cho Mipu AI nhé!", Toast.LENGTH_LONG).show()
        } catch (_: Exception) {}
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 1001 && hasMicPermission()) {
            ContextCompat.startForegroundService(this, Intent(this, MipuBackgroundService::class.java).setAction(MipuBackgroundService.ACTION_START))
        }
        if (requestCode == 1003) {
            refreshLiveLocationNow(silent = true)
            // Continue wizard automatically to next system toggle!
            runAutoPermissionWizard()
            return
        }
        if (requestCode == 1002 || requestCode == 1001) {
            Thread {
                contactCaller.loadContacts(true)
                locationWeather.refreshLocationAndWeather(forceLocation = true)
                runOnUiThread { refreshUi() }
            }.start()
        }
    }

    private fun refreshUi() {
        statusTv.text = MipuStateBus.statusText
        locationWeatherTv.text = "${MipuStateBus.currentLocationText}\n${MipuStateBus.currentWeatherText}"
        audioRouteTv.text = MipuStateBus.audioDeviceInfo
        if (MipuStateBus.isRunning) {
            toggleBtn.text = "⏹️ ĐANG CHẠY NGẦM 24/7 (BẤM ĐỂ TẠM DỪNG)"
            toggleBtn.background = gradientBg("#059669", "#0891B2", 18)
        } else {
            toggleBtn.text = "🎙️ BẬT MIPU CHẠY NGẦM 24/7"
            toggleBtn.background = gradientBg("#7C5CFC", "#22D3EE", 18)
        }
        val pmCheck = getSystemService(Context.POWER_SERVICE) as PowerManager
        val hasOverlayNow = try { Settings.canDrawOverlays(this) } catch (_: Exception) { false }
        val hasAutoOpenSvc = MipuAutoOpenService.isRunning()
        val hasAllCore = hasMicPermission() && locationWeather.hasLocationPermission() &&
            contactCaller.hasContactsPermission() && contactCaller.hasCallPermission() &&
            pmCheck.isIgnoringBatteryOptimizations(packageName) && (hasOverlayNow || hasAutoOpenSvc)
        if (hasAllCore && hasAutoOpenSvc) {
            autoPermWizardBtn.text = "✅ ĐÃ ĐỦ 100% QUYỀN MỞ APP, GPS & GỌI TỰ ĐỘNG"
            autoPermWizardBtn.background = gradientBg("#047857", "#0F766E", 16)
        } else if (hasAllCore) {
            autoPermWizardBtn.text = "⚡ Bật thêm Trợ năng Mipu (Mở App 100% không bị chặn)"
            autoPermWizardBtn.background = gradientBg("#0284C7", "#4F46E5", 16)
        } else {
            autoPermWizardBtn.text = "⚡ CẤP ĐỦ QUYỀN MỞ APP, GPS & GỌI TỰ ĐỘNG (1 LẦN)"
            autoPermWizardBtn.background = gradientBg("#D97706", "#EA580C", 16)
        }
        speakerRouteBtn.text = if (MipuStateBus.forceSpeakerphone) "📢 Loa ngoài: BẬT" else "🎧 Loa: Tự động"
        sensitiveBtn.text = if (MipuStateBus.ultraSensitive) "👂 Giọng nhỏ: BẬT" else "👂 Giọng nhỏ: THƯỜNG"
        unlimitedBtn.text = if (MipuStateBus.alwaysChatMode) "♾️ Liên tục: MÃI" else "♾️ Liên tục: 3p"
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        batteryBtn.text = if (pm.isIgnoringBatteryOptimizations(packageName)) "✅ Pin: Không giới hạn" else "🔋 Tắt tiết kiệm pin"
        val hasOverlay = try { Settings.canDrawOverlays(this) } catch (_: Exception) { false }
        overlayBtn.text = if (hasOverlay) "✅ Mở App" else "🪟 Mở App"
        overlayBtn.background = if (hasOverlay) roundedBg("#064E3B", 13, "#10B981") else roundedBg("#78350F", 13, "#F59E0B")
        val hasPhoneAndContacts = contactCaller.hasContactsPermission() && contactCaller.hasCallPermission()
        callPermBtn.text = if (hasPhoneAndContacts) "✅ Gọi tự động" else "📞 Quyền Gọi"
        callPermBtn.background = if (hasPhoneAndContacts) roundedBg("#064E3B", 13, "#10B981") else roundedBg("#78350F", 13, "#F59E0B")
        val hasDirectKey = (getSharedPreferences(MipuBackgroundService.PREFS_NAME, Context.MODE_PRIVATE)
            .getString(MipuBrain.PREF_DIRECT_GEMINI_KEY, "")?.trim()?.length ?: 0) >= 20
        directKeyBtn.text = if (hasDirectKey) "✅ 0-Server" else "🔑 0-Server"
        directKeyBtn.background = if (hasDirectKey) roundedBg("#064E3B", 13, "#10B981") else roundedBg("#161C2E", 13, "#2A3550")
        if (MipuStateBus.isAlarmActive) {
            alarmStatusTv.text = "🔔 ĐANG BÁO THỨC! Tắt thông báo để trả lời Mipu hoặc bấm Dậy rồi"
            alarmStatusTv.setTextColor(Color.parseColor("#FDA4AF"))
            alarmDismissNotifBtn.background = roundedBg("#92400E", 13, "#F59E0B")
            alarmStopAwakeBtn.text = "✅ Tôi dậy rồi!"
            alarmStopAwakeBtn.background = roundedBg("#065F46", 13, "#10B981")
        } else {
            alarmStatusTv.text = "⏰ Báo thức thông minh: ${MipuStateBus.nextAlarmText}"
            alarmStatusTv.setTextColor(Color.parseColor("#FDE68A"))
            alarmDismissNotifBtn.background = roundedBg("#161C2E", 13, "#2A3550")
            alarmStopAwakeBtn.text = "🗑️ Hủy báo thức"
            alarmStopAwakeBtn.background = roundedBg("#161C2E", 13, "#2A3550")
        }
        val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val maxVol = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
        val curVol = am.getStreamVolume(AudioManager.STREAM_MUSIC)
        volSeekBar.max = maxVol
        volSeekBar.progress = curVol
        volLabelTv.text = "🔊 Loa: ${(curVol * 100) / maxVol}%"
        logTv.text = MipuStateBus.getLogsText()
        logScroll.post { logScroll.fullScroll(ScrollView.FOCUS_DOWN) }

        // Live Mode Action Pill (Meeting Recorder / Sleep Sounds / Voice Game)
        when {
            MipuStateBus.meetingRecording -> {
                modeBannerBtn.visibility = View.VISIBLE
                modeBannerBtn.text = "🔴 ĐANG GHI ÂM — BẤM ĐỂ DỪNG & TÓM TẮT AI"
                modeBannerBtn.background = gradientBg("#DC2626", "#991B1B", 14)
            }
            MipuStateBus.sleepSoundText.isNotEmpty() -> {
                modeBannerBtn.visibility = View.VISIBLE
                modeBannerBtn.text = "🌙 ${MipuStateBus.sleepSoundText} — Bấm để Tắt"
                modeBannerBtn.background = gradientBg("#1D4ED8", "#312E81", 14)
            }
            MipuStateBus.activeGameText.isNotEmpty() -> {
                modeBannerBtn.visibility = View.VISIBLE
                modeBannerBtn.text = "${MipuStateBus.activeGameText} — Bấm để Dừng chơi"
                modeBannerBtn.background = gradientBg("#7C3AED", "#4338CA", 14)
            }
            else -> {
                modeBannerBtn.visibility = View.GONE
            }
        }

        // Apple-style Handoff: auto-popup PC Desktop Screenshot when delivered from Windows PC!
        val shotB64 = MipuStateBus.pendingPcScreenshotB64
        if (!shotB64.isNullOrEmpty()) {
            MipuStateBus.pendingPcScreenshotB64 = null
            showPcScreenshotDialog(shotB64)
        }
    }

    private fun showPcScreenshotDialog(b64: String) {
        try {
            val bytes = Base64.decode(b64, Base64.DEFAULT)
            val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return
            val iv = ImageView(this).apply {
                setImageBitmap(bmp)
                adjustViewBounds = true
                setPadding(dp(8), dp(8), dp(8), dp(8))
            }
            AlertDialog.Builder(this)
                .setTitle("💻 Ảnh Màn Hình Máy Tính (Handoff)")
                .setView(iv)
                .setPositiveButton("💾 Lưu vào Thư viện") { _, _ ->
                    saveJpegToGallery(bytes)
                }
                .setNegativeButton("Đóng", null)
                .show()
        } catch (_: Exception) {}
    }

    private fun saveJpegToGallery(bytes: ByteArray) {
        try {
            val name = "Mipu_PC_${System.currentTimeMillis()}.jpg"
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, name)
                put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/MipuAI")
                }
            }
            val uri = contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
            if (uri != null) {
                contentResolver.openOutputStream(uri)?.use { it.write(bytes) }
                Toast.makeText(this, "✅ Đã lưu ảnh màn hình PC vào Thư viện ảnh/MipuAI!", Toast.LENGTH_LONG).show()
            }
        } catch (_: Exception) {
            Toast.makeText(this, "Không lưu được ảnh lúc này.", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onResume() {
        super.onResume()
        refreshUi()
    }

    override fun onDestroy() {
        MipuStateBus.removeListener(stateListener)
        MipuStateBus.removeLevelListener(levelListener)
        super.onDestroy()
    }
}
