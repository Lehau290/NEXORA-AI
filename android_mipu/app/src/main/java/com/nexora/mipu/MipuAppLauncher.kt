package com.nexora.mipu

import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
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
 * 100% Universal Android App Discovery & Launcher for Realme C53 & Xiaomi Redmi Pad 2 9.7:
 * - Scans EVERY launchable app on the device via BOTH PackageManager.queryIntentActivities(MATCH_ALL)
 *   AND PackageManager.getInstalledApplications() + getLaunchIntentForPackage()
 * - Multi-stage Vietnamese/English/Phonetic/No-Space/Acronym/Package-Token/Fuzzy Levenshtein matching
 * - Launches safely on Main Looper with explicit ComponentName fallback & SYSTEM_ALERT_WINDOW BAL support
 */
class MipuAppLauncher(private val context: Context) {

    data class InstalledApp(
        val label: String,
        val norm: String,
        val compact: String,
        val initials: String,
        val pkgTokens: List<String>,
        val packageName: String,
        val activityName: String? = null
    )

    data class LaunchResult(
        val opened: Boolean,
        val displayName: String,
        val needsOverlayPermission: Boolean = false
    )

    private var cachedApps: List<InstalledApp> = emptyList()
    private var lastScanMs: Long = 0L
    private val mainHandler = Handler(Looper.getMainLooper())

    private data class KnownApp(
        val displayName: String,
        val aliases: List<String>,
        val packages: List<String>,
        val labelHints: List<String> = emptyList(),
        val webFallback: String? = null
    )

