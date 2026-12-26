package com.nexora.mipu

import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL

/**
 * Cross-Device Phone <-> PC Control Bridge & Morning Daily Briefing Engine:
 * - Sends voice commands from Phone straight to PC Mipu 24/7 via Render Cloud Relay
 *   (works on ANY Wi-Fi or 4G even when PC local Flask server is OFF!).
 * - Builds crisp 15-second Morning Daily Briefing (exact live location & temperature + today's reminders + top 2 VN news).
 */
class MipuCrossDeviceBridge(
    private val locationWeather: MipuLocationWeather,
    private val memoryStore: MipuMemoryStore
) {
    companion object {
        private const val DEVICE_RELAY_URL = "${MipuBrain.CLOUD_BASE_URL}/api/siri/device-cmd"
        private const val DEVICE_SYNC_TOKEN = "mipu_hau_29092006"
    }

    /** Push a remote command from Phone -> PC Mipu daemon! */
    fun sendCommandToPc(pcCommand: String): Pair<Boolean, String> {
        val clean = pcCommand.trim()
        if (clean.isEmpty()) return Pair(false, "Chủ nhân muốn em điều khiển máy tính làm gì nè?")
        var conn: HttpURLConnection? = null
        return try {
            val body = JSONObject().apply {
                put("token", DEVICE_SYNC_TOKEN)
                put("target", "pc")
                put("command", clean)
                put("source", "android")
            }.toString()
            val c = (URL(DEVICE_RELAY_URL).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                connectTimeout = 7000
                readTimeout = 10000
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
            }
            conn = c
            c.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            if (c.responseCode == 200) {
                MipuStateBus.log("💻 Đã gửi lệnh sang Máy tính: $clean")
                Pair(true, "Em đã gửi lệnh \"$clean\" sang máy tính của chủ nhân rồi nè, máy tính sẽ tự thực hiện trong vài giây nữa đó ạ!")
            } else {
                Pair(false, "Trạm đồng bộ máy tính đang khởi động lại một chút, chủ nhân thử lại sau vài giây giúp em nhé!")
            }
        } catch (_: Exception) {
            Pair(false, "Em chưa kết nối được tới trạm đồng bộ máy tính lúc này, chủ nhân kiểm tra mạng giúp em nhé!")
        } finally {
            try { conn?.disconnect() } catch (_: Exception) {}
        }
    }

    /** Build a crisp, warm 15-second Morning Daily Briefing (Weather + Today's Reminders + Top 2 VN News)! */
    fun buildMorningBriefing(): String {
        val parts = ArrayList<String>()

        // 1. Live exact location & temperature
        val (loc, wx) = locationWeather.refreshLocationAndWeather(forceLocation = false, preferGpsOverPin = true)
        if (loc != null && wx != null) {
            val rainTip = if (wx.rainChance >= 55) "Khả năng mưa ${wx.rainChance} phần trăm nên nhớ mang áo mưa nha." else "Trời ${wx.descriptionVi}, khá dễ chịu."
            parts.add("Tại ${loc.shortCity} chỗ chủ nhân đang ở, nhiệt độ đang là ${wx.tempSpokenVi}. $rainTip")
        }

        // 2. Today's saved reminders
        val remSummary = memoryStore.getTodayRemindersSummary()
        if (remSummary.isNotEmpty()) {
            parts.add("Lịch nhắc việc của chủ nhân hôm nay gồm có: $remSummary.")
        } else {
            parts.add("Hôm nay chủ nhân chưa có lịch nhắc việc gấp nào.")
        }

        // 3. Top 2 Vietnam news headlines (fast Google News VN RSS)
        val headlines = fetchTopVietnamHeadlines(2)
        if (headlines.isNotEmpty()) {
            parts.add("Điểm nhanh tin nổi bật hôm nay: ${headlines.joinToString(". Và tin thứ hai: ")}.")
        }

        return if (parts.isEmpty()) {
            "Chúc chủ nhân một ngày mới thật tràn đầy năng lượng nha! Hôm nay chủ nhân có kế hoạch gì vui không?"
        } else {
            parts.joinToString(" ") + " Chủ nhân có muốn em đọc kỹ tin nào hay đặt thêm nhắc việc không nè?"
        }
    }

    private fun fetchTopVietnamHeadlines(limit: Int): List<String> {
        var conn: HttpURLConnection? = null
        val out = ArrayList<String>()
        try {
            val url = URL("https://news.google.com/rss?hl=vi&gl=VN&ceid=VN:vi")
            val c = (url.openConnection() as HttpURLConnection).apply {
                connectTimeout = 3500
                readTimeout = 4000
                setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 14)")
            }
            conn = c
            if (c.responseCode == 200) {
                val xml = BufferedReader(InputStreamReader(c.inputStream, Charsets.UTF_8)).use { it.readText() }
                val items = Regex("<item>([\\s\\S]*?)</item>").findAll(xml).take(limit)
                for (it in items) {
                    val rawTitle = Regex("<title>(?:<!\\[CDATA\\[)?(.*?)(?:\\]\\]>)?</title>")
                        .find(it.groupValues[1])?.groupValues?.get(1)
                        ?.replace(Regex("\\s*-\\s*[^-]+$"), "")
                        ?.replace(Regex("<[^>]+>"), "")
                        ?.replace("&quot;", "")?.replace("&amp;", "&")?.trim() ?: ""
                    if (rawTitle.length >= 10) out.add(rawTitle.take(110))
                }
            }
        } catch (_: Exception) {
        } finally {
            try { conn?.disconnect() } catch (_: Exception) {}
        }
        return out
    }
}
