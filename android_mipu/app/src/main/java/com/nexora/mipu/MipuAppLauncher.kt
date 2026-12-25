package com.nexora.mipu

import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.net.Uri
import android.provider.AlarmClock
import android.provider.MediaStore
import android.provider.Settings
import androidx.core.app.NotificationCompat
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.text.Normalizer
import kotlin.math.max
import kotlin.math.min

/**
 * Universal Android App Launcher for Realme C53 & Xiaomi Redmi Pad 2 9.7:
 * - Indexes EVERY installed launchable app via PackageManager
 * - Supports Vietnamese aliases, OEM Realme/Xiaomi system apps, games, banking & fuzzy matching
 * - Launches directly from Background Service using SYSTEM_ALERT_WINDOW (Android 10-15 BAL exemption)
 *   plus high-priority notification tap fallback if overlay permission hasn't been granted yet!
 */
class MipuAppLauncher(private val context: Context) {

    data class InstalledApp(val label: String, val norm: String, val packageName: String)
    data class LaunchResult(val opened: Boolean, val displayName: String, val needsOverlayPermission: Boolean = false)

    private var cachedApps: List<InstalledApp> = emptyList()
    private var lastScanMs: Long = 0L

    private data class KnownApp(
        val displayName: String,
        val aliases: List<String>,
        val packages: List<String>,
        val webFallback: String? = null
    )

