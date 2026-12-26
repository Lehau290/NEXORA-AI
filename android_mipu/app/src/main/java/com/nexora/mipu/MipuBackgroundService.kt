package com.nexora.mipu

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import java.util.concurrent.LinkedBlockingQueue

/**
 * True 24/7 Android Background Microphone, Speaker & Smart Wake-Up Alarm Foreground Service!
 * Stays alive across Home Screen, Zalo, TikTok, Facebook, Games, AND Screen Off (PARTIAL_WAKE_LOCK).
 * Smart Alarm Flow:
 * 1. Exact Alarm rings -> shows dismissible Alarm Notification.
 * 2. When user dismisses notification -> Mipu asks "Chủ nhân đã dậy chưa ạ?"
 * 3. If user replies "rồi / dậy rồi / dạy rồi / tắt báo thức" -> stops alarm & wishes a happy workday!
 * 4. If user replies "chưa" (or stays silent) -> raises alarm volume to MAX 100% and keeps ringing
 *    until user dismisses/stops alarm or says "tôi dậy rồi / dậy rồi"!
 */
class MipuBackgroundService : Service() {

    companion object {
        const val CHANNEL_ID = "mipu_always_on_channel"
        const val NOTIF_ID = 2909
        const val ACTION_START = "com.nexora.mipu.ACTION_START"
        const val ACTION_STOP = "com.nexora.mipu.ACTION_STOP"
        const val ACTION_WAKE_NOW = "com.nexora.mipu.ACTION_WAKE_NOW"
        const val ACTION_TEXT_QUERY = "com.nexora.mipu.ACTION_TEXT_QUERY"
        const val ACTION_TEST_SPEAKER = "com.nexora.mipu.ACTION_TEST_SPEAKER"
        const val ACTION_TEST_MIC = "com.nexora.mipu.ACTION_TEST_MIC"
        const val ACTION_ALARM_TRIGGER = "com.nexora.mipu.ACTION_ALARM_TRIGGER"
        const val ACTION_ALARM_NOTIF_DISMISSED = "com.nexora.mipu.ACTION_ALARM_NOTIF_DISMISSED"
        const val ACTION_ALARM_STOP_AWAKE = "com.nexora.mipu.ACTION_ALARM_STOP_AWAKE"
        const val ACTION_TEST_ALARM_10S = "com.nexora.mipu.ACTION_TEST_ALARM_10S"
        const val ACTION_CANCEL_ALARM = "com.nexora.mipu.ACTION_CANCEL_ALARM"
        const val ACTION_INCOMING_MESSAGE = "com.nexora.mipu.ACTION_INCOMING_MESSAGE"
        const val ACTION_REMINDER_TRIGGER = "com.nexora.mipu.ACTION_REMINDER_TRIGGER"
        const val ACTION_STOP_MEETING_SUMMARY = "com.nexora.mipu.ACTION_STOP_MEETING_SUMMARY"
        const val ACTION_STOP_SLEEP_SOUND = "com.nexora.mipu.ACTION_STOP_SLEEP_SOUND"
        const val EXTRA_TEXT = "extra_text"
        const val PREFS_NAME = "mipu_prefs"
        const val KEY_AUTOSTART = "background_enabled"
        private const val CONV_IDLE_TIMEOUT_MS = 180_000L
        private const val ALARM_ASK_TEXT = "Chủ nhân đã dậy chưa ạ?"
        private const val ALARM_GOOD_DAY_TEXT = "Dạ em đã tắt báo thức rồi ạ! Chúc chủ nhân có một ngày làm việc thật vui vẻ và tràn đầy năng lượng nhé!"
        private const val ALARM_ESCALATE_TEXT = "Chủ nhân chưa dậy hả? Vậy em tăng âm lượng báo thức lên hết cỡ để gọi chủ nhân dậy nhé! Khi nào dậy chủ nhân nhớ nói Tôi dậy rồi nha!"
    }

    private enum class AlarmMode {
        IDLE,
        RINGING_INITIAL,
        ASKING_AWAKE,
        ESCALATED_MAX
    }

    private lateinit var audioEngine: MipuAudioEngine
    private lateinit var voicePlayer: MipuVoicePlayer
    private lateinit var appLauncher: MipuAppLauncher
    private lateinit var alarmManager: MipuAlarmManager
    private lateinit var contactCaller: MipuContactCaller
    private lateinit var locationWeather: MipuLocationWeather
    private lateinit var memoryStore: MipuMemoryStore
    private lateinit var visionEngine: MipuVisionEngine
    private lateinit var deviceControl: MipuDeviceControl
    private lateinit var crossDeviceBridge: MipuCrossDeviceBridge
    private lateinit var sleepSoundPlayer: MipuSleepSoundPlayer
    private lateinit var meetingRecorder: MipuMeetingRecorder
    private lateinit var voiceGames: MipuVoiceGames
    private lateinit var brain: MipuBrain

    private var wakeLock: PowerManager.WakeLock? = null
    private var workerThread: Thread? = null
    private val manualCommands = LinkedBlockingQueue<String>()
    private val alarmEvents = LinkedBlockingQueue<String>()
    @Volatile private var running = false
    @Volatile private var alarmMode: AlarmMode = AlarmMode.IDLE
    @Volatile private var currentAlarmLabel: String = ""

