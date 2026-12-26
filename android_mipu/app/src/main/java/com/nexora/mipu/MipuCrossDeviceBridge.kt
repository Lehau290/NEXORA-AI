package com.nexora.mipu

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject

/**
 * Cross-Device Phone <-> PC Control, Apple-Style Handoff (Open on PC + PC Screenshot -> Phone)
 * & Morning Daily Briefing Engine (powered by MipuHttpClient HTTP/2 Keep-Alive!).
 */
class MipuCrossDeviceBridge(
    private val locationWeather: MipuLocationWeather,
    private val memoryStore: MipuMemoryStore
) {
    companion object {
        private const val DEVICE_RELAY_URL = "${MipuBrain.CLOUD_BASE_URL}/api/siri/device-cmd"
        private const val HANDOFF_SHOT_URL = "${MipuBrain.CLOUD_BASE_URL}/api/siri/handoff/screenshot"
        private const val DEVICE_SYNC_TOKEN = "mipu_hau_29092006"
    }

    /** Push a remote command from Phone -> PC Mipu daemon! */
    fun sendCommandToPc(pcCommand: String): Pair<Boolean, String> {
        val clean = pcCommand.trim()
        if (clean.isEmpty()) return Pair(false, "Chủ nhân muốn em điều khiển máy tính làm gì nè?")
        return try {
            val body = JSONObject().apply {
                put("token", DEVICE_SYNC_TOKEN)
                put("target", "pc")
                put("command", clean)
                put("source", "android")
            }.toString()
            val req = Request.Builder()
                .url(DEVICE_RELAY_URL)
                .post(body.toRequestBody("application/json; charset=utf-8".toMediaType()))
                .build()
            MipuHttpClient.fast.newCall(req).execute().use { resp ->
                if (resp.isSuccessful) {
                    MipuStateBus.log("💻 Đã gửi lệnh sang Máy tính: $clean")
                    Pair(true, "Em đã gửi lệnh \"$clean\" sang máy tính của chủ nhân rồi nè, máy tính sẽ tự thực hiện trong vài giây nữa đó ạ!")
                } else {
                    Pair(false, "Trạm đồng bộ máy tính đang khởi động lại một chút, chủ nhân thử lại sau vài giây giúp em nhé!")
                }
            }
        } catch (_: Exception) {
            Pair(false, "Em chưa kết nối được tới trạm đồng bộ máy tính lúc này, chủ nhân kiểm tra mạng giúp em nhé!")
        }
    }

    /** Apple-style Handoff: transfer currently viewed video / URL / article straight onto the big Windows PC screen! */
    fun handoffCurrentScreenToPc(kind: String, payload: String): Pair<Boolean, String> {
        if (payload.isBlank()) {
            return Pair(false, "Em chưa đọc được đường link hay tên video trên màn hình lúc này! Chủ nhân nhớ bật Trợ năng Mipu và mở sẵn video hoặc bài viết muốn chuyển nhé.")
        }
        val cmd = "__HANDOFF_OPEN__|$kind|$payload"
        val (ok, _) = sendCommandToPc(cmd)
        return if (ok) {
            val shortLabel = payload.take(55)
            Pair(true, "Em đã chuyển \"$shortLabel\" sang máy tính để xem cho to rồi nè! Máy tính sẽ tự mở lên sau 2 đến 4 giây nữa ạ.")
        } else {
            Pair(false, "Em chưa kết nối được trạm Handoff sang máy tính lúc này, chủ nhân thử lại sau vài giây nhé!")
        }
    }

    /** Request PC Mipu to capture its Windows desktop & send the JPEG straight back to this phone! */
    fun requestPcScreenshotToPhone(): Pair<String?, String> {
        val beforeSec = (System.currentTimeMillis() / 1000.0) - 1.0
        val (sent, _) = sendCommandToPc("__HANDOFF_SCREENSHOT__")
        if (!sent) {
            return Pair(null, "Em chưa gửi được lệnh chụp màn hình sang máy tính lúc này ạ.")
        }
        MipuStateBus.log("📸 Đang chờ máy tính chụp và gửi ảnh màn hình về điện thoại...")
        for (i in 0 until 13) {
            try { Thread.sleep(1000L) } catch (_: InterruptedException) { break }
            try {
                val url = "$HANDOFF_SHOT_URL?token=$DEVICE_SYNC_TOKEN&after_ts=$beforeSec"
                val req = Request.Builder().url(url).get().build()
                MipuHttpClient.fast.newCall(req).execute().use { resp ->
                    if (resp.isSuccessful) {
                        val j = JSONObject(resp.body?.string() ?: "{}")
                        if (j.optBoolean("ready", false)) {
                            val b64 = j.optString("image_b64", "")
                            if (b64.length > 200) {
                                MipuStateBus.log("🖼️ Đã nhận ảnh màn hình từ Máy tính!")
                                return Pair(b64, "Em đã chụp màn hình máy tính và gửi về hiển thị ngay trên điện thoại cho chủ nhân rồi nè!")
                            }
                        }
                    }
                }
            } catch (_: Exception) {}
        }
        return Pair(null, "Máy tính chưa phản hồi ảnh chụp màn hình kịp lúc này. Chủ nhân kiểm tra xem máy tính có đang bật và có mạng không nhé!")
    }

    /** Build a crisp, warm 15-second Morning Daily Briefing (Weather + Today's Reminders + Top 2 VN News)! */
    fun buildMorningBriefing(): String {
        val parts = ArrayList<String>()

        val (loc, wx) = locationWeather.refreshLocationAndWeather(forceLocation = false, preferGpsOverPin = true)
        if (loc != null && wx != null) {
            val rainTip = if (wx.rainChance >= 55) "Khả năng mưa ${wx.rainChance} phần trăm nên nhớ mang áo mưa nha." else "Trời ${wx.descriptionVi}, khá dễ chịu."
            parts.add("Tại ${loc.shortCity} chỗ chủ nhân đang ở, nhiệt độ đang là ${wx.tempSpokenVi}. $rainTip")
        }

        val remSummary = memoryStore.getTodayRemindersSummary()
        if (remSummary.isNotEmpty()) {
            parts.add("Lịch nhắc việc của chủ nhân hôm nay gồm có: $remSummary.")
        } else {
            parts.add("Hôm nay chủ nhân chưa có lịch nhắc việc gấp nào.")
        }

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
        val out = ArrayList<String>()
        try {
            val req = Request.Builder()
                .url("https://news.google.com/rss?hl=vi&gl=VN&ceid=VN:vi")
                .header("User-Agent", "Mozilla/5.0 (Linux; Android 14)")
                .get()
                .build()
            MipuHttpClient.fast.newCall(req).execute().use { resp ->
                if (resp.isSuccessful) {
                    val xml = resp.body?.string() ?: ""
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
            }
        } catch (_: Exception) {}
        return out
    }
}