    private val knownApps = listOf(
        // Social & Messaging
        KnownApp("Zalo", listOf("zalo", "da lo", "gia lo", "za lo"), listOf("com.zing.zalo"), "https://chat.zalo.me"),
        KnownApp("TikTok", listOf("tiktok", "tik tok", "tich toc", "tit toc"), listOf("com.ss.android.ugc.trill", "com.zhiliaoapp.musically"), "https://www.tiktok.com"),
        KnownApp("YouTube", listOf("youtube", "du tup", "yeu tup", "you tube"), listOf("com.google.android.youtube"), "https://m.youtube.com"),
        KnownApp("Facebook", listOf("facebook", "phay buc", "fb", "face"), listOf("com.facebook.katana", "com.facebook.lite"), "https://m.facebook.com"),
        KnownApp("Messenger", listOf("messenger", "mec sen go", "mess", "nhan tin facebook"), listOf("com.facebook.orca", "com.facebook.mlite"), "https://www.messenger.com"),
        KnownApp("Instagram", listOf("instagram", "insta"), listOf("com.instagram.android"), "https://www.instagram.com"),
        KnownApp("Threads", listOf("threads", "thret"), listOf("com.instagram.barcelona"), "https://www.threads.net"),
        KnownApp("Telegram", listOf("telegram", "te le gram", "tele"), listOf("org.telegram.messenger"), "https://web.telegram.org"),
        KnownApp("WhatsApp", listOf("whatsapp", "whats app"), listOf("com.whatsapp"), "https://web.whatsapp.com"),
        KnownApp("Discord", listOf("discord", "dit cot"), listOf("com.discord"), "https://discord.com/app"),

        // Google & Browsers & AI
        KnownApp("Chrome", listOf("chrome", "google chrome", "cho rom", "trinh duyet"), listOf("com.android.chrome"), "https://www.google.com"),
        KnownApp("Google", listOf("google", "gu go"), listOf("com.google.android.googlequicksearchbox"), "https://www.google.com"),
        KnownApp("Google Maps", listOf("google maps", "ban do", "maps", "chi duong"), listOf("com.google.android.apps.maps"), "https://maps.google.com"),
        KnownApp("Gmail", listOf("gmail", "email", "mail", "thu dien tu"), listOf("com.google.android.gm"), "https://mail.google.com"),
        KnownApp("Google Drive", listOf("google drive", "drive"), listOf("com.google.android.apps.docs"), "https://drive.google.com"),
        KnownApp("Google Dịch", listOf("google dich", "google translate", "dich thuat", "translate"), listOf("com.google.android.apps.translate"), "https://translate.google.com"),
        KnownApp("CH Play", listOf("ch play", "play store", "cua hang play", "cua hang ung dung", "google play"), listOf("com.android.vending"), null),
        KnownApp("ChatGPT", listOf("chatgpt", "chat gpt"), listOf("com.openai.chatgpt"), "https://chatgpt.com"),
        KnownApp("Gemini", listOf("gemini", "google gemini"), listOf("com.google.android.apps.bard"), "https://gemini.google.com"),

        // Entertainment & Tools
        KnownApp("Spotify", listOf("spotify", "xi pot ti phai"), listOf("com.spotify.music"), "https://open.spotify.com"),
        KnownApp("Zing MP3", listOf("zing mp3", "zingmp3", "zing"), listOf("com.zing.mp3"), "https://zingmp3.vn"),
        KnownApp("NhacCuaTui", listOf("nhaccuatui", "nhac cua tui", "nct"), listOf("ht.nct"), "https://www.nhaccuatui.com"),
        KnownApp("Netflix", listOf("netflix"), listOf("com.netflix.mediaclient"), "https://www.netflix.com"),
        KnownApp("FPT Play", listOf("fpt play", "fptplay"), listOf("com.fptplay.activity"), "https://fptplay.vn"),
        KnownApp("VieON", listOf("vieon", "vie on"), listOf("com.vieon.android"), "https://vieon.vn"),
        KnownApp("CapCut", listOf("capcut", "cap cat", "cat ghep video"), listOf("com.lemon.lvoverseas"), "https://www.capcut.com"),
        KnownApp("Canva", listOf("canva", "can va"), listOf("com.canva.editor"), "https://www.canva.com"),

        // Shopping, Rides & Vietnam Finance
        KnownApp("Shopee", listOf("shopee", "sop pi", "so pi"), listOf("com.shopee.vn"), "https://shopee.vn"),
        KnownApp("Lazada", listOf("lazada"), listOf("com.lazada.android"), "https://www.lazada.vn"),
        KnownApp("Tiki", listOf("tiki"), listOf("vn.tiki.app.tikiandroid"), "https://tiki.vn"),
        KnownApp("Grab", listOf("grab", "goi xe"), listOf("com.grabtaxi.passenger"), null),
        KnownApp("Be", listOf("app be", "xe be", "be bike"), listOf("xyz.be.customer"), null),
        KnownApp("Xanh SM", listOf("xanh sm", "taxi xanh"), listOf("com.gsm.customer"), null),
        KnownApp("MoMo", listOf("momo", "vi momo"), listOf("com.mservice.momotransfer"), null),
        KnownApp("ZaloPay", listOf("zalopay", "zalo pay"), listOf("vn.com.vng.zalopay"), null),
        KnownApp("Vietcombank", listOf("vietcombank", "vcb", "ngan hang vietcombank"), listOf("com.VCB"), null),
        KnownApp("MB Bank", listOf("mb bank", "mbbank", "mb", "quan doi"), listOf("com.mbmobile"), null),
        KnownApp("Techcombank", listOf("techcombank", "tcb"), listOf("vn.com.techcombank.bb.app"), null),
        KnownApp("BIDV", listOf("bidv", "smart banking"), listOf("com.vnpay.bidv"), null),
        KnownApp("VietinBank", listOf("vietinbank", "ipay"), listOf("com.vietinbank.ipay"), null),
        KnownApp("Agribank", listOf("agribank"), listOf("com.vnpay.Agribank3g"), null),

        // Popular Games in Vietnam
        KnownApp("Liên Quân Mobile", listOf("lien quan", "lien quan mobile", "aov"), listOf("com.garena.game.kgvn"), null),
        KnownApp("Free Fire", listOf("free fire", "fi fai", "freefire", "ff"), listOf("com.dts.freefireth", "com.dts.freefiremax"), null),
        KnownApp("PUBG Mobile", listOf("pubg", "pubg mobile", "bap gi"), listOf("com.vng.pubgmobile", "com.tencent.ig"), null),
        KnownApp("Roblox", listOf("roblox", "ro bloc"), listOf("com.roblox.client"), null),
        KnownApp("Minecraft", listOf("minecraft", "mai crap"), listOf("com.mojang.minecraftpe"), null),
        KnownApp("Tốc Chiến", listOf("toc chien", "lien minh toc chien", "wild rift"), listOf("com.riotgames.league.wildriftvn"), null),

        // OEM Realme / Xiaomi / Google Utility Apps
        KnownApp("Thư viện ảnh", listOf("thu vien", "thu vien anh", "bo suu tap", "anh", "gallery", "photos", "xem anh"),
            listOf("com.coloros.gallery3d", "com.oneplus.gallery", "com.miui.gallery", "com.google.android.apps.photos"), null),
        KnownApp("Máy tính", listOf("may tinh", "calculator", "may tinh bo tui"),
            listOf("com.coloros.calculator", "com.miui.calculator", "com.google.android.calculator", "com.android.calculator2"), null),
        KnownApp("Ghi chú", listOf("ghi chu", "notes", "note", "so tay"),
            listOf("com.coloros.note", "com.miui.notes", "com.google.android.keep"), null),
        KnownApp("Quản lý tệp", listOf("tep", "quan ly tep", "file", "files", "thu muc", "quan ly file"),
            listOf("com.coloros.filemanager", "com.mi.android.globalFileexplorer", "com.google.android.apps.nbu.files"), null)
    )

