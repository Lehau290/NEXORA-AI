package com.nexora.mipu

import android.content.Context
import android.content.Intent
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.net.Uri
import android.provider.AlarmClock
import android.provider.MediaStore
import android.provider.Settings
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.text.Normalizer

/**
 * Universal Android App Launcher, Volume Controller, Flashlight Controller & Direct YouTube Opener.
 * Scans ALL installed apps on Realme C53 & Xiaomi Redmi Pad 2 9.7 via PackageManager!
 */
class MipuAppLauncher(private val context: Context) {

    data class InstalledApp(val label: String, val norm: String, val packageName: String)

    private var cachedApps: List<InstalledApp> = emptyList()
    private var lastScanMs: Long = 0L

    private data class KnownApp(
        val displayName: String,
        val aliases: List<String>,
        val packages: List<String>,
        val webFallback: String? = null
    )

    private val knownApps = listOf(
        KnownApp("Zalo", listOf("zalo", "da lo", "gia lo", "za lo"), listOf("com.zing.zalo"), "https://chat.zalo.me"),
        KnownApp("TikTok", listOf("tiktok", "tik tok", "tich toc", "tit toc"), listOf("com.ss.android.ugc.trill", "com.zhiliaoapp.musically"), "https://www.tiktok.com"),
        KnownApp("YouTube", listOf("youtube", "du tup", "yeu tup", "you tube"), listOf("com.google.android.youtube"), "https://m.youtube.com"),
        KnownApp("Facebook", listOf("facebook", "phay buc", "fb", "face"), listOf("com.facebook.katana", "com.facebook.lite"), "https://m.facebook.com"),
        KnownApp("Messenger", listOf("messenger", "mec sen go", "mess"), listOf("com.facebook.orca", "com.facebook.mlite"), "https://www.messenger.com"),
        KnownApp("Instagram", listOf("instagram", "insta"), listOf("com.instagram.android"), "https://www.instagram.com"),
        KnownApp("Telegram", listOf("telegram", "te le gram"), listOf("org.telegram.messenger"), "https://web.telegram.org"),
        KnownApp("Chrome", listOf("chrome", "google chrome", "cho rom", "trinh duyet"), listOf("com.android.chrome"), "https://www.google.com"),
        KnownApp("Google Maps", listOf("google maps", "ban do", "maps", "chi duong"), listOf("com.google.android.apps.maps"), "https://maps.google.com"),
        KnownApp("Spotify", listOf("spotify", "xi pot ti phai"), listOf("com.spotify.music"), "https://open.spotify.com"),
        KnownApp("Shopee", listOf("shopee", "sop pi", "so pi"), listOf("com.shopee.vn"), "https://shopee.vn"),
        KnownApp("Lazada", listOf("lazada"), listOf("com.lazada.android"), "https://www.lazada.vn"),
        KnownApp("Grab", listOf("grab", "goi xe"), listOf("com.grabtaxi.passenger"), null),
        KnownApp("CapCut", listOf("capcut", "cap cat"), listOf("com.lemon.lvoverseas"), "https://www.capcut.com"),
        KnownApp("Gmail", listOf("gmail", "email", "mail", "thu dien tu"), listOf("com.google.android.gm"), "https://mail.google.com"),
        KnownApp("Netflix", listOf("netflix"), listOf("com.netflix.mediaclient"), "https://www.netflix.com"),
        KnownApp("Zing MP3", listOf("zing mp3", "zingmp3", "zing"), listOf("com.zing.mp3"), "https://zingmp3.vn"),
        KnownApp("Google", listOf("google", "gu go"), listOf("com.google.android.googlequicksearchbox"), "https://www.google.com"),
        KnownApp("ChatGPT", listOf("chatgpt", "chat gpt"), listOf("com.openai.chatgpt"), "https://chatgpt.com")
    )

