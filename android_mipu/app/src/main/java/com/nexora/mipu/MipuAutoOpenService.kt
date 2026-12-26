package com.nexora.mipu

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import java.io.ByteArrayOutputStream
import java.text.Normalizer
import java.util.ArrayDeque
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Full Hands-Free Automation AccessibilityService for Mipu AI (Realme C53 & Xiaomi Redmi Pad 2 9.7):
 * - Guaranteed background app launching (immune to Android 13-15 / Realme UI / HyperOS BAL blocks)
 * - Auto Messenger Chat: opens Messenger, finds the requested contact, types exact dictated words & sends!
 * - Auto Social Actions: Heart/Like & Save Post on Facebook, Instagram, and TikTok + hands-free scrolling!
 * - Global Actions: Home, Back, Recents, Notifications, Screenshot, Lock Screen.
 */
class MipuAutoOpenService : AccessibilityService() {

    data class SocialResult(val ok: Boolean, val message: String)

    companion object {
        @Volatile private var instance: MipuAutoOpenService? = null
        @Volatile private var lastForegroundPkg: String = ""
        private val mainHandler = Handler(Looper.getMainLooper())

        fun isRunning(): Boolean = instance != null

        fun getCurrentForegroundPackage(): String {
            val svc = instance ?: return lastForegroundPkg
            val live = try { svc.rootInActiveWindow?.packageName?.toString() } catch (_: Exception) { null }
            return live?.takeIf { it.isNotBlank() } ?: lastForegroundPkg
        }

        fun launchActivityGuaranteed(intent: Intent): Boolean {
            val svc = instance ?: return false
            intent.addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP
            )
            var ok = false
            val latch = CountDownLatch(1)
            mainHandler.post {
                try {
                    svc.startActivity(intent)
                    ok = true
                } catch (_: Exception) {
                    ok = false
                } finally {
                    latch.countDown()
                }
            }
            latch.await(1500, TimeUnit.MILLISECONDS)
            return ok
        }

        fun goHome(): Boolean = instance?.performGlobalAction(GLOBAL_ACTION_HOME) == true
        fun goBack(): Boolean = instance?.performGlobalAction(GLOBAL_ACTION_BACK) == true
        fun openRecents(): Boolean = instance?.performGlobalAction(GLOBAL_ACTION_RECENTS) == true
        fun openNotifications(): Boolean = instance?.performGlobalAction(GLOBAL_ACTION_NOTIFICATIONS) == true

