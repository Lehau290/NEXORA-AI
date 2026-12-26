package com.nexora.mipu

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList

object MipuStateBus {
    @Volatile var isRunning: Boolean = false
    @Volatile var statusText: String = "Mipu đang nghỉ — bấm Bật để chạy ngầm 24/7"
    @Volatile var inConversation: Boolean = false
    @Volatile var alwaysChatMode: Boolean = false
    @Volatile var ultraSensitive: Boolean = true
    @Volatile var forceSpeakerphone: Boolean = true
    @Volatile var lastHeard: String = ""
    @Volatile var micLevel: Int = 0 // 0..100 live VU meter
    @Volatile var audioDeviceInfo: String = "🎙️ Micro máy • 🔊 Loa ngoài"
    @Volatile var nextAlarmText: String = "Chưa đặt báo thức"
    @Volatile var isAlarmActive: Boolean = false
    @Volatile var currentLocationText: String = "📍 Đang định vị..."
    @Volatile var currentWeatherText: String = "⛅ Đang cập nhật thời tiết..."
    @Volatile var autoReadMessagesEnabled: Boolean = true
    @Volatile var bargeInEnabled: Boolean = true
    @Volatile var activeModeText: String = ""
    @Volatile var sleepSoundText: String = ""
    @Volatile var meetingRecording: Boolean = false
    @Volatile var activeGameText: String = ""
    @Volatile var lastIncomingSummary: String = ""
    @Volatile var pendingPcScreenshotB64: String? = null

    private val logs = ArrayList<String>()
    private val listeners = CopyOnWriteArrayList<() -> Unit>()
    private val levelListeners = CopyOnWriteArrayList<(Int) -> Unit>()
    private val timeFmt = SimpleDateFormat("HH:mm:ss", Locale.getDefault())

    fun addListener(listener: () -> Unit) {
        listeners.add(listener)
    }

    fun removeListener(listener: () -> Unit) {
        listeners.remove(listener)
    }

    fun addLevelListener(listener: (Int) -> Unit) {
        levelListeners.add(listener)
    }

    fun removeLevelListener(listener: (Int) -> Unit) {
        levelListeners.remove(listener)
    }

    fun updateMicLevel(level: Int) {
        val clamped = level.coerceIn(0, 100)
        micLevel = clamped
        for (l in levelListeners) {
            try { l(clamped) } catch (_: Exception) {}
        }
    }

    fun notifyChanged() {
        for (l in listeners) {
            try { l() } catch (_: Exception) {}
        }
    }

    fun updateStatus(text: String) {
        statusText = text
        notifyChanged()
    }

    @Synchronized
    fun log(msg: String) {
        val line = "[${timeFmt.format(Date())}] $msg"
        logs.add(line)
        if (logs.size > 80) {
            logs.removeAt(0)
        }
        notifyChanged()
    }

    @Synchronized
    fun getLogsText(): String {
        return if (logs.isEmpty()) {
            "🌸 Sẵn sàng chạy ngầm 24/7 trên điện thoại!\n• Nói \"Đặt báo thức 6 giờ 30\" hoặc \"Báo thức sau 1 phút\".\n• Khi tắt thông báo báo thức, Mipu sẽ hỏi \"Chủ nhân đã dậy chưa ạ?\"!"
        } else {
            logs.joinToString("\n")
        }
    }
}
