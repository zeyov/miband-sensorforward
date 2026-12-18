package com.sensorforward.gesture.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.sensorforward.gesture.AppPrefs

/** Restores armed gesture control after reboot/app update if the user left it enabled. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (!AppPrefs.isServiceEnabled(context)) return
        try {
            GestureControlService.arm(context)
        } catch (_: Exception) {
        }
    }
}
