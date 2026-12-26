package com.nexora.mipu

import android.content.Context
import android.content.Intent
import android.os.Build
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.Calendar
import java.util.TimeZone
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.roundToInt

/**
 * 100% Server-Independent Brain for Mipu Android:
 * - Works smoothly even when PC local server is OFF (and even if Render Cloud is OFF!):
 *   1. Direct on-phone Weather (Open-Meteo), YouTube, Alarms, Apps, Date/Time, Flashlight, Volume, Creator
 *   2. Optional Direct Gemini API Key stored privately on phone (calls Google Gemini + Bing/News directly!)
 *   3. Warm Render Cloud (/api/siri/mipu-chat) with cold-start retry
 *   4. Zero-server Vietnamese Wikipedia & Bing RSS factual fallback!
 */
class MipuBrain(
    private val context: Context,
    private val appLauncher: MipuAppLauncher,
    private val voicePlayer: MipuVoicePlayer,
    private val alarmManager: MipuAlarmManager,
    private val contactCaller: MipuContactCaller,
    private val locationWeather: MipuLocationWeather,
    private val memoryStore: MipuMemoryStore,
    private val visionEngine: MipuVisionEngine,
    private val deviceControl: MipuDeviceControl,
    private val crossDeviceBridge: MipuCrossDeviceBridge,
    private val sleepSoundPlayer: MipuSleepSoundPlayer,
    private val meetingRecorder: MipuMeetingRecorder,
    private val voiceGames: MipuVoiceGames
) {
    companion object {
        const val CLOUD_BASE_URL = "https://nexora-ai-sprb.onrender.com"
        const val CREATOR_REPLY = "Người cha đáng kính của tôi tên Lê Trung Hậu, sinh ngày 29 tháng 9 năm 2006."
        const val PREF_DIRECT_GEMINI_KEY = "direct_gemini_api_key"
        private const val MAX_HISTORY = 20
    }

    private var replyCounter = 0
    @Volatile private var activeChatApp: String? = null // "messenger" | "zalo"
    @Volatile private var activeMessengerTarget: String? = null
    @Volatile private var pendingIncomingApp: String? = null
    @Volatile private var pendingIncomingSender: String? = null
    @Volatile private var pendingIncomingUntilMs: Long = 0L
    @Volatile private var awaitingIncomingReplyText: Boolean = false
    @Volatile private var interpreterMode: Boolean = false
    @Volatile private var englishTutorMode: Boolean = false
    private val waitScheduler = Executors.newSingleThreadScheduledExecutor()

    fun isBilingualModeActive(): Boolean = interpreterMode || englishTutorMode

    fun stopMeetingAndSpeakSummary(): String {
        val rep = meetingRecorder.stopAndSummarize(
            summarizer = { p -> quickGeminiSingleShot(p, getSavedDirectGeminiKey()) },
            memoryStore = memoryStore
        )
        voicePlayer.speakBlocking(rep)
        return rep
    }

    fun markPendingIncomingReply(appName: String, sender: String) {
        pendingIncomingApp = appName
        pendingIncomingSender = sender
        pendingIncomingUntilMs = System.currentTimeMillis() + 35_000L
        awaitingIncomingReplyText = false
    }

    private fun pickNatural(vararg options: String): String {
        replyCounter++
        return options[replyCounter % options.size]
    }

    fun getSavedDirectGeminiKey(): String {
        return context.getSharedPreferences(MipuBackgroundService.PREFS_NAME, Context.MODE_PRIVATE)
            .getString(PREF_DIRECT_GEMINI_KEY, "")?.trim() ?: ""
    }

    private val history = ArrayList<Pair<String, String>>() // (role, content)
    private val deviceLabel: String = run {
        val m = "${Build.MANUFACTURER} ${Build.MODEL}".trim()
        if (m.isNotEmpty()) "thiết bị $m" else "điện thoại Android"
    }

    private val mipuToken =
        "(?:mipu|mipoo|mi[\\s-]*pu|m[iíìỉĩị][\\s-]*p[uúùủũụ]|mipo|mi[\\s-]*po|mi[\\s-]*pô|miphu|mi[\\s-]*phu|" +
        "meepo|meepoo|meebo|meep|mibo|mi[\\s-]*bo|máy[\\s-]*bo|mibu|mi[\\s-]*bu|m[iíì][\\s-]*b[uúùư]|" +
        "midu|mi[\\s-]*du|m[iíì][\\s-]*d[uúù]|miku|mi[\\s-]*ku|mitu|mi[\\s-]*tu|minu|mi[\\s-]*nu|misu|mi[\\s-]*su|mivu|mi[\\s-]*vu|" +
        "miu|mi[\\s-]*u|mimi|mi[\\s-]*mi|baby[\\s-]*boo|mini[\\s-]*world|mivo|mi[\\s-]*v[oô]|mi[\\s-]*buồn|" +
        "bipu|bi[\\s-]*pu|bipo|bi[\\s-]*po|bibu|bi[\\s-]*bu|bibo|bi[\\s-]*bo|b[iíìị][\\s-]*b[oôuú]|bibô|b[íì][\\s-]*bô|bị[\\s-]*bù|bidu|bi[\\s-]*du|" +
        "vipu|vi[\\s-]*pu|vibu|vi[\\s-]*bu|mepu|me[\\s-]*pu|my[\\s-]*pu|m[yỹý][\\s-]*p[uú]|mi[\\s-]*phú|mỹ[\\s-]*phú|m[ìỳ][\\s-]*pù)"
    private val wakePrefix = "(?:hey|hi|hay|hây|hãy|hạnh|hai|ảnh|ê|ơi|này|chào)"

    private val standaloneWakeRegex = Regex(
        "^\\s*(?:$wakePrefix\\s*)?(?:$mipuToken|vivo|vi\\s*vo|nexora|net\\s*sora)(?:\\s*(?:ơi|à|nhé|nha))?\\s*[,.:;!?]*\\s*$",
        RegexOption.IGNORE_CASE
    )
    private val wakePatterns = listOf(
        Regex("(?:^|[\\s,.;!?])$wakePrefix\\s*(?:$mipuToken|vivo|vi\\s*vo|nexora)(?:[\\s,.:;!?]+|$)", RegexOption.IGNORE_CASE),
        Regex("(?:^|[\\s,.;!?])(?:$mipuToken|vivo|vi\\s*vo|nexora)\\s*(?:ơi|à|nhé|nha)(?:[\\s,.:;!?]+|$)", RegexOption.IGNORE_CASE),
        Regex("(?:^|[\\s,.;!?])$mipuToken(?:[\\s,.:;!?]+|$)", RegexOption.IGNORE_CASE)
    )
    private val vivoCmdRegex = Regex(
        "^\\s*(?:vivo|vi\\s*vo)\\s+((?:mở|bật|tắt|dừng|phát|xem|tìm|vào|chạy|cho|hãy|giúp|tăng|giảm|gọi|hôm\\s+nay|mấy\\s+giờ|thời\\s+tiết)\\b.*)$",
        RegexOption.IGNORE_CASE
    )
    val sleepMipuRegex = Regex(
        "(?:^|[\\s,.;!?])(?:ngừng\\s+lại|ngưng\\s+lại|ngừng\\s+đi|ngưng\\s+đi|ngừng\\s+nói(?:\\s+chuyện)?)(?:\\s+(?:đi|nhé|nha|ạ))*\\s*[.!?]*$",
        RegexOption.IGNORE_CASE
    )
    private val explicitSearchRequestRegex = Regex(
        "(?:tìm\\s+(?:cái\\s+này|giúp\\s+tôi|cho\\s+tôi|hộ\\s+tôi|thông\\s+tin|kiếm|hiểu|trên\\s+google|xem)|" +
        "tìm\\s+.{1,60}\\s+(?:cho\\s+tôi|giúp\\s+tôi|hộ\\s+tôi)|" +
        "tra\\s+(?:cứu|google|thông\\s+tin|giúp\\s+tôi|cho\\s+tôi|hộ\\s+tôi|xem)|" +
        "search\\s+)",
        RegexOption.IGNORE_CASE
    )
    val endChatRegex = Regex(
        "(?:tạm\\s+biệt|bye|thôi\\s+nhé|thôi\\s+nha|kết\\s+thúc|dừng\\s+nói\\s+chuyện|nghỉ\\s+đi|im\\s+lặng\\s+đi)",
        RegexOption.IGNORE_CASE
    )
    val continuousOnRegex = Regex(
        "(?:bật\\s+(?:chế\\s+độ\\s+)?(?:nói\\s+chuyện|giao\\s+tiếp|trò\\s+chuyện)\\s+liên\\s+tục|(?:nói\\s+chuyện|giao\\s+tiếp)\\s+liên\\s+tục\\s*(?:đi|nhé|nha|luôn)?$|đừng\\s+tự\\s+tắt)",
        RegexOption.IGNORE_CASE
    )
    val continuousOffRegex = Regex(
        "(?:tắt\\s+(?:chế\\s+độ\\s+)?(?:nói\\s+chuyện|giao\\s+tiếp|trò\\s+chuyện)\\s+liên\\s+tục|dừng\\s+chế\\s+độ\\s+liên\\s+tục)",
        RegexOption.IGNORE_CASE
    )
    private val directShortcutRegex = Regex(
        "^\\s*(?:(?:hãy|giúp\\s+tôi|cho\\s+tôi|em\\s+ơi|mipu\\s+ơi)\\s+)*" +
        "(?:bật\\s+đèn\\s+pin|tắt\\s+đèn\\s+pin|" +
        "máy\\s+đâu\\s+rồi|điện\\s+thoại\\s+đâu\\s+rồi|tìm\\s+điện\\s+thoại|thấy\\s+rồi|tìm\\s+thấy\\s+rồi|" +
        "về\\s+màn\\s+hình\\s+chính|chụp\\s+(?:ảnh\\s+)?màn\\s+hình|khóa\\s+màn\\s+hình|quay\\s+lại|" +
        "(?:thả\\s+tim|tim\\s+bài|tim\\s+video|tim\\s+facebook|tim\\s+instagram|tim\\s+tik\\s*tok|lưu\\s+bài(?:\\s+viết)?|lưu\\s+yêu\\s+thích|lưu\\s+video|lướt\\s+tiếp|video\\s+tiếp\\s+theo|bình\\s+luận|comment).*|" +
        "(?:vào\\s+|mở\\s+)?(?:messenger|zalo)\\s+nhắn.*|nhắn\\s+(?:tin\\s+)?(?:messenger|zalo).*|" +
        "(?:nhìn\\s+màn\\s+hình|giải\\s+bài\\s+trên\\s+màn\\s+hình|dịch\\s+màn\\s+hình|chụp\\s+ảnh\\s+xem).*|" +
        "chế\\s+độ\\s+(?:đi\\s+ngủ|lái\\s+xe|học\\s+bài|làm\\s+việc|tập\\s+trung).*|" +
        "(?:bật|tắt)\\s+(?:chế\\s+độ\\s+)?(?:không\\s+làm\\s+phiền|wi-?fi|bluetooth|4g|tự\\s+đọc\\s+tin\\s+nhắn|phiên\\s+dịch).*|" +
        "(?:tăng|giảm|chỉnh|đặt)\\s+độ\\s+sáng.*|pin\\s+còn\\s+bao\\s+nhiêu|" +
        "(?:tắt|ngủ|mở|tăng|giảm).*máy\\s+tính.*|" +
        "(?:chuyển\\s+(?:bài|video|trang|link)?.*sang\\s+máy\\s+tính|chụp\\s+(?:ảnh\\s+)?màn\\s+hình\\s+máy\\s+tính).*|" +
        "(?:bật|tắt|nghe)\\s+(?:tiếng\\s+)?(?:mưa(?:\\s+rơi)?|sóng\\s+biển|lửa\\s+trại|ru\\s+ngủ).*|kể\\s+chuyện\\s+ru\\s+ngủ.*|" +
        "(?:chỉ\\s+đường|dẫn\\s+đường|tìm\\s+.+\\s+(?:gần\\s+đây|gần\\s+tôi)).*|" +
        "(?:ghi\\s+âm|dừng\\s+ghi\\s+âm|kết\\s+thúc\\s+ghi\\s+âm).*|" +
        "(?:ghi\\s+(?:chi|thu)|chi\\s+tiêu|báo\\s+cáo\\s+thu\\s+chi|xem\\s+thu\\s+chi).*|" +
        "(?:chơi\\s+nối\\s+từ|đố\\s+vui(?:\\s+hại\\s+não)?|hỏi\\s+trắc\\s+nghiệm|chơi\\s+trắc\\s+nghiệm).*|" +
        "(?:cập\\s+nhật\\s+)?vị\\s+trí(?:\\s+hiện\\s+tại)?|tôi\\s+đang\\s+ở\\s+đâu|" +
        "nhiệt\\s+độ(?:\\s+(?:hiện\\s+tại|bây\\s+giờ|chỗ\\s+tôi(?:\\s+đang\\s+đứng)?|ở\\s+đây))?|bao\\s+nhiêu\\s+độ|" +
        "thời\\s+tiết(?:\\s+hôm\\s+nay|\\s+hiện\\s+tại)?|" +
        "(?:đặt|hẹn)\\s+(?:giờ\\s+)?báo\\s+thức.*|hẹn\\s+giờ\\s+\\d+.*|hủy\\s+báo\\s+thức|xóa\\s+báo\\s+thức|tắt\\s+báo\\s+thức|" +
        "(?:mở|xem|lướt|vào|bật)\\s+(?:tik\\s*tok|tích\\s+tốc|tít\\s+tốc)|" +
        "(?:tăng|giảm|hạ|chỉnh|đặt)\\s+âm\\s+lư[ợơo]ng(?:\\s+(?:lên|xuống|thêm|về|mức|\\d{1,3}\\s*%?)){0,3}|" +
        "tắt\\s+tiếng|mở\\s+tiếng|bật\\s+tiếng)" +
        "(?:\\s+(?:đi|nhé|nha|ngay|giúp\\s+tôi|cho\\s+tôi))*\\s*[.!?]*\\s*$",
        RegexOption.IGNORE_CASE
    )
    private val directOpenAppRegex = Regex(
        "^\\s*(?:(?:hãy|giúp\\s+tôi|cho\\s+tôi|em\\s+ơi|làm\\s+ơn)\\s+)*(?:mở|bật|vào|chơi|lướt|xem|chạy|khởi\\s+động)\\s+(?:ứng\\s+dụng\\s+|app\\s+|game\\s+|phần\\s+mềm\\s+|ngân\\s+hàng\\s+|ví\\s+)?(.{2,36})\\s*[.!?]*\\s*$",
        RegexOption.IGNORE_CASE
    )
    private val phoneCallIntentRegex = Regex(
        "^\\s*(?:(?:hãy|giúp\\s+tôi|cho\\s+tôi|em\\s+ơi|mipu\\s+ơi|làm\\s+ơn)\\s+)*(?:gọi\\s+điện\\s+thoại|gọi\\s+điện|gọi\\s+số|gọi\\s+loa\\s+ngoài|gọi|alo)(?:\\s+(?:cho|tới|đến))?\\s+(.{1,40})\\s*[.!?]*\\s*$",
        RegexOption.IGNORE_CASE
    )
    private val nonCallExclusionRegex = Regex(
        "(?:gọi\\s+(?:tôi|anh|em)\\s+dậy|gọi\\s+là|gọi\\s+tên|gọi\\s+món|gọi\\s+xe|gọi\\s+grab|gọi\\s+taxi|hey\\s+mipu|mipu\\s+ơi)",
        RegexOption.IGNORE_CASE
    )
    private val creatorRegex = Regex(
        "(?:(?:người\\s+(?:đã\\s+)?tạo|ai\\s+(?:là\\s+người\\s+)?(?:đã\\s+)?(?:tạo|làm|viết|lập\\s+trình|sinh)|cha\\s+đẻ|cha\\s+của|bố\\s+của|tác\\s+giả).*(?:bạn|em|mipu|mi\\s*pu|nexora|trợ\\s+lý|ai\\s+này)|" +
        "(?:bạn|em|mipu|nexora).*(?:do\\s+ai\\s+tạo|ai\\s+tạo\\s+ra|cha\\s+đẻ.*là\\s+ai))",
        RegexOption.IGNORE_CASE
    )
    private val politePrefixRegex = Regex(
        "^(?:(?:bây\\s+giờ|hãy|giúp\\s+tôi|cho\\s+tôi|em\\s+ơi|mipu\\s+ơi|làm\\s+ơn)\\s+)+",
        RegexOption.IGNORE_CASE
    )

    fun isStandaloneWake(text: String): Boolean = standaloneWakeRegex.matches(text.trim())

    fun extractWakeWord(text: String): Pair<Boolean, String> {
        val t = text.trim()
        if (t.isEmpty()) return Pair(false, "")
        if (standaloneWakeRegex.matches(t)) return Pair(true, "")
        val mv = vivoCmdRegex.find(t)
        if (mv != null) return Pair(true, mv.groupValues[1].trim(' ', ',', '.', ':', ';', '!', '?', '-'))
        for (pat in wakePatterns) {
            val m = pat.find(t)
            if (m != null) {
                val cmd = t.substring(m.range.last + 1).trimStart(' ', ',', '.', ':', ';', '!', '?', '-').trim()
                return Pair(true, cmd)
            }
        }
        return Pair(false, "")
    }

    fun matchDirectStandbyCommand(alts: List<String>): String? {
        for (a in alts) {
            if (directShortcutRegex.matches(a)) return a
        }
        // Direct hands-free phone call in standby ONLY when target matches a real phone number or real Contact!
        for (a in alts) {
            if (nonCallExclusionRegex.containsMatchIn(a)) continue
            val cm = phoneCallIntentRegex.find(a)
            if (cm != null) {
                val targetRaw = cm.groupValues[1].trim()
                val (contact, phone) = contactCaller.resolveTarget(targetRaw)
                if (contact != null || !phone.isNullOrEmpty()) return a
            }
        }
        for (a in alts) {
            val m = directOpenAppRegex.find(a)
            if (m != null && appLauncher.hasMatchingApp(m.groupValues[1])) {
                return a
            }
        }
        return null
    }

    @Synchronized
    private fun recordTurn(user: String, assistant: String) {
        if (user.isBlank() || assistant.isBlank()) return
        history.add(Pair("user", user.take(400)))
        history.add(Pair("assistant", assistant.take(500)))
        while (history.size > MAX_HISTORY) {
            history.removeAt(0)
        }
    }

    /**
     * Handle any command: local Android actions (0ms) OR real-time SSE Cloud AI with pipelined voice speech.
     * Returns Pair(replyText, shouldPauseContinuousChatAfterMedia)
     */
    fun handleAndSpeak(command: String): Pair<String, Boolean> {
        val raw = command.trim()
        if (raw.isEmpty()) return Pair("", false)
        val norm = politePrefixRegex.replace(raw, "").trim().ifEmpty { raw }
        val low = norm.lowercase()

        // 0.1 FIND MY PHONE ("Mipu ơi máy đâu rồi?", "Tìm điện thoại", "Điện thoại đâu rồi")
        if (Regex("(máy\\s+đâu\\s+rồi|điện\\s+thoại\\s+đâu\\s+rồi|tìm\\s+điện\\s+thoại|máy\\s+ở\\s+đâu\\s+rồi)").containsMatchIn(low)) {
            deviceControl.triggerFindMyPhone()
            return Pair("Em ở đây nè chủ nhân ơi!", false)
        }
        if (deviceControl.findPhoneActive && Regex("(thấy\\s+rồi|tìm\\s+thấy|tắt\\s+đi|ok\\s+rồi)").containsMatchIn(low)) {
            deviceControl.stopFindMyPhone()
            val rep = "Hí hí, chủ nhân tìm thấy máy rồi nè! Em tắt đèn nháy rồi nhé."
            voicePlayer.speakBlocking(rep)
            return Pair(rep, false)
        }

        // 0.14 PUT MIPU INTO STANDBY SLEEP MODE ("Ngừng lại" -> exact custom sleep message!)
        if (sleepMipuRegex.containsMatchIn(low)) {
            voicePlayer.stopSpeaking()
            interpreterMode = false
            englishTutorMode = false
            if (voiceGames.isPlaying()) voiceGames.stopGame()
            MipuStateBus.activeModeText = ""
            MipuStateBus.notifyChanged()
            val rep = MipuVoicePlayer.SLEEP_MIPU_REPLY
            MipuStateBus.log("😴 Mipu vào chế độ ngủ: $rep")
            voicePlayer.speakBlocking(rep, allowBargeIn = false)
            return Pair(rep, true)
        }

        // 0.15 BARGE-IN QUICK STOP PHRASE ("Thôi được rồi", "Dừng lại")
        if (Regex("^(?:thôi\\s+được\\s+rồi|được\\s+rồi|dừng\\s+lại|dừng\\s+nói|thôi\\s+im\\s+đi|im\\s+lặng)$").matches(low)) {
            voicePlayer.stopSpeaking()
            if (sleepSoundPlayer.isPlaying()) sleepSoundPlayer.stopSilent()
            if (voiceGames.isPlaying()) {
                val rep = voiceGames.stopGame()
                voicePlayer.speakBlocking(rep)
                return Pair(rep, false)
            }
            val rep = "Dạ em dừng rồi ạ, chủ nhân cần gì cứ nói nha!"
            voicePlayer.speakBlocking(rep, allowBargeIn = false)
            return Pair(rep, false)
        }

        // 0.16 INTERACTIVE VOICE GAMES (Nối từ, Đố vui hại não, Trắc nghiệm kiến thức!)
        if (voiceGames.isPlaying()) {
            val rep = voiceGames.handlePlayerTurn(raw) { p -> quickGeminiSingleShot(p, getSavedDirectGeminiKey()) }
            recordTurn(raw, rep); MipuStateBus.log("🎮 Mipu [Game]: $rep"); voicePlayer.speakBlocking(rep); return Pair(rep, false)
        }
        if (Regex("(chơi\\s+nối\\s+từ|nối\\s+từ\\s+(?:đi|nhé|nha|với\\s+tôi))").containsMatchIn(low)) {
            val rep = voiceGames.startWordChain()
            recordTurn(raw, rep); MipuStateBus.log("🎮 $rep"); voicePlayer.speakBlocking(rep); return Pair(rep, false)
        }
        if (Regex("(đố\\s+vui(?:\\s+hại\\s+não)?|chơi\\s+đố\\s+vui|đố\\s+mẹo)").containsMatchIn(low)) {
            val rep = voiceGames.startRiddle { p -> quickGeminiSingleShot(p, getSavedDirectGeminiKey()) }
            recordTurn(raw, rep); MipuStateBus.log("🧩 $rep"); voicePlayer.speakBlocking(rep); return Pair(rep, false)
        }
        val quizM = Regex("(?:hỏi\\s+trắc\\s+nghiệm|chơi\\s+trắc\\s+nghiệm|đố\\s+trắc\\s+nghiệm|trắc\\s+nghiệm)(?:\\s+(?:môn|chủ\\s+đề|về))?\\s*(.*)$", RegexOption.IGNORE_CASE).find(norm)
        if (quizM != null) {
            val topic = quizM.groupValues[1].replace(Regex("(?:đi|nhé|nha|với\\s+tôi|cho\\s+tôi)$", RegexOption.IGNORE_CASE), "").trim()
            val rep = voiceGames.startQuiz(topic) { p -> quickGeminiSingleShot(p, getSavedDirectGeminiKey()) }
            recordTurn(raw, rep); MipuStateBus.log("🎯 $rep"); voicePlayer.speakBlocking(rep); return Pair(rep, false)
        }

        // 0.17 SLEEP AMBIENT SOUNDS (Tiếng mưa rơi / Sóng biển / Lửa trại + Hẹn giờ tự tắt) & BEDTIME STORY!
        if (Regex("(tắt|dừng)\\s+(?:tiếng\\s+)?(?:mưa(?:\\s+rơi)?|sóng\\s+biển|lửa\\s+trại|âm\\s+thanh\\s+ru\\s+ngủ|ru\\s+ngủ)").containsMatchIn(low)) {
            val rep = sleepSoundPlayer.stop()
            recordTurn(raw, rep); voicePlayer.speakBlocking(rep); return Pair(rep, false)
        }
        if (Regex("(?:bật|phát|mở|nghe)?\\s*(?:tiếng\\s+)?(?:mưa\\s+rơi|tiếng\\s+mưa|sóng\\s+biển|lửa\\s+trại|âm\\s+thanh\\s+ru\\s+ngủ)").containsMatchIn(low)) {
            val hM = Regex("(\\d{1,2})\\s*(?:giờ|tiếng)").find(low)
            val mM = Regex("(\\d{1,3})\\s*phút").find(low)
            val mins = ((hM?.groupValues?.get(1)?.toIntOrNull() ?: 0) * 60 + (mM?.groupValues?.get(1)?.toIntOrNull() ?: 0)).let { if (it > 0) it else 30 }
            val rep = sleepSoundPlayer.start(low, mins)
            recordTurn(raw, rep); voicePlayer.speakBlocking(rep, allowBargeIn = false); return Pair(rep, true)
        }
        if (Regex("(kể\\s+(?:một\\s+)?(?:câu\\s+)?chuyện\\s+ru\\s+ngủ|chuyện\\s+dễ\\s+ngủ|ru\\s+tôi\\s+ngủ)").containsMatchIn(low)) {
            val storyPrompt = "Hãy kể một câu chuyện ru ngủ tiếng Việt thật êm dịu, ấm áp, thơ mộng trong khoảng 5 câu ngắn nhẹ nhàng (không markdown) để giúp chủ nhân thư giãn dễ chìm vào giấc ngủ."
            val story = quickGeminiSingleShot(storyPrompt, getSavedDirectGeminiKey())
                ?: "Ngày xửa ngày xưa, trên ngọn đồi gió mát có một ngôi nhà nhỏ bên hàng thông xanh. Đêm xuống, ánh trăng bạc dịu dàng trải khắp khu vườn, tiếng dế rì rầm như bản nhạc ru êm ái. Chúc chủ nhân thả lỏng đôi vai, thở nhẹ nhàng và chìm vào giấc ngủ thật ngon nhé."
            recordTurn(raw, story); MipuStateBus.log("🌙 Kể chuyện ru ngủ"); voicePlayer.speakBlocking(story); return Pair(story, false)
        }

        // 0.18 LECTURE / MEETING RECORDER & AI SUMMARIZER!
        if (Regex("(dừng|kết\\s+thúc|tắt)\\s+ghi\\s+âm").containsMatchIn(low) || (meetingRecorder.isRecording() && low.contains("tóm tắt"))) {
            val rep = stopMeetingAndSpeakSummary()
            recordTurn(raw, rep); return Pair(rep, false)
        }
        if (Regex("(?:bắt\\s+đầu\\s+)?ghi\\s+âm\\s+(?:bài\\s+giảng|cuộc\\s+họp|lớp\\s+học|buổi\\s+họp|nội\\s+dung)").containsMatchIn(low)) {
            val topic = when {
                low.contains("bài giảng") || low.contains("lớp học") -> "Bài giảng"
                low.contains("cuộc họp") || low.contains("buổi họp") -> "Cuộc họp"
                else -> "Ghi âm cuộc họp"
            }
            val rep = "Dạ em bắt đầu ghi âm $topic ngay bây giờ ạ! Khi nào xong chủ nhân chỉ cần nói Mipu dừng ghi âm hoặc bấm nút Dừng ghi âm để em tóm tắt lưu vào ghi chú nhé!"
            voicePlayer.speakBlocking(rep, allowBargeIn = false)
            Thread.sleep(200)
            meetingRecorder.start(topic)
            return Pair(rep, true)
        }

        // 0.19 VOICE AI EXPENSE & INCOME TRACKER + 3-WAY CLOUD SYNC!
        if (Regex("(đồng\\s+bộ\\s+(?:dữ\\s+liệu|bộ\\s+nhớ|ghi\\s+chú|3\\s+thiết\\s+bị))").containsMatchIn(low)) {
            val ok = memoryStore.syncWithCloudNow()
            val rep = if (ok) "Em đã đồng bộ xong 100 phần trăm bộ nhớ, ghi chú, nhắc việc và sổ thu chi giữa Điện thoại, Máy tính bảng và Máy tính rồi nè!" else "Mạng đồng bộ hơi chậm, chủ nhân thử lại sau vài giây giúp em nhé!"
            recordTurn(raw, rep); voicePlayer.speakBlocking(rep); return Pair(rep, false)
        }
        if (Regex("(?:báo\\s+cáo\\s+thu\\s+chi|xem\\s+(?:sổ\\s+)?thu\\s+chi|kiểm\\s+tra\\s+chi\\s+tiêu|(?:hôm\\s+nay|tháng\\s+này|tổng\\s+cộng)?.*tiêu\\s+(?:hết\\s+)?bao\\s+nhiêu)").containsMatchIn(low)) {
            val period = when {
                low.contains("tháng này") || low.contains("tháng") -> "month"
                low.contains("tất cả") || low.contains("tổng cộng") -> "all"
                else -> "today"
            }
            val rep = memoryStore.getExpenseReport(period)
            recordTurn(raw, rep); voicePlayer.speakBlocking(rep); return Pair(rep, false)
        }
        if (Regex("^(?:ghi\\s+chi(?:\\s+tiêu)?|chi\\s+tiêu|ghi\\s+thu(?:\\s+nhập)?|thu\\s+nhập|tôi\\s+vừa\\s+(?:tiêu|chi|mua|đổ\\s+xăng|thu)|hôm\\s+nay\\s+(?:chi|tiêu|thu)|đổ\\s+xăng|ăn\\s+(?:sáng|trưa|tối)\\s+hết)").containsMatchIn(low)) {
            val amt = memoryStore.parseVietnameseMoney(norm)
            if (amt > 0L) {
                val isIncome = Regex("(?:ghi\\s+thu|thu\\s+nhập|nhận\\s+lương|hôm\\s+nay\\s+thu|vừa\\s+thu)").containsMatchIn(low)
                val cleanNote = norm
                    .replace(Regex("^(?:ghi\\s+chi(?:\\s+tiêu)?|chi\\s+tiêu|ghi\\s+thu(?:\\s+nhập)?|thu\\s+nhập|tôi\\s+vừa\\s+(?:tiêu|chi|thu)|hôm\\s+nay\\s+(?:chi|tiêu|thu))\\s*", RegexOption.IGNORE_CASE), "")
                    .replace(Regex("\\b\\d+(?:[.,]\\d+)?\\s*(?:triệu|tr|củ|trăm\\s*(?:nghìn|ngàn|k)|nghìn|ngàn|k|đồng)?(?:\\s*\\d{1,3})?\\b", RegexOption.IGNORE_CASE), "")
                    .replace(Regex("\\b(?:hết|tiền)\\b", RegexOption.IGNORE_CASE), "")
                    .replace(Regex("\\s+"), " ").trim(' ', '.', ',', '-', ':')
                val rep = memoryStore.addExpense(if (isIncome) "income" else "expense", amt, cleanNote)
                recordTurn(raw, rep); voicePlayer.speakBlocking(rep); return Pair(rep, false)
            }
        }

        // 0.20 SMART GPS GOOGLE MAPS NAVIGATION ("Chỉ đường tới quán cơm gần đây nhất", "Tìm cây xăng gần tôi", "Dẫn đường về nhà")
        val saveHomeM = Regex("(?:lưu\\s+địa\\s+chỉ\\s+nhà(?:\\s+tôi)?(?:\\s+(?:ở|là))?|địa\\s+chỉ\\s+nhà\\s+(?:tôi|mình)\\s+(?:ở|là)|nhà\\s+tôi\\s+ở)\\s+(.{3,160})$", RegexOption.IGNORE_CASE).find(norm)
        if (saveHomeM != null && !Regex("(?:đâu|chỗ\\s+nào)", RegexOption.IGNORE_CASE).containsMatchIn(saveHomeM.groupValues[1])) {
            val rep = memoryStore.setHomeAddress(saveHomeM.groupValues[1])
            recordTurn(raw, rep); voicePlayer.speakBlocking(rep); return Pair(rep, false)
        }
        if (Regex("(?:dẫn\\s+đường|chỉ\\s+đường)\\s+về\\s+nhà").containsMatchIn(low)) {
            memoryStore.pullFromCloudIfStale(15_000L)
            val home = memoryStore.getHomeAddress()
            if (home.isEmpty()) {
                val rep = "Chủ nhân chưa lưu địa chỉ nhà nè! Chủ nhân nói Lưu địa chỉ nhà tôi là kèm tên đường để em nhớ và dẫn đường về nhà ngay nhé."
                recordTurn(raw, rep); voicePlayer.speakBlocking(rep); return Pair(rep, false)
            }
            val (loc, _) = locationWeather.refreshLocationAndWeather(forceLocation = false, preferGpsOverPin = true)
            appLauncher.openGoogleMapsNavigation(home, loc?.lat, loc?.lon, nearbySearch = false)
            val rep = "Em đã bật Google Maps dẫn đường từ vị trí GPS hiện tại về nhà tại $home rồi nè! Chủ nhân đi đường cẩn thận nhé!"
            recordTurn(raw, rep); MipuStateBus.log("🗺️ Dẫn đường về nhà: $home"); voicePlayer.speakBlocking(rep); return Pair(rep, true)
        }
        val navM = Regex("(?:(?:chỉ\\s+đường|dẫn\\s+đường)\\s+(?:tới|đến|đi|ra|tìm)?\\s*(.+)|tìm\\s+(.+?)\\s+(?:gần\\s+đây(?:\\s+nhất)?|gần\\s+tôi(?:\\s+nhất)?|quanh\\s+đây))$", RegexOption.IGNORE_CASE).find(norm)
        if (navM != null) {
            val destRaw = (navM.groupValues[1].ifBlank { navM.groupValues[2] })
                .replace(Regex("\\s+(?:không\\s+kẹt\\s+xe|nhanh\\s+nhất|giúp\\s+tôi|cho\\s+tôi)$", RegexOption.IGNORE_CASE), "")
                .trim(' ', '.', ',', '!', '?')
            if (destRaw.length >= 2) {
                val isNearby = Regex("(gần\\s+đây|gần\\s+tôi|quanh\\s+đây)").containsMatchIn(low)
                val (loc, _) = locationWeather.refreshLocationAndWeather(forceLocation = true, preferGpsOverPin = true)
                appLauncher.openGoogleMapsNavigation(destRaw, loc?.lat, loc?.lon, nearbySearch = isNearby)
                val where = loc?.shortCity?.let { " tại khu vực $it" } ?: ""
                val rep = if (isNearby) {
                    "Em đã lấy tọa độ GPS chính xác$where và mở Google Maps tìm \"$destRaw\" gần chủ nhân nhất rồi nè!"
                } else {
                    "Em đã bật chỉ đường Google Maps từ vị trí hiện tại tới \"$destRaw\" cho chủ nhân rồi nè! Chúc chủ nhân thượng lộ bình an nhé."
                }
                recordTurn(raw, rep); MipuStateBus.log("🗺️ Google Maps: $destRaw"); voicePlayer.speakBlocking(rep); return Pair(rep, true)
            }
        }

        // 0.21 APPLE-STYLE HANDOFF: PC SCREENSHOT -> PHONE & PHONE VIDEO/LINK -> PC!
        if (Regex("(chụp\\s+(?:ảnh\\s+)?màn\\s+hình\\s+(?:máy\\s+tính|pc|laptop)|xem\\s+màn\\s+hình\\s+máy\\s+tính)").containsMatchIn(low)) {
            voicePlayer.speakBlocking("Chủ nhân chờ em vài giây, em đang bảo máy tính chụp màn hình gửi về điện thoại ngay đây ạ!", allowBargeIn = false)
            val (b64, rep) = crossDeviceBridge.requestPcScreenshotToPhone()
            if (!b64.isNullOrEmpty()) {
                MipuStateBus.pendingPcScreenshotB64 = b64
                MipuStateBus.notifyChanged()
                try {
                    val showIntent = Intent(context, MainActivity::class.java).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                    }
                    MipuAutoOpenService.launchActivityGuaranteed(showIntent) || run { context.startActivity(showIntent); true }
                } catch (_: Exception) {}
            }
            recordTurn(raw, rep); voicePlayer.speakBlocking(rep); return Pair(rep, false)
        }
        if (Regex("(chuyển\\s+(?:bài(?:\\s+này)?|video(?:\\s+này)?|trang(?:\\s+này)?|link(?:\\s+này)?|cái\\s+này)?\\s*sang\\s+(?:máy\\s+tính|laptop|pc)|mở\\s+(?:bài\\s+này|video\\s+này|trang\\s+này)\\s+(?:trên|sang)\\s+(?:máy\\s+tính|laptop|pc))").containsMatchIn(low)) {
            val (kind, payload) = MipuAutoOpenService.extractCurrentScreenShareableContent()
            val (_, rep) = crossDeviceBridge.handoffCurrentScreenToPc(kind, payload)
            recordTurn(raw, rep); MipuStateBus.log("🚀 Handoff -> PC: [$kind] $payload"); voicePlayer.speakBlocking(rep); return Pair(rep, false)
        }

        // 0.2 PENDING INCOMING MESSAGE VOICE REPLY (Zalo / Messenger / SMS!)
        val nowMs = System.currentTimeMillis()
        if (pendingIncomingSender != null && nowMs <= pendingIncomingUntilMs) {
            val sender = pendingIncomingSender!!
            val appName = pendingIncomingApp ?: "tin nhắn"
            if (Regex("^(?:không|khỏi|thôi|không\\s+cần|bỏ\\s+qua|để\\s+sau).*$").containsMatchIn(low)) {
                pendingIncomingSender = null
                awaitingIncomingReplyText = false
                val rep = "Dạ vâng nè, vậy em không nhắn lại đâu ạ."
                recordTurn(raw, rep); voicePlayer.speakBlocking(rep); return Pair(rep, false)
            }
            if (awaitingIncomingReplyText) {
                pendingIncomingSender = null
                awaitingIncomingReplyText = false
                val body = norm.replace(Regex("^(?:nhắn\\s+lại\\s+là|nhắn\\s+là|trả\\s+lời\\s+là|gửi\\s+là)\\s+", RegexOption.IGNORE_CASE), "").trim()
                val (_, msg) = MipuNotificationListenerService.replyToLatestDirect(body)
                recordTurn(raw, msg); MipuStateBus.log("📩 $msg"); voicePlayer.speakBlocking(msg); return Pair(msg, false)
            }
            val inlineReplyM = Regex("(?:có|ừ|ok|nhắn\\s+lại|trả\\s+lời|gửi\\s+lại)(?:\\s+(?:nhắn\\s+lại|nhắn|trả\\s+lời|gửi))?(?:\\s+(?:là|rằng|bảo|cho\\s+.*\\s+là))?\\s+(.+)$", RegexOption.IGNORE_CASE).find(norm)
            if (Regex("^(?:có|ừ|ok|nhắn\\s+lại|trả\\s+lời|được)(?:\\s+(?:em|đi|nha|nhé|ạ))?$").matches(low)) {
                awaitingIncomingReplyText = true
                pendingIncomingUntilMs = System.currentTimeMillis() + 30_000L
                val rep = "Dạ chủ nhân muốn em nhắn lại gì cho $sender trên $appName nè?"
                recordTurn(raw, rep); voicePlayer.speakBlocking(rep); return Pair(rep, false)
            } else if (inlineReplyM != null && Regex("^(?:có|ừ|ok|nhắn\\s+lại|trả\\s+lời|gửi\\s+lại)").containsMatchIn(low)) {
                pendingIncomingSender = null
                awaitingIncomingReplyText = false
                val body = inlineReplyM.groupValues[1].trim()
                val (_, msg) = MipuNotificationListenerService.replyToLatestDirect(body)
                recordTurn(raw, msg); MipuStateBus.log("📩 $msg"); voicePlayer.speakBlocking(msg); return Pair(msg, false)
            }
        } else if (pendingIncomingSender != null && nowMs > pendingIncomingUntilMs) {
            pendingIncomingSender = null
            awaitingIncomingReplyText = false
        }

        // Explicit reply to latest incoming message anytime ("Trả lời tin nhắn vừa rồi là...")
        val explicitReplyM = Regex("(?:trả\\s+lời\\s+tin\\s+nhắn(?:\\s+vừa\\s+rồi|\\s+mới\\s+nhất)?|nhắn\\s+lại\\s+tin\\s+nhắn)\\s+(?:là|rằng|bảo)?\\s*(.+)$", RegexOption.IGNORE_CASE).find(norm)
        if (explicitReplyM != null) {
            val body = explicitReplyM.groupValues[1].trim()
            val (_, msg) = MipuNotificationListenerService.replyToLatestDirect(body)
            recordTurn(raw, msg); MipuStateBus.log("📩 $msg"); voicePlayer.speakBlocking(msg); return Pair(msg, false)
        }
        if (Regex("(bật|mở)\\s+(?:chế\\s+độ\\s+)?tự\\s+đọc\\s+tin\\s+nhắn").containsMatchIn(low)) {
            MipuStateBus.autoReadMessagesEnabled = true
            val rep = if (MipuNotificationListenerService.isConnected()) {
                "Dạ em đã bật chế độ tự động đọc tin nhắn Zalo, Messenger và SMS đến rồi nè!"
            } else {
                "Em đã bật công tắc rồi, chủ nhân bấm Cấp Đủ Quyền Tự Động để bật Quyền Đọc Tin Nhắn cho Mipu nhé!"
            }
            recordTurn(raw, rep); voicePlayer.speakBlocking(rep); return Pair(rep, false)
        }
        if (Regex("(tắt|dừng)\\s+(?:chế\\s+độ\\s+)?tự\\s+đọc\\s+tin\\s+nhắn").containsMatchIn(low)) {
            MipuStateBus.autoReadMessagesEnabled = false
            val rep = "Dạ em đã tắt tự động đọc tin nhắn đến rồi ạ."
            recordTurn(raw, rep); voicePlayer.speakBlocking(rep); return Pair(rep, false)
        }

        // 0.3 LIVE 2-WAY INTERPRETER (VIETNAMESE <-> ENGLISH) & ENGLISH SPEAKING TUTOR
        if (Regex("(tắt|dừng|thoát)\\s+(?:chế\\s+độ\\s+)?(?:phiên\\s+dịch|dịch\\s+hai\\s+chiều|luyện\\s+(?:nói\\s+)?tiếng\\s+anh)|nói\\s+tiếng\\s+việt\\s+lại").containsMatchIn(low)) {
            interpreterMode = false
            englishTutorMode = false
            MipuStateBus.activeModeText = ""
            MipuStateBus.notifyChanged()
            val rep = "Dạ em đã tắt chế độ tiếng Anh và quay về nói tiếng Việt bình thường với chủ nhân rồi nè!"
            recordTurn(raw, rep); voicePlayer.speakBlocking(rep); return Pair(rep, false)
        }
        if (Regex("(?:bật\\s+(?:chế\\s+độ\\s+)?|chế\\s+độ\\s+)?(?:phiên\\s+dịch(?:\\s+việt\\s*[-\\s]*anh|\\s+anh\\s*[-\\s]*việt|\\s+tiếng\\s+anh)?|dịch\\s+(?:trực\\s+tiếp\\s+)?hai\\s+chiều)").containsMatchIn(low)) {
            interpreterMode = true
            englishTutorMode = false
            MipuStateBus.activeModeText = "🌐 Phiên dịch Việt ↔ Anh"
            MipuStateBus.notifyChanged()
            val rep = "Em đã bật Chế độ Phiên dịch 2 chiều Việt Anh rồi nè! Chủ nhân nói tiếng Việt em đọc ngay tiếng Anh, nói tiếng Anh em dịch ngay tiếng Việt luôn nha. Khi nào xong chỉ cần nói Tắt chế độ phiên dịch nhé!"
            recordTurn(raw, rep); voicePlayer.speakBlocking(rep); return Pair(rep, false)
        }
        if (Regex("(luyện\\s+(?:nói\\s+)?tiếng\\s+anh|tập\\s+nói\\s+tiếng\\s+anh|nói\\s+chuyện\\s+bằng\\s+tiếng\\s+anh)").containsMatchIn(low)) {
            englishTutorMode = true
            interpreterMode = false
            MipuStateBus.activeModeText = "🇬🇧 Luyện nói Tiếng Anh"
            MipuStateBus.notifyChanged()
            val rep = "Yay, let's practice English together! Hi Master, how is your day going so far?"
            recordTurn(raw, rep); MipuStateBus.log("🇬🇧 Mipu Tutor: $rep"); voicePlayer.speakInLanguageBlocking(rep, "en"); return Pair(rep, false)
        }
        if (interpreterMode) {
            return handleInterpreterTurn(raw)
        }
        if (englishTutorMode) {
            return handleEnglishTutorTurn(raw)
        }

        // 1. Creator identity
        if (creatorRegex.containsMatchIn(norm)) {
            val rep = "Dạ, $CREATOR_REPLY Chủ nhân còn muốn hỏi thêm gì về em không ạ?"
            recordTurn(raw, rep)
            MipuStateBus.log("Mipu: $rep")
            voicePlayer.speakBlocking(rep)
            return Pair(rep, false)
        }

        // 2. Local instant Vietnam Date & Time (GMT+7)
        if (Regex("(mấy giờ|bây giờ là mấy|hôm nay.*(thứ mấy|ngày bao nhiêu|ngày mấy|ngày gì)|ngày mai.*(thứ mấy|ngày bao nhiêu|ngày mấy|ngày gì))").containsMatchIn(low)) {
            val cal = Calendar.getInstance(TimeZone.getTimeZone("Asia/Ho_Chi_Minh"))
            val days = arrayOf("Chủ Nhật", "Thứ Hai", "Thứ Ba", "Thứ Tư", "Thứ Năm", "Thứ Sáu", "Thứ Bảy")
            val rep = when {
                low.contains("ngày mai") -> {
                    cal.add(Calendar.DAY_OF_MONTH, 1)
                    "Dạ ngày mai là ${days[cal.get(Calendar.DAY_OF_WEEK) - 1]}, ngày ${cal.get(Calendar.DAY_OF_MONTH)} tháng ${cal.get(Calendar.MONTH) + 1} năm ${cal.get(Calendar.YEAR)} ạ. Chủ nhân có dự định gì cho ngày mai không ạ?"
                }
                low.contains("mấy giờ") || low.contains("bây giờ") -> {
                    "Dạ bây giờ là ${cal.get(Calendar.HOUR_OF_DAY)} giờ ${"%02d".format(cal.get(Calendar.MINUTE))} phút, ${days[cal.get(Calendar.DAY_OF_WEEK) - 1]} ngày ${cal.get(Calendar.DAY_OF_MONTH)} tháng ${cal.get(Calendar.MONTH) + 1} ạ. Chủ nhân cần em làm gì tiếp không ạ?"
                }
                else -> {
                    "Dạ hôm nay là ${days[cal.get(Calendar.DAY_OF_WEEK) - 1]}, ngày ${cal.get(Calendar.DAY_OF_MONTH)} tháng ${cal.get(Calendar.MONTH) + 1} năm ${cal.get(Calendar.YEAR)} ạ. Chủ nhân muốn xem thời tiết hay hỏi gì thêm không ạ?"
                }
            }
            recordTurn(raw, rep)
            MipuStateBus.log("Mipu: $rep")
            voicePlayer.speakBlocking(rep)
            return Pair(rep, false)
        }

        // 2.5 Smart Wake-Up Alarm Scheduling / Canceling / Checking on Phone!
        if (Regex("(hủy\\s+báo\\s+thức|xóa\\s+báo\\s+thức|tắt\\s+(?:hết\\s+)?báo\\s+thức)").containsMatchIn(low)) {
            alarmManager.cancelScheduledAlarm()
            alarmManager.stopAlarmCompletely()
            val rep = "Dạ em đã hủy và tắt báo thức trên điện thoại cho chủ nhân rồi ạ!"
            recordTurn(raw, rep)
            MipuStateBus.log("Mipu [Báo thức]: $rep")
            voicePlayer.speakBlocking(rep)
            return Pair(rep, false)
        }
        if (Regex("(kiểm\\s+tra\\s+báo\\s+thức|có\\s+báo\\s+thức\\s+nào|mấy\\s+giờ\\s+báo\\s+thức|xem\\s+báo\\s+thức)").containsMatchIn(low)) {
            val info = alarmManager.syncNextAlarmDisplay()
            val rep = if (info.startsWith("⏰")) {
                "Dạ hiện tại chủ nhân đang có lịch báo thức vào lúc ${info.removePrefix("⏰ ").trim()} ạ! Chủ nhân có muốn đổi giờ hay đặt thêm không ạ?"
            } else {
                "Dạ hiện tại chưa có lịch báo thức nào được đặt ạ. Chủ nhân muốn em hẹn báo thức lúc mấy giờ nè?"
            }
            recordTurn(raw, rep)
            MipuStateBus.log("Mipu [Báo thức]: $rep")
            voicePlayer.speakBlocking(rep)
            return Pair(rep, false)
        }
        if (Regex("(báo\\s+thức|hẹn\\s+giờ|gọi\\s+(?:tôi|anh|em)\\s+dậy)").containsMatchIn(low)) {
            val parsed = alarmManager.parseVietnameseAlarmCommand(norm)
            if (parsed != null) {
                val (triggerMs, label) = parsed
                val hhmm = alarmManager.scheduleAlarm(triggerMs, label)
                val desc = if (label.isNotEmpty()) "$label (lúc $hhmm)" else "lúc $hhmm"
                val rep = "Dạ em đã hẹn giờ báo thức $desc trên điện thoại cho chủ nhân rồi ạ! Đến giờ khi chủ nhân tắt thông báo, em sẽ hỏi chủ nhân đã dậy chưa nhé!"
                recordTurn(raw, rep)
                MipuStateBus.log("Mipu [Báo thức]: $rep")
                voicePlayer.speakBlocking(rep)
                return Pair(rep, false)
            } else if (Regex("(đặt|hẹn|tạo)\\s+(?:giờ\\s+)?báo\\s+thức").containsMatchIn(low)) {
                val rep = "Dạ chủ nhân muốn em hẹn báo thức lúc mấy giờ, hoặc sau bao nhiêu phút nữa ạ?"
                recordTurn(raw, rep)
                MipuStateBus.log("Mipu [Báo thức]: $rep")
                voicePlayer.speakBlocking(rep)
                return Pair(rep, false)
            }
        }

        // 2.7 Hands-free Global Phone Actions via MipuAutoOpenService (Home, Back, Screenshot, Lock Screen, Notifications)
        if (Regex("(về\\s+màn\\s+hình\\s+chính|ra\\s+màn\\s+hình\\s+chính)").containsMatchIn(low)) {
            activeMessengerTarget = null
            val ok = MipuAutoOpenService.goHome()
            val rep = if (ok) "Dạ em đã đưa về màn hình chính rồi ạ!" else "Chủ nhân bấm nút Cấp Đủ Quyền Tự Động trong Mipu AI và bật Trợ năng Mipu để em về màn hình chính tự động nhé!"
            recordTurn(raw, rep); voicePlayer.speakBlocking(rep); return Pair(rep, false)
        }
        if (Regex("^\\s*(?:quay\\s+lại|trở\\s+lại)\\s*$").containsMatchIn(low)) {
            activeMessengerTarget = null
            val ok = MipuAutoOpenService.goBack()
            val rep = if (ok) "Dạ em đã quay lại trang trước ạ." else "Chủ nhân bật Trợ năng Mipu để em thao tác quay lại tự động nhé!"
            recordTurn(raw, rep); voicePlayer.speakBlocking(rep); return Pair(rep, false)
        }
        if (Regex("(chụp\\s+(?:ảnh\\s+)?màn\\s+hình|screenshot)").containsMatchIn(low)) {
            val ok = MipuAutoOpenService.takeScreenshot()
            val rep = if (ok) "Dạ em đã chụp ảnh màn hình cho chủ nhân rồi ạ!" else "Chủ nhân bật Trợ năng Mipu trong mục Cấp Đủ Quyền để em chụp màn hình tự động nhé!"
            recordTurn(raw, rep); voicePlayer.speakBlocking(rep); return Pair(rep, false)
        }
        if (Regex("(khóa\\s+màn\\s+hình|tắt\\s+màn\\s+hình)").containsMatchIn(low)) {
            activeMessengerTarget = null
            val ok = MipuAutoOpenService.lockScreen()
            val rep = if (ok) "Dạ em khóa màn hình ngay cho chủ nhân ạ." else "Chủ nhân bật Trợ năng Mipu trong mục Cấp Đủ Quyền để em khóa màn hình tự động nhé!"
            recordTurn(raw, rep); voicePlayer.speakBlocking(rep); return Pair(rep, ok)
        }

        // 2.72 Stop Messenger / Zalo Dictation Mode ("dừng nhắn tin", "thôi không nhắn nữa", "thoát nhắn tin")
        if (activeMessengerTarget != null && Regex("(dừng\\s+nhắn\\s+tin|thôi\\s+không\\s+nhắn|thoát\\s+nhắn\\s+tin|nhắn\\s+xong\\s+rồi)").containsMatchIn(low)) {
            val who = activeMessengerTarget
            activeMessengerTarget = null
            activeChatApp = null
            val rep = "Dạ vâng nè, em đã thoát chế độ nhắn tin cho $who rồi ạ! Chủ nhân muốn làm gì tiếp theo không nè?"
            recordTurn(raw, rep); MipuStateBus.log("💬 Mipu [Chat]: Đã thoát chế độ nhắn tin"); voicePlayer.speakBlocking(rep); return Pair(rep, false)
        }

        // 2.725 Auto ZALO Messaging — One-shot OR Two-step Continuous Dictation!
        val zaloOneShotM = Regex(
            "(?:(?:vào|mở)\\s+zalo\\s+)?(?:nhắn\\s+tin|nhắn|gửi\\s+tin\\s+nhắn|gửi\\s+tin)(?:\\s+(?:trên|qua|bằng|ở)?\\s*zalo)?\\s+(?:cho|với|tới|đến)\\s+([^:,]+?)\\s+(?:là|rằng|nội\\s+dung(?:\\s+là)?|bảo|nói(?:\\s+là)?)\\s+(.+)$",
            RegexOption.IGNORE_CASE
        ).find(norm)
        if (zaloOneShotM != null && low.contains("zalo")) {
            val recipient = zaloOneShotM.groupValues[1].replace(Regex("\\s+(?:trên|qua|ở)\\s+zalo$", RegexOption.IGNORE_CASE), "").trim(' ', '.', ',', '!', '?')
            val textBody = zaloOneShotM.groupValues[2].trim()
            if (recipient.isNotEmpty() && textBody.isNotEmpty()) {
                val res = MipuAutoOpenService.openZaloAndSend(recipient, textBody)
                if (res.ok) { activeMessengerTarget = recipient; activeChatApp = "zalo" }
                val rep = if (res.ok) {
                    "Em đã gửi Zalo cho $recipient tin nhắn \"$textBody\" rồi nè! Chủ nhân muốn nhắn tiếp gì nữa cứ đọc thẳng ra nhé."
                } else res.message
                recordTurn(raw, rep); MipuStateBus.log("💬 Mipu [Zalo -> $recipient]: $rep"); voicePlayer.speakBlocking(rep); return Pair(rep, false)
            }
        }
        val zaloOpenChatM = Regex(
            "(?:(?:vào|mở)\\s+zalo\\s+(?:để\\s+)?(?:nhắn(?:\\s+tin)?|nói\\s+chuyện|chat)\\s+(?:cho|với|tới|đến)|(?:nhắn(?:\\s+tin)?|chat)\\s+(?:trên\\s+|qua\\s+|ở\\s+)?zalo\\s+(?:cho|với|tới|đến))\\s+(.{1,40})$",
            RegexOption.IGNORE_CASE
        ).find(norm)
        if (zaloOpenChatM != null) {
            val recipient = zaloOpenChatM.groupValues[1].trim(' ', '.', ',', '!', '?')
            if (recipient.isNotEmpty()) {
                val res = MipuAutoOpenService.openZaloAndSelectContact(recipient)
                if (res.ok) { activeMessengerTarget = recipient; activeChatApp = "zalo" }
                val rep = if (res.ok) {
                    "Em đã vào Zalo mở khung chat với $recipient rồi nè! Chủ nhân muốn nhắn gì cứ đọc, em gõ gửi nguyên văn luôn nha!"
                } else res.message
                recordTurn(raw, rep); MipuStateBus.log("💬 Mipu [Zalo]: $rep"); voicePlayer.speakBlocking(rep); return Pair(rep, false)
            }
        }

        // 2.73 Auto Messenger Messaging — One-shot OR Two-step Continuous Dictation!
        val msgOneShotM = Regex(
            "(?:(?:vào|mở)\\s+messenger\\s+)?(?:nhắn\\s+tin|nhắn|gửi\\s+tin\\s+nhắn|gửi\\s+tin)(?:\\s+(?:trên|qua|bằng|ở)?\\s*messenger)?\\s+(?:cho|với|tới|đến)\\s+([^:,]+?)\\s+(?:là|rằng|nội\\s+dung(?:\\s+là)?|bảo|nói(?:\\s+là)?)\\s+(.+)$",
            RegexOption.IGNORE_CASE
        ).find(norm)
        if (msgOneShotM != null && !low.contains("zalo") && (low.contains("messenger") || low.contains("nhắn tin") || low.contains("nhắn cho") || low.contains("nhắn với"))) {
            val recipient = msgOneShotM.groupValues[1].replace(Regex("\\s+(?:trên|qua|ở)\\s+messenger$", RegexOption.IGNORE_CASE), "").trim(' ', '.', ',', '!', '?')
            val textBody = msgOneShotM.groupValues[2].trim()
            if (recipient.isNotEmpty() && textBody.isNotEmpty()) {
                val res = MipuAutoOpenService.openMessengerAndSend(recipient, textBody)
                if (res.ok) { activeMessengerTarget = recipient; activeChatApp = "messenger" }
                val rep = if (res.ok) {
                    "Em đã gửi cho $recipient tin nhắn \"$textBody\" rồi nè! Chủ nhân muốn nhắn tiếp gì nữa cứ đọc thẳng ra nhé."
                } else {
                    res.message
                }
                recordTurn(raw, rep); MipuStateBus.log("💬 Mipu [Messenger -> $recipient]: $rep"); voicePlayer.speakBlocking(rep); return Pair(rep, false)
            }
        }

        val msgOpenChatM = Regex(
            "(?:(?:vào|mở)\\s+messenger\\s+(?:để\\s+)?(?:nhắn(?:\\s+tin)?|nói\\s+chuyện|chat)\\s+(?:cho|với|tới|đến)|(?:nhắn(?:\\s+tin)?|chat)\\s+(?:trên\\s+|qua\\s+|ở\\s+)?messenger\\s+(?:cho|với|tới|đến))\\s+(.{1,40})$",
            RegexOption.IGNORE_CASE
        ).find(norm)
        if (msgOpenChatM != null) {
            val recipient = msgOpenChatM.groupValues[1].trim(' ', '.', ',', '!', '?')
            if (recipient.isNotEmpty()) {
                val res = MipuAutoOpenService.openMessengerAndSelectContact(recipient)
                if (res.ok) { activeMessengerTarget = recipient; activeChatApp = "messenger" }
                val rep = if (res.ok) {
                    "Em đã vào Messenger mở khung chat với $recipient rồi nè! Chủ nhân muốn nhắn gì cứ nói, em gõ gửi y hệt lời chủ nhân luôn nha!"
                } else {
                    res.message
                }
                recordTurn(raw, rep); MipuStateBus.log("💬 Mipu [Messenger]: $rep"); voicePlayer.speakBlocking(rep); return Pair(rep, false)
            }
        }

        val currentMsgTarget = activeMessengerTarget
        val fgPkgNow = MipuAutoOpenService.getCurrentForegroundPackage().lowercase()
        val inMessengerFg = fgPkgNow.contains("facebook.orca") || fgPkgNow.contains("facebook.mlite")
        val inZaloFg = fgPkgNow.contains("zing.zalo")
        if (currentMsgTarget != null && ((activeChatApp == "zalo" && inZaloFg) || (activeChatApp != "zalo" && inMessengerFg)) &&
            !Regex("^(?:tạm\\s+biệt|bye|thời\\s+tiết|mấy\\s+giờ|nhiệt\\s+độ|tôi\\s+đang\\s+ở\\s+đâu|thả\\s+tim|lưu\\s+bài|bình\\s+luận|mở\\s+)").containsMatchIn(low)
        ) {
            val dictated = norm.replace(Regex("^(?:nhắn\\s+tiếp(?:\\s+là)?|nhắn\\s+là|gửi\\s+là|nhắn|gửi)\\s+", RegexOption.IGNORE_CASE), "").trim()
            if (dictated.isNotEmpty()) {
                val res = if (activeChatApp == "zalo") {
                    MipuAutoOpenService.typeAndSendInCurrentZalo(dictated)
                } else {
                    MipuAutoOpenService.typeAndSendInCurrentMessenger(dictated)
                }
                val rep = if (res.ok) {
                    pickNatural(
                        "Đã gửi cho $currentMsgTarget rồi nè! Chủ nhân muốn nhắn tiếp gì nữa không?",
                        "Em gửi nguyên văn \"$dictated\" rồi nha! Còn muốn nhắn thêm gì nữa không chủ nhân?"
                    )
                } else {
                    res.message
                }
                recordTurn(raw, rep); MipuStateBus.log("💬 Mipu [Nhắn tiếp -> $currentMsgTarget]: $dictated"); voicePlayer.speakBlocking(rep); return Pair(rep, false)
            }
        } else if (currentMsgTarget != null && !inMessengerFg && !inZaloFg) {
            activeMessengerTarget = null
            activeChatApp = null
        }

        // 2.735 Auto Comment on Facebook, Instagram, TikTok ("Bình luận bài này là Đẹp quá bạn ơi")
        val cmtM = Regex(
            "(?:bình\\s+luận|comment)(?:\\s+(?:bài(?:\\s+này|\\s+viết)?|video(?:\\s+này)?))?(?:\\s+(?:trên|ở)\\s+(facebook|fb|instagram|insta|ig|tik\\s*tok|tích\\s+tốc))?(?:\\s+(?:bài(?:\\s+này|\\s+viết)?|video(?:\\s+này)?))?\\s+(?:là|rằng|nội\\s+dung(?:\\s+là)?)\\s+(.+)$",
            RegexOption.IGNORE_CASE
        ).find(norm)
        if (cmtM != null) {
            val targetApp = cmtM.groupValues[1].ifBlank { null }
            val cmtText = cmtM.groupValues[2].trim()
            val res = MipuAutoOpenService.commentCurrentOrApp(targetApp, cmtText)
            recordTurn(raw, res.message); MipuStateBus.log("💬 Mipu [Bình luận]: ${res.message}"); voicePlayer.speakBlocking(res.message); return Pair(res.message, false)
        }

        // 2.74 Auto Heart / Like on Facebook, Instagram, TikTok
        if (Regex("(thả\\s+tim|tim\\s+bài|tim\\s+video|tim\\s+(?:trên\\s+)?(?:facebook|fb|instagram|insta|ig|tik\\s*tok|tích\\s+tốc)|bấm\\s+tim|nhấn\\s+tim|thích\\s+bài(?:\\s+viết)?|thích\\s+video)").containsMatchIn(low)) {
            val targetApp = when {
                Regex("(facebook|\\bfb\\b)").containsMatchIn(low) -> "facebook"
                Regex("(instagram|insta|\\big\\b)").containsMatchIn(low) -> "instagram"
                Regex("(tik\\s*tok|tích\\s+tốc|tít\\s+tốc)").containsMatchIn(low) -> "tiktok"
                else -> null
            }
            val res = MipuAutoOpenService.heartCurrentOrApp(targetApp)
            recordTurn(raw, res.message); MipuStateBus.log("❤️ Mipu [Thả tim]: ${res.message}"); voicePlayer.speakBlocking(res.message); return Pair(res.message, false)
        }

        // 2.75 Auto Save Post / Save Favorite on Facebook, Instagram, TikTok
        if (Regex("(lưu\\s+bài(?:\\s+viết)?|lưu\\s+yêu\\s+thích|lưu\\s+video|thêm\\s+vào\\s+yêu\\s+thích|lưu\\s+(?:trên\\s+)?(?:facebook|fb|instagram|insta|ig|tik\\s*tok|tích\\s+tốc))").containsMatchIn(low)) {
            val targetApp = when {
                Regex("(facebook|\\bfb\\b)").containsMatchIn(low) -> "facebook"
                Regex("(instagram|insta|\\big\\b)").containsMatchIn(low) -> "instagram"
                Regex("(tik\\s*tok|tích\\s+tốc|tít\\s+tốc)").containsMatchIn(low) -> "tiktok"
                else -> null
            }
            val res = MipuAutoOpenService.saveCurrentOrApp(targetApp)
            recordTurn(raw, res.message); MipuStateBus.log("🔖 Mipu [Lưu bài]: ${res.message}"); voicePlayer.speakBlocking(res.message); return Pair(res.message, false)
        }

        // 2.76 Hands-Free Scroll Feed
        if (Regex("^(?:lướt\\s+tiếp|lướt\\s+xuống|kéo\\s+xuống|video\\s+tiếp\\s+theo|qua\\s+video\\s+khác|bài\\s+tiếp\\s+theo)$").containsMatchIn(low)) {
            val res = MipuAutoOpenService.scrollFeedNext()
            recordTurn(raw, res.message); MipuStateBus.log("📱 Mipu [Lướt]: ${res.message}"); voicePlayer.speakBlocking(res.message); return Pair(res.message, false)
        }

        // 2.77 LONG-TERM PERSONAL MEMORY, QUICK NOTES & TIMED REMINDERS
        val memAddM = Regex("(?:ghi\\s+nhớ(?:\\s+giúp\\s+tôi|\\s+cho\\s+tôi)?|nhớ\\s+giúp\\s+tôi|lưu\\s+vào\\s+(?:trí\\s+nhớ|bộ\\s+nhớ))(?:\\s+là)?\\s+(.+)$", RegexOption.IGNORE_CASE).find(norm)
        if (memAddM != null) {
            val rep = memoryStore.addMemory(memAddM.groupValues[1])
            recordTurn(raw, rep); voicePlayer.speakBlocking(rep); return Pair(rep, false)
        }
        val memForgetM = Regex("(?:quên\\s+(?:chuyện|thông\\s+tin|điều)|xóa\\s+(?:trí\\s+nhớ|bộ\\s+nhớ)\\s+về)\\s+(.+?)(?:\\s+đi|\\s+nhé|\\s+nha)?$", RegexOption.IGNORE_CASE).find(norm)
        if (memForgetM != null) {
            val rep = memoryStore.forgetMemory(memForgetM.groupValues[1])
            recordTurn(raw, rep); voicePlayer.speakBlocking(rep); return Pair(rep, false)
        }
        if (Regex("(?:bạn|em|mipu)\\s+(?:đang\\s+)?nhớ\\s+(?:những\\s+)?gì\\s+về\\s+tôi|xem\\s+trí\\s+nhớ").containsMatchIn(low)) {
            val mems = memoryStore.getMemories()
            val rep = if (mems.isEmpty()) {
                "Em chưa lưu điều cá nhân nào của chủ nhân hết nè! Chủ nhân thử nói Ghi nhớ giúp tôi là tôi thích gì đi để em nhớ nhé?"
            } else {
                "Em đang nhớ kỹ những điều này về chủ nhân nè: ${mems.take(5).joinToString("; ")}. Chủ nhân muốn em nhớ thêm gì nữa không?"
            }
            recordTurn(raw, rep); voicePlayer.speakBlocking(rep); return Pair(rep, false)
        }
        if (Regex("(?:đọc|xem|tìm|mở|kiểm\\s+tra)\\s+(?:lại\\s+)?ghi\\s+chú").containsMatchIn(low)) {
            val qM = Regex("ghi\\s+chú(?:\\s+về|\\s+của)?\\s*(.*)$", RegexOption.IGNORE_CASE).find(norm)
            val q = (qM?.groupValues?.get(1) ?: "").replace(Regex("^(?:tôi|mình|nhanh)$", RegexOption.IGNORE_CASE), "").trim()
            val rep = memoryStore.searchNotes(q)
            recordTurn(raw, rep); voicePlayer.speakBlocking(rep); return Pair(rep, false)
        }
        val noteAddM = Regex("^(?:ghi\\s+chú(?:\\s+nhanh)?|lưu\\s+ghi\\s+chú|tạo\\s+ghi\\s+chú|thêm\\s+ghi\\s+chú)(?:\\s+là|\\s*:)?\\s+(.+)$", RegexOption.IGNORE_CASE).find(norm)
        if (noteAddM != null) {
            val rep = memoryStore.addNote(noteAddM.groupValues[1])
            recordTurn(raw, rep); voicePlayer.speakBlocking(rep); return Pair(rep, false)
        }
        if (Regex("(?:có\\s+lịch\\s+nhắc\\s+việc\\s+nào|xem\\s+nhắc\\s+việc|lịch\\s+nhắc\\s+hôm\\s+nay)").containsMatchIn(low)) {
            val sum = memoryStore.getTodayRemindersSummary()
            val rep = if (sum.isEmpty()) "Hôm nay chưa có lịch nhắc việc nào được đặt nè, chủ nhân muốn em nhắc việc gì không?"
            else "Lịch nhắc việc của chủ nhân gồm: $sum. Chủ nhân có muốn thêm nhắc việc nào nữa không?"
            recordTurn(raw, rep); voicePlayer.speakBlocking(rep); return Pair(rep, false)
        }
        if (Regex("^(?:nhắc\\s+(?:tôi|anh|em)|đặt\\s+nhắc\\s+việc|hẹn\\s+nhắc)").containsMatchIn(low)) {
            val parsed = alarmManager.parseVietnameseAlarmCommand(norm)
            if (parsed != null) {
                val (triggerMs, _) = parsed
                val cleanTask = norm
                    .replace(Regex("^(?:nhắc\\s+(?:tôi|anh|em)|đặt\\s+nhắc\\s+việc|hẹn\\s+nhắc)\\s+", RegexOption.IGNORE_CASE), "")
                    .replace(Regex("\\b(?:lúc|vào|sau|trong)?\\s*\\d{1,3}\\s*(?:giờ|tiếng|h|:)\\s*(?:rưỡi|kém\\s*\\d{1,2}|\\d{1,2}\\s*(?:phút)?)?(?:\\s+(?:sáng|trưa|chiều|tối|đêm|hôm\\s+nay|ngày\\s+mai|nay|nữa))?", RegexOption.IGNORE_CASE), "")
                    .replace(Regex("\\b(?:sau|trong)?\\s*\\d{1,3}\\s*(?:phút|giây)(?:\\s+(?:nữa|sau))?", RegexOption.IGNORE_CASE), "")
                    .trim(' ', '.', ',', '-', ':')
                    .ifEmpty { "đến giờ công việc chủ nhân hẹn" }
                val hhmm = memoryStore.scheduleReminder(triggerMs, cleanTask)
                val rep = "Dạ em đã đặt lịch nhắc việc lúc $hhmm: \"$cleanTask\" rồi nè! Đến đúng giờ em sẽ tự lên tiếng nhắc chủ nhân nhé."
                recordTurn(raw, rep); voicePlayer.speakBlocking(rep); return Pair(rep, false)
            }
        }

        // 2.78 GEMINI VISION — SEE SCREEN & REAR CAMERA!
        if (Regex("(nhìn\\s+màn\\s+hình|xem\\s+màn\\s+hình|giải\\s+bài\\s+(?:trên\\s+)?màn\\s+hình|dịch\\s+màn\\s+hình|trên\\s+màn\\s+hình\\s+có\\s+gì|tóm\\s+tắt\\s+màn\\s+hình)").containsMatchIn(low)) {
            voicePlayer.speakBlocking("Chủ nhân chờ em chút, em đang nhìn màn hình và phân tích ạ!")
            val ans = visionEngine.analyzeCurrentScreen(raw, getSavedDirectGeminiKey())
            recordTurn(raw, ans); MipuStateBus.log("👁️ Mipu [Vision Màn hình]: $ans"); voicePlayer.speakBlocking(ans); return Pair(ans, false)
        }
        if (Regex("(chụp\\s+ảnh\\s+(?:xem|giải|dịch|đọc)|xem\\s+giúp\\s+tôi\\s+(?:cái\\s+này|đây)\\s+là\\s+gì|mở\\s+camera\\s+xem|chụp\\s+xem\\s+đây\\s+là\\s+gì)").containsMatchIn(low)) {
            voicePlayer.speakBlocking("Chủ nhân giữ chắc điện thoại hướng về phía cần xem nhé, em đang chụp ảnh và phân tích ạ!")
            val ans = visionEngine.captureCameraAndAnalyze(raw, getSavedDirectGeminiKey())
            recordTurn(raw, ans); MipuStateBus.log("📷 Mipu [Vision Camera]: $ans"); voicePlayer.speakBlocking(ans); return Pair(ans, false)
        }

        // 2.785 MORNING DAILY BRIEFING ("Tóm tắt buổi sáng", "Điểm tin hôm nay", "Lịch hôm nay có gì")
        if (Regex("(tóm\\s+tắt\\s+buổi\\s+sáng|điểm\\s+tin\\s+(?:hôm\\s+nay|buổi\\s+sáng)|chào\\s+buổi\\s+sáng\\s+điểm\\s+tin|lịch\\s+hôm\\s+nay\\s+có\\s+gì)").containsMatchIn(low)) {
            voicePlayer.speakBlocking("Chủ nhân chờ em chút, em đang tổng hợp thời tiết, lịch việc và tin mới hôm nay ạ!")
            val briefing = crossDeviceBridge.buildMorningBriefing()
            recordTurn(raw, briefing); MipuStateBus.log("☀️ Mipu [Điểm tin]: $briefing"); voicePlayer.speakBlocking(briefing); return Pair(briefing, false)
        }

        // 2.79 JARVIS ROUTINES / SHORTCUTS ("Chế độ đi ngủ", "Chế độ lái xe", "Chế độ học bài / làm việc")
        if (Regex("chế\\s+độ\\s+(?:đi\\s+)?ngủ").containsMatchIn(low)) {
            val rep = deviceControl.runSleepRoutine(alarmManager)
            recordTurn(raw, rep); MipuStateBus.log("🌙 $rep"); voicePlayer.speakBlocking(rep); return Pair(rep, false)
        }
        if (Regex("chế\\s+độ\\s+lái\\s+xe").containsMatchIn(low)) {
            val rep = deviceControl.runDrivingRoutine()
            recordTurn(raw, rep); MipuStateBus.log("🚗 $rep"); voicePlayer.speakBlocking(rep); return Pair(rep, false)
        }
        if (Regex("chế\\s+độ\\s+(?:học\\s+bài|làm\\s+việc|tập\\s+trung|pomodoro)").containsMatchIn(low)) {
            val rep = deviceControl.runFocusPomodoroRoutine(memoryStore)
            recordTurn(raw, rep); MipuStateBus.log("📚 $rep"); voicePlayer.speakBlocking(rep); return Pair(rep, true)
        }

        // 2.792 HARDWARE & CONNECTIVITY CONTROLS (Battery, Brightness, DND, Wi-Fi, Bluetooth, 4G)
        if (Regex("(pin\\s+còn\\s+bao\\s+nhiêu|bao\\s+nhiêu\\s+phần\\s+trăm\\s+pin|kiểm\\s+tra\\s+pin|mấy\\s+phần\\s+trăm\\s+pin)").containsMatchIn(low)) {
            val rep = deviceControl.getBatterySpokenReply()
            recordTurn(raw, rep); voicePlayer.speakBlocking(rep); return Pair(rep, false)
        }
        if (Regex("(độ\\s+sáng|màn\\s+hình\\s+(?:sáng|tối)\\s+(?:hơn|lên|xuống))").containsMatchIn(low)) {
            val numM = Regex("(\\d{1,3})\\s*%?").find(low)
            val rep = when {
                Regex("(tối\\s+đa|hết\\s+cỡ|100)").containsMatchIn(low) -> deviceControl.setBrightnessPercent(100)
                numM != null -> deviceControl.setBrightnessPercent(numM.groupValues[1].toIntOrNull() ?: 50)
                Regex("(tăng|sáng\\s+hơn|sáng\\s+lên)").containsMatchIn(low) -> deviceControl.adjustBrightnessDelta(25)
                Regex("(giảm|hạ|tối\\s+hơn|tối\\s+xuống)").containsMatchIn(low) -> deviceControl.adjustBrightnessDelta(-25)
                else -> deviceControl.setBrightnessPercent(50)
            }
            recordTurn(raw, rep); voicePlayer.speakBlocking(rep); return Pair(rep, false)
        }
        if (Regex("không\\s+làm\\s+phiền|chế\\s+độ\\s+dnd").containsMatchIn(low)) {
            val enable = !Regex("(tắt|hủy|ngưng)").containsMatchIn(low)
            val rep = deviceControl.setDoNotDisturb(enable)
            recordTurn(raw, rep); voicePlayer.speakBlocking(rep); return Pair(rep, false)
        }
        if (Regex("(bật|tắt|mở|cài\\s+đặt)\\s+(?:mạng\\s+)?(wi-?fi|bluetooth|4g|5g|dữ\\s+liệu\\s+di\\s+động)").containsMatchIn(low)) {
            val kind = when {
                Regex("wi-?fi").containsMatchIn(low) -> "wifi"
                Regex("bluetooth").containsMatchIn(low) -> "bluetooth"
                else -> "4g"
            }
            val rep = deviceControl.openConnectivityPanel(kind)
            recordTurn(raw, rep); voicePlayer.speakBlocking(rep); return Pair(rep, false)
        }

        // 2.795 CROSS-DEVICE PHONE -> PC REMOTE CONTROL ("Tắt máy tính giúp tôi", "Mở bài ... trên máy tính")
        if (Regex("(?:(?:tắt|khởi\\s+động\\s+lại|hủy\\s+tắt|cho\\s+.*ngủ|sleep|bật|tăng\\s+âm\\s+lượng|giảm\\s+âm\\s+lượng|tắt\\s+video|mở|phát).*(?:máy\\s+tính|laptop|\\bpc\\b)|(?:máy\\s+tính|laptop|\\bpc\\b).*(?:tắt|ngủ|sleep|mở|phát))").containsMatchIn(low) &&
            !low.contains("máy tính bỏ túi") && !low.contains("calculator")
        ) {
            val pcCmd = norm.replace(Regex("\\s*(?:trên|ở|của)?\\s*(?:máy\\s+tính|laptop|\\bpc\\b)(?:\\s+giúp\\s+tôi|\\s+cho\\s+tôi)?", RegexOption.IGNORE_CASE), " máy tính")
                .replace(Regex("\\s+"), " ").trim()
            val (_, rep) = crossDeviceBridge.sendCommandToPc(pcCmd)
            recordTurn(raw, rep); voicePlayer.speakBlocking(rep); return Pair(rep, false)
        }

        // 2.8 Pin/Set Exact Current Location by Voice ("Tôi đang ở Biên Hòa", "Lưu vị trí tôi ở Quận 7", "Định vị GPS lại")
        if (Regex("(định\\s+vị\\s+gps\\s+lại|cập\\s+nhật\\s+vị\\s+trí\\s+(?:tự\\s+động|gps)|xóa\\s+vị\\s+trí\\s+ghim)").containsMatchIn(low)) {
            locationWeather.clearPinnedLocation()
            val (loc, wx) = locationWeather.refreshLocationAndWeather(forceLocation = true, preferGpsOverPin = true)
            val rep = if (loc != null && loc.source != "IP") {
                val wxPart = if (wx != null) " Nhiệt độ ngay chỗ chủ nhân đang đứng là ${wx.tempSpokenVi}, cảm giác khoảng ${wx.feelsLikeC} độ, ${wx.descriptionVi}." else ""
                val ask = pickNatural(
                    "Chủ nhân vừa mới di chuyển tới đây hả?",
                    "Lát nữa chủ nhân có định đi đâu nữa không nè?"
                )
                "Em vừa dò lại GPS trực tiếp rồi nè, chủ nhân đang ở ${loc.displayAddress}.$wxPart $ask"
            } else {
                "Em chưa bắt được sóng GPS lúc này, chủ nhân kiểm tra nút Vị trí trên điện thoại đã bật chưa nhé! Nếu đang ở trong nhà kín thì chủ nhân nói tên chỗ mình ở để em cập nhật luôn nha?"
            }
            recordTurn(raw, rep); MipuStateBus.log("📍 Mipu [GPS]: $rep"); voicePlayer.speakBlocking(rep); return Pair(rep, false)
        }
        val pinLocM = Regex("(?:tôi\\s+đang\\s+ở|mình\\s+đang\\s+ở|đặt\\s+vị\\s+trí(?:\\s+của\\s+tôi)?\\s+(?:ở|tại|là)|lưu\\s+vị\\s+trí(?:\\s+của\\s+tôi)?\\s+(?:ở|tại|là)|cập\\s+nhật\\s+vị\\s+trí(?:\\s+của\\s+tôi)?\\s+(?:ở|tại|thành|là))\\s+(.{2,60})$", RegexOption.IGNORE_CASE).find(norm)
        if (pinLocM != null && !Regex("(?:đâu|chỗ\\s+nào|gì)", RegexOption.IGNORE_CASE).containsMatchIn(pinLocM.groupValues[1])) {
            val place = pinLocM.groupValues[1].trim(' ', '.', ',', '!', '?')
            val pinned = locationWeather.pinCustomLocationByName(place)
            val rep = if (pinned != null) {
                val (_, wx) = locationWeather.refreshLocationAndWeather(forceLocation = false, preferGpsOverPin = false)
                val wxPart = if (wx != null) " Nhiệt độ ngay tại đây đang là ${wx.tempSpokenVi}, ${wx.descriptionVi}." else ""
                val ask = pickNatural(
                    "Chủ nhân đang đi chơi hay đang làm việc ở đó vậy?",
                    "Hôm nay ở chỗ đó có đông vui không chủ nhân?"
                )
                "Được rồi nè, em đã nhớ chính xác chủ nhân đang ở ${pinned.displayAddress}.$wxPart $ask"
            } else {
                "Em chưa tìm thấy địa danh $place trên bản đồ, chủ nhân nói rõ thêm tên quận hoặc tỉnh giúp em nha?"
            }
            recordTurn(raw, rep); MipuStateBus.log("📍 Mipu [Ghim vị trí]: $rep"); voicePlayer.speakBlocking(rep); return Pair(rep, false)
        }

        // 2.85 Live GPS/Network Current Location & Exact Temperature right where user stands ("Tôi đang ở đâu", "Cập nhật vị trí hiện tại")
        if (Regex("(tôi\\s+đang\\s+ở\\s+đâu|đang\\s+ở\\s+đâu|đang\\s+đứng\\s+ở\\s+đâu|vị\\s+trí\\s+hiện\\s+tại|cập\\s+nhật\\s+vị\\s+trí|địa\\s+chỉ\\s+hiện\\s+tại|định\\s+vị\\s+tôi)").containsMatchIn(low)) {
            val (loc, wx) = locationWeather.refreshLocationAndWeather(forceLocation = true, preferGpsOverPin = true)
            val rep = if (loc != null) {
                if (loc.gpsSwitchOff) {
                    "GPS trên điện thoại đang tắt nên em chưa định vị chuẩn từng con đường được. Chủ nhân bật nút Vị trí lên giúp em nha, hay là chủ nhân đọc tên nơi mình đang ở để em lưu ngay?"
                } else if (loc.source == "IP") {
                    "Hiện em chỉ ước tính theo mạng là ${loc.displayAddress} nên dễ bị lệch vùng á. Chủ nhân đã bật công tắc Vị trí GPS trên thanh thông báo chưa nè?"
                } else {
                    val wxPart = if (wx != null) " Nhiệt độ ngay chỗ chủ nhân đang đứng là ${wx.tempSpokenVi}, cảm giác thực tế khoảng ${wx.feelsLikeC} độ, ${wx.descriptionVi}." else ""
                    val ask = when {
                        wx != null && wx.rainChance >= 55 -> "Khả năng mưa tới ${wx.rainChance} phần trăm lận, chủ nhân có mang áo mưa chưa nè?"
                        wx != null && wx.tempC >= 33 -> "Trời ở đây đang khá nóng đó, chủ nhân nhớ uống thêm nước nha, lát nữa chủ nhân có đi đâu nữa không?"
                        else -> pickNatural(
                            "Chủ nhân đang đi công việc hay đi chơi ở khu vực này vậy?",
                            "Chủ nhân có cần em mở bản đồ chỉ đường đi đâu gần đây không nè?"
                        )
                    }
                    "Chủ nhân đang ở ${loc.displayAddress} nè.$wxPart $ask"
                }
            } else {
                "Em chưa lấy được tín hiệu vị trí, chủ nhân kiểm tra bật nút Vị trí GPS trên điện thoại giúp em nhé?"
            }
            recordTurn(raw, rep)
            MipuStateBus.log("📍 Mipu [Vị trí]: $rep")
            voicePlayer.speakBlocking(rep)
            return Pair(rep, false)
        }

        // 2.9 Live Exact Hyper-Local Temperature & Weather at EXACT Current GPS Location (or named city!) — 0-Server!
        if (Regex("(thời\\s+tiết|nhiệt\\s+độ|bao\\s+nhiêu\\s+độ|mấy\\s+độ|trời\\s+có\\s+mưa|trời\\s+(?:nóng|lạnh|mát)\\s+không|trời\\s+(?:hôm\\s+nay|bây\\s+giờ|ngoài\\s+trời)\\s+thế\\s+nào)").containsMatchIn(low)) {
            val cityM = Regex("(?:\\bở|(?<!hiện\\s)\\btại)\\s+([a-zA-ZÀ-ỹ0-9.\\s]+?)(?:\\s+(?:hôm\\s+nay|bây\\s+giờ|hiện\\s+tại|thế\\s+nào|bao\\s+nhiêu|không|\\?)|$)", RegexOption.IGNORE_CASE).find(norm)
            val explicitCity = cityM?.groupValues?.get(1)?.trim()
                ?.takeIf { !Regex("^(?:đây|chỗ\\s+tôi.*|vị\\s+trí\\s+hiện\\s+tại|nơi\\s+tôi.*|thế\\s+nào|ra\\s+sao|ngoài\\s+trời)$", RegexOption.IGNORE_CASE).matches(it) }

            val rep = if (!explicitCity.isNullOrEmpty()) {
                val wx = locationWeather.fetchWeatherForCity(explicitCity)
                if (wx != null) {
                    val ask = pickNatural(
                        "Chủ nhân định đi tới ${wx.locationLabel} chơi hay công tác vậy?",
                        "Chủ nhân có muốn em xem thêm thời tiết chỗ nào khác không nè?"
                    )
                    "Ở ${wx.locationLabel} bây giờ đang là ${wx.tempSpokenVi}, cảm giác khoảng ${wx.feelsLikeC} độ, ${wx.descriptionVi}, khả năng mưa tầm ${wx.rainChance} phần trăm. $ask"
                } else {
                    "Em chưa tìm thấy dữ liệu thời tiết của $explicitCity lúc này, chủ nhân nói lại tên tỉnh hoặc thành phố giúp em nha?"
                }
            } else {
                val (loc, wx) = locationWeather.refreshLocationAndWeather(forceLocation = true, preferGpsOverPin = true)
                if (wx != null) {
                    val where = loc?.displayAddress ?: wx.locationLabel
                    val moodAsk = when {
                        wx.rainChance >= 55 -> "Khả năng mưa lên tới ${wx.rainChance} phần trăm lận, ra ngoài chủ nhân có mang áo mưa chưa nè?"
                        wx.tempC >= 33 -> "Ngoài trời khá nóng đó, chủ nhân có đang ở trong nhà mát không hay sắp phải đi ra đường?"
                        wx.tempC <= 22 -> "Trời hơi se lạnh dễ chịu ghê, chủ nhân có mặc thêm áo khoác cho ấm chưa nè?"
                        else -> pickNatural(
                            "Trời hôm nay khá dễ chịu luôn, lát nữa chủ nhân có kế hoạch đi đâu chơi không?",
                            "Thời tiết này ra ngoài cafe hay đi dạo thích lắm nè, hôm nay chủ nhân dự định làm gì?"
                        )
                    }
                    "Ngay tại $where chỗ chủ nhân đang đứng, nhiệt độ chính xác đang là ${wx.tempSpokenVi}, cảm giác thực tế khoảng ${wx.feelsLikeC} độ, độ ẩm ${wx.humidity} phần trăm, trời ${wx.descriptionVi}. $moodAsk"
                } else {
                    "Em chưa tải được nhiệt độ lúc này, chủ nhân kiểm tra mạng giúp em nhé?"
                }
            }
            recordTurn(raw, rep)
            MipuStateBus.log("⛅ Mipu [Nhiệt độ/Thời tiết]: $rep")
            voicePlayer.speakBlocking(rep)
            return Pair(rep, false)
        }

        // 3. Real Android Flashlight (Realme C53 LED torch!)
        if (low.contains("bật đèn pin") || low.contains("mở đèn pin")) {
            val rep = appLauncher.setFlashlight(true)
            recordTurn(raw, rep)
            MipuStateBus.log("Mipu: $rep")
            voicePlayer.speakBlocking(rep)
            return Pair(rep, false)
        }
        if (low.contains("tắt đèn pin")) {
            val rep = appLauncher.setFlashlight(false)
            recordTurn(raw, rep)
            MipuStateBus.log("Mipu: $rep")
            voicePlayer.speakBlocking(rep)
            return Pair(rep, false)
        }

        // 4. Real Android System Volume control
        if (Regex("(âm\\s+lư[ợơo]ng|volume|vặn\\s+(?:to|nhỏ)|tắt\\s+tiếng|mở\\s+tiếng|bật\\s+tiếng)").containsMatchIn(low)) {
            val pctM = Regex("(\\d{1,3})\\s*%?").find(low)
            val rep = when {
                Regex("(mở\\s+tiếng|bật\\s+tiếng|unmute)").containsMatchIn(low) -> appLauncher.controlVolume("unmute")
                Regex("(tắt\\s+tiếng|tắt\\s+loa|mute)").containsMatchIn(low) -> appLauncher.controlVolume("mute")
                pctM != null && Regex("(mức|về|đặt|chỉnh|còn)\\s+\\d").containsMatchIn(low) -> appLauncher.controlVolume("set", pctM.groupValues[1].toIntOrNull())
                Regex("(tăng|to\\s+lên|to\\s+hơn|vặn\\s+to|lớn\\s+hơn)").containsMatchIn(low) -> appLauncher.controlVolume("up")
                Regex("(giảm|hạ|nhỏ\\s+lại|nhỏ\\s+xuống|vặn\\s+nhỏ)").containsMatchIn(low) -> appLauncher.controlVolume("down")
                else -> appLauncher.controlVolume("set", pctM?.groupValues?.get(1)?.toIntOrNull() ?: 65)
            }
            recordTurn(raw, rep)
            MipuStateBus.log("Mipu: $rep")
            voicePlayer.speakBlocking(rep)
            return Pair(rep, false)
        }

        // 5. Auto Phone Call by Contact Name OR Number ("Gọi mẹ", "Gọi điện cho anh Hùng", "Gọi loa ngoài cho ba", "Gọi số 09...")
        if (!nonCallExclusionRegex.containsMatchIn(low)) {
            val callM = phoneCallIntentRegex.find(norm)
            if (callM != null) {
                val rawTarget = callM.groupValues[1].trim()
                val useSpeaker = low.contains("loa ngoài")
                val cleanedTarget = contactCaller.cleanContactQuery(rawTarget)
                val (contact, phoneNum) = contactCaller.resolveTarget(cleanedTarget)

                if (!phoneNum.isNullOrEmpty()) {
                    val who = contact?.name ?: phoneNum
                    val canAuto = contactCaller.hasCallPermission()
                    val preMsg = if (canAuto) {
                        "Dạ em đang gọi điện cho $who ngay đây ạ!"
                    } else {
                        "Dạ em đã mở số của $who rồi ạ! Chủ nhân nhớ bấm nút Quyền Gọi trong Mipu AI để lần sau em tự bấm gọi luôn nhé!"
                    }
                    recordTurn(raw, preMsg)
                    MipuStateBus.log("📞 Mipu gọi điện: $who ($phoneNum)" + if (canAuto) " [Tự gọi]" else " [Mở bàn phím]")
                    // Speak confirmation FIRST cleanly before phone call audio takes over mic & speaker!
                    voicePlayer.speakBlocking(preMsg)
                    Thread.sleep(150)
                    contactCaller.placeCall(phoneNum, who, speakerphone = useSpeaker)
                    return Pair(preMsg, true)
                } else if (!contactCaller.hasContactsPermission()) {
                    val rep = "Dạ em chưa được cấp quyền đọc Danh bạ để tìm số của $cleanedTarget ạ. Chủ nhân mở app Mipu AI bấm nút Quyền Gọi & Danh bạ giúp em nhé!"
                    recordTurn(raw, rep)
                    MipuStateBus.log("📞 Cần cấp quyền Danh bạ để tìm: $cleanedTarget")
                    voicePlayer.speakBlocking(rep)
                    return Pair(rep, false)
                } else if (Regex("(?:gọi\\s+điện|gọi\\s+cho|gọi\\s+số|gọi\\s+loa\\s+ngoài)", RegexOption.IGNORE_CASE).containsMatchIn(low)) {
                    val rep = "Dạ em tìm trong danh bạ chưa thấy ai tên $cleanedTarget ạ. Chủ nhân có muốn đọc số điện thoại hoặc nói lại tên lưu trong danh bạ giúp em không ạ?"
                    recordTurn(raw, rep)
                    MipuStateBus.log("📞 Không tìm thấy liên hệ '$cleanedTarget' trong danh bạ")
                    voicePlayer.speakBlocking(rep)
                    return Pair(rep, false)
                }
            }
        }

        // 6. Direct YouTube Video Playback
        val ytM = Regex("(?:phát\\s+trực\\s+tiếp|phát\\s+video|mở\\s+video|xem\\s+video|bật\\s+video|phát\\s+nhạc|mở\\s+nhạc|mở\\s+bài|phát\\s+bài|nghe\\s+bài|karaoke)\\s+(.+)$", RegexOption.IGNORE_CASE).find(norm)
        if (ytM != null && !Regex("(tik\\s*tok|tích\\s+tốc)", RegexOption.IGNORE_CASE).containsMatchIn(low)) {
            val q = ytM.groupValues[1].replace(Regex("\\s+(?:trên\\s+youtube|cho\\s+tôi|giúp\\s+tôi|đi|nhé|nha)$", RegexOption.IGNORE_CASE), "").trim()
            if (q.isNotEmpty()) {
                val rep = appLauncher.openYouTubeVideo(q, CLOUD_BASE_URL)
                recordTurn(raw, rep)
                MipuStateBus.log("Mipu: $rep")
                voicePlayer.speakBlocking(rep)
                return Pair(rep, true)
            }
        }

        // 6.8 Download / Search App on CH Play ("tải ứng dụng ...", "cài app ...")
        val dlM = Regex("^(?:tải|cài|tìm\\s+tải)\\s+(?:ứng\\s+dụng|app|game|trò\\s+chơi)\\s+(.+)$", RegexOption.IGNORE_CASE).find(norm)
        if (dlM != null) {
            val q = dlM.groupValues[1].trim()
            if (q.isNotEmpty()) {
                appLauncher.openPlayStoreSearch(q)
                val rep = "Dạ em đã mở CH Play tìm ứng dụng $q cho chủ nhân tải về rồi ạ!"
                recordTurn(raw, rep)
                MipuStateBus.log("Mipu [CH Play]: $rep")
                voicePlayer.speakBlocking(rep)
                return Pair(rep, false)
            }
        }

        // 7. Universal Android App Launcher ("Mở Zalo", "Vào TikTok", "Chơi Liên Quân", "Mở Vietcombank", "Bật Camera", or standalone "Zalo"!)
        val openM = Regex("^(?:mở|vào|bật|chạy|chơi|khởi\\s+chạy|khởi\\s+động|xem|lướt|open|launch)\\s+(.+)$", RegexOption.IGNORE_CASE).find(norm)
        val appCandidate = when {
            openM != null -> openM.groupValues[1].trim()
            norm.split(Regex("\\s+")).size <= 3 && !Regex("(là gì|ở đâu|như thế nào|tại sao|bao nhiêu|thời tiết|ai là)").containsMatchIn(low) -> norm
            else -> ""
        }
        if (appCandidate.isNotEmpty()) {
            val res = appLauncher.launchApp(appCandidate)
            if (res.opened) {
                val openedName = res.displayName
                val isMediaApp = openedName.equals("TikTok", true) || openedName.equals("YouTube", true)
                val rep = when {
                    res.needsOverlayPermission ->
                        "Em gửi lệnh mở $openedName rồi nè! Chủ nhân nhớ bấm nút Cấp Đủ Quyền Tự Động trong Mipu AI để lần sau em bật thẳng luôn nhé."
                    isMediaApp ->
                        pickNatural("Em mở $openedName rồi nè!", "Mở $openedName cho chủ nhân xem rồi nha!")
                    else ->
                        pickNatural("Em mở $openedName rồi nè!", "Mở $openedName cho chủ nhân rồi nha!", "$openedName lên rồi đó chủ nhân!")
                }
                recordTurn(raw, rep)
                MipuStateBus.log("Mipu [App]: $openedName" + if (res.needsOverlayPermission) " (cần bật quyền Hiển thị trên app khác!)" else " -> OK")
                voicePlayer.speakBlocking(rep)
                return Pair(rep, isMediaApp)
            } else if (openM != null && Regex("(?:ứng\\s+dụng|app|game|phần\\s+mềm)", RegexOption.IGNORE_CASE).containsMatchIn(low)) {
                val cleanName = appLauncher.cleanAppQuery(norm)
                val rep = "Dạ em chưa thấy ứng dụng $cleanName được cài trên điện thoại ạ. Chủ nhân có muốn em mở CH Play để tìm tải $cleanName không ạ?"
                recordTurn(raw, rep)
                MipuStateBus.log("Mipu [App]: Không thấy $cleanName trên máy")
                voicePlayer.speakBlocking(rep)
                return Pair(rep, false)
            }
        }

        // 8. AI Engine Priority:
        //    (A) Direct Google Gemini SSE straight from phone (if user saved API Key -> 0% server dependency!)
        //    (B) Warm Render Cloud SSE (/api/siri/mipu-chat -> works 24/7 when PC server is OFF!)
        //    (C) Direct Phone Wikipedia / Bing RSS factual fallback (works even if ALL servers are OFF!)
        val directKey = getSavedDirectGeminiKey()
        if (directKey.length >= 20) {
            val directAns = streamDirectGeminiAndSpeak(raw, directKey)
            if (directAns != null) return Pair(directAns, false)
        }
        return streamCloudAiAndSpeak(raw)
    }

    private fun fetchDirectWeather(cityRaw: String): String {
        val aliases = mapOf(
            "hcm" to "Ho Chi Minh City", "tphcm" to "Ho Chi Minh City", "tp.hcm" to "Ho Chi Minh City",
            "sài gòn" to "Ho Chi Minh City", "hồ chí minh" to "Ho Chi Minh City",
            "hà nội" to "Hanoi", "đà nẵng" to "Da Nang", "cần thơ" to "Can Tho",
            "hải phòng" to "Hai Phong", "nha trang" to "Nha Trang", "đà lạt" to "Da Lat",
            "huế" to "Hue", "vũng tàu" to "Vung Tau", "phú quốc" to "Phu Quoc"
        )
        val searchCity = aliases[cityRaw.lowercase().trim(' ', '.', ',', '?')] ?: cityRaw.ifEmpty { "Ho Chi Minh City" }
        return try {
            var lat = 10.8231
            var lon = 106.6297
            var loc = "Thành phố Hồ Chí Minh"
            val geoUrl = URL("https://geocoding-api.open-meteo.com/v1/search?name=${URLEncoder.encode(searchCity, "UTF-8")}&count=1&language=vi&format=json")
            val gConn = (geoUrl.openConnection() as HttpURLConnection).apply { connectTimeout = 5000; readTimeout = 6000 }
            if (gConn.responseCode == 200) {
                val gBody = BufferedReader(InputStreamReader(gConn.inputStream, Charsets.UTF_8)).use { it.readText() }
                val res = JSONObject(gBody).optJSONArray("results")
                if (res != null && res.length() > 0) {
                    val top = res.getJSONObject(0)
                    lat = top.optDouble("latitude", lat)
                    lon = top.optDouble("longitude", lon)
                    loc = top.optString("name", loc)
                }
            }
            gConn.disconnect()

            val wxUrl = URL("https://api.open-meteo.com/v1/forecast?latitude=$lat&longitude=$lon&current=temperature_2m,relative_humidity_2m,weather_code&daily=precipitation_probability_max&timezone=auto&forecast_days=1")
            val wConn = (wxUrl.openConnection() as HttpURLConnection).apply { connectTimeout = 5000; readTimeout = 6000 }
            if (wConn.responseCode == 200) {
                val wJson = JSONObject(BufferedReader(InputStreamReader(wConn.inputStream, Charsets.UTF_8)).use { it.readText() })
                val cur = wJson.getJSONObject("current")
                val temp = cur.optDouble("temperature_2m", 0.0).roundToInt()
                val hum = cur.optInt("relative_humidity_2m", 0)
                val code = cur.optInt("weather_code", 0)
                val rain = wJson.optJSONObject("daily")?.optJSONArray("precipitation_probability_max")?.optInt(0, 0) ?: 0
                val desc = when (code) {
                    0 -> "trời quang nắng đẹp"
                    1, 2 -> "có mây nhẹ"
                    3 -> "nhiều mây"
                    in 51..67, in 80..82 -> "có mưa"
                    in 95..99 -> "có mưa dông"
                    else -> "thời tiết ổn định"
                }
                wConn.disconnect()
                "Dạ thời tiết tại $loc hiện tại là $temp độ C, $desc, độ ẩm $hum phần trăm, khả năng mưa $rain phần trăm ạ. Chủ nhân có dự định đi đâu hôm nay không ạ?"
            } else {
                wConn.disconnect()
                "Dạ em chưa lấy được dữ liệu thời tiết lúc này, chủ nhân thử lại sau một chút nhé!"
            }
        } catch (_: Exception) {
            "Dạ em chưa kết nối được máy chủ thời tiết lúc này ạ."
        }
    }

    private fun fetchDirectWebSnippets(query: String): String {
        val lines = ArrayList<String>()
        val urls = listOf(
            "https://www.bing.com/search?format=rss&q=${URLEncoder.encode(query, "UTF-8")}&setlang=vi",
            "https://news.google.com/rss/search?q=${URLEncoder.encode(query, "UTF-8")}&hl=vi&gl=VN&ceid=VN:vi"
        )
        for (u in urls) {
            var conn: HttpURLConnection? = null
            try {
                conn = (URL(u).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 3500; readTimeout = 4000
                    setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 14)")
                }
                if (conn.responseCode == 200) {
                    val xml = BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8)).use { it.readText() }
                    val items = Regex("<item>([\\s\\S]*?)</item>").findAll(xml).take(3)
                    for (it in items) {
                        val block = it.groupValues[1]
                        val title = Regex("<title>(?:<!\\[CDATA\\[)?(.*?)(?:\\]\\]>)?</title>").find(block)?.groupValues?.get(1)?.replace(Regex("<[^>]+>"), "")?.trim() ?: ""
                        val desc = Regex("<description>(?:<!\\[CDATA\\[)?(.*?)(?:\\]\\]>)?</description>").find(block)?.groupValues?.get(1)?.replace(Regex("<[^>]+>"), "")?.trim() ?: ""
                        if (title.isNotEmpty()) lines.add("- $title: ${desc.take(180)}")
                    }
                }
            } catch (_: Exception) {
            } finally {
                try { conn?.disconnect() } catch (_: Exception) {}
            }
            if (lines.size >= 4) break
        }
        return if (lines.isEmpty()) "" else "[THÔNG TIN INTERNET TRỰC TIẾP]:\n" + lines.joinToString("\n")
    }

    private fun fetchDirectZeroServerFallback(prompt: String): String {
        // Query Bing Vietnam RSS directly from phone when both PC server & Cloud server are offline!
        try {
            val u = "https://www.bing.com/search?format=rss&q=${URLEncoder.encode(prompt, "UTF-8")}&setlang=vi"
            val conn = (URL(u).openConnection() as HttpURLConnection).apply {
                connectTimeout = 4000; readTimeout = 5000
                setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 14)")
            }
            if (conn.responseCode == 200) {
                val xml = BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8)).use { it.readText() }
                val firstItem = Regex("<item>([\\s\\S]*?)</item>").find(xml)?.groupValues?.get(1)
                if (firstItem != null) {
                    val desc = Regex("<description>(?:<!\\[CDATA\\[)?(.*?)(?:\\]\\]>)?</description>")
                        .find(firstItem)?.groupValues?.get(1)
                        ?.replace(Regex("<[^>]+>"), " ")
                        ?.replace("&quot;", "\"")?.replace("&amp;", "&")?.replace("&#39;", "'")
                        ?.replace(Regex("\\s+"), " ")?.trim() ?: ""
                    if (desc.length >= 20) {
                        conn.disconnect()
                        return "Dạ em tìm nhanh trên Internet cho chủ nhân nè: ${desc.take(220)}. Chủ nhân cần em tìm thêm gì không ạ?"
                    }
                }
            }
            conn.disconnect()
        } catch (_: Exception) {}
        return "Dạ hiện server AI đang khởi động lại một chút, chủ nhân chờ vài giây rồi hỏi lại hoặc nhập API Key trực tiếp trong Mipu AI để chạy không cần server nhé!"
    }

    /** Direct Phone -> Google Gemini SSE API (0.5s target TTFA + automatic 1.0s "Chủ nhân chờ em chút..." watchdog!). */
    private fun streamDirectGeminiAndSpeak(prompt: String, apiKey: String): String? {
        val cal = Calendar.getInstance(TimeZone.getTimeZone("Asia/Ho_Chi_Minh"))
        val days = arrayOf("Chủ Nhật", "Thứ Hai", "Thứ Ba", "Thứ Tư", "Thứ Năm", "Thứ Sáu", "Thứ Bảy")
        val nowStr = "${cal.get(Calendar.HOUR_OF_DAY)} giờ ${"%02d".format(cal.get(Calendar.MINUTE))} phút, ${days[cal.get(Calendar.DAY_OF_WEEK) - 1]} ngày ${cal.get(Calendar.DAY_OF_MONTH)} tháng ${cal.get(Calendar.MONTH) + 1} năm ${cal.get(Calendar.YEAR)}"

        val speaker = voicePlayer.createStreamSpeaker()
        val firstAudioTriggered = AtomicBoolean(false)
        val isExplicitSearch = explicitSearchRequestRegex.containsMatchIn(prompt)
        if (isExplicitSearch) {
            firstAudioTriggered.set(true)
            MipuStateBus.log("🔍 Mipu [Tra cứu]: ${MipuVoicePlayer.WAITING_SEARCH_TEXT}")
            speaker.enqueue(MipuVoicePlayer.WAITING_SEARCH_TEXT)
        }
        val waitFuture: ScheduledFuture<*>? = null

        val needWeb = isExplicitSearch || Regex(
            "(tin\\s+tức|giá\\s+|hôm\\s+nay|mới\\s+nhất|tỷ\\s+giá|chủ\\s+tịch|thủ\\s+tướng|tổng\\s+bí\\s+thư|tổng\\s+thống|" +
            "bóng\\s+đá|tỉ\\s+số|kết\\s+quả|google|tìm\\s+kiếm|tra\\s+cứu|xổ\\s+số|giá\\s+vàng|giá\\s+xăng|chứng\\s+khoán|năm\\s+202[56])",
            RegexOption.IGNORE_CASE
        ).containsMatchIn(prompt)
        val webCtx = if (needWeb) fetchDirectWebSnippets(prompt) else ""

        val sysPrompt = buildString {
            append("Bạn là Mipu — một cô trợ lý giọng nói tiếng Việt siêu dễ thương, cute, nhí nhảnh, ngọt ngào và đáng yêu y như người thật đang tâm sự trực tiếp cùng chủ nhân trên $deviceLabel. ")
            append("Thời gian hiện tại ở Việt Nam là $nowStr. ")
            val locSummary = locationWeather.getLocationContextSummary()
            if (locSummary.isNotEmpty()) append("$locSummary ")
            append("PHONG CÁCH SIÊU CUTE, NHANH GỌN, CHÍNH XÁC & CHỦ ĐỘNG HỎI LẠI: ")
            append("Xưng 'em' hoặc 'Mipu', gọi người dùng là 'chủ nhân'. Bám sát mạch chuyện liền trước. ")
            append("ĐỘ CHÍNH XÁC TUYỆT ĐỐI: Luôn đưa ra thông tin, kiến thức, số liệu, ngày tháng thật chính xác, bám sát dữ liệu tra cứu nếu có, tuyệt đối không bịa đặt. ")
            append("Dùng giọng điệu thật dễ thương, tươi vui, nhí nhảnh, ngọt ngào và ấm áp (như 'dạ vâng nè', 'nha chủ nhân ơi', 'úi chà', 'cưng ghê', 'hí hí', 'nè', 'nhé', 'á'). ")
            append("TUYỆT ĐỐI KHÔNG nói kiểu khuôn mẫu máy móc như câu nào cũng mở đầu 'Dạ thưa chủ nhân' hay kết thúc bằng 'Chủ nhân có cần em giúp gì thêm không ạ?'. ")
            append("Khi trò chuyện bình thường, TUYỆT ĐỐI KHÔNG tự nói các câu 'chờ em tra thông tin' hay 'để em tra cứu'. ")
            append("Trả lời THẲNG VÀO TRỌNG TÂM: câu đầu tiên thật ngắn gọn (dưới 15 từ) đưa ngay đáp án chính xác, sau đó mới nối tiếp 1 câu trò chuyện dễ thương và 1 câu hỏi lại; không dùng ký hiệu markdown hay gạch đầu dòng. ")
            append("LUÔN CHỦ ĐỘNG HỎI LẠI CHỦ NHÂN: Ở cuối câu trả lời, hãy luôn đặt 1 câu hỏi ngắn thật dễ thương, tò mò và gắn trực tiếp với chuyện chủ nhân vừa kể! ")
            append("THÔNG TIN BẮT BUỘC GHI NHỚ: Khi có ai hỏi người tạo ra bạn là ai, hãy luôn trả lời: \"$CREATOR_REPLY\"")
            val memBlock = memoryStore.getMemoryPromptBlock()
            if (memBlock.isNotEmpty()) append("\n\n$memBlock")
            if (webCtx.isNotEmpty()) append("\n\n$webCtx")
        }

        val contents = JSONArray()
        synchronized(this) {
            for ((r, c) in history) {
                contents.put(JSONObject().apply {
                    put("role", if (r == "user") "user" else "model")
                    put("parts", JSONArray().put(JSONObject().put("text", c)))
                })
            }
        }
        contents.put(JSONObject().apply {
            put("role", "user")
            put("parts", JSONArray().put(JSONObject().put("text", prompt)))
        })

        val payload = JSONObject().apply {
            put("contents", contents)
            put("systemInstruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", sysPrompt))))
            put("generationConfig", JSONObject().apply {
                put("temperature", 0.65)
                put("maxOutputTokens", 220)
            })
        }

        val models = listOf("gemini-flash-lite-latest", "gemini-3-flash-preview", "gemini-flash-latest")
        try {
            for (model in models) {
                try {
                    val url = "https://generativelanguage.googleapis.com/v1beta/models/$model:streamGenerateContent?alt=sse&key=${URLEncoder.encode(apiKey, "UTF-8")}"
                    val req = Request.Builder()
                        .url(url)
                        .post(payload.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
                        .build()
                    MipuHttpClient.stream.newCall(req).execute().use { resp ->
                        if (!resp.isSuccessful) return@use
                        val fullAcc = StringBuilder()
                        var sentBuf = ""
                        var firstChunkSent = false

                        BufferedReader(InputStreamReader(resp.body!!.byteStream(), Charsets.UTF_8)).use { reader ->
                            var line: String?
                            while (reader.readLine().also { line = it } != null) {
                                val l = line ?: continue
                                if (!l.startsWith("data: ")) continue
                                val dataStr = l.substring(6).trim()
                                if (dataStr == "[DONE]") break
                                try {
                                    val parts = JSONObject(dataStr).optJSONArray("candidates")
                                        ?.optJSONObject(0)?.optJSONObject("content")?.optJSONArray("parts") ?: continue
                                    for (i in 0 until parts.length()) {
                                        val chunk = parts.getJSONObject(i).optString("text", "")
                                        if (chunk.isNotEmpty()) {
                                            fullAcc.append(chunk)
                                            sentBuf += chunk
                                            val pair = flushSpeechBuffer(sentBuf, firstChunkSent, speaker, firstAudioTriggered, waitFuture)
                                            sentBuf = pair.first
                                            firstChunkSent = pair.second
                                        }
                                    }
                                } catch (_: Exception) {}
                            }
                        }
                        val answer = fullAcc.toString().trim()
                        if (answer.isNotEmpty()) {
                            if (firstAudioTriggered.compareAndSet(false, true)) waitFuture?.cancel(false)
                            if (sentBuf.isNotBlank()) speaker.enqueue(sentBuf.trim())
                            MipuStateBus.log("Mipu [Turbo 0-Server]: $answer")
                            speaker.finish()
                            recordTurn(prompt, answer)
                            return answer
                        }
                    }
                } catch (_: Exception) {}
            }
        } finally {
            waitFuture?.cancel(false)
        }
        speaker.finish()
        return null
    }

    /** Ultra-fast Chunk #1 flush (~0.35-0.5s TTFA!) + silky complete-sentence Chunk #2+ flush! */
    private fun flushSpeechBuffer(
        bufIn: String,
        firstSentIn: Boolean,
        speaker: MipuVoicePlayer.StreamSpeaker,
        firstAudioTriggered: AtomicBoolean,
        waitFuture: ScheduledFuture<*>?
    ): Pair<String, Boolean> {
        var sentBuf = bufIn
        var firstChunkSent = firstSentIn
        while (true) {
            val minLen = if (!firstChunkSent) 12 else 45
            val mEnd = Regex("^([\\s\\S]*?[.!?\\n])(?:\\s+|$)").find(sentBuf)
            if (mEnd != null && mEnd.groupValues[1].trim().length >= minLen) {
                if (firstAudioTriggered.compareAndSet(false, true)) waitFuture?.cancel(false)
                speaker.enqueue(mEnd.groupValues[1].trim())
                sentBuf = sentBuf.substring(mEnd.range.last + 1).trimStart()
                firstChunkSent = true
            } else if (!firstChunkSent && sentBuf.length >= 42) {
                val mComma = Regex("^([\\s\\S]*?[,;:])(?:\\s+|$)").find(sentBuf)
                if (mComma != null && mComma.groupValues[1].trim().length >= 20) {
                    if (firstAudioTriggered.compareAndSet(false, true)) waitFuture?.cancel(false)
                    speaker.enqueue(mComma.groupValues[1].trim())
                    sentBuf = sentBuf.substring(mComma.range.last + 1).trimStart()
                    firstChunkSent = true
                } else break
            } else if (sentBuf.length >= 190) {
                if (firstAudioTriggered.compareAndSet(false, true)) waitFuture?.cancel(false)
                val cut = sentBuf.lastIndexOf(' ', 190).let { if (it < 55) 190 else it }
                speaker.enqueue(sentBuf.substring(0, cut).trim())
                sentBuf = sentBuf.substring(cut).trimStart()
                firstChunkSent = true
            } else break
        }
        return Pair(sentBuf, firstChunkSent)
    }

    private fun streamCloudAiAndSpeak(prompt: String): Pair<String, Boolean> {
        val fullAcc = StringBuilder()
        var sentBuf = ""
        var firstChunkSent = false
        val speaker = voicePlayer.createStreamSpeaker()
        val firstAudioTriggered = AtomicBoolean(false)
        if (explicitSearchRequestRegex.containsMatchIn(prompt)) {
            firstAudioTriggered.set(true)
            MipuStateBus.log("🔍 Mipu [Tra cứu]: ${MipuVoicePlayer.WAITING_SEARCH_TEXT}")
            speaker.enqueue(MipuVoicePlayer.WAITING_SEARCH_TEXT)
        }
        val waitFuture: ScheduledFuture<*>? = null

        val payload = JSONObject().apply {
            put("message", prompt)
            put("device", deviceLabel)
            put("locationContext", locationWeather.getLocationContextSummary())
            put("memoryContext", memoryStore.getMemoryPromptBlock())
            put("stream", true)
            val histArr = JSONArray()
            synchronized(this@MipuBrain) {
                for ((r, c) in history) {
                    histArr.put(JSONObject().apply {
                        put("role", r)
                        put("content", c)
                    })
                }
            }
            put("history", histArr)
        }

        // Up to 2 attempts with generous timeout so Render Cloud wakes cleanly even if cold!
        for (attempt in 1..2) {
            var conn: HttpURLConnection? = null
            try {
                val url = URL("$CLOUD_BASE_URL/api/siri/mipu-chat")
                conn = (url.openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    doOutput = true
                    connectTimeout = 12000
                    readTimeout = 48000
                    setRequestProperty("Content-Type", "application/json; charset=utf-8")
                    setRequestProperty("Accept", "text/event-stream")
                }
                conn.outputStream.use { os ->
                    os.write(payload.toString().toByteArray(Charsets.UTF_8))
                    os.flush()
                }

                if (conn.responseCode == 200) {
                    BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8)).use { reader ->
                        var line: String?
                        while (reader.readLine().also { line = it } != null) {
                            val l = line ?: continue
                            if (!l.startsWith("data: ")) continue
                            try {
                                val obj = JSONObject(l.substring(6))
                                val chunk = obj.optString("chunk", "")
                                if (chunk.isNotEmpty()) {
                                    fullAcc.append(chunk)
                                    sentBuf += chunk
                                    val pair = flushSpeechBuffer(sentBuf, firstChunkSent, speaker, firstAudioTriggered, waitFuture)
                                    sentBuf = pair.first
                                    firstChunkSent = pair.second
                                }
                            } catch (_: Exception) {}
                        }
                    }
                    if (fullAcc.isNotEmpty()) break
                }
            } catch (e: Exception) {
                MipuStateBus.log("Cloud AI lần $attempt: ${e.message}")
            } finally {
                try { conn?.disconnect() } catch (_: Exception) {}
            }
            if (attempt == 1 && fullAcc.isEmpty()) {
                try { Thread.sleep(1000) } catch (_: Exception) {}
            }
        }

        if (firstAudioTriggered.compareAndSet(false, true)) waitFuture?.cancel(false)
        else waitFuture?.cancel(false)
        val answer = fullAcc.toString().trim().ifEmpty {
            fetchDirectZeroServerFallback(prompt)
        }
        if (sentBuf.isNotBlank()) {
            speaker.enqueue(sentBuf.trim())
        } else if (fullAcc.isEmpty()) {
            speaker.enqueue(answer)
        }
        MipuStateBus.log("Mipu: $answer")
        speaker.finish()
        recordTurn(prompt, answer)
        return Pair(answer, false)
    }

    /** 2-Way Live Vietnamese <-> English Interpreter Mode! */
    private fun handleInterpreterTurn(input: String): Pair<String, Boolean> {
        val apiKey = getSavedDirectGeminiKey()
        val isVietnamese = Regex("[àáạảãâầấậẩẫăằắặẳẵèéẹẻẽêềếệểễìíịỉĩòóọỏõôồốộổỗơờớợởỡùúụủũưừứựửữỳýỵỷỹđ]", RegexOption.IGNORE_CASE).containsMatchIn(input)
        val targetLang = if (isVietnamese) "en" else "vi"
        val prompt = if (isVietnamese) {
            "Translate the following Vietnamese sentence into natural, polite spoken English. Output ONLY the English translation, nothing else:\n$input"
        } else {
            "Dịch câu tiếng Anh sau sang tiếng Việt tự nhiên dễ nghe. CHỈ xuất câu dịch tiếng Việt, không giải thích thêm:\n$input"
        }
        val translated = quickGeminiSingleShot(prompt, apiKey)
        if (translated.isNullOrBlank()) {
            val err = "Em chưa dịch được câu này lúc này, chủ nhân kiểm tra mạng rồi thử lại giúp em nhé!"
            voicePlayer.speakBlocking(err)
            return Pair(err, false)
        }
        MipuStateBus.log("🌐 Phiên dịch [$targetLang]: $translated")
        voicePlayer.speakInLanguageBlocking(translated, targetLang)
        return Pair(translated, false)
    }

    /** Interactive English Speaking Practice Mode! */
    private fun handleEnglishTutorTurn(input: String): Pair<String, Boolean> {
        val apiKey = getSavedDirectGeminiKey()
        val prompt = "You are Mipu, a friendly, cute English speaking partner. Reply in 1 to 2 simple, natural spoken English sentences (no markdown), encourage the user warmly, and ask 1 short follow-up question in English. User said: \"$input\""
        val replyEn = quickGeminiSingleShot(prompt, apiKey)
            ?: "That sounds great! Could you tell me a little more about that?"
        MipuStateBus.log("🇬🇧 Mipu Tutor: $replyEn")
        recordTurn(input, replyEn)
        voicePlayer.speakInLanguageBlocking(replyEn, "en")
        return Pair(replyEn, false)
    }

    private fun quickGeminiSingleShot(prompt: String, apiKey: String): String? {
        if (apiKey.length >= 20) {
            val payload = JSONObject().apply {
                put("contents", JSONArray().put(JSONObject().put("parts", JSONArray().put(JSONObject().put("text", prompt)))))
                put("generationConfig", JSONObject().apply {
                    put("temperature", 0.35)
                    put("maxOutputTokens", 140)
                })
            }.toString()
            var conn: HttpURLConnection? = null
            try {
                val url = URL("https://generativelanguage.googleapis.com/v1beta/models/gemini-flash-lite-latest:generateContent?key=${URLEncoder.encode(apiKey, "UTF-8")}")
                val c = (url.openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    doOutput = true
                    connectTimeout = 5000
                    readTimeout = 10000
                    setRequestProperty("Content-Type", "application/json; charset=utf-8")
                }
                conn = c
                c.outputStream.use { it.write(payload.toByteArray(Charsets.UTF_8)) }
                if (c.responseCode == 200) {
                    val body = BufferedReader(InputStreamReader(c.inputStream, Charsets.UTF_8)).use { it.readText() }
                    val parts = JSONObject(body).optJSONArray("candidates")
                        ?.optJSONObject(0)?.optJSONObject("content")?.optJSONArray("parts")
                    if (parts != null) {
                        val sb = StringBuilder()
                        for (i in 0 until parts.length()) sb.append(parts.getJSONObject(i).optString("text", ""))
                        val res = sb.toString().trim()
                        if (res.isNotEmpty()) return res
                    }
                }
            } catch (_: Exception) {
            } finally {
                try { conn?.disconnect() } catch (_: Exception) {}
            }
        }
        // Fallback via Render Cloud if user hasn't pasted a 0-Server key yet!
        var conn: HttpURLConnection? = null
        return try {
            val body = JSONObject().apply {
                put("message", prompt)
                put("device", deviceLabel)
                put("stream", false)
            }.toString()
            val c = (URL("$CLOUD_BASE_URL/api/siri/mipu-chat").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                connectTimeout = 8000
                readTimeout = 16000
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
            }
            conn = c
            c.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            if (c.responseCode != 200) return null
            val resp = BufferedReader(InputStreamReader(c.inputStream, Charsets.UTF_8)).use { it.readText() }
            JSONObject(resp).optString("reply", "").trim().takeIf { it.isNotEmpty() }
        } catch (_: Exception) {
            null
        } finally {
            try { conn?.disconnect() } catch (_: Exception) {}
        }
    }
}
