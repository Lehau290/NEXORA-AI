package com.nexora.mipu

import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioManager
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.provider.Settings
import java.util.Calendar
import java.util.TimeZone

/**
 * Deep Jarvis Phone Hardware Control, Routines (Sleep / Driving / Focus Pomodoro),
 * Battery Watchdog (<15% alert) & Find My Phone (Max Speaker + Flashing LED Torch!).
 */
class MipuDeviceControl(
    private val context: Context,
    private val appLauncher: MipuAppLauncher,
    private val voicePlayer: MipuVoicePlayer
) {
    @Volatile var findPhoneActive: Boolean = false
    @Volatile private var lowBatteryWarned: Boolean = false

    // ---------------- 1. BATTERY STATUS & AUTO <15% ALERT ----------------

    fun getBatteryInfo(): Pair<Int, Boolean> {
        return try {
            val intent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            val level = intent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
            val scale = intent?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
            val status = intent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
            val charging = status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL
            val pct = if (level >= 0 && scale > 0) (level * 100) / scale else -1
            Pair(pct, charging)
        } catch (_: Exception) {
            Pair(-1, false)
        }
    }

    fun getBatterySpokenReply(): String {
        val (pct, charging) = getBatteryInfo()
        if (pct < 0) return "Em chưa đọc được phần trăm pin lúc này ạ."
        val state = if (charging) "và máy đang cắm sạc rồi nè" else if (pct <= 15) "pin sắp yếu rồi, chủ nhân nhớ cắm sạc liền nhé" else "chưa cắm sạc"
        return "Pin điện thoại hiện còn $pct phần trăm, $state! Chủ nhân cần em bật chế độ tiết kiệm hay làm gì nữa không?"
    }

    /** Returns an alert message ONCE when battery drops under 15% while unplugged! */
    fun checkLowBatteryAlertOnce(): String? {
        val (pct, charging) = getBatteryInfo()
        if (charging || pct > 18) {
            lowBatteryWarned = false
            return null
        }
        if (pct in 1..15 && !lowBatteryWarned) {
            lowBatteryWarned = true
            return "Chủ nhân ơi, pin điện thoại chỉ còn $pct phần trăm thôi nè! Chủ nhân nhớ cắm sạc để em ở bên trò chuyện tiếp nhé!"
        }
        return null
    }

    // ---------------- 2. SCREEN BRIGHTNESS ----------------

    fun canWriteSystemSettings(): Boolean {
        return try { Settings.System.canWrite(context) } catch (_: Exception) { false }
    }

    fun openWriteSettingsPermission() {
        try {
            val i = Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS, Uri.parse("package:${context.packageName}"))
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(i)
        } catch (_: Exception) {}
    }

    fun setBrightnessPercent(percent: Int): String {
        val pct = percent.coerceIn(2, 100)
        if (!canWriteSystemSettings()) {
            openWriteSettingsPermission()
            return "Chủ nhân bật công tắc Cho phép sửa đổi cài đặt hệ thống vừa mở lên để em tự chỉnh độ sáng màn hình giúp nhé!"
        }
        return try {
            Settings.System.putInt(context.contentResolver, Settings.System.SCREEN_BRIGHTNESS_MODE, Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL)
            val val255 = ((pct * 255) / 100).coerceIn(5, 255)
            Settings.System.putInt(context.contentResolver, Settings.System.SCREEN_BRIGHTNESS, val255)
            "Em đã chỉnh độ sáng màn hình về $pct phần trăm cho chủ nhân rồi nè! Nhìn thế này đã dịu mắt chưa ạ?"
        } catch (_: Exception) {
            "Em chưa chỉnh được độ sáng trên máy lúc này ạ."
        }
    }

    fun adjustBrightnessDelta(deltaPercent: Int): String {
        if (!canWriteSystemSettings()) {
            openWriteSettingsPermission()
            return "Chủ nhân bật quyền Sửa đổi cài đặt hệ thống để em tăng giảm độ sáng tự động nhé!"
        }
        return try {
            val cur = Settings.System.getInt(context.contentResolver, Settings.System.SCREEN_BRIGHTNESS, 128)
            val curPct = (cur * 100) / 255
            setBrightnessPercent((curPct + deltaPercent).coerceIn(5, 100))
        } catch (_: Exception) {
            setBrightnessPercent(if (deltaPercent > 0) 75 else 25)
        }
    }

    // ---------------- 3. DO NOT DISTURB (DND) ----------------

    fun hasDndPermission(): Boolean {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        return nm.isNotificationPolicyAccessGranted
    }

    fun openDndPermission() {
        try {
            val i = Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS)
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(i)
        } catch (_: Exception) {}
    }

    fun setDoNotDisturb(enable: Boolean): String {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (!nm.isNotificationPolicyAccessGranted) {
            openDndPermission()
            return "Chủ nhân bật quyền Không làm phiền cho Mipu AI vừa mở lên để em tự bật tắt chế độ này giúp nhé!"
        }
        return try {
            nm.setInterruptionFilter(
                if (enable) NotificationManager.INTERRUPTION_FILTER_PRIORITY else NotificationManager.INTERRUPTION_FILTER_ALL
            )
            if (enable) "Em đã bật chế độ Không làm phiền cho chủ nhân rồi nè!" else "Em đã tắt chế độ Không làm phiền rồi ạ!"
        } catch (_: Exception) {
            "Em chưa đổi được chế độ Không làm phiền lúc này ạ."
        }
    }

    // ---------------- 4. WI-FI, BLUETOOTH & 4G PANEL CONTROLS ----------------

    fun openConnectivityPanel(kind: String): String {
        val intent = when (kind) {
            "wifi" -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) Intent(Settings.Panel.ACTION_WIFI) else Intent(Settings.ACTION_WIFI_SETTINGS)
            "4g" -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) Intent(Settings.Panel.ACTION_INTERNET_CONNECTIVITY) else Intent(Settings.ACTION_DATA_ROAMING_SETTINGS)
            "bluetooth" -> Intent(Settings.ACTION_BLUETOOTH_SETTINGS)
            else -> Intent(Settings.ACTION_SETTINGS)
        }
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val opened = MipuAutoOpenService.launchActivityGuaranteed(intent) || try {
            context.startActivity(intent); true
        } catch (_: Exception) { false }

        val label = when (kind) {
            "wifi" -> "Wi-Fi"
            "4g" -> "mạng di động 4G"
            "bluetooth" -> "Bluetooth"
            else -> "Cài đặt kết nối"
        }
        return if (opened) {
            "Em đã bật bảng điều khiển $label lên ngay trước mắt để chủ nhân gạt nhanh một chạm rồi nè!"
        } else {
            "Em chưa mở được cài đặt $label lúc này ạ."
        }
    }

    // ---------------- 5. FIND MY PHONE ("Mipu ơi máy đâu rồi?") ----------------

    fun triggerFindMyPhone() {
        findPhoneActive = true
        MipuStateBus.log("🔦 Đang kích hoạt TÌM ĐIỆN THOẠI (Max loa + nháy đèn Flash)!")
        try {
            val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            am.mode = AudioManager.MODE_NORMAL
            @Suppress("DEPRECATION")
            am.isSpeakerphoneOn = true
            val maxM = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
            val maxA = am.getStreamMaxVolume(AudioManager.STREAM_ALARM)
            am.setStreamVolume(AudioManager.STREAM_MUSIC, maxM, 0)
            am.setStreamVolume(AudioManager.STREAM_ALARM, maxA, 0)
        } catch (_: Exception) {}

        // Blink rear LED flashlight rapidly in background so user sees the phone under blankets/in the dark!
        Thread {
            for (i in 0 until 14) {
                if (!findPhoneActive) break
                appLauncher.setFlashlight(i % 2 == 0)
                try { Thread.sleep(240) } catch (_: InterruptedException) { break }
            }
            appLauncher.setFlashlight(false)
        }.start()

        voicePlayer.playChime(880.0, 1175.0, 110)
        voicePlayer.speakBlocking("Em ở đây nè chủ nhân ơi! Điện thoại đang ở ngay đây, em đang nháy đèn pin gọi chủ nhân nè! Tìm thấy rồi thì nói Thấy rồi để em tắt nhé!")
        findPhoneActive = false
        appLauncher.setFlashlight(false)
    }

    fun stopFindMyPhone() {
        findPhoneActive = false
        appLauncher.setFlashlight(false)
        voicePlayer.stopSpeaking()
    }

    // ---------------- 6. JARVIS ROUTINES / SHORTCUTS ----------------

    fun runSleepRoutine(alarmManager: MipuAlarmManager): String {
        MipuStateBus.activeModeText = "🌙 Chế độ Đi ngủ"
        MipuStateBus.notifyChanged()
        if (canWriteSystemSettings()) setBrightnessPercent(5)
        if (hasDndPermission()) setDoNotDisturb(true)
        // Ensure a 7:00 AM wake-up alarm if user hasn't set one yet
        val existingAlarm = alarmManager.syncNextAlarmDisplay()
        var alarmNote = ""
        if (!existingAlarm.startsWith("⏰")) {
            val cal = Calendar.getInstance(TimeZone.getTimeZone("Asia/Ho_Chi_Minh")).apply {
                set(Calendar.HOUR_OF_DAY, 7); set(Calendar.MINUTE, 0); set(Calendar.SECOND, 0)
                if (timeInMillis <= System.currentTimeMillis()) add(Calendar.DAY_OF_MONTH, 1)
            }
            val hhmm = alarmManager.scheduleAlarm(cal.timeInMillis, "Thức dậy buổi sáng")
            alarmNote = " Em cũng hẹn sẵn báo thức lúc $hhmm sáng mai rồi nha."
        }
        return "Em đã bật Chế độ Đi ngủ: hạ màn hình dịu tối, bật Không làm phiền cho chủ nhân rồi nè.$alarmNote Chúc chủ nhân ngủ thật ngon và mơ đẹp nhé! Chủ nhân có muốn đổi giờ báo thức không?"
    }

    fun runDrivingRoutine(): String {
        MipuStateBus.activeModeText = "🚗 Chế độ Lái xe"
        MipuStateBus.forceSpeakerphone = true
        MipuStateBus.autoReadMessagesEnabled = true
        MipuStateBus.notifyChanged()
        appLauncher.controlVolume("set", 88)
        appLauncher.launchApp("Google Maps")
        return "Em đã bật Chế độ Lái xe an toàn rồi nè: mở loa ngoài to rõ, bật tự động đọc tin nhắn Zalo Messenger đến và mở sẵn Google Maps! Chủ nhân muốn đi tới địa chỉ nào để em chỉ đường luôn không?"
    }

    fun runFocusPomodoroRoutine(memoryStore: MipuMemoryStore): String {
        MipuStateBus.activeModeText = "📚 Tập trung Pomodoro 25p"
        MipuStateBus.notifyChanged()
        if (hasDndPermission()) setDoNotDisturb(true)
        val endMs = System.currentTimeMillis() + 25L * 60_000L
        val hhmm = memoryStore.scheduleReminder(endMs, "Hoàn thành phiên tập trung 25 phút rồi, chủ nhân đứng dậy uống nước nghỉ 5 phút nhé!")
        appLauncher.openYouTubeVideo("nhạc lofi học bài làm việc không lời", MipuBrain.CLOUD_BASE_URL)
        return "Em đã kích hoạt Chế độ Học tập làm việc rồi nè: bật Không làm phiền, hẹn đồng hồ Pomodoro 25 phút tới $hhmm và mở nhạc Lofi nhẹ nhàng cho chủ nhân tập trung nhé!"
    }
}
