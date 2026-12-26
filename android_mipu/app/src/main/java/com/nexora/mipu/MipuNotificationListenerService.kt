package com.nexora.mipu

import android.app.Notification
import android.app.PendingIntent
import android.app.RemoteInput
import android.content.Intent
import android.os.Bundle
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import androidx.core.content.ContextCompat

/**
 * Real-Time Incoming Message Listener for Zalo, Messenger & SMS (Works even while driving or screen OFF!).
 * - Detects incoming messages, deduplicates noise, and routes to MipuBackgroundService to read aloud.
 * - Captures Android's native RemoteInput PendingIntent so Mipu can reply silently in the background
 *   straight from voice without even unlocking the screen!
 */
class MipuNotificationListenerService : NotificationListenerService() {

    data class IncomingMsg(
        val appName: String, // "Messenger" | "Zalo" | "SMS"
        val packageName: String,
        val sender: String,
        val text: String,
        val timestampMs: Long,
        val replyAction: PendingIntent?,
        val remoteInput: RemoteInput?
    )

    companion object {
        @Volatile private var instance: MipuNotificationListenerService? = null
        @Volatile var latestIncoming: IncomingMsg? = null
        @Volatile private var lastDedupKey: String = ""
        @Volatile private var lastDedupTime: Long = 0L

        private val WATCHED_APPS = mapOf(
            "com.facebook.orca" to "Messenger",
            "com.facebook.mlite" to "Messenger",
            "com.zing.zalo" to "Zalo",
            "com.google.android.apps.messaging" to "SMS",
            "com.android.mms" to "SMS",
            "com.samsung.android.messaging" to "SMS",
            "com.coloros.mms" to "SMS",
            "com.oplus.mms" to "SMS",
            "com.miui.mms" to "SMS"
        )

        fun isConnected(): Boolean = instance != null

        /** Send a direct background reply via Android Notification RemoteInput (works even with screen locked!). */
        fun replyToLatestDirect(replyText: String): Pair<Boolean, String> {
            val svc = instance
            val msg = latestIncoming ?: return Pair(false, "Hiện chưa có tin nhắn đến nào gần đây để trả lời ạ.")
            if (svc != null && msg.replyAction != null && msg.remoteInput != null) {
                return try {
                    val fillIn = Intent()
                    val bundle = Bundle().apply {
                        putCharSequence(msg.remoteInput.resultKey, replyText)
                    }
                    RemoteInput.addResultsToIntent(arrayOf(msg.remoteInput), fillIn, bundle)
                    msg.replyAction.send(svc, 0, fillIn)
                    Pair(true, "Em đã gửi tin nhắn trả lời \"${replyText}\" cho ${msg.sender} trên ${msg.appName} rồi nè!")
                } catch (_: Exception) {
                    fallbackReplyViaAccessibility(msg, replyText)
                }
            }
            return fallbackReplyViaAccessibility(msg, replyText)
        }

        private fun fallbackReplyViaAccessibility(msg: IncomingMsg, replyText: String): Pair<Boolean, String> {
            return when (msg.appName) {
                "Messenger" -> {
                    val res = MipuAutoOpenService.openMessengerAndSend(msg.sender, replyText)
                    Pair(res.ok, res.message)
                }
                "Zalo" -> {
                    val res = MipuAutoOpenService.openZaloAndSend(msg.sender, replyText)
                    Pair(res.ok, res.message)
                }
                else -> Pair(false, "Tin nhắn SMS này không hỗ trợ trả lời nhanh nền, chủ nhân mở ứng dụng Tin nhắn giúp em nhé!")
            }
        }
    }

    override fun onListenerConnected() {
        super.onListenerConnected()
        instance = this
        MipuStateBus.log("🔔 Đã bật quyền Tự Đọc & Trả Lời Tin Nhắn (Zalo • Messenger • SMS)!")
        MipuStateBus.notifyChanged()
    }

    override fun onListenerDisconnected() {
        instance = null
        MipuStateBus.notifyChanged()
        super.onListenerDisconnected()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        if (sbn == null) return
        val pkg = sbn.packageName ?: return
        val appName = WATCHED_APPS[pkg] ?: return
        val notif = sbn.notification ?: return

        // Skip group summaries, ongoing calls/chat-heads, and empty system notices
        if ((notif.flags and Notification.FLAG_GROUP_SUMMARY) != 0) return
        if ((notif.flags and Notification.FLAG_ONGOING_EVENT) != 0) return

        val extras = notif.extras ?: return
        val rawTitle = (extras.getCharSequence(Notification.EXTRA_CONVERSATION_TITLE)
            ?: extras.getCharSequence(Notification.EXTRA_TITLE))?.toString()?.trim() ?: ""
        val rawText = (extras.getCharSequence(Notification.EXTRA_BIG_TEXT)
            ?: extras.getCharSequence(Notification.EXTRA_TEXT))?.toString()?.trim() ?: ""

        if (rawTitle.isEmpty() || rawText.isEmpty()) return
        val lowTxt = rawText.lowercase()
        // Ignore generic system notifications ("2 tin nhắn mới", "Đang gọi...", "Chat heads active")
        if (lowTxt.contains("bong bóng") || lowTxt.contains("chat head") || lowTxt.contains("đang hoạt động") ||
            lowTxt.contains("đang chạy") || lowTxt.matches(Regex("^\\d+\\s+(?:tin\\s+nhắn|messages?).*$"))
        ) return

        val now = System.currentTimeMillis()
        val dedupKey = "$pkg|$rawTitle|$rawText"
        if (dedupKey == lastDedupKey && (now - lastDedupTime) < 8000L) return
        lastDedupKey = dedupKey
        lastDedupTime = now

        // Extract inline direct-reply PendingIntent + RemoteInput if the app provides one!
        var replyPi: PendingIntent? = null
        var replyInput: RemoteInput? = null
        notif.actions?.forEach { act ->
            val inputs = act.remoteInputs
            if (!inputs.isNullOrEmpty() && replyPi == null) {
                replyPi = act.actionIntent
                replyInput = inputs[0]
            }
        }

        val incoming = IncomingMsg(
            appName = appName,
            packageName = pkg,
            sender = rawTitle.take(40),
            text = rawText.take(220),
            timestampMs = now,
            replyAction = replyPi,
            remoteInput = replyInput
        )
        latestIncoming = incoming
        MipuStateBus.lastIncomingSummary = "💬 [$appName] ${incoming.sender}: ${incoming.text}"
        MipuStateBus.log("📩 Tin nhắn mới ($appName) từ ${incoming.sender}: ${incoming.text}")

        if (!MipuStateBus.autoReadMessagesEnabled || !MipuStateBus.isRunning || MipuStateBus.isAlarmActive) return

        // Route into MipuBackgroundService so Mipu speaks it aloud & asks if user wants to reply!
        val svcIntent = Intent(this, MipuBackgroundService::class.java).apply {
            action = MipuBackgroundService.ACTION_INCOMING_MESSAGE
            putExtra("msg_app", incoming.appName)
            putExtra("msg_sender", incoming.sender)
            putExtra("msg_text", incoming.text)
        }
        try {
            ContextCompat.startForegroundService(this, svcIntent)
        } catch (_: Exception) {
            try { startService(svcIntent) } catch (_: Exception) {}
        }
    }
}