    private val knownApps = listOf(
        // Social & Messaging
        KnownApp("Zalo", listOf("zalo", "da lo", "gia lo", "za lo", "da lo di"), listOf("com.zing.zalo"), listOf("zalo"), "https://chat.zalo.me"),
        KnownApp("TikTok", listOf("tiktok", "tik tok", "tich toc", "tit toc", "tic toc"), listOf("com.ss.android.ugc.trill", "com.zhiliaoapp.musically", "com.ss.android.ugc.aweme"), listOf("tiktok"), "https://www.tiktok.com"),
        KnownApp("YouTube", listOf("youtube", "du tup", "yeu tup", "you tube", "iu tup"), listOf("com.google.android.youtube", "app.revanced.android.youtube"), listOf("youtube"), "https://m.youtube.com"),
        KnownApp("Facebook", listOf("facebook", "phay buc", "phay buk", "fb", "face", "phey buc"), listOf("com.facebook.katana", "com.facebook.lite"), listOf("facebook"), "https://m.facebook.com"),
        KnownApp("Messenger", listOf("messenger", "mec sen go", "mess", "met sen go", "nhan tin facebook"), listOf("com.facebook.orca", "com.facebook.mlite"), listOf("messenger"), "https://www.messenger.com"),
        KnownApp("Instagram", listOf("instagram", "insta", "in sta gram"), listOf("com.instagram.android"), listOf("instagram"), "https://www.instagram.com"),
        KnownApp("Threads", listOf("threads", "thret", "tret"), listOf("com.instagram.barcelona"), listOf("threads"), "https://www.threads.net"),
        KnownApp("Telegram", listOf("telegram", "te le gram", "tele"), listOf("org.telegram.messenger", "org.telegram.messenger.web"), listOf("telegram"), "https://web.telegram.org"),
        KnownApp("WhatsApp", listOf("whatsapp", "whats app", "wat ap"), listOf("com.whatsapp"), listOf("whatsapp"), "https://web.whatsapp.com"),
        KnownApp("Discord", listOf("discord", "dit cot", "dis cord"), listOf("com.discord"), listOf("discord"), "https://discord.com/app"),
        KnownApp("Viber", listOf("viber", "vai bo"), listOf("com.viber.voip"), listOf("viber")),
        KnownApp("Line", listOf("line", "app line"), listOf("jp.naver.line.android"), listOf("line")),

        // Google, Browsers, Office & AI
        KnownApp("Chrome", listOf("chrome", "google chrome", "cho rom", "co rom", "crom", "trinh duyet"), listOf("com.android.chrome"), listOf("chrome"), "https://www.google.com"),
        KnownApp("Cốc Cốc", listOf("coc coc", "trinh duyet coc coc"), listOf("com.coccoc.trinhduyet"), listOf("coc coc")),
        KnownApp("Google", listOf("google", "gu go", "gu gu"), listOf("com.google.android.googlequicksearchbox"), listOf("google"), "https://www.google.com"),
        KnownApp("Google Maps", listOf("google maps", "ban do", "maps", "chi duong", "gu go map"), listOf("com.google.android.apps.maps"), listOf("maps", "ban do"), "https://maps.google.com"),
        KnownApp("Gmail", listOf("gmail", "go meo", "email", "mail", "thu dien tu"), listOf("com.google.android.gm"), listOf("gmail"), "https://mail.google.com"),
        KnownApp("Google Drive", listOf("google drive", "drive", "gu go drive"), listOf("com.google.android.apps.docs"), listOf("drive"), "https://drive.google.com"),
        KnownApp("Google Docs", listOf("google docs", "google tai lieu", "tai lieu"), listOf("com.google.android.apps.docs.editors.docs"), listOf("docs", "tai lieu")),
        KnownApp("Google Sheets", listOf("google sheets", "trang tinh"), listOf("com.google.android.apps.docs.editors.sheets"), listOf("sheets", "trang tinh")),
        KnownApp("Google Meet", listOf("google meet", "meet"), listOf("com.google.android.apps.tachyon", "com.google.android.apps.meetings"), listOf("meet")),
        KnownApp("Zoom", listOf("zoom", "hop zoom"), listOf("us.zoom.videomeetings"), listOf("zoom")),
        KnownApp("Microsoft Word", listOf("word", "microsoft word", "quoc", "quot"), listOf("com.microsoft.office.word", "com.microsoft.office.officehubrow"), listOf("word")),
        KnownApp("Microsoft Excel", listOf("excel", "ich seo", "microsoft excel"), listOf("com.microsoft.office.excel"), listOf("excel")),
        KnownApp("Microsoft PowerPoint", listOf("powerpoint", "power point", "pao boi"), listOf("com.microsoft.office.powerpoint"), listOf("powerpoint")),
        KnownApp("WPS Office", listOf("wps", "wps office"), listOf("cn.wps.moffice_eng"), listOf("wps")),
        KnownApp("Google Dịch", listOf("google dich", "google translate", "dich thuat", "translate", "dich"), listOf("com.google.android.apps.translate"), listOf("translate", "dich"), "https://translate.google.com"),
        KnownApp("CH Play", listOf("ch play", "play store", "cua hang play", "cua hang ung dung", "google play", "cua hang"), listOf("com.android.vending"), listOf("play store", "ch play")),
        KnownApp("ChatGPT", listOf("chatgpt", "chat gpt"), listOf("com.openai.chatgpt"), listOf("chatgpt"), "https://chatgpt.com"),
        KnownApp("Gemini", listOf("gemini", "google gemini"), listOf("com.google.android.apps.bard"), listOf("gemini"), "https://gemini.google.com"),

        // Entertainment, Music, Video & Editing
        KnownApp("Spotify", listOf("spotify", "xi pot ti phai", "so pot ti phai"), listOf("com.spotify.music"), listOf("spotify"), "https://open.spotify.com"),
        KnownApp("Zing MP3", listOf("zing mp3", "zingmp3", "zing", "nghe nhac zing"), listOf("com.zing.mp3"), listOf("zing mp3"), "https://zingmp3.vn"),
        KnownApp("NhacCuaTui", listOf("nhaccuatui", "nhac cua tui", "nct"), listOf("ht.nct"), listOf("nhaccuatui"), "https://www.nhaccuatui.com"),
        KnownApp("SoundCloud", listOf("soundcloud", "sound cloud"), listOf("com.soundcloud.android"), listOf("soundcloud"), "https://soundcloud.com"),
        KnownApp("Netflix", listOf("netflix", "net flix"), listOf("com.netflix.mediaclient"), listOf("netflix"), "https://www.netflix.com"),
        KnownApp("FPT Play", listOf("fpt play", "fptplay"), listOf("com.fptplay.activity"), listOf("fpt play"), "https://fptplay.vn"),
        KnownApp("VieON", listOf("vieon", "vie on"), listOf("com.vieon.android"), listOf("vieon"), "https://vieon.vn"),
        KnownApp("CapCut", listOf("capcut", "cap cat", "cat cat", "cat ghep video"), listOf("com.lemon.lvoverseas"), listOf("capcut"), "https://www.capcut.com"),
        KnownApp("Canva", listOf("canva", "can va"), listOf("com.canva.editor"), listOf("canva"), "https://www.canva.com"),
        KnownApp("PicsArt", listOf("picsart", "pic art"), listOf("com.picsart.studio"), listOf("picsart")),
        KnownApp("Snapseed", listOf("snapseed", "snap seed"), listOf("com.niksoftware.snapseed"), listOf("snapseed")),
        KnownApp("Lightroom", listOf("lightroom", "light room"), listOf("com.adobe.lrmobile"), listOf("lightroom")),

        // Shopping, Delivery, Rides & VN Banking / E-Wallets
        KnownApp("Shopee", listOf("shopee", "sop pi", "so pi", "shop bi"), listOf("com.shopee.vn"), listOf("shopee"), "https://shopee.vn"),
        KnownApp("ShopeeFood", listOf("shopeefood", "shopee food", "dat do an"), listOf("com.deliverynow"), listOf("shopeefood")),
        KnownApp("Lazada", listOf("lazada", "la da da"), listOf("com.lazada.android"), listOf("lazada"), "https://www.lazada.vn"),
        KnownApp("Tiki", listOf("tiki", "ti ki"), listOf("vn.tiki.app.tikiandroid"), listOf("tiki"), "https://tiki.vn"),
        KnownApp("Grab", listOf("grab", "go rap", "goi xe"), listOf("com.grabtaxi.passenger"), listOf("grab")),
        KnownApp("Be", listOf("app be", "xe be", "be bike"), listOf("xyz.be.customer"), listOf("be")),
        KnownApp("Xanh SM", listOf("xanh sm", "taxi xanh"), listOf("com.gsm.customer"), listOf("xanh sm")),
        KnownApp("MoMo", listOf("momo", "vi momo", "mo mo"), listOf("com.mservice.momotransfer"), listOf("momo")),
        KnownApp("ZaloPay", listOf("zalopay", "zalo pay"), listOf("vn.com.vng.zalopay"), listOf("zalopay")),
        KnownApp("VNPAY", listOf("vnpay", "vn pay"), listOf("vn.vnpay.ewallet"), listOf("vnpay")),
        KnownApp("Vietcombank", listOf("vietcombank", "viet com bank", "vcb", "vcb digibank", "ngan hang vietcombank"), listOf("com.VCB"), listOf("vcb", "vietcombank")),
        KnownApp("MB Bank", listOf("mb bank", "mbbank", "mb", "mo be bank", "ngan hang quan doi"), listOf("com.mbmobile"), listOf("mb bank", "mbbank")),
        KnownApp("Techcombank", listOf("techcombank", "tech com bank", "tcb"), listOf("vn.com.techcombank.bb.app"), listOf("techcombank")),
        KnownApp("BIDV", listOf("bidv", "bi ai di vi", "smart banking", "bidv smartbanking"), listOf("com.vnpay.bidv"), listOf("bidv")),
        KnownApp("VietinBank", listOf("vietinbank", "vietin bank", "ipay"), listOf("com.vietinbank.ipay"), listOf("vietinbank", "ipay")),
        KnownApp("Agribank", listOf("agribank", "a gi bank", "agribank plus"), listOf("com.vnpay.Agribank3g"), listOf("agribank")),
        KnownApp("ACB ONE", listOf("acb", "acb one"), listOf("mobile.acb.com.vn"), listOf("acb")),
        KnownApp("TPBank", listOf("tpbank", "tp bank"), listOf("com.tpb.mb.gprsandroid"), listOf("tpbank")),
        KnownApp("VPBank NEO", listOf("vpbank", "vp bank", "vpbank neo"), listOf("com.vnpay.vpbankonline"), listOf("vpbank")),
        KnownApp("Sacombank", listOf("sacombank", "sacom bank", "sacombank pay"), listOf("com.sacombank.ewallet", "src.com.sacombank"), listOf("sacombank")),
        KnownApp("Cake", listOf("cake", "ngan hang cake"), listOf("xyz.be.cake"), listOf("cake")),
        KnownApp("VNeID", listOf("vneid", "vn eid", "dinh danh dien tu"), listOf("com.vnid"), listOf("vneid")),

        // Popular Games in Vietnam
        KnownApp("Liên Quân Mobile", listOf("lien quan", "lien quan mobile", "lqm", "aov"), listOf("com.garena.game.kgvn"), listOf("lien quan")),
        KnownApp("Free Fire", listOf("free fire", "fi fai", "freefire", "ff"), listOf("com.dts.freefireth", "com.dts.freefiremax"), listOf("free fire")),
        KnownApp("PUBG Mobile", listOf("pubg", "pubg mobile", "bap gi", "pap gi"), listOf("com.vng.pubgmobile", "com.tencent.ig"), listOf("pubg")),
        KnownApp("Roblox", listOf("roblox", "ro bloc", "ro block"), listOf("com.roblox.client"), listOf("roblox")),
        KnownApp("Minecraft", listOf("minecraft", "mai crap", "mine craft"), listOf("com.mojang.minecraftpe"), listOf("minecraft")),
        KnownApp("Tốc Chiến", listOf("toc chien", "lien minh toc chien", "wild rift"), listOf("com.riotgames.league.wildriftvn"), listOf("toc chien", "wild rift")),
        KnownApp("Genshin Impact", listOf("genshin", "genshin impact"), listOf("com.miHoYo.GenshinImpact"), listOf("genshin")),
        KnownApp("Play Together", listOf("play together", "play to ghe tho"), listOf("com.vng.playtogether", "com.haegin.playtogether"), listOf("play together")),
        KnownApp("FC Mobile", listOf("fc mobile", "fifa", "fifa mobile"), listOf("com.ea.gp.fifamobile"), listOf("fc mobile", "fifa")),

        // OEM Realme C53 / Xiaomi Redmi Pad 2 9.7 / Google Utility Apps
        KnownApp("Thư viện ảnh", listOf("thu vien", "thu vien anh", "bo suu tap", "anh", "gallery", "photos", "xem anh", "google photos"),
            listOf("com.coloros.gallery3d", "com.oneplus.gallery", "com.miui.gallery", "com.google.android.apps.photos", "com.android.gallery3d"),
            listOf("gallery", "photos", "anh", "bo suu tap", "thu vien")),
        KnownApp("Máy tính", listOf("may tinh", "calculator", "may tinh bo tui", "tinh toan"),
            listOf("com.coloros.calculator", "com.miui.calculator", "com.google.android.calculator", "com.android.calculator2"),
            listOf("calculator", "may tinh")),
        KnownApp("Ghi chú", listOf("ghi chu", "notes", "note", "so tay", "keep"),
            listOf("com.coloros.note", "com.miui.notes", "com.google.android.keep", "com.oplus.note"),
            listOf("notes", "note", "ghi chu", "keep")),
        KnownApp("Quản lý tệp", listOf("tep", "quan ly tep", "file", "files", "thu muc", "quan ly file", "file manager"),
            listOf("com.coloros.filemanager", "com.mi.android.globalFileexplorer", "com.android.fileexplorer", "com.google.android.apps.nbu.files"),
            listOf("files", "file", "tep", "quan ly tep")),
        KnownApp("Ghi âm", listOf("ghi am", "may ghi am", "recorder", "sound recorder"),
            listOf("com.coloros.soundrecorder", "com.android.soundrecorder", "com.miui.soundrecorder", "com.google.android.apps.recorder"),
            listOf("recorder", "ghi am")),
        KnownApp("Thời tiết", listOf("app thoi tiet", "ung dung thoi tiet", "weather"),
            listOf("com.coloros.weather2", "com.miui.weather2"),
            listOf("weather", "thoi tiet")),
        KnownApp("La bàn", listOf("la ban", "compass"),
            listOf("com.coloros.compass2", "com.miui.compass"),
            listOf("compass", "la ban")),
        KnownApp("Nhạc", listOf("trinh phat nhac", "ung dung nhac", "app nhac", "music"),
            listOf("com.heytap.music", "com.miui.player", "com.google.android.apps.youtube.music"),
            listOf("music", "nhac")),
        KnownApp("Chủ đề", listOf("chu de", "themes", "theme store"),
            listOf("com.heytap.themestore", "com.android.thememanager"),
            listOf("themes", "chu de")),
        KnownApp("Bảo mật / Trình quản lý điện thoại", listOf("bao mat", "quan ly dien thoai", "don rac", "phone manager", "security"),
            listOf("com.coloros.phonemanager", "com.miui.securitycenter"),
            listOf("phone manager", "security", "bao mat", "quan ly dien thoai"))
    )

