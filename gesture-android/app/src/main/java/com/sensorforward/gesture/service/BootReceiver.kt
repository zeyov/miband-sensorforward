package com.sensorforward.gesture.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.sensorforward.gesture.AppPrefs

/** Restarts gesture control after reboot/app update if the user left it enabled. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (!AppPrefs.isServiceEnabled(context)) return
        try {
            val svc = Intent(context, GestureControlService::class.java).setAction(GestureControlService.ACTION_START)
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                context.startForegroundService(svc)
            } else {
                context.startService(svc)
            }
        } catch (_: Exception) {
        }
    }
}