        fun takeScreenshot(): Boolean {
            val svc = instance ?: return false
            return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                svc.performGlobalAction(GLOBAL_ACTION_TAKE_SCREENSHOT)
            } else false
        }

        fun lockScreen(): Boolean {
            val svc = instance ?: return false
            return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                svc.performGlobalAction(GLOBAL_ACTION_LOCK_SCREEN)
            } else false
        }

        // ---------------- PUBLIC SOCIAL AUTOMATION API ----------------

        fun openMessengerAndSelectContact(recipient: String): SocialResult {
            val svc = instance ?: return needPermResult()
            return svc.doOpenMessengerAndSelect(recipient)
        }

        fun typeAndSendInCurrentMessenger(message: String): SocialResult {
            val svc = instance ?: return needPermResult()
            return svc.doTypeAndSendMessenger(message)
        }

        fun openMessengerAndSend(recipient: String, message: String): SocialResult {
            val svc = instance ?: return needPermResult()
            val openRes = svc.doOpenMessengerAndSelect(recipient)
            if (!openRes.ok) return openRes
            Thread.sleep(350)
            return svc.doTypeAndSendMessenger(message)
        }

        fun openZaloAndSelectContact(recipient: String): SocialResult {
            val svc = instance ?: return needPermResult()
            return svc.doOpenZaloAndSelect(recipient)
        }

        fun typeAndSendInCurrentZalo(message: String): SocialResult {
            val svc = instance ?: return needPermResult()
            return svc.doTypeAndSendZalo(message)
        }

        fun openZaloAndSend(recipient: String, message: String): SocialResult {
            val svc = instance ?: return needPermResult()
            val openRes = svc.doOpenZaloAndSelect(recipient)
            if (!openRes.ok) return openRes
            Thread.sleep(350)
            return svc.doTypeAndSendZalo(message)
        }

        fun commentCurrentOrApp(targetApp: String?, commentText: String): SocialResult {
            val svc = instance ?: return needPermResult()
            return svc.doCommentPost(targetApp, commentText)
        }

        /** Silently capture current screen as compressed JPEG Base64 for Gemini Vision (Android 11+!). */
        fun captureScreenJpegBase64(): String? {
            val svc = instance ?: return null
            return svc.doCaptureScreenJpegBase64()
        }

        /** Extract currently visible URL, YouTube video title, or article title for Apple-style Handoff -> PC! */
        fun extractCurrentScreenShareableContent(): Pair<String, String> {
            val svc = instance ?: return Pair("", "")
            return svc.doExtractScreenShareableContent()
        }

        private fun compressBitmapToBase64(bmp: Bitmap, maxSide: Int, quality: Int): String {
            val w = bmp.width
            val h = bmp.height
            val scaled = if (w > maxSide || h > maxSide) {
                val ratio = maxSide.toFloat() / maxOf(w, h).toFloat()
                Bitmap.createScaledBitmap(bmp, (w * ratio).toInt().coerceAtLeast(1), (h * ratio).toInt().coerceAtLeast(1), true)
            } else bmp
            val out = ByteArrayOutputStream()
            scaled.compress(Bitmap.CompressFormat.JPEG, quality, out)
            if (scaled !== bmp) scaled.recycle()
            return Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
        }

        fun heartCurrentOrApp(targetApp: String?): SocialResult {
            val svc = instance ?: return needPermResult()
            return svc.doHeartPost(targetApp)
        }

        fun saveCurrentOrApp(targetApp: String?): SocialResult {
            val svc = instance ?: return needPermResult()
            return svc.doSavePost(targetApp)
        }

        fun scrollFeedNext(): SocialResult {
            val svc = instance ?: return needPermResult()
            val dm = svc.resources.displayMetrics
            val w = dm.widthPixels.toFloat()
            val h = dm.heightPixels.toFloat()
            val ok = svc.dispatchSwipe(w * 0.50f, h * 0.76f, w * 0.50f, h * 0.22f, 260L)
            return SocialResult(ok, if (ok) "Em lướt tiếp rồi nè!" else "Em chưa lướt được màn hình lúc này.")
        }

        private fun needPermResult(): SocialResult =
            SocialResult(
                false,
                "Chủ nhân mở app Mipu AI bấm nút Cấp Đủ Quyền Tự Động rồi bật Trợ năng Mipu để em tự nhắn tin và thả tim giúp nhé!"
            )

        private fun normVi(s: String?): String {
            if (s.isNullOrBlank()) return ""
            val nfd = Normalizer.normalize(s.lowercase().trim(), Normalizer.Form.NFD)
            return nfd.replace(Regex("\\p{InCombiningDiacriticalMarks}+"), "")
                .replace('đ', 'd')
                .replace(Regex("\\s+"), " ")
                .trim()
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        MipuStateBus.log("✅ Đã bật Trợ năng Tự Động Mipu (Mở App • Nhắn Messenger • Tim/Lưu FB, IG, TikTok)!")
        MipuStateBus.notifyChanged()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val pkg = event?.packageName?.toString()
        if (!pkg.isNullOrBlank() && pkg != packageName && pkg != "com.android.systemui") {
            lastForegroundPkg = pkg
        }
    }

    override fun onInterrupt() {}

    override fun onDestroy() {
        instance = null
        MipuStateBus.notifyChanged()
        super.onDestroy()
    }

    // ---------------- LOW-LEVEL GESTURE & NODE PRIMITIVES ----------------

    private fun screenWidth(): Int = resources.displayMetrics.widthPixels.coerceAtLeast(720)
    private fun screenHeight(): Int = resources.displayMetrics.heightPixels.coerceAtLeast(1280)

    private fun dispatchTap(x: Float, y: Float): Boolean {
        val cx = x.coerceIn(10f, screenWidth() - 10f)
        val cy = y.coerceIn(10f, screenHeight() - 10f)
        val path = Path().apply { moveTo(cx, cy) }
        val stroke = GestureDescription.StrokeDescription(path, 0L, 65L)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        return dispatchGestureBlocking(gesture, 900L)
    }

    private fun dispatchDoubleTap(x: Float, y: Float): Boolean {
        val ok1 = dispatchTap(x, y)
        Thread.sleep(95)
        val ok2 = dispatchTap(x, y)
        return ok1 && ok2
    }

    private fun dispatchLongPress(x: Float, y: Float, durationMs: Long = 680L): Boolean {
        val cx = x.coerceIn(10f, screenWidth() - 10f)
        val cy = y.coerceIn(10f, screenHeight() - 10f)
        val path = Path().apply { moveTo(cx, cy) }
        val stroke = GestureDescription.StrokeDescription(path, 0L, durationMs)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        return dispatchGestureBlocking(gesture, durationMs + 900L)
    }

    private fun dispatchSwipe(x1: Float, y1: Float, x2: Float, y2: Float, durationMs: Long = 260L): Boolean {
        val path = Path().apply {
            moveTo(x1.coerceIn(10f, screenWidth() - 10f), y1.coerceIn(10f, screenHeight() - 10f))
            lineTo(x2.coerceIn(10f, screenWidth() - 10f), y2.coerceIn(10f, screenHeight() - 10f))
        }
        val stroke = GestureDescription.StrokeDescription(path, 0L, durationMs)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        return dispatchGestureBlocking(gesture, durationMs + 900L)
    }

    private fun dispatchGestureBlocking(gesture: GestureDescription, waitMs: Long): Boolean {
        val latch = CountDownLatch(1)
        var done = false
        mainHandler.post {
            try {
                val dispatched = dispatchGesture(gesture, object : GestureResultCallback() {
                    override fun onCompleted(gestureDescription: GestureDescription?) {
                        done = true
                        latch.countDown()
                    }
                    override fun onCancelled(gestureDescription: GestureDescription?) {
                        done = false
                        latch.countDown()
                    }
                }, null)
                if (!dispatched) latch.countDown()
            } catch (_: Exception) {
                latch.countDown()
            }
        }
        latch.await(waitMs, TimeUnit.MILLISECONDS)
        return done
    }

    private fun allVisibleNodes(): List<AccessibilityNodeInfo> {
        val out = ArrayList<AccessibilityNodeInfo>()
        val roots = ArrayList<AccessibilityNodeInfo>()
        try {
            rootInActiveWindow?.let { roots.add(it) }
            for (w in windows) {
                w.root?.let { r -> if (roots.none { it == r }) roots.add(r) }
            }
        } catch (_: Exception) {}

        val q = ArrayDeque<AccessibilityNodeInfo>()
        for (r in roots) q.add(r)
        var guard = 0
        while (q.isNotEmpty() && guard < 600) {
            guard++
            val cur = q.removeFirst()
            if (cur.isVisibleToUser) {
                out.add(cur)
            }
            val n = cur.childCount
            for (i in 0 until n) {
                val ch = try { cur.getChild(i) } catch (_: Exception) { null }
                if (ch != null) q.add(ch)
            }
        }
        return out
    }

    private fun nodeBounds(node: AccessibilityNodeInfo): Rect {
        val r = Rect()
        try { node.getBoundsInScreen(r) } catch (_: Exception) {}
        return r
    }

    private fun nodeLabel(node: AccessibilityNodeInfo): String {
        val t = node.text?.toString()?.trim() ?: ""
        val d = node.contentDescription?.toString()?.trim() ?: ""
        return when {
            t.isNotEmpty() && d.isNotEmpty() && !t.equals(d, true) -> "$t $d"
            d.isNotEmpty() -> d
            else -> t
        }
    }

    private fun clickNodeOrTap(node: AccessibilityNodeInfo): Boolean {
        var cur: AccessibilityNodeInfo? = node
        var depth = 0
        while (cur != null && depth < 6) {
            if (cur.isClickable) {
                val clicked = try { cur.performAction(AccessibilityNodeInfo.ACTION_CLICK) } catch (_: Exception) { false }
                if (clicked) return true
            }
            cur = try { cur.parent } catch (_: Exception) { null }
            depth++
        }
        val b = nodeBounds(node)
        if (!b.isEmpty && b.width() > 2 && b.height() > 2) {
            return dispatchTap(b.exactCenterX(), b.exactCenterY())
        }
        return false
    }

    private fun setNodeTextReliable(node: AccessibilityNodeInfo, text: String): Boolean {
        try {
            node.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
            node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        } catch (_: Exception) {}
        Thread.sleep(120)
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        val ok = try { node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args) } catch (_: Exception) { false }
        if (ok) return true

        // Fallback: Clipboard paste
        return try {
            val latch = CountDownLatch(1)
            mainHandler.post {
                try {
                    val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    cm.setPrimaryClip(ClipData.newPlainText("MipuMsg", text))
                } catch (_: Exception) {}
                latch.countDown()
            }
            latch.await(500, TimeUnit.MILLISECONDS)
            node.performAction(AccessibilityNodeInfo.ACTION_PASTE)
        } catch (_: Exception) {
            false
        }
    }

    private fun launchPackageIfNeeded(packages: List<String>, waitMs: Long = 2400L): Boolean {
        val curPkg = getCurrentForegroundPackage()
        if (packages.any { curPkg.equals(it, true) }) return true

        for (pkg in packages) {
            val intent = try { packageManager.getLaunchIntentForPackage(pkg) } catch (_: Exception) { null }
            if (intent != null) {
                if (launchActivityGuaranteed(intent)) {
                    val deadline = System.currentTimeMillis() + waitMs
                    while (System.currentTimeMillis() < deadline) {
                        val fg = getCurrentForegroundPackage()
                        if (packages.any { fg.equals(it, true) }) {
                            Thread.sleep(450)
                            return true
                        }
                        Thread.sleep(150)
                    }
                    return true
                }
            }
        }
        return false
    }

    // ---------------- 1. MESSENGER AUTO-OPEN & SEND ----------------

    private fun doOpenMessengerAndSelect(recipientRaw: String): SocialResult {
        val recipient = recipientRaw.trim(' ', '.', ',', '!', '?')
        if (recipient.isEmpty()) {
            return SocialResult(false, "Chủ nhân muốn em vào Messenger nhắn với ai nè?")
        }
        val messengerPkgs = listOf("com.facebook.orca", "com.facebook.mlite")
        if (!launchPackageIfNeeded(messengerPkgs, 2800L)) {
            return SocialResult(false, "Em chưa thấy ứng dụng Messenger trên máy, chủ nhân kiểm tra cài Messenger giúp em nhé!")
        }

        val normTarget = normVi(recipient)
        val targetTokens = normTarget.split(" ").filter { it.length >= 2 }
        val h = screenHeight()

        // Check if we are ALREADY inside this exact person's chat!
        val initNodes = allVisibleNodes()
        val hasBottomChatInput = initNodes.any { n ->
            val cls = n.className?.toString() ?: ""
            val b = nodeBounds(n)
            cls.contains("EditText", true) && b.top > h * 0.45f
        }
        if (hasBottomChatInput) {
            val headerMatches = initNodes.any { n ->
                val b = nodeBounds(n)
                b.top < h * 0.18f && matchesRecipient(normVi(nodeLabel(n)), normTarget, targetTokens)
            }
            if (headerMatches) {
                return SocialResult(true, "Em đang ở ngay khung chat Messenger với $recipient rồi nè!")
            }
            // Currently inside someone ELSE's chat -> go back once to Messenger home list
            performGlobalAction(GLOBAL_ACTION_BACK)
            Thread.sleep(650)
        }

        // Step 1: Find & tap Messenger Search bar ("Tìm kiếm" / "Search")
        var searchField: AccessibilityNodeInfo? = null
        for (attempt in 1..2) {
            val nodes = allVisibleNodes()
            val searchTrigger = nodes.firstOrNull { n ->
                val b = nodeBounds(n)
                val lbl = normVi(nodeLabel(n))
                b.top < h * 0.35f && !b.isEmpty && (
                    lbl.contains("tim kiem") || lbl.contains("search") ||
                        lbl.contains("hoi meta ai") || (n.className?.toString()?.contains("EditText", true) == true)
                    )
            }
            if (searchTrigger != null) {
                clickNodeOrTap(searchTrigger)
                Thread.sleep(600)
                val afterNodes = allVisibleNodes()
                searchField = afterNodes.firstOrNull { n ->
                    val cls = n.className?.toString() ?: ""
                    val b = nodeBounds(n)
                    cls.contains("EditText", true) && b.top < h * 0.35f
                }
                if (searchField != null) break
            } else if (attempt == 1) {
                // Maybe in a sub-tab -> press back once
                performGlobalAction(GLOBAL_ACTION_BACK)
                Thread.sleep(550)
            }
        }

        if (searchField == null) {
            return SocialResult(false, "Em đã mở Messenger nhưng chưa thấy ô Tìm kiếm, chủ nhân bấm vào cuộc trò chuyện với $recipient giúp em nhé!")
        }

        // Step 2: Type recipient name into Search bar
        setNodeTextReliable(searchField, recipient)
        Thread.sleep(1150)

        // Step 3: Pick best matching contact row below the search box!
        val resultNodes = allVisibleNodes()
        var bestNode: AccessibilityNodeInfo? = null
        var bestScore = 0
        for (n in resultNodes) {
            val cls = n.className?.toString() ?: ""
            if (cls.contains("EditText", true)) continue
            val b = nodeBounds(n)
            if (b.isEmpty || b.top < h * 0.14f || b.top > h * 0.88f) continue
            val lbl = normVi(nodeLabel(n))
            if (lbl.isEmpty() || lbl.contains("tim kiem") || lbl.contains("search") || lbl.contains("meta ai")) continue
            val score = scoreRecipientMatch(lbl, normTarget, targetTokens)
            if (score > bestScore) {
                bestScore = score
                bestNode = n
            }
        }

        if (bestNode == null) {
            return SocialResult(false, "Em đã gõ tên $recipient trên Messenger nhưng chưa thấy kết quả khớp, chủ nhân chạm chọn người muốn nhắn giúp em nha!")
        }

        clickNodeOrTap(bestNode)
        Thread.sleep(900)
        return SocialResult(true, "Em đã mở khung chat Messenger với $recipient rồi nè!")
    }

    private fun doTypeAndSendMessenger(messageRaw: String): SocialResult {
        val msg = messageRaw.trim()
        if (msg.isEmpty()) return SocialResult(false, "Chủ nhân muốn nhắn nội dung gì nè?")

        val h = screenHeight()
        val w = screenWidth()
        var inputNode: AccessibilityNodeInfo? = null

        for (tryIdx in 1..3) {
            val nodes = allVisibleNodes()
            inputNode = nodes.firstOrNull { n ->
                val cls = n.className?.toString() ?: ""
                val b = nodeBounds(n)
                cls.contains("EditText", true) && b.top > h * 0.35f
            } ?: nodes.firstOrNull { n ->
                val b = nodeBounds(n)
                val lbl = normVi(nodeLabel(n))
                b.top > h * 0.55f && (lbl.contains("nhan tin") || lbl.contains("message") || lbl == "aa" || lbl.contains("tin nhan"))
            }
            if (inputNode != null) break
            Thread.sleep(350)
        }

        val targetInput = inputNode
            ?: return SocialResult(false, "Em chưa thấy ô nhập tin nhắn Messenger, chủ nhân mở đúng cuộc trò chuyện rồi đọc lại giúp em nhé!")

        if (!setNodeTextReliable(targetInput, msg)) {
            return SocialResult(false, "Em chưa gõ được vào ô tin nhắn Messenger, chủ nhân thử bấm vào ô nhập một cái giúp em nhé!")
        }
        Thread.sleep(320)

        // Find and click the Send button ("Gửi" / "Send")
        val afterNodes = allVisibleNodes()
        val inputBounds = nodeBounds(targetInput)
        val sendBtn = afterNodes.firstOrNull { n ->
            val cls = n.className?.toString() ?: ""
            if (cls.contains("EditText", true)) return@firstOrNull false
            val b = nodeBounds(n)
            val lbl = normVi(nodeLabel(n))
            !b.isEmpty && b.left > w * 0.68f && b.top > h * 0.35f && (
                lbl == "gui" || lbl == "send" || lbl.startsWith("gui ") || lbl.contains("send message") || lbl.contains("gui tin nhan")
                )
        }

        val sent = if (sendBtn != null) {
            clickNodeOrTap(sendBtn)
        } else {
            // Fallback: tap the Messenger Send icon directly to the right of the message input box!
            val tapY = if (!inputBounds.isEmpty) inputBounds.exactCenterY() else h * 0.92f
            dispatchTap(w * 0.93f, tapY)
        }

        return if (sent) {
            SocialResult(true, "Em đã gửi tin nhắn \"$msg\" rồi nè!")
        } else {
            SocialResult(false, "Em đã gõ sẵn tin nhắn rồi, chủ nhân bấm nút Gửi giúp em nhé!")
        }
    }

    private fun matchesRecipient(labelNorm: String, targetNorm: String, tokens: List<String>): Boolean {
        return scoreRecipientMatch(labelNorm, targetNorm, tokens) >= 60
    }

    private fun scoreRecipientMatch(labelNorm: String, targetNorm: String, tokens: List<String>): Int {
        if (labelNorm == targetNorm) return 100
        if (labelNorm.startsWith("$targetNorm ") || labelNorm.endsWith(" $targetNorm")) return 92
        if (labelNorm.contains(targetNorm)) return 85
        if (tokens.isNotEmpty() && tokens.all { labelNorm.contains(it) }) return 75
        if (tokens.size >= 2) {
            val hits = tokens.count { labelNorm.contains(it) }
            if (hits * 2 >= tokens.size) return 60
        }
        return 0
    }

    // ---------------- 2. AUTO HEART / LIKE (FACEBOOK, INSTAGRAM, TIKTOK) ----------------

    private fun detectSocialPlatform(requestedApp: String?): String {
        val req = normVi(requestedApp)
        if (req.contains("facebook") || req == "fb") return "facebook"
        if (req.contains("instagram") || req == "ig" || req.contains("insta")) return "instagram"
        if (req.contains("tiktok") || req.contains("tich toc") || req.contains("tit toc")) return "tiktok"

        val fg = getCurrentForegroundPackage().lowercase()
        return when {
            fg.contains("musically") || fg.contains("trill") || fg.contains("tiktok") -> "tiktok"
            fg.contains("instagram") -> "instagram"
            fg.contains("facebook.katana") || fg.contains("facebook.lite") -> "facebook"
            else -> "unknown"
        }
    }

    private fun doHeartPost(requestedApp: String?): SocialResult {
        val platform = detectSocialPlatform(requestedApp)
        if (platform == "unknown") {
            return SocialResult(false, "Chủ nhân đang chưa mở Facebook, Instagram hay TikTok á! Chủ nhân muốn em mở ứng dụng nào để thả tim nè?")
        }

        when (platform) {
            "tiktok" -> {
                if (!launchPackageIfNeeded(listOf("com.zhiliaoapp.musically", "com.ss.android.ugc.trill"), 2400L)) {
                    return SocialResult(false, "Em chưa thấy app TikTok trên máy chủ nhân ơi!")
                }
                val nodes = allVisibleNodes()
                val w = screenWidth()
                val h = screenHeight()
                // Find unliked TikTok heart icon on the right rail
                val heartNode = nodes.firstOrNull { n ->
                    val b = nodeBounds(n)
                    val lbl = normVi(nodeLabel(n))
                    !b.isEmpty && b.left > w * 0.72f && b.top in (h * 0.25f).toInt()..(h * 0.85f).toInt() &&
                        (lbl.contains("thich") || lbl.contains("like")) &&
                        !lbl.contains("bo thich") && !lbl.contains("da thich") && !lbl.contains("unlike") &&
                        !lbl.contains("yeu thich") && !lbl.contains("favorite") && !lbl.contains("luu")
                }
                val ok = if (heartNode != null) {
                    clickNodeOrTap(heartNode)
                } else {
                    // Bulletproof TikTok heart: double-tap center of video (NEVER unlikes!)
                    dispatchDoubleTap(w * 0.50f, h * 0.45f)
                }
                return SocialResult(ok, if (ok) "Em đã thả tim video TikTok này rồi nè!" else "Em chưa thả tim được video TikTok này, chủ nhân thử lại nhé!")
            }

            "instagram" -> {
                if (!launchPackageIfNeeded(listOf("com.instagram.android"), 2400L)) {
                    return SocialResult(false, "Em chưa thấy app Instagram trên máy chủ nhân ơi!")
                }
                val nodes = allVisibleNodes()
                val w = screenWidth()
                val h = screenHeight()
                val likeNode = nodes.firstOrNull { n ->
                    val vid = n.viewIdResourceName?.lowercase() ?: ""
                    val lbl = normVi(nodeLabel(n))
                    val b = nodeBounds(n)
                    !b.isEmpty && b.top in (h * 0.12f).toInt()..(h * 0.90f).toInt() && (
                        vid.endsWith("row_feed_button_like") || vid.endsWith("like_button") ||
                            ((lbl == "thich" || lbl == "like" || lbl.startsWith("thich ") || lbl.startsWith("like ")) &&
                                !lbl.contains("da thich") && !lbl.contains("bo thich") && !lbl.contains("unlike"))
                        )
                }
                val ok = if (likeNode != null) {
                    clickNodeOrTap(likeNode)
                } else {
                    // Bulletproof Instagram heart: double-tap center of post/reel!
                    dispatchDoubleTap(w * 0.50f, h * 0.45f)
                }
                return SocialResult(ok, if (ok) "Em đã thả tim bài Instagram này rồi nè!" else "Em chưa thả tim được trên Instagram lúc này ạ.")
            }

            "facebook" -> {
                if (!launchPackageIfNeeded(listOf("com.facebook.katana", "com.facebook.lite"), 2400L)) {
                    return SocialResult(false, "Em chưa thấy app Facebook trên máy chủ nhân ơi!")
                }
                val nodes = allVisibleNodes()
                val h = screenHeight()
                val likeBtn = nodes.firstOrNull { n ->
                    val b = nodeBounds(n)
                    val lbl = normVi(nodeLabel(n))
                    !b.isEmpty && b.top in (h * 0.16f).toInt()..(h * 0.90f).toInt() &&
                        (lbl == "thich" || lbl == "like" || lbl.startsWith("nut thich") || lbl.startsWith("like button")) &&
                        !lbl.contains("da thich") && !lbl.contains("bo thich") && !lbl.contains("unlike") &&
                        !lbl.contains("binh luan") && !lbl.contains("chia se")
                }
                if (likeBtn == null) {
                    return SocialResult(false, "Em chưa thấy nút Thích của bài viết trên màn hình Facebook, chủ nhân cuộn cho thấy thanh nút bên dưới bài viết rồi nói lại nhé!")
                }
                val lb = nodeBounds(likeBtn)
                // Long-press Like button to open Facebook's Heart (Yêu thích ❤️) reaction tray!
                dispatchLongPress(lb.exactCenterX(), lb.exactCenterY(), 680L)
                Thread.sleep(480)
                val trayNodes = allVisibleNodes()
                val loveNode = trayNodes.firstOrNull { n ->
                    val lbl = normVi(nodeLabel(n))
                    lbl == "yeu thich" || lbl == "love" || lbl.startsWith("yeu thich") || lbl.startsWith("love ")
                }
                val ok = if (loveNode != null) {
                    clickNodeOrTap(loveNode)
                } else {
                    // Fallback: tap the 2nd reaction icon (Heart ❤️) slightly above-right of Like button!
                    val heartX = (lb.exactCenterX() + screenWidth() * 0.13f).coerceAtMost(screenWidth() * 0.85f)
                    val heartY = (lb.top - screenHeight() * 0.055f).coerceAtLeast(80f)
                    dispatchTap(heartX, heartY)
                }
                return SocialResult(ok, if (ok) "Em đã thả tim Yêu thích bài viết Facebook này rồi nè!" else "Em chưa bấm được nút tim trên Facebook lúc này ạ.")
            }
        }
        return SocialResult(false, "Em chưa nhận diện được ứng dụng cần thả tim ạ.")
    }

    // ---------------- 3. AUTO SAVE POST / FAVORITE (FACEBOOK, INSTAGRAM, TIKTOK) ----------------

    private fun doSavePost(requestedApp: String?): SocialResult {
        val platform = detectSocialPlatform(requestedApp)
        if (platform == "unknown") {
            return SocialResult(false, "Chủ nhân đang chưa mở Facebook, Instagram hay TikTok á! Chủ nhân mở bài viết muốn lưu rồi bảo em nhé.")
        }

        when (platform) {
            "tiktok" -> {
                if (!launchPackageIfNeeded(listOf("com.zhiliaoapp.musically", "com.ss.android.ugc.trill"), 2400L)) {
                    return SocialResult(false, "Em chưa thấy app TikTok trên máy chủ nhân ơi!")
                }
                val nodes = allVisibleNodes()
                val w = screenWidth()
                val h = screenHeight()
                val favNode = nodes.firstOrNull { n ->
                    val b = nodeBounds(n)
                    val lbl = normVi(nodeLabel(n))
                    !b.isEmpty && b.left > w * 0.72f && b.top in (h * 0.25f).toInt()..(h * 0.90f).toInt() &&
                        (lbl.contains("yeu thich") || lbl.contains("favorite") || lbl.contains("bookmark") || lbl.contains("luu")) &&
                        !lbl.contains("xoa khoi") && !lbl.contains("bo luu") && !lbl.contains("remove")
                }
                val ok = if (favNode != null) {
                    clickNodeOrTap(favNode)
                } else {
                    // Right-rail TikTok Bookmark button fallback (between Comment & Share on right edge)
                    val rightButtons = nodes.filter { n ->
                        val b = nodeBounds(n)
                        n.isClickable && !b.isEmpty && b.left > w * 0.80f && b.top in (h * 0.38f).toInt()..(h * 0.86f).toInt() && b.height() in 36..240
                    }.sortedBy { nodeBounds(it).top }
                    if (rightButtons.size >= 4) {
                        clickNodeOrTap(rightButtons[rightButtons.size - 2])
                    } else {
                        false
                    }
                }
                return SocialResult(ok, if (ok) "Em đã lưu yêu thích video TikTok này cho chủ nhân rồi nè!" else "Em chưa thấy nút Lưu yêu thích trên màn hình TikTok lúc này ạ.")
            }

            "instagram" -> {
                if (!launchPackageIfNeeded(listOf("com.instagram.android"), 2400L)) {
                    return SocialResult(false, "Em chưa thấy app Instagram trên máy chủ nhân ơi!")
                }
                val nodes = allVisibleNodes()
                val h = screenHeight()
                val saveNode = nodes.firstOrNull { n ->
                    val vid = n.viewIdResourceName?.lowercase() ?: ""
                    val lbl = normVi(nodeLabel(n))
                    val b = nodeBounds(n)
                    !b.isEmpty && b.top in (h * 0.12f).toInt()..(h * 0.92f).toInt() && (
                        vid.endsWith("row_feed_button_save") || vid.endsWith("save_button") ||
                            ((lbl == "luu" || lbl == "save" || lbl.contains("them vao muc da luu") || lbl.startsWith("luu ")) &&
                                !lbl.contains("bo luu") && !lbl.contains("unsave") && !lbl.contains("da luu"))
                        )
                }
                val ok = saveNode != null && clickNodeOrTap(saveNode)
                return SocialResult(ok, if (ok) "Em đã lưu bài viết Instagram này vào bộ sưu tập cho chủ nhân rồi nè!" else "Em chưa thấy nút Lưu bài viết trên màn hình Instagram lúc này ạ.")
            }

            "facebook" -> {
                if (!launchPackageIfNeeded(listOf("com.facebook.katana", "com.facebook.lite"), 2400L)) {
                    return SocialResult(false, "Em chưa thấy app Facebook trên máy chủ nhân ơi!")
                }
                val nodes = allVisibleNodes()
                val w = screenWidth()
                val h = screenHeight()
                // Find post's "..." (More options) menu button in top-right of visible post
                val moreBtn = nodes.firstOrNull { n ->
                    val b = nodeBounds(n)
                    val lbl = normVi(nodeLabel(n))
                    !b.isEmpty && b.left > w * 0.72f && b.top in (h * 0.10f).toInt()..(h * 0.72f).toInt() &&
                        (lbl.contains("tuy chon khac") || lbl.contains("more") || lbl.contains("menu") || lbl.contains("hanh dong") || lbl.contains("xem them"))
                }
                if (moreBtn == null) {
                    return SocialResult(false, "Em chưa thấy nút ba chấm của bài viết Facebook trên màn hình, chủ nhân cuộn lên thấy đầu bài viết rồi nói lại nhé!")
                }
                clickNodeOrTap(moreBtn)
                Thread.sleep(720)
                val menuNodes = allVisibleNodes()
                val saveItem = menuNodes.firstOrNull { n ->
                    val lbl = normVi(nodeLabel(n))
                    lbl.contains("luu bai viet") || lbl.contains("luu video") || lbl.contains("luu thuoc phim") ||
                        lbl.contains("luu reel") || lbl.contains("save post") || lbl.contains("save video") || lbl.contains("save reel")
                }
                val ok = saveItem != null && clickNodeOrTap(saveItem)
                return SocialResult(ok, if (ok) "Em đã lưu bài viết Facebook này cho chủ nhân rồi nè!" else "Em đã mở menu bài viết nhưng chưa thấy mục Lưu bài viết ạ.")
            }
        }
        return SocialResult(false, "Em chưa nhận diện được ứng dụng cần lưu bài viết ạ.")
    }

    // ---------------- 4. ZALO AUTO-OPEN & SEND ----------------

    private fun doOpenZaloAndSelect(recipientRaw: String): SocialResult {
        val recipient = recipientRaw.trim(' ', '.', ',', '!', '?')
        if (recipient.isEmpty()) {
            return SocialResult(false, "Chủ nhân muốn em vào Zalo nhắn cho ai nè?")
        }
        val zaloPkgs = listOf("com.zing.zalo")
        if (!launchPackageIfNeeded(zaloPkgs, 2800L)) {
            return SocialResult(false, "Em chưa thấy ứng dụng Zalo trên máy, chủ nhân kiểm tra cài Zalo giúp em nhé!")
        }

        val normTarget = normVi(recipient)
        val targetTokens = normTarget.split(" ").filter { it.length >= 2 }
        val h = screenHeight()

        // Check if already inside this person's Zalo chat!
        val initNodes = allVisibleNodes()
        val hasBottomChatInput = initNodes.any { n ->
            val cls = n.className?.toString() ?: ""
            val b = nodeBounds(n)
            cls.contains("EditText", true) && b.top > h * 0.45f
        }
        if (hasBottomChatInput) {
            val headerMatches = initNodes.any { n ->
                val b = nodeBounds(n)
                b.top < h * 0.18f && matchesRecipient(normVi(nodeLabel(n)), normTarget, targetTokens)
            }
            if (headerMatches) {
                return SocialResult(true, "Em đang ở ngay khung chat Zalo với $recipient rồi nè!")
            }
            performGlobalAction(GLOBAL_ACTION_BACK)
            Thread.sleep(650)
        }

        // Step 1: Tap Zalo top search bar ("Tìm kiếm" / "Search")
        var searchField: AccessibilityNodeInfo? = null
        for (attempt in 1..2) {
            val nodes = allVisibleNodes()
            val searchTrigger = nodes.firstOrNull { n ->
                val b = nodeBounds(n)
                val lbl = normVi(nodeLabel(n))
                b.top < h * 0.25f && !b.isEmpty && (
                    lbl.contains("tim kiem") || lbl.contains("search") ||
                        (n.className?.toString()?.contains("EditText", true) == true)
                    )
            }
            if (searchTrigger != null) {
                clickNodeOrTap(searchTrigger)
                Thread.sleep(600)
                val afterNodes = allVisibleNodes()
                searchField = afterNodes.firstOrNull { n ->
                    val cls = n.className?.toString() ?: ""
                    val b = nodeBounds(n)
                    cls.contains("EditText", true) && b.top < h * 0.28f
                }
                if (searchField != null) break
            } else if (attempt == 1) {
                performGlobalAction(GLOBAL_ACTION_BACK)
                Thread.sleep(550)
            }
        }

        if (searchField == null) {
            return SocialResult(false, "Em đã mở Zalo nhưng chưa thấy ô Tìm kiếm, chủ nhân bấm vào cuộc trò chuyện với $recipient giúp em nhé!")
        }

        setNodeTextReliable(searchField, recipient)
        Thread.sleep(1150)

        // Step 2: Select best matching contact row in Zalo results
        val resultNodes = allVisibleNodes()
        var bestNode: AccessibilityNodeInfo? = null
        var bestScore = 0
        for (n in resultNodes) {
            val cls = n.className?.toString() ?: ""
            if (cls.contains("EditText", true)) continue
            val b = nodeBounds(n)
            if (b.isEmpty || b.top < h * 0.14f || b.top > h * 0.86f) continue
            val lbl = normVi(nodeLabel(n))
            if (lbl.isEmpty() || lbl.contains("tim kiem") || lbl.contains("search") || lbl.contains("official account")) continue
            val score = scoreRecipientMatch(lbl, normTarget, targetTokens)
            if (score > bestScore) {
                bestScore = score
                bestNode = n
            }
        }

        if (bestNode == null) {
            return SocialResult(false, "Em đã gõ tên $recipient trên Zalo nhưng chưa thấy kết quả khớp, chủ nhân chạm chọn người muốn nhắn giúp em nha!")
        }

        clickNodeOrTap(bestNode)
        Thread.sleep(900)
        return SocialResult(true, "Em đã vào Zalo mở khung chat với $recipient rồi nè!")
    }

    private fun doTypeAndSendZalo(messageRaw: String): SocialResult {
        val msg = messageRaw.trim()
        if (msg.isEmpty()) return SocialResult(false, "Chủ nhân muốn nhắn nội dung gì trên Zalo nè?")

        val h = screenHeight()
        val w = screenWidth()
        var inputNode: AccessibilityNodeInfo? = null
        for (tryIdx in 1..3) {
            val nodes = allVisibleNodes()
            inputNode = nodes.firstOrNull { n ->
                val cls = n.className?.toString() ?: ""
                val b = nodeBounds(n)
                cls.contains("EditText", true) && b.top > h * 0.35f
            } ?: nodes.firstOrNull { n ->
                val b = nodeBounds(n)
                val lbl = normVi(nodeLabel(n))
                b.top > h * 0.55f && (lbl.contains("tin nhan") || lbl.contains("message") || lbl.contains("nhan tin"))
            }
            if (inputNode != null) break
            Thread.sleep(350)
        }

        val targetInput = inputNode
            ?: return SocialResult(false, "Em chưa thấy ô nhập tin nhắn Zalo, chủ nhân mở đúng khung chat rồi nói lại giúp em nhé!")

        if (!setNodeTextReliable(targetInput, msg)) {
            return SocialResult(false, "Em chưa gõ được vào ô tin nhắn Zalo lúc này ạ.")
        }
        Thread.sleep(320)

        val afterNodes = allVisibleNodes()
        val inputBounds = nodeBounds(targetInput)
        val sendBtn = afterNodes.firstOrNull { n ->
            val cls = n.className?.toString() ?: ""
            if (cls.contains("EditText", true)) return@firstOrNull false
            val b = nodeBounds(n)
            val lbl = normVi(nodeLabel(n))
            !b.isEmpty && b.left > w * 0.68f && b.top > h * 0.35f && (
                lbl == "gui" || lbl == "send" || lbl.contains("gui tin") || lbl.contains("send")
                )
        }

        val sent = if (sendBtn != null) {
            clickNodeOrTap(sendBtn)
        } else {
            val tapY = if (!inputBounds.isEmpty) inputBounds.exactCenterY() else h * 0.92f
            dispatchTap(w * 0.93f, tapY)
        }

        return if (sent) {
            SocialResult(true, "Em đã gửi tin nhắn Zalo \"$msg\" rồi nè!")
        } else {
            SocialResult(false, "Em đã gõ sẵn tin nhắn trên Zalo rồi, chủ nhân bấm nút Gửi giúp em nhé!")
        }
    }

    // ---------------- 5. AUTO COMMENT ON FACEBOOK, INSTAGRAM & TIKTOK ----------------

    private fun doCommentPost(requestedApp: String?, commentRaw: String): SocialResult {
        val comment = commentRaw.trim()
        if (comment.isEmpty()) return SocialResult(false, "Chủ nhân muốn bình luận nội dung gì nè?")

        val platform = detectSocialPlatform(requestedApp)
        if (platform == "unknown") {
            return SocialResult(false, "Chủ nhân đang chưa mở Facebook, Instagram hay TikTok á! Chủ nhân mở bài viết muốn bình luận rồi nói lại nhé.")
        }

        val w = screenWidth()
        val h = screenHeight()

        when (platform) {
            "facebook" -> {
                if (!launchPackageIfNeeded(listOf("com.facebook.katana", "com.facebook.lite"), 2400L)) {
                    return SocialResult(false, "Em chưa thấy ứng dụng Facebook trên máy ạ.")
                }
                val nodes = allVisibleNodes()
                // If comment box isn't open yet, tap the "Bình luận" / "Comment" button first!
                var commentBox = nodes.firstOrNull { n ->
                    val cls = n.className?.toString() ?: ""
                    val b = nodeBounds(n)
                    cls.contains("EditText", true) && b.top > h * 0.35f
                }
                if (commentBox == null) {
                    val cmtBtn = nodes.firstOrNull { n ->
                        val b = nodeBounds(n)
                        val lbl = normVi(nodeLabel(n))
                        !b.isEmpty && b.top in (h * 0.16f).toInt()..(h * 0.92f).toInt() &&
                            (lbl == "binh luan" || lbl == "comment" || lbl.startsWith("binh luan") || lbl.startsWith("comment") || lbl.contains("viet binh luan"))
                    }
                    if (cmtBtn != null) {
                        clickNodeOrTap(cmtBtn)
                        Thread.sleep(750)
                    }
                    val after = allVisibleNodes()
                    commentBox = after.firstOrNull { n ->
                        val cls = n.className?.toString() ?: ""
                        val b = nodeBounds(n)
                        cls.contains("EditText", true) && b.top > h * 0.30f
                    }
                }
                if (commentBox == null) {
                    return SocialResult(false, "Em chưa thấy ô viết bình luận trên Facebook, chủ nhân bấm mở phần bình luận bài viết giúp em nha!")
                }
                setNodeTextReliable(commentBox, comment)
                Thread.sleep(350)
                val postNodes = allVisibleNodes()
                val cb = nodeBounds(commentBox)
                val sendBtn = postNodes.firstOrNull { n ->
                    val cls = n.className?.toString() ?: ""
                    if (cls.contains("EditText", true)) return@firstOrNull false
                    val b = nodeBounds(n)
                    val lbl = normVi(nodeLabel(n))
                    !b.isEmpty && b.left > w * 0.68f && b.top > h * 0.30f &&
                        (lbl == "gui" || lbl == "send" || lbl == "dang" || lbl == "post" || lbl.contains("gui binh luan"))
                }
                val ok = if (sendBtn != null) clickNodeOrTap(sendBtn) else dispatchTap(w * 0.93f, if (!cb.isEmpty) cb.exactCenterY() else h * 0.90f)
                return SocialResult(ok, if (ok) "Em đã bình luận \"$comment\" trên Facebook cho chủ nhân rồi nè!" else "Em đã gõ bình luận sẵn rồi, chủ nhân bấm Gửi giúp em nhé!")
            }

            "instagram" -> {
                if (!launchPackageIfNeeded(listOf("com.instagram.android"), 2400L)) {
                    return SocialResult(false, "Em chưa thấy ứng dụng Instagram trên máy ạ.")
                }
                val nodes = allVisibleNodes()
                var commentBox = nodes.firstOrNull { n ->
                    val cls = n.className?.toString() ?: ""
                    val b = nodeBounds(n)
                    cls.contains("EditText", true) && b.top > h * 0.35f
                }
                if (commentBox == null) {
                    val cmtBtn = nodes.firstOrNull { n ->
                        val vid = n.viewIdResourceName?.lowercase() ?: ""
                        val lbl = normVi(nodeLabel(n))
                        val b = nodeBounds(n)
                        !b.isEmpty && b.top in (h * 0.14f).toInt()..(h * 0.92f).toInt() && (
                            vid.endsWith("row_feed_button_comment") || vid.endsWith("comment_button") ||
                                lbl == "binh luan" || lbl == "comment" || lbl.startsWith("binh luan ")
                            )
                    }
                    if (cmtBtn != null) {
                        clickNodeOrTap(cmtBtn)
                        Thread.sleep(750)
                    }
                    commentBox = allVisibleNodes().firstOrNull { n ->
                        val cls = n.className?.toString() ?: ""
                        val b = nodeBounds(n)
                        cls.contains("EditText", true) && b.top > h * 0.30f
                    }
                }
                if (commentBox == null) {
                    return SocialResult(false, "Em chưa thấy ô thêm bình luận trên Instagram lúc này ạ.")
                }
                setNodeTextReliable(commentBox, comment)
                Thread.sleep(350)
                val postBtn = allVisibleNodes().firstOrNull { n ->
                    val cls = n.className?.toString() ?: ""
                    if (cls.contains("EditText", true)) return@firstOrNull false
                    val b = nodeBounds(n)
                    val lbl = normVi(nodeLabel(n))
                    !b.isEmpty && b.left > w * 0.68f && b.top > h * 0.30f &&
                        (lbl == "dang" || lbl == "post" || lbl == "gui" || lbl == "send")
                }
                val cb = nodeBounds(commentBox)
                val ok = if (postBtn != null) clickNodeOrTap(postBtn) else dispatchTap(w * 0.91f, if (!cb.isEmpty) cb.exactCenterY() else h * 0.90f)
                return SocialResult(ok, if (ok) "Em đã đăng bình luận \"$comment\" trên Instagram cho chủ nhân rồi nè!" else "Em đã gõ sẵn bình luận trên Instagram, chủ nhân bấm Đăng giúp em nhé!")
            }

            "tiktok" -> {
                if (!launchPackageIfNeeded(listOf("com.zhiliaoapp.musically", "com.ss.android.ugc.trill"), 2400L)) {
                    return SocialResult(false, "Em chưa thấy ứng dụng TikTok trên máy ạ.")
                }
                val nodes = allVisibleNodes()
                var commentBox = nodes.firstOrNull { n ->
                    val cls = n.className?.toString() ?: ""
                    val b = nodeBounds(n)
                    cls.contains("EditText", true) && b.top > h * 0.35f
                }
                if (commentBox == null) {
                    val cmtBtn = nodes.firstOrNull { n ->
                        val b = nodeBounds(n)
                        val lbl = normVi(nodeLabel(n))
                        !b.isEmpty && b.left > w * 0.72f && b.top in (h * 0.25f).toInt()..(h * 0.88f).toInt() &&
                            (lbl.contains("binh luan") || lbl.contains("comment"))
                    }
                    if (cmtBtn != null) {
                        clickNodeOrTap(cmtBtn)
                        Thread.sleep(800)
                    }
                    // Tap "Thêm bình luận..." bar at bottom of TikTok comment sheet
                    val sheetNodes = allVisibleNodes()
                    val addBar = sheetNodes.firstOrNull { n ->
                        val b = nodeBounds(n)
                        val lbl = normVi(nodeLabel(n))
                        b.top > h * 0.75f && (lbl.contains("them binh luan") || lbl.contains("add comment") || n.className?.toString()?.contains("EditText", true) == true)
                    }
                    if (addBar != null) {
                        clickNodeOrTap(addBar)
                        Thread.sleep(450)
                    }
                    commentBox = allVisibleNodes().firstOrNull { n ->
                        val cls = n.className?.toString() ?: ""
                        val b = nodeBounds(n)
                        cls.contains("EditText", true) && b.top > h * 0.25f
                    }
                }
                if (commentBox == null) {
                    return SocialResult(false, "Em chưa thấy ô nhập bình luận trên TikTok lúc này ạ.")
                }
                setNodeTextReliable(commentBox, comment)
                Thread.sleep(350)
                val sendBtn = allVisibleNodes().firstOrNull { n ->
                    val cls = n.className?.toString() ?: ""
                    if (cls.contains("EditText", true)) return@firstOrNull false
                    val b = nodeBounds(n)
                    val lbl = normVi(nodeLabel(n))
                    !b.isEmpty && b.left > w * 0.72f && b.top > h * 0.25f &&
                        (lbl == "gui" || lbl == "send" || lbl == "dang" || lbl == "post" || lbl.contains("gui binh luan"))
                }
                val cb = nodeBounds(commentBox)
                val ok = if (sendBtn != null) clickNodeOrTap(sendBtn) else dispatchTap(w * 0.92f, if (!cb.isEmpty) cb.exactCenterY() else h * 0.88f)
                return SocialResult(ok, if (ok) "Em đã bình luận \"$comment\" trên video TikTok này rồi nè!" else "Em đã gõ sẵn bình luận trên TikTok rồi, chủ nhân bấm Gửi giúp em nhé!")
            }
        }
        return SocialResult(false, "Em chưa nhận diện được ứng dụng để bình luận ạ.")
    }

    /** Member helper with explicit AccessibilityService.TakeScreenshotCallback qualification for Kotlin 1.9! */
    private fun doCaptureScreenJpegBase64(): String? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        val latch = CountDownLatch(1)
        var b64: String? = null
        try {
            takeScreenshot(
                Display.DEFAULT_DISPLAY,
                mainExecutor,
                object : AccessibilityService.TakeScreenshotCallback {
                    override fun onSuccess(screenshot: AccessibilityService.ScreenshotResult) {
                        try {
                            val hw = Bitmap.wrapHardwareBuffer(screenshot.hardwareBuffer, screenshot.colorSpace)
                            if (hw != null) {
                                val sw = hw.copy(Bitmap.Config.ARGB_8888, false)
                                hw.recycle()
                                if (sw != null) {
                                    b64 = compressBitmapToBase64(sw, 1024, 74)
                                    sw.recycle()
                                }
                            }
                        } catch (_: Exception) {
                        } finally {
                            try { screenshot.hardwareBuffer.close() } catch (_: Exception) {}
                            latch.countDown()
                        }
                    }

                    override fun onFailure(errorCode: Int) {
                        latch.countDown()
                    }
                }
            )
            latch.await(4500, TimeUnit.MILLISECONDS)
        } catch (_: Exception) {}
        return b64
    }

    private fun doExtractScreenShareableContent(): Pair<String, String> {
        val fg = getCurrentForegroundPackage().lowercase()
        val nodes = allVisibleNodes()
        val h = screenHeight()

        // 1. Browser URL bar (Chrome, Edge, Cốc Cốc, Firefox, Brave, Samsung Internet)
        for (n in nodes) {
            val vid = n.viewIdResourceName?.lowercase() ?: ""
            val txt = n.text?.toString()?.trim() ?: ""
            if (txt.isEmpty()) continue
            if (vid.contains("url_bar") || vid.contains("address") || vid.contains("omnibox") || vid.contains("location_bar")) {
                val url = if (txt.startsWith("http://") || txt.startsWith("https://")) txt
                else if (txt.contains(".") && !txt.contains(" ")) "https://$txt" else ""
                if (url.isNotEmpty()) return Pair("url", url)
            }
        }
        // Any explicit https:// URL visible near top of screen
        for (n in nodes) {
            val txt = n.text?.toString()?.trim() ?: ""
            if (txt.startsWith("https://") || txt.startsWith("http://")) {
                return Pair("url", txt.split(Regex("\\s+")).first())
            }
        }

        // 2. YouTube app: grab the visible video title below the player!
        if (fg.contains("youtube")) {
            val ytTitle = nodes.mapNotNull { n ->
                val b = nodeBounds(n)
                val txt = n.text?.toString()?.trim() ?: ""
                if (txt.length in 6..140 && b.top in (h * 0.22f).toInt()..(h * 0.62f).toInt() &&
                    !txt.contains("lượt xem", true) && !txt.contains("views", true) &&
                    !txt.contains("đăng ký", true) && !txt.contains("subscribe", true)
                ) txt else null
            }.maxByOrNull { it.length }
            if (!ytTitle.isNullOrEmpty()) return Pair("youtube", ytTitle)
        }

        // 3. TikTok / Facebook / Other apps: grab largest meaningful text headline on screen!
        val headline = nodes.mapNotNull { n ->
            val txt = n.text?.toString()?.trim() ?: ""
            if (txt.length in 8..130 && !txt.startsWith("http")) txt else null
        }.maxByOrNull { it.length }
        if (!headline.isNullOrEmpty()) {
            return if (fg.contains("tiktok") || fg.contains("musically") || fg.contains("trill")) {
                Pair("tiktok", headline)
            } else {
                Pair("search", headline)
            }
        }
        return Pair("", "")
    }
}