    fun stripAccents(input: String): String {
        val n = Normalizer.normalize(input.lowercase(), Normalizer.Form.NFD)
        return n.replace(Regex("\\p{InCombiningDiacriticalMarks}+"), "")
            .replace("đ", "d")
            .replace(Regex("[^a-z0-9\\s]+"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
    }

    fun canLaunchFromBackground(): Boolean {
        return try {
            Settings.canDrawOverlays(context)
        } catch (_: Exception) {
            true
        }
    }

    fun getIndexedCount(): Int = refreshAppIndex(false).size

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

    private fun startIntentSmart(intent: Intent, displayName: String): Pair<Boolean, Boolean> {
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
        val hasOverlay = canLaunchFromBackground()
        val launched = try {
            context.startActivity(intent)
            true
        } catch (_: Exception) {
            false
        }
        // If overlay permission isn't enabled on Android 10-15, also post a 1-tap notification fallback!
        if (!hasOverlay) {
            postOpenAppFallbackNotification(intent, displayName)
        }
        return Pair(launched, !hasOverlay)
    }

    private fun postOpenAppFallbackNotification(intent: Intent, displayName: String) {
        try {
            val pi = PendingIntent.getActivity(
                context,
                (System.currentTimeMillis() % 10000).toInt(),
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val notif = NotificationCompat.Builder(context, MipuBackgroundService.CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_mipu_launcher)
                .setContentTitle("📱 Chạm để mở $displayName")
                .setContentText("Bật 'Quyền mở App ngầm' trong Mipu AI để tự mở không cần chạm!")
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setAutoCancel(true)
                .setContentIntent(pi)
                .build()
            val nm = context.getSystemService(NotificationManager::class.java)
            nm.notify(2910, notif)
        } catch (_: Exception) {}
    }

    fun cleanAppQuery(raw: String): String {
        return raw.trim()
            .replace(
                Regex("^(?:(?:hãy|giúp\\s+tôi|cho\\s+tôi|em\\s+ơi|bây\\s+giờ)\\s+)*(?:mở|bật|vào|chạy|chơi|lướt|xem|khởi\\s+chạy|khởi\\s+động|open|launch)\\s+(?:ứng\\s+dụng\\s+|app\\s+|phần\\s+mềm\\s+|game\\s+|trò\\s+chơi\\s+)?", RegexOption.IGNORE_CASE),
                ""
            )
            .replace(Regex("\\s+(?:lên|ra|đi|nhé|nha|ngay|luôn|giúp\\s+tôi|cho\\s+tôi|trên\\s+điện\\s+thoại|trên\\s+máy)$", RegexOption.IGNORE_CASE), "")
            .trim(' ', ',', '.', '!', '?')
    }

    private fun levenshteinSimilarity(a: String, b: String): Double {
        if (a == b) return 1.0
        val maxLen = max(a.length, b.length)
        if (maxLen == 0) return 1.0
        val prev = IntArray(b.length + 1) { it }
        val curr = IntArray(b.length + 1)
        for (i in 1..a.length) {
            curr[0] = i
            for (j in 1..b.length) {
                val cost = if (a[i - 1] == b[j - 1]) 0 else 1
                curr[j] = min(min(curr[j - 1] + 1, prev[j] + 1), prev[j - 1] + cost)
            }
            System.arraycopy(curr, 0, prev, 0, b.length + 1)
        }
        return 1.0 - (prev[b.length].toDouble() / maxLen.toDouble())
    }

    private fun resolveSystemIntent(norm: String): Pair<String, Intent>? {
        return when (norm) {
            "cai dat", "settings", "thiet lap", "cau hinh" ->
                Pair("Cài đặt", Intent(Settings.ACTION_SETTINGS))
            "wifi", "wi fi", "cai dat wifi", "mang wifi" ->
                Pair("Cài đặt Wi-Fi", Intent(Settings.ACTION_WIFI_SETTINGS))
            "bluetooth", "cai dat bluetooth" ->
                Pair("Cài đặt Bluetooth", Intent(Settings.ACTION_BLUETOOTH_SETTINGS))
            "camera", "may anh", "chup anh", "quay phim" ->
                Pair("Máy ảnh", Intent(MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA))
            "dong ho", "bao thuc", "clock", "hen gio" ->
                Pair("Đồng hồ", Intent(AlarmClock.ACTION_SHOW_ALARMS))
            "dien thoai", "goi dien", "cuoc goi", "ban phim goi" ->
                Pair("Điện thoại", Intent(Intent.ACTION_DIAL))
            "tin nhan", "sms", "messages" ->
                Pair("Tin nhắn", Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_APP_MESSAGING))
            "danh ba", "contacts" ->
                Pair("Danh bạ", Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_APP_CONTACTS))
            "lich", "calendar" ->
                Pair("Lịch", Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_APP_CALENDAR))
            else -> null
        }
    }

