package com.example.callrecorder

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.telephony.TelephonyManager
import androidx.core.content.ContextCompat

class CallStateReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        val svc = CallMonitorService.instance ?: run {
            // Сервис должен быть запущен из MainActivity / BootReceiver и жить постоянно.
            // На Android 12+ старт FGS из фона запрещён, поэтому здесь не стартуем, только игнорим.
            return
        }
        when (intent.action) {
            "android.intent.action.PHONE_STATE" -> {
                val state = intent.getStringExtra(TelephonyManager.EXTRA_STATE) ?: return
                var number = intent.getStringExtra(TelephonyManager.EXTRA_INCOMING_NUMBER) ?: ""
                val subId = pickSubId(intent)
                val dir = when (state) {
                    TelephonyManager.EXTRA_STATE_RINGING -> "in"
                    TelephonyManager.EXTRA_STATE_OFFHOOK -> svc.let { "call" }
                    else -> "unknown"
                }
                // На 13-м номер в OFFHOOK часто пустой — сервис доберёт из CallLog при необходимости.
                // Здесь просто пробрасываем то, что есть.
                val fwd = Intent(ctx, CallMonitorService::class.java).apply {
                    action = CallMonitorService.ACTION_CALL_EVENT
                    putExtra(CallMonitorService.EXTRA_STATE, mapState(state))
                    putExtra(CallMonitorService.EXTRA_NUMBER, number)
                    putExtra(CallMonitorService.EXTRA_SUB, subId)
                    putExtra(CallMonitorService.EXTRA_DIR, dir)
                }
                ctx.startService(fwd)
            }
            "android.intent.action.NEW_OUTGOING_CALL" -> {
                val number = intent.getStringExtra(Intent.EXTRA_PHONE_NUMBER) ?: ""
                val subId = pickSubId(intent)
                val fwd = Intent(ctx, CallMonitorService::class.java).apply {
                    action = CallMonitorService.ACTION_CALL_EVENT
                    putExtra(CallMonitorService.EXTRA_STATE, "OFFHOOK")
                    putExtra(CallMonitorService.EXTRA_NUMBER, number)
                    putExtra(CallMonitorService.EXTRA_SUB, subId)
                    putExtra(CallMonitorService.EXTRA_DIR, "out")
                }
                ctx.startService(fwd)
            }
        }
    }

    private fun mapState(s: String): String = when (s) {
        TelephonyManager.EXTRA_STATE_RINGING -> "RINGING"
        TelephonyManager.EXTRA_STATE_OFFHOOK -> "OFFHOOK"
        else -> "IDLE"
    }

    private fun pickSubId(intent: Intent): Int {
        // Разные прошивки кладут по-разному
        var id = intent.getIntExtra("subscription", -1)
        if (id == -1) id = intent.getIntExtra("android.telecom.extra.SUBSCRIPTION_ID", -1)
        if (id == -1 && Build.VERSION.SDK_INT >= 22) {
            id = intent.getIntExtra("android.telephony.extra.SUBSCRIPTION_ID", -1)
        }
        return id
    }
}