    fun stripAccents(input: String): String {
        val n = Normalizer.normalize(input.lowercase(), Normalizer.Form.NFD)
        return n.replace(Regex("\\p{InCombiningDiacriticalMarks}+"), "")
            .replace("đ", "d")
            .replace(Regex("[^a-z0-9\\s]+"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
    }

    private fun makeInitials(norm: String): String {
        return norm.split(" ").filter { it.isNotEmpty() }.joinToString("") { it.first().toString() }
    }

    private fun extractPkgTokens(pkg: String): List<String> {
        val ignore = setOf("com", "vn", "org", "net", "app", "android", "google", "client", "mobile", "pro", "lite", "global", "oplus", "coloros", "miui", "heytap", "ss", "ugc", "vng", "garena", "game")
        return pkg.lowercase().split(".", "_", "-").filter { it.length >= 2 && it !in ignore }
    }

    fun canLaunchFromBackground(): Boolean {
        if (MipuAutoOpenService.isRunning()) return true
        return try { Settings.canDrawOverlays(context) } catch (_: Exception) { true }
    }

    fun getAllInstalledApps(force: Boolean = false): List<InstalledApp> = refreshAppIndex(force)

    fun getIndexedCount(): Int = refreshAppIndex(false).size

    /**
     * Complete 2-source Android App Indexer:
     * 1. queryIntentActivities(ACTION_MAIN + CATEGORY_LAUNCHER, MATCH_ALL)
     * 2. getInstalledApplications() filtered by getLaunchIntentForPackage() != null
     * Captures 100% of user apps, games, OEM Realme/Xiaomi apps & Google system apps!
     */
    fun refreshAppIndex(force: Boolean = false): List<InstalledApp> {
        val now = System.currentTimeMillis()
        if (!force && cachedApps.isNotEmpty() && (now - lastScanMs) < 60_000L) {
            return cachedApps
        }
        val pm = context.packageManager
        val byKey = LinkedHashMap<String, InstalledApp>()

        // Source 1: All launcher activities with MATCH_ALL flag
        val mainIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val activities = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.queryIntentActivities(mainIntent, PackageManager.ResolveInfoFlags.of(PackageManager.MATCH_ALL.toLong()))
            } else {
                @Suppress("DEPRECATION")
                pm.queryIntentActivities(mainIntent, PackageManager.MATCH_ALL)
            }
        } catch (_: Exception) {
            try {
                @Suppress("DEPRECATION")
                pm.queryIntentActivities(mainIntent, 0)
            } catch (_: Exception) { emptyList() }
        }

        for (ri in activities) {
            val ai = ri.activityInfo ?: continue
            val pkg = ai.packageName ?: continue
            if (pkg == context.packageName) continue
            val label = try { ri.loadLabel(pm)?.toString()?.trim() } catch (_: Exception) { null } ?: continue
            val norm = stripAccents(label)
            if (norm.isEmpty()) continue
            val dedupKey = "$pkg|$norm"
            if (!byKey.containsKey(dedupKey)) {
                byKey[dedupKey] = InstalledApp(
                    label = label,
                    norm = norm,
                    compact = norm.replace(" ", ""),
                    initials = makeInitials(norm),
                    pkgTokens = extractPkgTokens(pkg),
                    packageName = pkg,
                    activityName = ai.name
                )
            }
        }

        // Source 2: Any additional launchable app from getInstalledApplications()
        val seenPkgs = byKey.values.map { it.packageName }.toHashSet()
        val allApps = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getInstalledApplications(PackageManager.ApplicationInfoFlags.of(PackageManager.MATCH_ALL.toLong()))
            } else {
                @Suppress("DEPRECATION")
                pm.getInstalledApplications(PackageManager.GET_META_DATA)
            }
        } catch (_: Exception) { emptyList() }

        for (appInfo in allApps) {
            val pkg = appInfo.packageName ?: continue
            if (pkg == context.packageName || pkg in seenPkgs) continue
            val launch = try { pm.getLaunchIntentForPackage(pkg) } catch (_: Exception) { null } ?: continue
            val label = try { pm.getApplicationLabel(appInfo)?.toString()?.trim() } catch (_: Exception) { null } ?: continue
            val norm = stripAccents(label)
            if (norm.isEmpty()) continue
            seenPkgs.add(pkg)
            byKey["$pkg|$norm"] = InstalledApp(
                label = label,
                norm = norm,
                compact = norm.replace(" ", ""),
                initials = makeInitials(norm),
                pkgTokens = extractPkgTokens(pkg),
                packageName = pkg,
                activityName = launch.component?.className
            )
        }

        cachedApps = byKey.values.sortedBy { it.label.lowercase() }
        lastScanMs = now
        return cachedApps
    }

    private fun buildLaunchIntentForInstalled(app: InstalledApp): Intent? {
        val pm = context.packageManager
        pm.getLaunchIntentForPackage(app.packageName)?.let { return it }
        if (!app.activityName.isNullOrEmpty()) {
            return Intent(Intent.ACTION_MAIN).apply {
                addCategory(Intent.CATEGORY_LAUNCHER)
                component = ComponentName(app.packageName, app.activityName)
            }
        }
        return null
    }

    private fun startIntentSmart(intent: Intent, displayName: String): Pair<Boolean, Boolean> {
        intent.addFlags(
            Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED or
                Intent.FLAG_ACTIVITY_CLEAR_TOP
        )
        // Priority 1: AccessibilityService launch (100% exempt from Android 13-15 / Realme / HyperOS BAL blocks!)
        if (MipuAutoOpenService.isRunning() && MipuAutoOpenService.launchActivityGuaranteed(intent)) {
            return Pair(true, false)
        }

        val hasOverlay = canLaunchFromBackground()
        var launched = false
        try {
            if (Looper.myLooper() == Looper.getMainLooper()) {
                context.startActivity(intent)
                launched = true
            } else {
                // Always invoke startActivity on Main Looper for reliable ColorOS/Realme & HyperOS launch!
                val latch = java.util.concurrent.CountDownLatch(1)
                mainHandler.post {
                    try {
                        context.startActivity(intent)
                        launched = true
                    } catch (_: Exception) {
                        launched = false
                    } finally {
                        latch.countDown()
                    }
                }
                latch.await(1500, java.util.concurrent.TimeUnit.MILLISECONDS)
            }
        } catch (_: Exception) {
            launched = false
        }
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
                .setContentText("Bật nút 'Mở App ngầm' trong Mipu AI để tự mở không cần chạm!")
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
                Regex("^(?:(?:hãy|giúp\\s+tôi|cho\\s+tôi|em\\s+ơi|mipu\\s+ơi|bây\\s+giờ|làm\\s+ơn)\\s+)*(?:mở|bật|vào|chạy|chơi|lướt|xem|khởi\\s+chạy|khởi\\s+động|open|launch)\\s+(?:ứng\\s+dụng\\s+|app\\s+|phần\\s+mềm\\s+|game\\s+|trò\\s+chơi\\s+|ngân\\s+hàng\\s+|ví\\s+)?", RegexOption.IGNORE_CASE),
                ""
            )
            .replace(Regex("\\s+(?:lên|ra|đi|nhé|nha|ngay|luôn|với|nào|giúp\\s+tôi|cho\\s+tôi|hộ\\s+tôi|trên\\s+điện\\s+thoại|trên\\s+máy)$", RegexOption.IGNORE_CASE), "")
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
            "cai dat pin", "pin" ->
                Pair("Cài đặt Pin", Intent(Intent.ACTION_POWER_USAGE_SUMMARY))
            "cai dat am thanh", "am thanh" ->
                Pair("Cài đặt Âm thanh", Intent(Settings.ACTION_SOUND_SETTINGS))
            "cai dat man hinh", "man hinh" ->
                Pair("Cài đặt Màn hình", Intent(Settings.ACTION_DISPLAY_SETTINGS))
            "cai dat ung dung", "quan ly ung dung" ->
                Pair("Quản lý Ứng dụng", Intent(Settings.ACTION_APPLICATION_SETTINGS))
            "camera", "may anh", "chup anh", "quay phim" ->
                Pair("Máy ảnh", Intent(MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA))
            "dong ho", "bao thuc", "clock", "hen gio" ->
                Pair("Đồng hồ", Intent(AlarmClock.ACTION_SHOW_ALARMS))
            "dien thoai", "goi dien", "cuoc goi", "ban phim goi", "phone" ->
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

    /**
     * Multi-stage intelligent scorer across 100% of installed apps:
     * 1. Exact label match (100)
     * 2. Compact no-space match (96) -> "tik tok" == "tiktok", "viet com bank" == "vietcombank"
     * 3. Exact acronym/initials match (92) -> "lqm" == "Lien Quan Mobile"
     * 4. Whole-word / prefix / token match (82..88)
     * 5. Package-name token match (80) -> matches even when app label is localized differently!
     * 6. Substring match (76)
     * 7. Fuzzy Levenshtein similarity >= 0.72 on both spaced & compact forms (72..75)
     */
    private fun findBestInstalledApp(norm: String): InstalledApp? {
        val installed = refreshAppIndex()
        if (installed.isEmpty() || norm.length < 2) return null
        val qCompact = norm.replace(" ", "")
        val qTokens = norm.split(" ").filter { it.length >= 2 }

        var bestApp: InstalledApp? = null
        var bestScore = 0.0

        for (app in installed) {
            var score = 0.0
            when {
                app.norm == norm -> score = 100.0
                app.compact == qCompact -> score = 96.0
                qCompact.length >= 2 && app.initials == qCompact -> score = 92.0
                app.norm.startsWith("$norm ") || app.compact.startsWith(qCompact) ->
                    score = 88.0 - min(6.0, (app.norm.length - norm.length) * 0.25)
                qTokens.isNotEmpty() && qTokens.all { qt -> app.norm.split(" ").any { it == qt || it.startsWith(qt) } } ->
                    score = 84.0 - min(6.0, (app.norm.length - norm.length) * 0.2)
                qCompact.length >= 3 && app.pkgTokens.any { it == qCompact || (qCompact.length >= 4 && it.contains(qCompact)) } ->
                    score = 80.0
                qCompact.length >= 3 && (app.norm.contains(norm) || app.compact.contains(qCompact)) ->
                    score = 76.0 - min(5.0, (app.norm.length - norm.length) * 0.15)
                qCompact.length >= 4 -> {
                    val sim1 = levenshteinSimilarity(norm, app.norm)
                    val sim2 = levenshteinSimilarity(qCompact, app.compact)
                    val bestSim = max(sim1, sim2)
                    if (bestSim >= 0.72) {
                        score = 68.0 + bestSim * 10.0
                    }
                }
            }
            if (score > bestScore) {
                bestScore = score
                bestApp = app
            }
        }
        return if (bestScore >= 72.0) bestApp else null
    }

    fun hasMatchingApp(rawQuery: String): Boolean {
        val norm = stripAccents(cleanAppQuery(rawQuery))
        if (norm.length < 2) return false
        val compact = norm.replace(" ", "")
        if (resolveSystemIntent(norm) != null) return true
        if (knownApps.any { ka -> ka.aliases.any { it == norm || it.replace(" ", "") == compact } }) return true
        return findBestInstalledApp(norm) != null
    }

    /** Launch a specific installed app directly (used by 1-tap full App List UI). */
    fun launchInstalledDirectly(app: InstalledApp): LaunchResult {
        val intent = buildLaunchIntentForInstalled(app) ?: return LaunchResult(false, app.label)
        val (ok, needOv) = startIntentSmart(intent, app.label)
        return LaunchResult(ok, app.label, needOv)
    }

    /** Open Google Play Store to search/install an app if requested ("tải ứng dụng ..."). */
    fun openPlayStoreSearch(appName: String): LaunchResult {
        val q = appName.trim()
        val marketIntent = Intent(Intent.ACTION_VIEW, Uri.parse("market://search?q=${URLEncoder.encode(q, "UTF-8")}&c=apps"))
        val (ok, needOv) = startIntentSmart(marketIntent, "CH Play ($q)")
        if (ok) return LaunchResult(true, "CH Play tìm $q", needOv)
        val webIntent = Intent(Intent.ACTION_VIEW, Uri.parse("https://play.google.com/store/search?q=${URLEncoder.encode(q, "UTF-8")}&c=apps"))
        val (ok2, needOv2) = startIntentSmart(webIntent, "CH Play ($q)")
        return LaunchResult(ok2, "CH Play tìm $q", needOv2)
    }

    /** Launch ANY installed Android app, system tool, or web fallback from foreground OR background! */
    fun launchApp(rawQuery: String): LaunchResult {
        val cleaned = cleanAppQuery(rawQuery)
        val norm = stripAccents(cleaned)
        if (norm.length < 2) return LaunchResult(false, "")
        val compact = norm.replace(" ", "")

        // 1. Built-in Android System Intents
        val sys = resolveSystemIntent(norm)
        if (sys != null) {
            val (ok, needOv) = startIntentSmart(sys.second, sys.first)
            if (ok) return LaunchResult(true, sys.first, needOv)
        }

        val pm = context.packageManager

        // 2. Known 80+ Vietnam / Global / OEM / Banking / Game apps
        for (app in knownApps) {
            if (app.aliases.any { it == norm || it.replace(" ", "") == compact }) {
                for (pkg in app.packages) {
                    val launch = try { pm.getLaunchIntentForPackage(pkg) } catch (_: Exception) { null }
                    if (launch != null) {
                        val (ok, needOv) = startIntentSmart(launch, app.displayName)
                        if (ok) return LaunchResult(true, app.displayName, needOv)
                    }
                }
                for (hint in app.labelHints) {
                    val found = findBestInstalledApp(hint)
                    if (found != null) {
                        val launch = buildLaunchIntentForInstalled(found)
                        if (launch != null) {
                            val (ok, needOv) = startIntentSmart(launch, found.label)
                            if (ok) return LaunchResult(true, found.label, needOv)
                        }
                    }
                }
                if (app.webFallback != null) {
                    val (ok, needOv) = startIntentSmart(Intent(Intent.ACTION_VIEW, Uri.parse(app.webFallback)), app.displayName)
                    if (ok) return LaunchResult(true, app.displayName, needOv)
                }
            }
        }

        // 3. Universal intelligent match across 100% of installed apps on the device!
        val matched = findBestInstalledApp(norm)
        if (matched != null) {
            val launch = buildLaunchIntentForInstalled(matched)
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
                            "Dạ em đã tìm thấy video $shortTitle! Chủ nhân nhớ bật nút Mở App ngầm trong Mipu AI để em tự bật YouTube từ nền nhé!"
                        } else {
                            "Dạ em đã mở phát trực tiếp video $shortTitle trên YouTube ngay ạ!"
                        }
                    }
                }
            }
            conn.disconnect()
        } catch (_: Exception) {}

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

    /** Launch real Google Maps turn-by-turn navigation or GPS nearby search ("Chỉ đường tới...", "Tìm cây xăng gần tôi", "Dẫn đường về nhà")! */
    fun openGoogleMapsNavigation(destination: String, lat: Double?, lon: Double?, nearbySearch: Boolean): Boolean {
        val qEnc = URLEncoder.encode(destination.trim(), "UTF-8")
        val uriStr = if (nearbySearch) {
            if (lat != null && lon != null) "geo:$lat,$lon?q=$qEnc" else "geo:0,0?q=$qEnc"
        } else {
            "google.navigation:q=$qEnc&mode=d"
        }
        val mapIntent = Intent(Intent.ACTION_VIEW, Uri.parse(uriStr)).apply {
            setPackage("com.google.android.apps.maps")
        }
        val (okApp, _) = startIntentSmart(mapIntent, "Google Maps")
        if (okApp) return true
        val webUrl = if (nearbySearch && lat != null && lon != null) {
            "https://www.google.com/maps/search/$qEnc/@$lat,$lon,15z"
        } else {
            "https://www.google.com/maps/dir/?api=1&destination=$qEnc"
        }
        val (okWeb, _) = startIntentSmart(Intent(Intent.ACTION_VIEW, Uri.parse(webUrl)), "Google Maps")
        return okWeb
    }
}
