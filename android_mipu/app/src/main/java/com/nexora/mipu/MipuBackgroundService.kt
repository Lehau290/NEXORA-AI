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
 * True 24/7 Android Background Microphone & Speaker Foreground Service!
 * Stays alive across Home Screen, Zalo, TikTok, Facebook, Games, AND Screen Off (PARTIAL_WAKE_LOCK).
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
        const val EXTRA_TEXT = "extra_text"
        const val PREFS_NAME = "mipu_prefs"
        const val KEY_AUTOSTART = "background_enabled"
        private const val CONV_IDLE_TIMEOUT_MS = 180_000L
    }

    private lateinit var audioEngine: MipuAudioEngine
    private lateinit var voicePlayer: MipuVoicePlayer
    private lateinit var appLauncher: MipuAppLauncher
    private lateinit var brain: MipuBrain

    private var wakeLock: PowerManager.WakeLock? = null
    private var workerThread: Thread? = null
    private val manualCommands = LinkedBlockingQueue<String>()
    @Volatile private var running = false

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        audioEngine = MipuAudioEngine(this)
        voicePlayer = MipuVoicePlayer(this)
        appLauncher = MipuAppLauncher(this)
        brain = MipuBrain(this, appLauncher, voicePlayer)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                saveEnabledPref(false)
                stopSelfClean()
                return START_NOT_STICKY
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
                if (!running) startForegroundAndLoop()
                return START_STICKY
            }
            ACTION_TEXT_QUERY -> {
                val txt = intent.getStringExtra(EXTRA_TEXT)?.trim()
                if (!txt.isNullOrEmpty()) {
                    manualCommands.offer(txt)
                    audioEngine.requestStop()
                }
                if (!running) startForegroundAndLoop()
                return START_STICKY
            }
            else -> {
                saveEnabledPref(true)
                if (!running) startForegroundAndLoop()
                return START_STICKY
            }
        }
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
                description = "Giữ Micro & Loa Mipu luôn hoạt động khi thoát ứng dụng hoặc tắt màn hình"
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
            .setContentTitle("🌸 Mipu AI — Micro & Loa 24/7")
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

    private fun startForegroundAndLoop() {
        val notif = buildNotification("Đang chờ gọi \"Hey Mipu\" hoặc \"Mipu ơi\"...")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceCompat.startForeground(
                this,
                NOTIF_ID,
                notif,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            )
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
        MipuStateBus.updateStatus("Đang khởi động Micro & Loa Mipu 24/7...")

        workerThread = Thread({ mainLoop() }, "MipuBackgroundWorker").apply { start() }
    }

    private fun mainLoop() {
        MipuStateBus.log("=== MIPU ANDROID MICRO & LOA 24/7 ĐÃ BẬT ===")
        voicePlayer.preloadCommonPhrasesAsync()
        Thread { appLauncher.refreshAppIndex(true) }.start()

        audioEngine.resetStop()
        audioEngine.calibrateNoise(0.8f)
        voicePlayer.playChime(523.0, 784.0, 70)
        voicePlayer.speakBlocking("Dạ, micro và loa của Mipu chạy ngầm đã sẵn sàng rồi ạ. Chủ nhân chỉ cần gọi Hey Mipu bất cứ lúc nào nhé!")
        Thread.sleep(280)

        var convLastActivity = 0L

        while (running) {
            try {
                // 0. Handle manual actions (Test Speaker, Test Mic, Wake Now, Text Query)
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
                            MipuStateBus.log("Chủ nhân: $manual")
                            MipuStateBus.updateStatus("Mipu đang trả lời...")
                            val (_, pauseAfter) = brain.handleAndSpeak(manual)
                            MipuStateBus.inConversation = !pauseAfter
                            convLastActivity = System.currentTimeMillis()
                            Thread.sleep(260)
                            continue
                        }
                    }
                }

                audioEngine.resetStop()

                // 1. CONTINUOUS CONVERSATION MODE (3-minute window or Unlimited!)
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
                        if (MipuStateBus.alwaysChatMode) "♾️ Giao tiếp liên tục KHÔNG GIỚI HẠN..."
                        else "💬 Đang lắng nghe liên tục (nói nhỏ vẫn nghe)..."
                    )
                    val alts = audioEngine.listenOnce(
                        waitTimeoutSec = 10.0f,
                        maxPhraseSec = 12.0f,
                        silenceStopSec = 0.80f,
                        isStandby = false
                    )
                    if (alts.isEmpty()) continue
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
                    MipuStateBus.updateStatus("Mipu đang suy nghĩ & trả lời...")
                    voicePlayer.playChime(659.0, 659.0, 45)
                    val (_, pauseAfter) = brain.handleAndSpeak(query)
                    if (pauseAfter) {
                        MipuStateBus.inConversation = false
                        MipuStateBus.alwaysChatMode = false
                        updateNotif("Đang chờ gọi \"Hey Mipu\" hoặc \"Mipu ơi\"...")
                    } else {
                        convLastActivity = System.currentTimeMillis()
                        voicePlayer.playChime(587.0, 740.0, 55)
                        Thread.sleep(260)
                    }
                    continue
                }

                // 2. SILENT STANDBY MODE (Zero beeps, works with screen OFF & across ALL apps!)
                MipuStateBus.updateStatus("🎙️ Đang chạy ngầm chờ \"Hey Mipu\" / \"Mipu ơi\"...")
                val alts = audioEngine.listenOnce(
                    waitTimeoutSec = 15.0f,
                    maxPhraseSec = 6.0f,
                    silenceStopSec = 0.62f,
                    isStandby = true
                )
                if (alts.isEmpty()) continue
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
        MipuStateBus.isRunning = false
        MipuStateBus.inConversation = false
        MipuStateBus.alwaysChatMode = false
        MipuStateBus.updateMicLevel(0)
        MipuStateBus.updateStatus("Mipu đang tạm dừng — bấm Bật để chạy ngầm 24/7")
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
        MipuStateBus.isRunning = false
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