    private fun findBestInstalledApp(norm: String): InstalledApp? {
        val installed = refreshAppIndex()
        if (installed.isEmpty() || norm.length < 2) return null

        // 1. Exact label match
        installed.firstOrNull { it.norm == norm }?.let { return it }

        // 2. Prefix or whole-token match
        installed.filter {
            it.norm.startsWith("$norm ") || it.norm.split(" ").contains(norm)
        }.minByOrNull { it.norm.length }?.let { return it }

        // 3. Substring match (>= 3 chars)
        if (norm.length >= 3) {
            installed.filter { it.norm.contains(norm) }
                .minByOrNull { it.norm.length }?.let { return it }
        }

        // 4. Fuzzy Levenshtein match for minor Vietnamese STT typos (>= 4 chars, similarity >= 0.76)
        if (norm.length >= 4) {
            var best: InstalledApp? = null
            var bestScore = 0.76
            for (app in installed) {
                val score = levenshteinSimilarity(norm, app.norm)
                if (score > bestScore) {
                    bestScore = score
                    best = app
                }
            }
            if (best != null) return best
        }
        return null
    }

    fun hasMatchingApp(rawQuery: String): Boolean {
        val norm = stripAccents(cleanAppQuery(rawQuery))
        if (norm.length < 2) return false
        if (resolveSystemIntent(norm) != null) return true
        if (knownApps.any { norm in it.aliases }) return true
        return findBestInstalledApp(norm) != null
    }

    /** Launch ANY installed Android app, system tool, or web fallback from foreground OR background! */
    fun launchApp(rawQuery: String): LaunchResult {
        val cleaned = cleanAppQuery(rawQuery)
        val norm = stripAccents(cleaned)
        if (norm.length < 2) return LaunchResult(false, "")

        // 1. Built-in Android System Intents (Settings, Camera, Clock, Phone, SMS, Contacts, Wi-Fi, BT)
        val sys = resolveSystemIntent(norm)
        if (sys != null) {
            val (ok, needOv) = startIntentSmart(sys.second, sys.first)
            if (ok) return LaunchResult(true, sys.first, needOv)
        }

        val pm = context.packageManager

        // 2. Known popular Vietnam / Global / OEM apps (prefer real installed APK -> web fallback)
        for (app in knownApps) {
            if (norm in app.aliases) {
                for (pkg in app.packages) {
                    val launch = pm.getLaunchIntentForPackage(pkg)
                    if (launch != null) {
                        val (ok, needOv) = startIntentSmart(launch, app.displayName)
                        if (ok) return LaunchResult(true, app.displayName, needOv)
                    }
                }
                // Try matching displayName in installed list too (e.g., OEM gallery/calculator with custom pkg)
                val byName = findBestInstalledApp(stripAccents(app.displayName))
                if (byName != null) {
                    val launch = pm.getLaunchIntentForPackage(byName.packageName)
                    if (launch != null) {
                        val (ok, needOv) = startIntentSmart(launch, byName.label)
                        if (ok) return LaunchResult(true, byName.label, needOv)
                    }
                }
                if (app.webFallback != null) {
                    val webIntent = Intent(Intent.ACTION_VIEW, Uri.parse(app.webFallback))
                    val (ok, needOv) = startIntentSmart(webIntent, app.displayName)
                    if (ok) return LaunchResult(true, app.displayName, needOv)
                }
            }
        }

        // 3. Universal fuzzy scan across EVERY installed app on Realme C53 & Xiaomi Redmi Pad 2 9.7!
        val matched = findBestInstalledApp(norm)
        if (matched != null) {
            val launch = pm.getLaunchIntentForPackage(matched.packageName)
            if (launch != null) {
                val (ok, needOv) = startIntentSmart(launch, matched.label)
                if (ok) return LaunchResult(true, matched.label, needOv)
            }
        }
        return LaunchResult(false, "")
    }