    fun stripAccents(input: String): String {
        val n = Normalizer.normalize(input.lowercase(), Normalizer.Form.NFD)
        val noMarks = n.replace(Regex("\\p{InCombiningDiacriticalMarks}+"), "")
            .replace("đ", "d")
            .replace(Regex("[^a-z0-9\\s]+"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
        return noMarks
    }

    fun refreshAppIndex(force: Boolean = false): List<InstalledApp> {
        val now = System.currentTimeMillis()
        if (!force && cachedApps.isNotEmpty() && (now - lastScanMs) < 120_000L) {
            return cachedApps
        }
        val pm = context.packageManager
        val mainIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val activities = try { pm.queryIntentActivities(mainIntent, 0) } catch (_: Exception) { emptyList() }
        val list = ArrayList<InstalledApp>()
        val seen = HashSet<String>()
        for (ri in activities) {
            val pkg = ri.activityInfo?.packageName ?: continue
            if (!seen.add(pkg)) continue
            val label = ri.loadLabel(pm)?.toString()?.trim() ?: continue
            val norm = stripAccents(label)
            if (norm.isNotEmpty()) {
                list.add(InstalledApp(label, norm, pkg))
            }
        }
        cachedApps = list
        lastScanMs = now
        return list
    }

    private fun startNewTask(intent: Intent): Boolean {
        return try {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
            true
        } catch (_: Exception) {
            false
        }
    }

    fun cleanAppQuery(raw: String): String {
        return raw.trim()
            .replace(Regex("^(?:(?:hãy|giúp\\s+tôi|cho\\s+tôi|em\\s+ơi)\\s+)*(?:mở|bật|vào|chạy|khởi\\s+chạy|open)\\s+(?:ứng\\s+dụng\\s+|app\\s+|phần\\s+mềm\\s+)?", RegexOption.IGNORE_CASE), "")
            .replace(Regex("\\s+(?:lên|ra|đi|nhé|nha|ngay|luôn|giúp\\s+tôi|cho\\s+tôi)$", RegexOption.IGNORE_CASE), "")
            .trim(' ', ',', '.', '!', '?')
    }

    fun hasMatchingApp(rawQuery: String): Boolean {
        val norm = stripAccents(cleanAppQuery(rawQuery))
        if (norm.length < 2) return false
        if (norm in setOf("cai dat", "settings", "camera", "may anh", "chup anh", "dong ho", "bao thuc")) return true
        if (knownApps.any { norm in it.aliases }) return true
        val installed = refreshAppIndex()
        return installed.any { it.norm == norm || it.norm.startsWith("$norm ") || (norm.length >= 4 && it.norm.contains(norm)) }
    }

    /** Launch ANY installed Android app, system tool, or web fallback. Returns displayName if opened. */
    fun launchApp(rawQuery: String): String? {
        val cleaned = cleanAppQuery(rawQuery)
        val norm = stripAccents(cleaned)
        if (norm.length < 2) return null

        // 1. Built-in Android System Intents
        if (norm in setOf("cai dat", "settings", "thiet lap")) {
            if (startNewTask(Intent(Settings.ACTION_SETTINGS))) return "Cài đặt"
        }
        if (norm in setOf("camera", "may anh", "chup anh")) {
            if (startNewTask(Intent(MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA))) return "Máy ảnh"
        }
        if (norm in setOf("dong ho", "bao thuc", "clock")) {
            if (startNewTask(Intent(AlarmClock.ACTION_SHOW_ALARMS))) return "Đồng hồ"
        }

        val pm = context.packageManager

        // 2. Known popular Android apps (direct package lookup first -> web fallback)
        for (app in knownApps) {
            if (norm in app.aliases) {
                for (pkg in app.packages) {
                    val launch = pm.getLaunchIntentForPackage(pkg)
                    if (launch != null && startNewTask(launch)) {
                        return app.displayName
                    }
                }
                if (app.webFallback != null) {
                    if (startNewTask(Intent(Intent.ACTION_VIEW, Uri.parse(app.webFallback)))) {
                        return app.displayName
                    }
                }
            }
        }

        // 3. Universal scan across EVERY installed app on Realme C53 / Xiaomi Redmi Pad 2 9.7!
        val installed = refreshAppIndex()
        val exact = installed.firstOrNull { it.norm == norm }
        val prefix = exact ?: installed.filter {
            it.norm.startsWith("$norm ") || it.norm.split(" ").contains(norm)
        }.minByOrNull { it.norm.length }
        val substr = prefix ?: if (norm.length >= 3) {
            installed.filter { it.norm.contains(norm) }.minByOrNull { it.norm.length }
        } else null

        if (substr != null) {
            val launch = pm.getLaunchIntentForPackage(substr.packageName)
            if (launch != null && startNewTask(launch)) {
                return substr.label
            }
        }
        return null
    }

    /** Fetch top YouTube video from Cloud NEXORA API & open straight in YouTube Android app! */
    fun openYouTubeVideo(query: String, cloudBaseUrl: String): String {
        val cleanQ = query.trim()
        try {
            val u = URL("$cloudBaseUrl/api/siri/audio/youtube?q=${URLEncoder.encode(cleanQ, "UTF-8")}")
            val conn = (u.openConnection() as HttpURLConnection).apply {
                connectTimeout = 5000
                readTimeout = 6000
            }
            if (conn.responseCode == 200) {
                val body = BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8)).use { it.readText() }
                val tracks = JSONObject(body).optJSONArray("tracks")
                if (tracks != null && tracks.length() > 0) {
                    val top = tracks.getJSONObject(0)
                    val watchUrl = top.optString("watchUrl", "")
                    val rawTitle = top.optString("title", cleanQ)
                    val shortTitle = rawTitle.replace(Regex("\\s*[|\\[(\\u2013\\u2014-].*$"), "").trim().ifEmpty { rawTitle }.take(40)
                    if (watchUrl.isNotEmpty() && startNewTask(Intent(Intent.ACTION_VIEW, Uri.parse(watchUrl)))) {
                        return "Dạ em đã mở phát trực tiếp video $shortTitle trên YouTube ngay ạ!"
                    }
                }
            }
            conn.disconnect()
        } catch (_: Exception) {}

        val fallback = "https://www.youtube.com/results?search_query=${URLEncoder.encode(cleanQ, "UTF-8")}"
        startNewTask(Intent(Intent.ACTION_VIEW, Uri.parse(fallback)))
        return "Dạ em đã mở YouTube tìm $cleanQ cho chủ nhân rồi ạ!"
    }

