package com.nexora.mipu

import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.accessibility.AccessibilityEvent
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Lightweight AccessibilityService giving Mipu AI guaranteed hands-free background app launching
 * (immune to Android 13-15 / Realme UI / Xiaomi HyperOS background activity launch blocks)
 * plus instant hands-free global actions (Home, Back, Recents, Screenshot, Lock Screen).
 */
class MipuAutoOpenService : AccessibilityService() {

    companion object {
        @Volatile private var instance: MipuAutoOpenService? = null
        private val mainHandler = Handler(Looper.getMainLooper())

        fun isRunning(): Boolean = instance != null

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
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        MipuStateBus.log("✅ Đã bật Dịch vụ Mở App Tự Động Mipu — mở mọi app từ nền không cần chạm!")
        MipuStateBus.notifyChanged()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // No screen reading or logging needed — strictly used for hands-free launching & global actions.
    }

    override fun onInterrupt() {}

    override fun onDestroy() {
        instance = null
        MipuStateBus.notifyChanged()
        super.onDestroy()
    }
}
