package com.nexora.mipu

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat

/**
 * Automatically restores saved Mipu alarms and restarts Mipu 24/7 background service
 * after phone/tablet reboot (Realme C53 & Xiaomi Redmi Pad 2 9.7).
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action == Intent.ACTION_BOOT_COMPLETED ||
            action == Intent.ACTION_LOCKED_BOOT_COMPLETED ||
            action == Intent.ACTION_MY_PACKAGE_REPLACED ||
            action == "android.intent.action.QUICKBOOT_POWERON"
        ) {
            try {
                MipuAlarmManager(context).rescheduleSavedAlarmIfFuture()
            } catch (_: Exception) {}

            val prefs = context.getSharedPreferences(MipuBackgroundService.PREFS_NAME, Context.MODE_PRIVATE)
            if (prefs.getBoolean(MipuBackgroundService.KEY_AUTOSTART, true)) {
                try {
                    val svc = Intent(context, MipuBackgroundService::class.java).apply {
                        this.action = MipuBackgroundService.ACTION_START
                    }
                    ContextCompat.startForegroundService(context, svc)
                } catch (_: Exception) {}
            }
        }
    }
}