    /** Real Android Media Volume control. */
    fun controlVolume(action: String, percent: Int? = null): String {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val maxVol = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
        val curVol = am.getStreamVolume(AudioManager.STREAM_MUSIC)
        return when (action) {
            "up" -> {
                val target = (curVol + (maxVol / 5).coerceAtLeast(2)).coerceAtMost(maxVol)
                am.setStreamVolume(AudioManager.STREAM_MUSIC, target, AudioManager.FLAG_SHOW_UI)
                "Dạ em đã tăng âm lượng lên cho chủ nhân rồi ạ."
            }
            "down" -> {
                val target = (curVol - (maxVol / 5).coerceAtLeast(2)).coerceAtLeast(0)
                am.setStreamVolume(AudioManager.STREAM_MUSIC, target, AudioManager.FLAG_SHOW_UI)
                "Dạ em đã giảm âm lượng xuống cho chủ nhân rồi ạ."
            }
            "mute" -> {
                am.setStreamVolume(AudioManager.STREAM_MUSIC, 0, AudioManager.FLAG_SHOW_UI)
                "Dạ em đã tắt tiếng rồi ạ."
            }
            "unmute" -> {
                val target = if (curVol == 0) (maxVol * 60) / 100 else curVol
                am.setStreamVolume(AudioManager.STREAM_MUSIC, target, AudioManager.FLAG_SHOW_UI)
                "Dạ em đã mở lại âm thanh cho chủ nhân rồi ạ."
            }
            "set" -> {
                val pct = (percent ?: 60).coerceIn(0, 100)
                val target = (maxVol * pct) / 100
                am.setStreamVolume(AudioManager.STREAM_MUSIC, target, AudioManager.FLAG_SHOW_UI)
                "Dạ em đã chỉnh âm lượng về $pct phần trăm rồi ạ."
            }
            else -> "Dạ em đã chỉnh âm lượng rồi ạ."
        }
    }

    /** Real Android Camera LED Flashlight control (Realme C53 / Android devices with flash). */
    fun setFlashlight(turnOn: Boolean): String {
        return try {
            val cm = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
            val backFlashId = cm.cameraIdList.firstOrNull { id ->
                val chars = cm.getCameraCharacteristics(id)
                chars.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
            }
            if (backFlashId != null) {
                cm.setTorchMode(backFlashId, turnOn)
                if (turnOn) "Dạ em đã bật đèn pin cho chủ nhân rồi ạ!" else "Dạ em đã tắt đèn pin rồi ạ!"
            } else {
                "Dạ thiết bị này không có đèn flash để bật đèn pin ạ."
            }
        } catch (_: Exception) {
            "Dạ em chưa bật được đèn pin lúc này ạ."
        }
    }

    /** Open Android Dialer cleanly for phone calls on Realme C53. */
    fun dialPhone(rawNumber: String): String {
        val clean = rawNumber.replace(Regex("[^0-9+]"), "")
        startNewTask(Intent(Intent.ACTION_DIAL, Uri.parse("tel:$clean")))
        return "Dạ em đã mở bàn phím gọi tới số $clean cho chủ nhân rồi ạ!"
    }
}