    /** Search YouTube DIRECTLY from the phone (ZERO NEXORA server required!) & open straight in YouTube Android app! */
    fun openYouTubeVideo(query: String, cloudBaseUrl: String): String {
        val cleanQ = query.trim()
        // 1. Direct YouTube search straight from phone -> works 100% even if ALL NEXORA servers are OFF!
        try {
            val ytUrl = URL("https://www.youtube.com/results?search_query=${URLEncoder.encode(cleanQ, "UTF-8")}")
            val conn = (ytUrl.openConnection() as HttpURLConnection).apply {
                connectTimeout = 5000
                readTimeout = 6500
                setRequestProperty("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 Chrome/128.0.0.0 Safari/537.36")
                setRequestProperty("Accept-Language", "vi-VN,vi;q=0.9,en;q=0.8")
            }
            if (conn.responseCode == 200) {
                val html = BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8)).use { it.readText() }
                val m = Regex("\"videoRenderer\":\\{\"videoId\":\"([a-zA-Z0-9_-]{11})\"[\\s\\S]{0,600}?\"title\":\\{\"runs\":\\[\\{\"text\":\"([^\"]+)\"\\}").find(html)
                val vid = m?.groupValues?.get(1) ?: Regex("\"videoId\":\"([a-zA-Z0-9_-]{11})\"").find(html)?.groupValues?.get(1)
                if (!vid.isNullOrEmpty()) {
                    val rawTitle = m?.groupValues?.get(2)?.replace("\\u0026", "&") ?: cleanQ
                    val shortTitle = rawTitle.replace(Regex("\\s*[|\\[(\\u2013\\u2014-].*$"), "").trim().ifEmpty { rawTitle }.take(40)
                    val watchUrl = "https://www.youtube.com/watch?v=$vid"
                    val (ok, needOv) = startIntentSmart(Intent(Intent.ACTION_VIEW, Uri.parse(watchUrl)), "YouTube")
                    if (ok) {
                        conn.disconnect()
                        return if (needOv) {
                            "Dạ em đã tìm thấy video $shortTitle! Chủ nhân nhớ bật nút Quyền mở App ngầm trong Mipu AI để em tự bật YouTube từ nền nhé!"
                        } else {
                            "Dạ em đã mở phát trực tiếp video $shortTitle trên YouTube ngay ạ!"
                        }
                    }
                }
            }
            conn.disconnect()
        } catch (_: Exception) {}

        // 2. Fallback to Cloud NEXORA YouTube API if direct HTML changed
        try {
            val u = URL("$cloudBaseUrl/api/siri/audio/youtube?q=${URLEncoder.encode(cleanQ, "UTF-8")}")
            val conn = (u.openConnection() as HttpURLConnection).apply {
                connectTimeout = 4000
                readTimeout = 5000
            }
            if (conn.responseCode == 200) {
                val body = BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8)).use { it.readText() }
                val tracks = JSONObject(body).optJSONArray("tracks")
                if (tracks != null && tracks.length() > 0) {
                    val top = tracks.getJSONObject(0)
                    val watchUrl = top.optString("watchUrl", "")
                    val rawTitle = top.optString("title", cleanQ)
                    val shortTitle = rawTitle.replace(Regex("\\s*[|\\[(\\u2013\\u2014-].*$"), "").trim().ifEmpty { rawTitle }.take(40)
                    if (watchUrl.isNotEmpty()) {
                        val (ok, _) = startIntentSmart(Intent(Intent.ACTION_VIEW, Uri.parse(watchUrl)), "YouTube")
                        if (ok) {
                            conn.disconnect()
                            return "Dạ em đã mở phát trực tiếp video $shortTitle trên YouTube ngay ạ!"
                        }
                    }
                }
            }
            conn.disconnect()
        } catch (_: Exception) {}

        val fallback = "https://www.youtube.com/results?search_query=${URLEncoder.encode(cleanQ, "UTF-8")}"
        startIntentSmart(Intent(Intent.ACTION_VIEW, Uri.parse(fallback)), "YouTube")
        return "Dạ em đã mở YouTube tìm $cleanQ cho chủ nhân rồi ạ!"
    }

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

    fun dialPhone(rawNumber: String): String {
        val clean = rawNumber.replace(Regex("[^0-9+]"), "")
        startIntentSmart(Intent(Intent.ACTION_DIAL, Uri.parse("tel:$clean")), "Gọi điện $clean")
        return "Dạ em đã mở bàn phím gọi tới số $clean cho chủ nhân rồi ạ!"
    }
}
