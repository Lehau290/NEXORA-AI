package com.nexora.mipu

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaPlayer
import android.media.RingtoneManager
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import androidx.core.app.NotificationCompat
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Smart Wake-Up Alarm Engine for Android (Realme C53 & Xiaomi Redmi Pad 2 9.7):
 * - Schedules exact AlarmClock alarms that wake the phone out of Doze / Screen Off
 * - Posts dismissible high-priority Alarm Notification with setDeleteIntent (detects swipe-dismiss!)
 * - Plays real STREAM_ALARM ringtone + vibration & escalates alarm volume to MAX 100% until user wakes up!
 */
class MipuAlarmManager(private val context: Context) {

    companion object {
        const val ALARM_CHANNEL_ID = "mipu_smart_alarm_channel"
        const val ALARM_NOTIF_ID = 2999
        private const val PREFS_ALARM = "mipu_alarm_prefs"
        private const val KEY_TRIGGER_MS = "alarm_trigger_ms"
        private const val KEY_LABEL = "alarm_label"
        private const val KEY_ORIG_VOL = "alarm_orig_vol"
    }

    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
    @Volatile private var alarmPlayer: MediaPlayer? = null

    init {
        createAlarmChannel()
        syncNextAlarmDisplay()
    }

    private fun createAlarmChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = context.getSystemService(NotificationManager::class.java)
            val ch = NotificationChannel(
                ALARM_CHANNEL_ID,
                "Báo thức thông minh Mipu",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "Thông báo báo thức Mipu — tắt thông báo để Mipu hỏi chủ nhân đã dậy chưa"
                setSound(null, null) // We drive real STREAM_ALARM ringtone volume directly!
                enableVibration(true)
                lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            }
            nm.createNotificationChannel(ch)
        }
    }

    private fun prefs() = context.getSharedPreferences(PREFS_ALARM, Context.MODE_PRIVATE)

    fun syncNextAlarmDisplay(): String {
        val ms = prefs().getLong(KEY_TRIGGER_MS, 0L)
        val lbl = prefs().getString(KEY_LABEL, "") ?: ""
        val now = System.currentTimeMillis()
        val text = if (ms > now) {
            val fmt = SimpleDateFormat("HH:mm dd/MM", Locale.getDefault()).apply {
                timeZone = TimeZone.getTimeZone("Asia/Ho_Chi_Minh")
            }
            val nice = fmt.format(Date(ms))
            if (lbl.isNotEmpty()) "⏰ $nice ($lbl)" else "⏰ $nice"
        } else {
            "Chưa đặt báo thức"
        }
        MipuStateBus.nextAlarmText = text
        MipuStateBus.notifyChanged()
        return text
    }

    /** Schedule an exact alarm at triggerAtMs (persists across reboots). */
    fun scheduleAlarm(triggerAtMs: Long, label: String = ""): String {
        prefs().edit()
            .putLong(KEY_TRIGGER_MS, triggerAtMs)
            .putString(KEY_LABEL, label)
            .apply()

        val triggerIntent = Intent(context, MipuAlarmReceiver::class.java).apply {
            action = MipuAlarmReceiver.ACTION_ALARM_FIRED
            putExtra(MipuAlarmReceiver.EXTRA_LABEL, label)
        }
        val pi = PendingIntent.getBroadcast(
            context,
            ALARM_NOTIF_ID,
            triggerIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val showIntent = PendingIntent.getActivity(
            context,
            ALARM_NOTIF_ID + 1,
            Intent(context, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        try {
            val info = AlarmManager.AlarmClockInfo(triggerAtMs, showIntent)
            alarmManager.setAlarmClock(info, pi)
        } catch (_: SecurityException) {
            try {
                alarmManager.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAtMs, pi)
            } catch (_: Exception) {
                alarmManager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAtMs, pi)
            }
        } catch (_: Exception) {
            alarmManager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAtMs, pi)
        }

        val fmt = SimpleDateFormat("HH:mm", Locale.getDefault()).apply {
            timeZone = TimeZone.getTimeZone("Asia/Ho_Chi_Minh")
        }
        val hhmm = fmt.format(Date(triggerAtMs))
        syncNextAlarmDisplay()
        MipuStateBus.log("⏰ Đã đặt báo thức Mipu lúc $hhmm" + if (label.isNotEmpty()) " ($label)" else "")
        return hhmm
    }

    /** Restore pending alarm after device reboot. */
    fun rescheduleSavedAlarmIfFuture() {
        val ms = prefs().getLong(KEY_TRIGGER_MS, 0L)
        val lbl = prefs().getString(KEY_LABEL, "") ?: ""
        if (ms > System.currentTimeMillis() + 2000L) {
            scheduleAlarm(ms, lbl)
        }
    }

    /** Cancel any scheduled alarm cleanly. */
    fun cancelScheduledAlarm() {
        val triggerIntent = Intent(context, MipuAlarmReceiver::class.java).apply {
            action = MipuAlarmReceiver.ACTION_ALARM_FIRED
        }
        val pi = PendingIntent.getBroadcast(
            context,
            ALARM_NOTIF_ID,
            triggerIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        try { alarmManager.cancel(pi) } catch (_: Exception) {}
        prefs().edit().remove(KEY_TRIGGER_MS).remove(KEY_LABEL).apply()
        syncNextAlarmDisplay()
    }

    /** Save user's original STREAM_ALARM volume once before escalating so we can restore it nicely. */
    fun saveOriginalAlarmVolume() {
        if (!prefs().contains(KEY_ORIG_VOL)) {
            val cur = audioManager.getStreamVolume(AudioManager.STREAM_ALARM)
            prefs().edit().putInt(KEY_ORIG_VOL, cur).apply()
        }
    }

    fun restoreOriginalAlarmVolume() {
        if (prefs().contains(KEY_ORIG_VOL)) {
            val orig = prefs().getInt(KEY_ORIG_VOL, -1)
            prefs().edit().remove(KEY_ORIG_VOL).apply()
            if (orig >= 0) {
                try {
                    val maxVol = audioManager.getStreamMaxVolume(AudioManager.STREAM_ALARM).coerceAtLeast(1)
                    audioManager.setStreamVolume(AudioManager.STREAM_ALARM, orig.coerceIn(0, maxVol), 0)
                } catch (_: Exception) {}
            }
        }
    }

    /** Set STREAM_ALARM volume to a percentage (e.g., 65% initial, 100% MAX when user hasn't woken up!). */
    fun setAlarmVolumePercent(percent: Int) {
        try {
            val maxVol = audioManager.getStreamMaxVolume(AudioManager.STREAM_ALARM).coerceAtLeast(1)
            val target = ((maxVol * percent.coerceIn(10, 100)) + 50) / 100
            audioManager.setStreamVolume(AudioManager.STREAM_ALARM, target.coerceIn(1, maxVol), AudioManager.FLAG_SHOW_UI)
        } catch (_: Exception) {}
    }

    /** Start loud real Android alarm ringtone on STREAM_ALARM + strong vibration. */
    fun startRinging(maxVolume: Boolean = false) {
        stopRingingOnly()
        saveOriginalAlarmVolume()
        setAlarmVolumePercent(if (maxVolume) 100 else 72)

        try {
            val uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
                ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)
                ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
            val mp = MediaPlayer().apply {
                setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ALARM)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build()
                )
                setDataSource(context, uri)
                isLooping = true
                setVolume(1.0f, 1.0f)
                prepare()
                start()
            }
            alarmPlayer = mp
        } catch (e: Exception) {
            MipuStateBus.log("Lỗi phát nhạc chuông báo thức: ${e.message}")
        }

        startVibration()
    }

    private fun startVibration() {
        try {
            val pattern = longArrayOf(0, 600, 350, 600, 350)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val vm = context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager
                vm.defaultVibrator.vibrate(VibrationEffect.createWaveform(pattern, 0))
            } else {
                @Suppress("DEPRECATION")
                val v = context.getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
                v.vibrate(VibrationEffect.createWaveform(pattern, 0))
            }
        } catch (_: Exception) {}
    }

    fun stopVibration() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val vm = context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager
                vm.defaultVibrator.cancel()
            } else {
                @Suppress("DEPRECATION")
                val v = context.getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
                v.cancel()
            }
        } catch (_: Exception) {}
    }

    /** Pause ringtone & vibration temporarily (so Mipu's mic can clearly hear user's answer!). */
    fun stopRingingOnly() {
        try {
            alarmPlayer?.stop()
            alarmPlayer?.release()
        } catch (_: Exception) {}
        alarmPlayer = null
        stopVibration()
    }

    /** Dismissible High-Priority Alarm Notification: swiping it away fires ACTION_NOTIF_DISMISSED -> Mipu asks "Chủ nhân đã dậy chưa ạ?"! */
    fun showAlarmNotification(escalatedMax: Boolean = false, label: String = "") {
        createAlarmChannel()

        // Swipe-to-dismiss notification -> triggers Mipu asking "Chủ nhân đã dậy chưa ạ?"
        val dismissPi = PendingIntent.getBroadcast(
            context,
            3001,
            Intent(context, MipuAlarmReceiver::class.java).setAction(MipuAlarmReceiver.ACTION_NOTIF_DISMISSED),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        // Explicit "Tắt báo thức / Tôi dậy rồi" button -> stops alarm completely & wishes happy workday!
        val awakePi = PendingIntent.getBroadcast(
            context,
            3002,
            Intent(context, MipuAlarmReceiver::class.java).setAction(MipuAlarmReceiver.ACTION_STOP_ALARM_AWAKE),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val openAppPi = PendingIntent.getActivity(
            context,
            3003,
            Intent(context, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val title = if (escalatedMax) {
            "🔊 BÁO THỨC MIPU (ÂM LƯỢNG TỐI ĐA 100%!)"
        } else {
            "⏰ Báo thức Mipu!" + if (label.isNotEmpty()) " ($label)" else ""
        }
        val body = if (escalatedMax) {
            "Chủ nhân dậy chưa ạ? Nói \"Tôi dậy rồi\" hoặc bấm Tắt báo thức để tắt hẳn!"
        } else {
            "Vuốt tắt thông báo này để Mipu hỏi \"Chủ nhân đã dậy chưa ạ?\" hoặc bấm Tắt báo thức."
        }

        val notif = NotificationCompat.Builder(context, ALARM_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_mipu_launcher)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setAutoCancel(true)
            .setOngoing(false) // MUST be swipe-dismissible so swiping triggers setDeleteIntent!
            .setDeleteIntent(dismissPi)
            .setContentIntent(openAppPi)
            .setFullScreenIntent(openAppPi, true)
            .addAction(0, "🔕 Tắt thông báo", dismissPi)
            .addAction(0, "✅ Tôi dậy rồi (Tắt hẳn)", awakePi)
            .build()

        try {
            val nm = context.getSystemService(NotificationManager::class.java)
            nm.notify(ALARM_NOTIF_ID, notif)
        } catch (_: Exception) {}
    }

    fun dismissAlarmNotification() {
        try {
            val nm = context.getSystemService(NotificationManager::class.java)
            nm.cancel(ALARM_NOTIF_ID)
        } catch (_: Exception) {}
    }

    /** Completely stop alarm ringing, notification, and restore original volume. */
    fun stopAlarmCompletely() {
        stopRingingOnly()
        dismissAlarmNotification()
        restoreOriginalAlarmVolume()
        // Clear triggered past alarm timestamp
        val ms = prefs().getLong(KEY_TRIGGER_MS, 0L)
        if (ms <= System.currentTimeMillis()) {
            prefs().edit().remove(KEY_TRIGGER_MS).remove(KEY_LABEL).apply()
        }
        MipuStateBus.isAlarmActive = false
        syncNextAlarmDisplay()
    }

    /**
     * Natural Vietnamese Alarm Time Parser:
     * Supports:
     * - "đặt báo thức 6 giờ", "hẹn giờ 6 giờ 30 sáng", "báo thức 7h15", "6 giờ kém 15", "14 giờ 30"
     * - "báo thức sau 1 phút", "hẹn giờ 30 giây", "báo thức 5 phút nữa", "hẹn giờ 2 tiếng nữa"
     */
    fun parseVietnameseAlarmCommand(raw: String): Pair<Long, String>? {
        val low = raw.lowercase().trim()
        val tz = TimeZone.getTimeZone("Asia/Ho_Chi_Minh")
        val nowCal = Calendar.getInstance(tz)

        // 1. Relative countdown ("sau 15 giây", "sau 5 phút", "10 phút nữa", "1 giờ 30 phút nữa")
        val relH = Regex("(?:sau\\s+|trong\\s+)?(\\d{1,2})\\s*(?:giờ|tiếng)(?:\\s*(?:nữa|sau))?").find(low)
        val relM = Regex("(?:sau\\s+|trong\\s+)?(\\d{1,3})\\s*phút(?:\\s*(?:nữa|sau))?").find(low)
        val relS = Regex("(?:sau\\s+|trong\\s+)?(\\d{1,3})\\s*giây(?:\\s*(?:nữa|sau))?").find(low)
        val isRelative = low.contains("sau ") || low.contains("nữa") || relS != null ||
            (relM != null && !Regex("\\d{1,2}\\s*(?:giờ|h|:)\\s*\\d{1,2}").containsMatchIn(low))

        if (isRelative && (relH != null || relM != null || relS != null)) {
            val addSec = (relH?.groupValues?.get(1)?.toIntOrNull() ?: 0) * 3600 +
                (relM?.groupValues?.get(1)?.toIntOrNull() ?: 0) * 60 +
                (relS?.groupValues?.get(1)?.toIntOrNull() ?: 0)
            if (addSec in 5..(48 * 3600)) {
                val targetMs = System.currentTimeMillis() + addSec * 1000L
                val desc = buildList {
                    if (relH != null) add("${relH.groupValues[1]} giờ")
                    if (relM != null) add("${relM.groupValues[1]} phút")
                    if (relS != null) add("${relS.groupValues[1]} giây")
                }.joinToString(" ")
                return Pair(targetMs, "sau $desc")
            }
        }

        // 2. Absolute clock time ("6 giờ 30", "6 giờ kém 15", "6 giờ rưỡi", "7h15", "06:45", "6 giờ sáng/chiều/tối")
        val kemM = Regex("(\\d{1,2})\\s*(?:giờ|h)\\s*kém\\s*(\\d{1,2})").find(low)
        val ruoiM = Regex("(\\d{1,2})\\s*(?:giờ|h)\\s*rưỡi").find(low)
        val hmM = Regex("(\\d{1,2})\\s*(?:giờ|h|:)\\s*(\\d{1,2})?").find(low)

        var hour = -1
        var minute = 0
        when {
            kemM != null -> {
                val h = kemM.groupValues[1].toIntOrNull() ?: return null
                val k = kemM.groupValues[2].toIntOrNull() ?: return null
                hour = (h - 1 + 24) % 24
                minute = (60 - k).coerceIn(0, 59)
            }
            ruoiM != null -> {
                hour = ruoiM.groupValues[1].toIntOrNull() ?: return null
                minute = 30
            }
            hmM != null -> {
                hour = hmM.groupValues[1].toIntOrNull() ?: return null
                minute = hmM.groupValues[2].toIntOrNull() ?: 0
            }
        }
        if (hour !in 0..23 || minute !in 0..59) return null

        // Vietnamese AM/PM adjustment
        if (Regex("(chiều|tối|đêm|pm)").containsMatchIn(low) && hour in 1..11) {
            hour += 12
        } else if (Regex("(trưa)").containsMatchIn(low) && hour in 1..11 && hour < 12) {
            if (hour <= 2) hour += 12
        } else if (Regex("(sáng|am)").containsMatchIn(low) && hour == 12) {
            hour = 0
        }

        val target = Calendar.getInstance(tz).apply {
            set(Calendar.HOUR_OF_DAY, hour)
            set(Calendar.MINUTE, minute)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }
        if (low.contains("ngày mai")) {
            target.add(Calendar.DAY_OF_MONTH, 1)
        } else if (target.timeInMillis <= nowCal.timeInMillis + 1000L) {
            target.add(Calendar.DAY_OF_MONTH, 1)
        }
        return Pair(target.timeInMillis, "")
    }
}
