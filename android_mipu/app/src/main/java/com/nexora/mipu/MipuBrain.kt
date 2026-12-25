package com.nexora.mipu

import android.content.Context
import android.os.Build
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.util.Calendar
import java.util.TimeZone

/**
 * Wake-word engine, local Android command dispatcher, and real-time SSE streaming client
 * to NEXORA Cloud (https://nexora-ai-sprb.onrender.com) — works 24/7 even when PC/server is OFF!
 */
class MipuBrain(
    private val context: Context,
    private val appLauncher: MipuAppLauncher,
    private val voicePlayer: MipuVoicePlayer,
    private val alarmManager: MipuAlarmManager
) {
    companion object {
        const val CLOUD_BASE_URL = "https://nexora-ai-sprb.onrender.com"
        const val CREATOR_REPLY = "Người cha đáng kính của tôi tên Lê Trung Hậu, sinh ngày 29 tháng 9 năm 2006."
        private const val MAX_HISTORY = 16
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
        "^\\s*(?:(?:hãy|giúp\\s+tôi|cho\\s+tôi|em\\s+ơi)\\s+)*" +
        "(?:bật\\s+đèn\\s+pin|tắt\\s+đèn\\s+pin|" +
        "(?:đặt|hẹn)\\s+(?:giờ\\s+)?báo\\s+thức.*|hẹn\\s+giờ\\s+\\d+.*|hủy\\s+báo\\s+thức|xóa\\s+báo\\s+thức|tắt\\s+báo\\s+thức|" +
        "(?:mở|xem|lướt|vào|bật)\\s+(?:tik\\s*tok|tích\\s+tốc|tít\\s+tốc)|" +
        "(?:tăng|giảm|hạ|chỉnh|đặt)\\s+âm\\s+lư[ợơo]ng(?:\\s+(?:lên|xuống|thêm|về|mức|\\d{1,3}\\s*%?)){0,3}|" +
        "tắt\\s+tiếng|mở\\s+tiếng|bật\\s+tiếng)" +
        "(?:\\s+(?:đi|nhé|nha|ngay|giúp\\s+tôi|cho\\s+tôi))*\\s*[.!?]*\\s*$",
        RegexOption.IGNORE_CASE
    )
    private val directOpenAppRegex = Regex(
        "^\\s*(?:mở|bật|vào|chơi|lướt)\\s+(?:ứng\\s+dụng\\s+|app\\s+|game\\s+|phần\\s+mềm\\s+)?([a-zA-ZÀ-ỹ0-9.\\s]{2,28})\\s*[.!?]*\\s*$",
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

        // 5. Phone Dialer ("gọi số 09...")
        val dialM = Regex("(?:gọi\\s+điện(?:\\s+cho)?|gọi\\s+số)\\s+([0-9\\s.+]{8,15})").find(low)
        if (dialM != null) {
            val rep = appLauncher.dialPhone(dialM.groupValues[1])
            recordTurn(raw, rep)
            MipuStateBus.log("Mipu: $rep")
            voicePlayer.speakBlocking(rep)
            return Pair(rep, true)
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

        // 7. Universal Android App Launcher ("Mở Zalo", "Vào TikTok", "Chơi Liên Quân", "Bật Camera", or standalone "Zalo" / "Facebook"!)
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
                        "Dạ em đã gửi lệnh mở $openedName rồi ạ! Chủ nhân nhớ mở app Mipu bấm nút Cấp quyền mở App ngầm để lần sau em bật thẳng từ nền không bị Android chặn nhé!"
                    isMediaApp ->
                        "Dạ em đã mở $openedName cho chủ nhân xem rồi ạ!"
                    else ->
                        "Dạ em đã mở $openedName cho chủ nhân rồi ạ! Chủ nhân cần em giúp gì tiếp theo không ạ?"
                }
                recordTurn(raw, rep)
                MipuStateBus.log("Mipu [App]: $openedName" + if (res.needsOverlayPermission) " (cần bật quyền Hiển thị trên app khác!)" else " -> OK")
                voicePlayer.speakBlocking(rep)
                return Pair(rep, isMediaApp)
            }
        }

        // 8. Real-time Cloud AI SSE Streaming (/api/siri/mipu-chat) -> Pipelined Cute Female TTS (~1s response!)
        return streamCloudAiAndSpeak(raw)
    }

    private fun streamCloudAiAndSpeak(prompt: String): Pair<String, Boolean> {
        var conn: HttpURLConnection? = null
        val fullAcc = StringBuilder()
        var sentBuf = ""
        var firstChunkSent = false
        val speaker = voicePlayer.createStreamSpeaker()

        try {
            val payload = JSONObject().apply {
                put("message", prompt)
                put("device", deviceLabel)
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
            val url = URL("$CLOUD_BASE_URL/api/siri/mipu-chat")
            conn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                connectTimeout = 8000
                readTimeout = 25000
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
                                while (true) {
                                    val mEnd = Regex("^([\\s\\S]*?[.!?\\n])(?:\\s+|$)").find(sentBuf)
                                    if (mEnd != null && mEnd.groupValues[1].trim().length >= 8) {
                                        speaker.enqueue(mEnd.groupValues[1].trim())
                                        sentBuf = sentBuf.substring(mEnd.range.last + 1).trimStart()
                                        firstChunkSent = true
                                    } else if (!firstChunkSent) {
                                        val mComma = Regex("^([\\s\\S]*?[,;:])(?:\\s+|$)").find(sentBuf)
                                        if (mComma != null && mComma.groupValues[1].trim().length >= 26) {
                                            speaker.enqueue(mComma.groupValues[1].trim())
                                            sentBuf = sentBuf.substring(mComma.range.last + 1).trimStart()
                                            firstChunkSent = true
                                        } else break
                                    } else if (sentBuf.length >= 140) {
                                        val cut = sentBuf.lastIndexOf(' ', 140).let { if (it < 40) 140 else it }
                                        speaker.enqueue(sentBuf.substring(0, cut).trim())
                                        sentBuf = sentBuf.substring(cut).trimStart()
                                        firstChunkSent = true
                                    } else break
                                }
                            }
                        } catch (_: Exception) {}
                    }
                }
            }
        } catch (e: Exception) {
            MipuStateBus.log("Lỗi kết nối Cloud AI: ${e.message}")
        } finally {
            try { conn?.disconnect() } catch (_: Exception) {}
        }

        val answer = fullAcc.toString().trim().ifEmpty {
            "Dạ hiện đường truyền mạng hơi chậm, chủ nhân thử hỏi lại giúp em nhé?"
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
}