    private val awakeConfirmRegex = Regex(
        "(?:tôi\\s+d[ậạ]y\\s+rồi|d[ậạ]y\\s+rồi|anh\\s+d[ậạ]y\\s+rồi|em\\s+d[ậạ]y\\s+rồi|chủ\\s+nhân\\s+d[ậạ]y\\s+rồi|" +
        "đã\\s+d[ậạ]y|tắt\\s+báo\\s+thức|tắt\\s+đi|tắt\\s+hẳn|^\\s*rồi(?:\\s+(?:em|ơi|nhé|nha|ạ|nè))?\\s*$|dạ\\s+rồi|ừ\\s+rồi|ok\\s+rồi|được\\s+rồi|^\\s*(?:ừ|có|yes|ok)\\s*$)",
        RegexOption.IGNORE_CASE
    )
    private val notAwakeNegativeRegex = Regex("(?:chưa|không|ngủ\\s+thêm|5\\s+phút|chút\\s+nữa|buồn\\s+ngủ)", RegexOption.IGNORE_CASE)

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        audioEngine = MipuAudioEngine(this)
        voicePlayer = MipuVoicePlayer(this)
        appLauncher = MipuAppLauncher(this)
        alarmManager = MipuAlarmManager(this)
        contactCaller = MipuContactCaller(this)
        locationWeather = MipuLocationWeather(this)
        memoryStore = MipuMemoryStore(this)
        visionEngine = MipuVisionEngine(this)
        deviceControl = MipuDeviceControl(this, appLauncher, voicePlayer)
        crossDeviceBridge = MipuCrossDeviceBridge(locationWeather, memoryStore)
        sleepSoundPlayer = MipuSleepSoundPlayer()
        meetingRecorder = MipuMeetingRecorder(audioEngine)
        voiceGames = MipuVoiceGames()
        voicePlayer.attachBargeInFactory { onCut -> audioEngine.startBargeInWatch(onCut) }
        meetingRecorder.setOnVoiceStopRequested {
            manualCommands.offer("__STOP_MEETING__")
            audioEngine.requestStop()
        }
        MipuHttpClient.warmupAsync()
        brain = MipuBrain(
            this, appLauncher, voicePlayer, alarmManager, contactCaller,
            locationWeather, memoryStore, visionEngine, deviceControl, crossDeviceBridge,
            sleepSoundPlayer, meetingRecorder, voiceGames
        )
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                saveEnabledPref(false)
                alarmMode = AlarmMode.IDLE
                alarmManager.stopAlarmCompletely()
                stopSelfClean()
                return START_NOT_STICKY
            }
            ACTION_ALARM_TRIGGER -> {
                currentAlarmLabel = intent.getStringExtra(MipuAlarmReceiver.EXTRA_LABEL) ?: ""
                MipuStateBus.isAlarmActive = true
                alarmEvents.clear()
                alarmEvents.offer("TRIGGER")
                audioEngine.requestStop()
                voicePlayer.stopSpeaking()
                if (!running) startForegroundAndLoop(skipStartupGreeting = true)
                return START_STICKY
            }
            ACTION_ALARM_NOTIF_DISMISSED -> {
                // User swiped away the phone alarm notification or tapped "Tắt thông báo"!
                alarmManager.stopRingingOnly()
                alarmEvents.offer("NOTIF_DISMISSED")
                audioEngine.requestStop()
                if (!running) startForegroundAndLoop(skipStartupGreeting = true)
                return START_STICKY
            }
            ACTION_ALARM_STOP_AWAKE -> {
                // User explicitly tapped "✅ Tôi dậy rồi (Tắt hẳn)" button!
                alarmManager.stopRingingOnly()
                alarmEvents.offer("STOP_AWAKE")
                audioEngine.requestStop()
                if (!running) {
                    Thread {
                        alarmManager.stopAlarmCompletely()
                        MipuStateBus.log("⏰ Chủ nhân đã tắt báo thức!")
                        voicePlayer.speakBlocking(ALARM_GOOD_DAY_TEXT)
                    }.start()
                    return START_NOT_STICKY
                }
                return START_STICKY
            }
            ACTION_TEST_ALARM_10S -> {
                val triggerAt = System.currentTimeMillis() + 10_000L
                val hhmm = alarmManager.scheduleAlarm(triggerAt, "Thử 10 giây")
                MipuStateBus.log("⏰ Đã đặt báo thức thử sau 10 giây (lúc $hhmm)!")
                if (!running) startForegroundAndLoop(skipStartupGreeting = true)
                return START_STICKY
            }
            ACTION_CANCEL_ALARM -> {
                alarmMode = AlarmMode.IDLE
                alarmEvents.clear()
                alarmManager.cancelScheduledAlarm()
                alarmManager.stopAlarmCompletely()
                MipuStateBus.log("⏰ Đã hủy và tắt báo thức!")
                return if (running) START_STICKY else START_NOT_STICKY
            }
            ACTION_TEST_SPEAKER -> {
                if (running) {
                    manualCommands.offer("__TEST_SPEAKER__")
                    audioEngine.requestStop()
                } else {
                    Thread {
                        audioEngine.refreshAudioDeviceSummary()
                        MipuStateBus.log("🔊 Đang kiểm tra loa điện thoại...")
                        voicePlayer.playChime(587.0, 880.0, 80)
                        voicePlayer.speakBlocking("Alo chủ nhân ơi! Loa điện thoại của Mipu đã kết nối to và rõ ràng rồi ạ!")
                        MipuStateBus.log("✅ Kiểm tra loa hoàn tất!")
                    }.start()
                }
                return if (running) START_STICKY else START_NOT_STICKY
            }
            ACTION_TEST_MIC -> {
                if (running) {
                    manualCommands.offer("__TEST_MIC__")
                    audioEngine.requestStop()
                    return START_STICKY
                } else {
                    Thread { runMicAndSpeakerHardwareTest() }.start()
                    return START_NOT_STICKY
                }
            }
            ACTION_WAKE_NOW -> {
                MipuStateBus.inConversation = true
                manualCommands.offer("__WAKE_NOW__")
                audioEngine.requestStop()
                if (!running) startForegroundAndLoop(skipStartupGreeting = false)
                return START_STICKY
            }
            ACTION_TEXT_QUERY -> {
                val txt = intent.getStringExtra(EXTRA_TEXT)?.trim()
                if (!txt.isNullOrEmpty()) {
                    manualCommands.offer(txt)
                    audioEngine.requestStop()
                }
                if (!running) startForegroundAndLoop(skipStartupGreeting = true)
                return START_STICKY
            }
            ACTION_INCOMING_MESSAGE -> {
                val app = intent.getStringExtra("msg_app") ?: "Tin nhắn"
                val sender = intent.getStringExtra("msg_sender") ?: "Ai đó"
                val text = intent.getStringExtra("msg_text") ?: ""
                if (text.isNotEmpty() && running) {
                    manualCommands.offer("__INCOMING__|$app|$sender|$text")
                    audioEngine.requestStop()
                }
                return START_STICKY
            }
            ACTION_REMINDER_TRIGGER -> {
                val label = intent.getStringExtra(MipuAlarmReceiver.EXTRA_LABEL) ?: "tới giờ công việc đã hẹn"
                val rid = intent.getIntExtra(MipuAlarmReceiver.EXTRA_REMINDER_ID, 0)
                manualCommands.offer("__REMINDER__|$rid|$label")
                audioEngine.requestStop()
                if (!running) startForegroundAndLoop(skipStartupGreeting = true)
                return START_STICKY
            }
            ACTION_STOP_MEETING_SUMMARY -> {
                manualCommands.offer("__STOP_MEETING__")
                audioEngine.requestStop()
                return if (running) START_STICKY else START_NOT_STICKY
            }
            ACTION_STOP_SLEEP_SOUND -> {
                sleepSoundPlayer.stopSilent()
                MipuStateBus.log("🌙 Đã tắt âm thanh ru ngủ")
                return if (running) START_STICKY else START_NOT_STICKY
            }
            else -> {
                saveEnabledPref(true)
                if (!running) startForegroundAndLoop(skipStartupGreeting = false)
                return START_STICKY
            }
        }
    }

    private fun isUserAwakeReply(alts: List<String>, requireExplicitWakeWord: Boolean = false): Boolean {
        for (a in alts) {
            val t = a.trim()
            if (t.isEmpty()) continue
            if (notAwakeNegativeRegex.containsMatchIn(t)) continue
            if (requireExplicitWakeWord) {
                if (Regex("(?:tôi\\s+d[ậạ]y\\s+rồi|d[ậạ]y\\s+rồi|đã\\s+d[ậạ]y|tắt\\s+báo\\s+thức|tắt\\s+hẳn)", RegexOption.IGNORE_CASE).containsMatchIn(t)) {
                    return true
                }
            } else {
                if (awakeConfirmRegex.containsMatchIn(t)) return true
            }
        }
        return false
    }

    private fun wakeScreenBriefly() {
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            @Suppress("DEPRECATION")
            val screenLock = pm.newWakeLock(
                PowerManager.FULL_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP or PowerManager.ON_AFTER_RELEASE,
                "MipuAI::AlarmScreenWake"
            )
            screenLock.acquire(15_000L)
        } catch (_: Exception) {}
    }

    /** Handle the complete Smart Wake-Up Alarm lifecycle seamlessly! */
    private fun runAlarmLoopStep() {
        // 1. Drain latest alarm events first (instant response to notification swipe or stop button!)
        val ev = alarmEvents.poll()
        when (ev) {
            "TRIGGER" -> {
                wakeScreenBriefly()
                MipuStateBus.isAlarmActive = true
                alarmMode = AlarmMode.RINGING_INITIAL
                MipuStateBus.updateStatus("⏰ ĐANG BÁO THỨC! Tắt thông báo để Mipu hỏi đã dậy chưa")
                MipuStateBus.log("⏰ ĐẾN GIỜ BÁO THỨC MIPU! Vuốt tắt thông báo để trả lời Mipu nhé!")
                alarmManager.showAlarmNotification(escalatedMax = false, label = currentAlarmLabel)
                alarmManager.startRinging(maxVolume = false)
                updateNotif("⏰ Đang báo thức! Vuốt tắt thông báo hoặc nói 'Tôi dậy rồi'")
                return
            }
            "NOTIF_DISMISSED" -> {
                if (alarmMode == AlarmMode.IDLE && !MipuStateBus.isAlarmActive) return
                alarmMode = AlarmMode.ASKING_AWAKE
                alarmManager.stopRingingOnly()
                alarmManager.dismissAlarmNotification()
                MipuStateBus.updateStatus("🌸 Chủ nhân đã dậy chưa ạ? (Mipu đang nghe...)")
                MipuStateBus.log("🔕 Chủ nhân vừa tắt thông báo báo thức -> Mipu hỏi: \"$ALARM_ASK_TEXT\"")
                voicePlayer.playChime(587.0, 784.0, 65)
                voicePlayer.speakBlocking(ALARM_ASK_TEXT)
                Thread.sleep(240)

                // Listen for user's answer (up to 9s, ultra-sensitive for sleepy/quiet morning voice!)
                audioEngine.resetStop()
                val alts = audioEngine.listenOnce(
                    waitTimeoutSec = 9.0f,
                    maxPhraseSec = 5.0f,
                    silenceStopSec = 0.72f,
                    isStandby = false
                )
                // Check if user tapped Stop button while we were listening
                if (alarmEvents.peek() == "STOP_AWAKE") return

                if (alts.isNotEmpty()) {
                    MipuStateBus.log("Chủ nhân trả lời báo thức: ${alts[0]}" + if (alts.size > 1) " (${alts.drop(1).take(2).joinToString(", ")})" else "")
                } else {
                    MipuStateBus.log("Chủ nhân chưa trả lời (im lặng) -> tăng âm lượng báo thức tối đa!")
                }

                if (isUserAwakeReply(alts, requireExplicitWakeWord = false)) {
                    finishAlarmAwake()
                } else {
                    escalateAlarmToMaxVolume()
                }
                return
            }
            "STOP_AWAKE" -> {
                finishAlarmAwake()
                return
            }
        }

        // 2. Ongoing ringing state (Initial 72% OR Escalated 100% MAX volume!)
        if (alarmMode == AlarmMode.RINGING_INITIAL || alarmMode == AlarmMode.ESCALATED_MAX) {
            val isMax = (alarmMode == AlarmMode.ESCALATED_MAX)
            // Ring in 7-second bursts, checking every 140ms so dismissing notification responds INSTANTLY!
            for (i in 0 until 50) {
                if (!running || alarmEvents.isNotEmpty() || alarmMode == AlarmMode.IDLE) return
                Thread.sleep(140)
            }
            if (!running || alarmEvents.isNotEmpty() || alarmMode == AlarmMode.IDLE) return

            // Brief 4-second hands-free voice check: lets user shout "Tôi dậy rồi" / "Dậy rồi" / "Tắt báo thức"!
            alarmManager.stopRingingOnly()
            MipuStateBus.updateStatus(
                if (isMax) "🔊 Mức MAX 100% — Nói \"Tôi dậy rồi\" hoặc \"Dậy rồi\" để tắt!"
                else "⏰ Đang báo thức — Tắt thông báo hoặc nói \"Tôi dậy rồi\"!"
            )
            Thread.sleep(220)
            audioEngine.resetStop()
            val alts = audioEngine.listenOnce(
                waitTimeoutSec = 4.2f,
                maxPhraseSec = 4.0f,
                silenceStopSec = 0.65f,
                isStandby = false
            )
            if (alarmEvents.isNotEmpty() || alarmMode == AlarmMode.IDLE) return

            if (alts.isNotEmpty()) {
                MipuStateBus.log("Nghe trong lúc báo thức: ${alts[0]}")
                if (isUserAwakeReply(alts, requireExplicitWakeWord = true)) {
                    finishAlarmAwake()
                    return
                }
                if (notAwakeNegativeRegex.containsMatchIn(alts[0]) && !isMax) {
                    escalateAlarmToMaxVolume()
                    return
                }
            }
            // Still not awake -> keep ringing (at MAX 100% if escalated!)
            alarmManager.startRinging(maxVolume = isMax)
        }
    }

    private fun escalateAlarmToMaxVolume() {
        alarmMode = AlarmMode.ESCALATED_MAX
        MipuStateBus.isAlarmActive = true
        MipuStateBus.updateStatus("🔊 CHƯA DẬY -> BÁO THỨC ÂM LƯỢNG TỐI ĐA 100%!")
        MipuStateBus.log("🔊 Chủ nhân chưa dậy -> TĂNG ÂM LƯỢNG BÁO THỨC LÊN HẾT CỠ 100%!")
        voicePlayer.speakBlocking(ALARM_ESCALATE_TEXT)
        Thread.sleep(150)
        alarmManager.showAlarmNotification(escalatedMax = true, label = currentAlarmLabel)
        alarmManager.startRinging(maxVolume = true)
        updateNotif("🔊 BÁO THỨC 100%! Nói 'Tôi dậy rồi' hoặc bấm Tắt báo thức")
    }

    private fun finishAlarmAwake() {
        alarmMode = AlarmMode.IDLE
        alarmEvents.clear()
        alarmManager.stopAlarmCompletely()
        MipuStateBus.isAlarmActive = false
        MipuStateBus.inConversation = false
        MipuStateBus.updateStatus("☀️ Chúc chủ nhân một ngày làm việc thật vui vẻ!")
        MipuStateBus.log("✅ Đã tắt báo thức -> Mipu chúc & điểm tin buổi sáng!")
        voicePlayer.playChime(523.0, 880.0, 75)
        voicePlayer.speakBlocking(ALARM_GOOD_DAY_TEXT)
        // Automatic 15-second Morning Daily Briefing (Exact weather + Today's reminders + Top 2 VN news!)
        try {
            val briefing = crossDeviceBridge.buildMorningBriefing()
            MipuStateBus.log("☀️ Điểm tin buổi sáng: $briefing")
            voicePlayer.speakBlocking(briefing)
        } catch (_: Exception) {}
        updateNotif("Đang chờ gọi \"Hey Mipu\" hoặc \"Mipu ơi\"...")
        Thread.sleep(200)
    }

    private fun runMicAndSpeakerHardwareTest() {
        audioEngine.refreshAudioDeviceSummary()
        MipuStateBus.updateStatus("🎙️ Đang thu thử Micro 2.6 giây — hãy nói gì đó...")
        MipuStateBus.log("🎙️ Bắt đầu thu thử Micro 2.6 giây (nói nhỏ cũng được)...")
        voicePlayer.playChime(523.0, 659.0, 65)
        Thread.sleep(220)
        val (pcm, peakRms) = audioEngine.recordTestSample(2.6f)
        MipuStateBus.log("🎙️ Đã thu xong (độ lớn đỉnh RMS=${"%.4f".format(peakRms)}). Đang phát lại ra loa & nhận diện...")
        MipuStateBus.updateStatus("🔊 Đang phát lại giọng vừa thu ra loa...")
        if (pcm.isNotEmpty()) {
            voicePlayer.playRawPcm16Blocking(pcm)
            val alts = audioEngine.transcribePcm(pcm, "vi-VN", 3)
            if (alts.isNotEmpty()) {
                val heard = alts[0]
                MipuStateBus.log("✅ Micro + Loa OK! Mipu nghe rõ: \"$heard\"")
                voicePlayer.speakBlocking("Micro và loa hoạt động rất tốt ạ! Em nghe rõ chủ nhân vừa nói: $heard")
            } else {
                MipuStateBus.log("⚠️ Micro có thu tiếng (RMS=${"%.4f".format(peakRms)}) nhưng chưa rõ lời — chủ nhân thử nói gần mic hơn một chút nhé!")
                voicePlayer.speakBlocking("Micro và loa đã kết nối rồi ạ, chủ nhân thử nói lại gần mic hơn một chút nhé!")
            }
        } else {
            MipuStateBus.log("❌ Không mở được Micro! Kiểm tra quyền Micro cho Mipu AI.")
            voicePlayer.speakBlocking("Em chưa nhận được tín hiệu Micro, chủ nhân kiểm tra quyền Micro giúp em nhé!")
        }
        MipuStateBus.updateStatus(
            if (running) "🎙️ Đang chạy ngầm chờ \"Hey Mipu\" / \"Mipu ơi\"..."
            else "Mipu đang nghỉ — bấm Bật để chạy ngầm 24/7"
        )
    }

    private fun saveEnabledPref(enabled: Boolean) {
        getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_AUTOSTART, enabled).apply()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NotificationManager::class.java)
            val ch = NotificationChannel(
                CHANNEL_ID,
                "Mipu AI Chạy Ngầm 24/7",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Giữ Micro, Loa & Báo thức thông minh Mipu hoạt động 24/7"
                setShowBadge(false)
            }
            nm.createNotificationChannel(ch)
        }
    }

    private fun buildNotification(subtitle: String): Notification {
        val openPi = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val wakePi = PendingIntent.getService(
            this, 1, Intent(this, MipuBackgroundService::class.java).setAction(ACTION_WAKE_NOW),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopPi = PendingIntent.getService(
            this, 2, Intent(this, MipuBackgroundService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_mipu_launcher)
            .setContentTitle("🌸 Mipu AI — Micro, Loa & Báo thức 24/7")
            .setContentText(subtitle)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(openPi)
            .addAction(0, "🎙️ Nói ngay", wakePi)
            .addAction(0, "⏹️ Tắt ngầm", stopPi)
            .build()
    }

    private fun updateNotif(subtitle: String) {
        try {
            val nm = getSystemService(NotificationManager::class.java)
            nm.notify(NOTIF_ID, buildNotification(subtitle))
        } catch (_: Exception) {}
    }

    private fun startForegroundAndLoop(skipStartupGreeting: Boolean) {
        val notif = buildNotification("Đang chờ gọi \"Hey Mipu\" hoặc \"Mipu ơi\"...")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val fgsTypes = if (locationWeather.hasLocationPermission()) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE or ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
            } else {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            }
            try {
                ServiceCompat.startForeground(this, NOTIF_ID, notif, fgsTypes)
            } catch (_: Throwable) {
                // Safe fallback if Android 14+ rejects location FGS before background permission is granted
                ServiceCompat.startForeground(this, NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
            }
        } else {
            startForeground(NOTIF_ID, notif)
        }

        try {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "MipuAI::BackgroundMicLock").apply {
                setReferenceCounted(false)
                acquire()
            }
        } catch (_: Exception) {}

        running = true
        MipuStateBus.isRunning = true
        MipuStateBus.updateStatus("Đang khởi động Micro, Loa & Báo thức Mipu 24/7...")

        workerThread = Thread({ mainLoop(skipStartupGreeting) }, "MipuBackgroundWorker").apply { start() }
    }

    private fun mainLoop(skipStartupGreeting: Boolean) {
        MipuStateBus.log("=== MIPU ANDROID 24/7 (MICRO • LOA • BÁO THỨC THÔNG MINH) ĐÃ BẬT ===")
        voicePlayer.preloadCommonPhrasesAsync()
        Thread { appLauncher.refreshAppIndex(true) }.start()
        Thread { contactCaller.loadContacts(true) }.start()
        locationWeather.startContinuousTracking { loc, wx ->
            val wxBit = if (wx != null) " • ${wx.tempDisplay}°C ${wx.descriptionVi}" else ""
            MipuStateBus.log("📍 Tự cập nhật vị trí mới: ${loc.displayAddress}$wxBit")
            if (!MipuStateBus.inConversation) {
                updateNotif("📍 ${loc.shortCity}$wxBit — gọi \"Hey Mipu\" để trò chuyện")
            }
        }
        alarmManager.syncNextAlarmDisplay()

        // Keep Render Cloud permanently warm + 3-Way Sync (Phone <-> Tablet <-> PC) every 60s!
        Thread({
            var tick = 0
            while (running) {
                try {
                    memoryStore.syncWithCloudNow()
                    if (tick % 9 == 0) {
                        locationWeather.refreshLocationAndWeather(forceLocation = (tick == 0), preferGpsOverPin = true)
                        val lowBatMsg = deviceControl.checkLowBatteryAlertOnce()
                        if (lowBatMsg != null && !MipuStateBus.isAlarmActive) {
                            manualCommands.offer("__ALERT_SPEAK__|$lowBatMsg")
                            audioEngine.requestStop()
                        }
                    }
                } catch (_: Exception) {}
                tick++
                try { Thread.sleep(60_000L) } catch (_: InterruptedException) { break }
            }
        }, "MipuCloudKeepAlive").start()

        // Pre-cache smart alarm spoken prompts in background so they play with 0ms delay!
        Thread {
            try {
                voicePlayer.fetchTtsFile(ALARM_ASK_TEXT)
                voicePlayer.fetchTtsFile(ALARM_GOOD_DAY_TEXT)
                voicePlayer.fetchTtsFile(ALARM_ESCALATE_TEXT)
            } catch (_: Exception) {}
        }.start()

        audioEngine.resetStop()
        if (!skipStartupGreeting) {
            audioEngine.calibrateNoise(0.8f)
            voicePlayer.playChime(523.0, 784.0, 70)
            voicePlayer.speakBlocking("Dạ, trợ lý Mipu chạy ngầm trên điện thoại đã sẵn sàng rồi ạ. Chủ nhân chỉ cần gọi Hey Mipu bất cứ lúc nào nhé!")
            Thread.sleep(280)
        } else {
            audioEngine.calibrateNoise(0.4f)
        }

        var convLastActivity = 0L

        while (running) {
            try {
                // Pause background mic cleanly while a real phone call is ringing or active so Mipu NEVER interferes!
                val am = getSystemService(Context.AUDIO_SERVICE) as android.media.AudioManager
                if (am.mode == android.media.AudioManager.MODE_IN_CALL ||
                    am.mode == android.media.AudioManager.MODE_RINGTONE ||
                    am.mode == android.media.AudioManager.MODE_IN_COMMUNICATION
                ) {
                    Thread.sleep(1000)
                    continue
                }

                // PRIORITY 0: Smart Wake-Up Alarm State Machine takes highest priority!
                if (alarmMode != AlarmMode.IDLE || alarmEvents.isNotEmpty()) {
                    runAlarmLoopStep()
                    continue
                }

                // PRIORITY 1: Manual UI actions (Test Speaker, Test Mic, Wake Now, Text Query)
                val manual = manualCommands.poll()
                if (manual != null) {
                    audioEngine.resetStop()
                    when (manual) {
                        "__TEST_SPEAKER__" -> {
                            MipuStateBus.log("🔊 Đang kiểm tra loa điện thoại...")
                            voicePlayer.playChime(587.0, 880.0, 80)
                            voicePlayer.speakBlocking("Alo chủ nhân ơi! Loa điện thoại của Mipu đã kết nối to và rõ ràng rồi ạ!")
                            MipuStateBus.log("✅ Kiểm tra loa hoàn tất!")
                            Thread.sleep(260)
                            continue
                        }
                        "__TEST_MIC__" -> {
                            runMicAndSpeakerHardwareTest()
                            Thread.sleep(260)
                            continue
                        }
                        "__STOP_MEETING__" -> {
                            brain.stopMeetingAndSpeakSummary()
                            MipuStateBus.inConversation = true
                            convLastActivity = System.currentTimeMillis()
                            Thread.sleep(100)
                            continue
                        }
                        "__WAKE_NOW__" -> {
                            MipuStateBus.inConversation = true
                            convLastActivity = System.currentTimeMillis()
                            MipuStateBus.updateStatus("Đang trò chuyện liên tục với chủ nhân...")
                            updateNotif("💬 Đang trò chuyện liên tục — cứ nói tự nhiên!")
                            voicePlayer.playChime(523.0, 784.0, 65)
                            voicePlayer.speakBlocking(MipuVoicePlayer.GREETING_TEXT)
                            Thread.sleep(260)
                            continue
                        }
                        else -> {
                            if (manual.startsWith("__INCOMING__|")) {
                                val parts = manual.split("|", limit = 4)
                                if (parts.size == 4) {
                                    val app = parts[1]
                                    val sender = parts[2]
                                    val msgTxt = parts[3]
                                    val announce = "$sender vừa nhắn trên $app: $msgTxt. Chủ nhân có muốn em nhắn lại không nè?"
                                    MipuStateBus.updateStatus("📩 Tin nhắn mới từ $sender ($app)")
                                    brain.markPendingIncomingReply(app, sender)
                                    voicePlayer.playChime(659.0, 880.0, 50)
                                    voicePlayer.speakBlocking(announce)
                                    MipuStateBus.inConversation = true
                                    convLastActivity = System.currentTimeMillis()
                                    Thread.sleep(150)
                                }
                                continue
                            }
                            if (manual.startsWith("__REMINDER__|")) {
                                val parts = manual.split("|", limit = 3)
                                val rid = parts.getOrNull(1)?.toIntOrNull() ?: 0
                                val label = parts.getOrNull(2) ?: "tới giờ hẹn rồi ạ"
                                if (rid > 0) memoryStore.removeReminderById(rid)
                                wakeScreenBriefly()
                                val say = "Chủ nhân ơi, tới giờ em nhắc việc rồi nè: $label! Chủ nhân nhớ làm nhé!"
                                MipuStateBus.log("📌 Nhắc việc đến giờ: $label")
                                voicePlayer.playChime(587.0, 880.0, 75)
                                voicePlayer.speakBlocking(say)
                                MipuStateBus.inConversation = true
                                convLastActivity = System.currentTimeMillis()
                                Thread.sleep(150)
                                continue
                            }
                            if (manual.startsWith("__ALERT_SPEAK__|")) {
                                val say = manual.removePrefix("__ALERT_SPEAK__|")
                                MipuStateBus.log("🔋 $say")
                                voicePlayer.playChime(523.0, 659.0, 60)
                                voicePlayer.speakBlocking(say)
                                Thread.sleep(150)
                                continue
                            }
                            MipuStateBus.log("Chủ nhân: $manual")
                            MipuStateBus.updateStatus("Mipu đang trả lời...")
                            val (_, pauseAfter) = brain.handleAndSpeak(manual)
                            MipuStateBus.inConversation = !pauseAfter
                            convLastActivity = System.currentTimeMillis()
                            Thread.sleep(150)
                            continue
                        }
                    }
                }

                // Do not compete with Lecture/Meeting Recorder's dedicated AudioRecord while recording!
                if (meetingRecorder.isRecording()) {
                    MipuStateBus.updateStatus("🔴 Đang ghi âm bài giảng / cuộc họp (nói \"Mipu dừng ghi âm\" để tóm tắt)...")
                    Thread.sleep(600)
                    continue
                }

                audioEngine.resetStop()

                // PRIORITY 2: CONTINUOUS CONVERSATION MODE (3-minute window or Unlimited!)
                if (MipuStateBus.inConversation) {
                    val now = System.currentTimeMillis()
                    if (!MipuStateBus.alwaysChatMode && (now - convLastActivity) >= CONV_IDLE_TIMEOUT_MS) {
                        MipuStateBus.log("[Im lặng 3 phút -> quay về chế độ chờ Hey Mipu]")
                        voicePlayer.playChime(587.0, 440.0, 65)
                        MipuStateBus.inConversation = false
                        MipuStateBus.updateStatus("Đang chạy ngầm chờ \"Hey Mipu\"...")
                        updateNotif("Đang chờ gọi \"Hey Mipu\" hoặc \"Mipu ơi\"...")
                        Thread.sleep(220)
                        continue
                    }

                    MipuStateBus.updateStatus(
                        if (MipuStateBus.activeModeText.isNotEmpty()) "${MipuStateBus.activeModeText} — đang nghe..."
                        else if (MipuStateBus.alwaysChatMode) "♾️ Giao tiếp liên tục KHÔNG GIỚI HẠN..."
                        else "💬 Đang lắng nghe liên tục (Turbo 50ms • Barge-In BẬT)..."
                    )
                    val alts = audioEngine.listenOnce(
                        waitTimeoutSec = 10.0f,
                        maxPhraseSec = 12.0f,
                        silenceStopSec = 0.42f,
                        isStandby = false,
                        bilingual = brain.isBilingualModeActive()
                    )
                    if (alarmEvents.isNotEmpty() || alts.isEmpty()) continue
                    val heard = alts[0]
                    convLastActivity = System.currentTimeMillis()
                    MipuStateBus.lastHeard = heard
                    MipuStateBus.log("Chủ nhân: $heard")

                    if (brain.continuousOnRegex.containsMatchIn(heard)) {
                        MipuStateBus.alwaysChatMode = true
                        voicePlayer.speakBlocking("Dạ em đã bật chế độ giao tiếp liên tục không giới hạn rồi ạ! Chủ nhân cứ nói chuyện thoải mái, khi nào nghỉ chỉ cần nói Tạm biệt nhé!")
                        convLastActivity = System.currentTimeMillis()
                        voicePlayer.playChime(587.0, 740.0, 55)
                        Thread.sleep(260)
                        continue
                    }
                    if (brain.continuousOffRegex.containsMatchIn(heard)) {
                        MipuStateBus.alwaysChatMode = false
                        voicePlayer.speakBlocking("Dạ em đã tắt chế độ không giới hạn, vẫn lắng nghe liên tục 3 phút sau mỗi câu nói ạ.")
                        convLastActivity = System.currentTimeMillis()
                        voicePlayer.playChime(587.0, 740.0, 55)
                        Thread.sleep(260)
                        continue
                    }
                    if (brain.sleepMipuRegex.containsMatchIn(heard)) {
                        MipuStateBus.log("😴 Chủ nhân nói ngừng lại -> Mipu vào chế độ ngủ chờ Mipu / Hey Mipu / Mipu ơi")
                        brain.handleAndSpeak(heard)
                        MipuStateBus.inConversation = false
                        MipuStateBus.alwaysChatMode = false
                        MipuStateBus.updateStatus("😴 Mipu đang ở chế độ ngủ — gọi \"Mipu\", \"Hey Mipu\" hoặc \"Mipu ơi\"...")
                        updateNotif("😴 Mipu đang ngủ — gọi \"Mipu\", \"Hey Mipu\" hoặc \"Mipu ơi\"")
                        Thread.sleep(220)
                        continue
                    }
                    if (brain.endChatRegex.containsMatchIn(heard)) {
                        MipuStateBus.log("[Kết thúc cuộc trò chuyện -> về chế độ chờ ngầm]")
                        voicePlayer.speakBlocking("Dạ, em Mipu tạm nghỉ chờ chủ nhân nhé! Khi nào cần chủ nhân cứ gọi Hey Mipu ạ.")
                        MipuStateBus.inConversation = false
                        MipuStateBus.alwaysChatMode = false
                        updateNotif("Đang chờ gọi \"Hey Mipu\" hoặc \"Mipu ơi\"...")
                        Thread.sleep(260)
                        continue
                    }
                    if (brain.isStandaloneWake(heard)) {
                        voicePlayer.playChime(523.0, 784.0, 65)
                        voicePlayer.speakBlocking(MipuVoicePlayer.GREETING_TEXT)
                        convLastActivity = System.currentTimeMillis()
                        Thread.sleep(260)
                        continue
                    }

                    val (_, stripped) = brain.extractWakeWord(heard)
                    val query = stripped.ifEmpty { heard }
                    MipuStateBus.updateStatus("Mipu đang trả lời...")
                    val (_, pauseAfter) = brain.handleAndSpeak(query)
                    if (pauseAfter) {
                        MipuStateBus.inConversation = false
                        MipuStateBus.alwaysChatMode = false
                        updateNotif("Đang chờ gọi \"Hey Mipu\" hoặc \"Mipu ơi\"...")
                    } else {
                        convLastActivity = System.currentTimeMillis()
                        // If user interrupted Mipu via Barge-In, listen IMMEDIATELY with 0ms delay!
                        if (!voicePlayer.wasInterruptedByBargeIn) Thread.sleep(70)
                    }
                    continue
                }

                // PRIORITY 3: SILENT STANDBY MODE (Zero beeps, works with screen OFF & across ALL apps!)
                MipuStateBus.updateStatus("🎙️ Đang chạy ngầm chờ \"Hey Mipu\" / \"Mipu ơi\"...")
                val alts = audioEngine.listenOnce(
                    waitTimeoutSec = 15.0f,
                    maxPhraseSec = 6.0f,
                    silenceStopSec = 0.62f,
                    isStandby = true
                )
                if (alarmEvents.isNotEmpty() || alts.isEmpty()) continue
                val top = alts[0]
                MipuStateBus.lastHeard = top
                MipuStateBus.log("Nghe (chờ): $top" + if (alts.size > 1) " (${alts.drop(1).take(2).joinToString(", ")})" else "")

                val directCmd = brain.matchDirectStandbyCommand(alts)
                if (directCmd != null) {
                    MipuStateBus.log("[Lệnh nhanh]: $directCmd")
                    voicePlayer.playChime(659.0, 880.0, 55)
                    val (_, pauseAfter) = brain.handleAndSpeak(directCmd)
                    if (!pauseAfter) {
                        MipuStateBus.inConversation = true
                        convLastActivity = System.currentTimeMillis()
                        updateNotif("💬 Đang trò chuyện liên tục...")
                        voicePlayer.playChime(587.0, 740.0, 55)
                    }
                    Thread.sleep(260)
                    continue
                }

                var woke = false
                var inlineCmd = ""
                for (a in alts) {
                    val (ok, cmd) = brain.extractWakeWord(a)
                    if (ok) {
                        woke = true
                        inlineCmd = cmd
                        break
                    }
                }
                if (!woke) continue

                MipuStateBus.inConversation = true
                convLastActivity = System.currentTimeMillis()
                updateNotif("💬 Đang trò chuyện liên tục với chủ nhân...")

                if (inlineCmd.isNotEmpty()) {
                    MipuStateBus.log("[Lệnh 1 hơi]: $inlineCmd")
                    voicePlayer.playChime(659.0, 880.0, 55)
                    val (_, pauseAfter) = brain.handleAndSpeak(inlineCmd)
                    if (pauseAfter) {
                        MipuStateBus.inConversation = false
                        updateNotif("Đang chờ gọi \"Hey Mipu\" hoặc \"Mipu ơi\"...")
                    } else {
                        convLastActivity = System.currentTimeMillis()
                        voicePlayer.playChime(587.0, 740.0, 55)
                        Thread.sleep(260)
                    }
                } else {
                    MipuStateBus.log("[Đánh thức]: $top -> ${MipuVoicePlayer.GREETING_TEXT}")
                    voicePlayer.playChime(523.0, 784.0, 65)
                    voicePlayer.speakBlocking(MipuVoicePlayer.GREETING_TEXT)
                    convLastActivity = System.currentTimeMillis()
                    Thread.sleep(260)
                }
            } catch (_: InterruptedException) {
                break
            } catch (e: Exception) {
                MipuStateBus.log("Lỗi vòng lặp nền: ${e.message}")
                try { Thread.sleep(1000) } catch (_: InterruptedException) { break }
            }
        }
    }

    private fun stopSelfClean() {
        running = false
        alarmMode = AlarmMode.IDLE
        MipuStateBus.isRunning = false
        MipuStateBus.isAlarmActive = false
        MipuStateBus.inConversation = false
        MipuStateBus.alwaysChatMode = false
        MipuStateBus.updateMicLevel(0)
        MipuStateBus.updateStatus("Mipu đang tạm dừng — bấm Bật để chạy ngầm 24/7")
        alarmManager.stopAlarmCompletely()
        audioEngine.requestStop()
        voicePlayer.stopSpeaking()
        workerThread?.interrupt()
        try {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        } catch (_: Exception) {}
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        running = false
        alarmMode = AlarmMode.IDLE
        MipuStateBus.isRunning = false
        MipuStateBus.isAlarmActive = false
        alarmManager.stopRingingOnly()
        sleepSoundPlayer.stopSilent()
        locationWeather.stopContinuousTracking()
        audioEngine.shutdown()
        voicePlayer.shutdown()
        workerThread?.interrupt()
        try {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        } catch (_: Exception) {}
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
