package com.nexora.mipu

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat

/**
 * Receives exact AlarmManager triggers, alarm notification swipe-dismissals,
 * and explicit "Tôi dậy rồi / Tắt báo thức" notification actions — routing them straight into MipuBackgroundService!
 */
class MipuAlarmReceiver : BroadcastReceiver() {

    companion object {
        const val ACTION_ALARM_FIRED = "com.nexora.mipu.ALARM_FIRED"
        const val ACTION_NOTIF_DISMISSED = "com.nexora.mipu.ALARM_NOTIF_DISMISSED"
        const val ACTION_STOP_ALARM_AWAKE = "com.nexora.mipu.ALARM_STOP_AWAKE"
        const val EXTRA_LABEL = "alarm_label"
    }

    override fun onReceive(context: Context, intent: Intent?) {
        val act = intent?.action ?: return
        val svcIntent = Intent(context, MipuBackgroundService::class.java).apply {
            when (act) {
                ACTION_ALARM_FIRED -> {
                    action = MipuBackgroundService.ACTION_ALARM_TRIGGER
                    putExtra(EXTRA_LABEL, intent.getStringExtra(EXTRA_LABEL) ?: "")
                }
                ACTION_NOTIF_DISMISSED -> {
                    action = MipuBackgroundService.ACTION_ALARM_NOTIF_DISMISSED
                }
                ACTION_STOP_ALARM_AWAKE -> {
                    action = MipuBackgroundService.ACTION_ALARM_STOP_AWAKE
                }
                else -> return
            }
        }
        try {
            ContextCompat.startForegroundService(context, svcIntent)
        } catch (_: Exception) {
            try { context.startService(svcIntent) } catch (_: Exception) {}
        }
    }
}
