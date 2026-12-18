package com.sensorforward.gesture.notification

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import androidx.core.app.NotificationCompat
import com.sensorforward.gesture.MainActivity
import com.sensorforward.gesture.R
import com.sensorforward.gesture.service.GestureControlService

/**
 * Builds the single ongoing notification of the foreground service.
 *
 * No custom RemoteViews / fake capsule layout is used: while gesture control is live the
 * notification carries the native Xiaomi HyperOS focus notification / Super Island params
 * (`miui.focus.param`, official protocol) and the Android 16+ Live Updates request, so the
 * status bar island is rendered by SystemUI itself. On unsupported systems it degrades to
 * a standard Android notification.
 */
object NotificationHelper {
    const val CHANNEL_ID = "gesture_control_running"
    const val NOTIFICATION_ID = 1001

    fun ensureChannel(context: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (nm.getNotificationChannel(CHANNEL_ID) == null) {
                val ch = NotificationChannel(
                    CHANNEL_ID,
                    context.getString(R.string.notification_channel_name),
                    NotificationManager.IMPORTANCE_LOW,
                ).apply {
                    description = context.getString(R.string.notification_channel_desc)
                    setShowBadge(false)
                    enableLights(false)
                    enableVibration(false)
                    setSound(null, null)
                    lockscreenVisibility = Notification.VISIBILITY_PUBLIC
                }
                nm.createNotificationChannel(ch)
            }
        }
    }

    /**
     * @param live true while gesture control is armed: attach native island / focus
     *             notification params and the Android 16+ promoted-ongoing request.
     *             false for the idle relay notification (plain standard notification).
     */
    fun build(
        context: Context,
        content: HyperOsIsland.Content,
        live: Boolean,
        capability: HyperOsIsland.Capability = HyperOsIsland.capability(context),
    ): Notification {
        ensureChannel(context)
        val open = PendingIntent.getActivity(
            context, 0, Intent(context, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            }, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val stop = PendingIntent.getService(
            context, 1, Intent(context, GestureControlService::class.java).setAction(GestureControlService.ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val builder = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_gesture)
            .setContentTitle(context.getString(R.string.app_name) + " · " + content.title)
            .setContentText(content.detail)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setContentIntent(open)
            .addAction(0, "停止", stop)

        if (live) {
            // Native HyperOS focus notification / Super Island params (only when the
            // system supports it and the focus notification permission is granted).
            HyperOsIsland.buildExtras(context, content, capability)?.let { builder.addExtras(it) }

            // Android 16+ AOSP Live Updates: the platform decides promotion based on
            // POST_PROMOTED_NOTIFICATIONS / user settings; without permission it is ignored.
            if (Build.VERSION.SDK_INT >= 36) {
                val extras = Bundle()
                extras.putBoolean(Notification.EXTRA_REQUEST_PROMOTED_ONGOING, true)
                extras.putString(HyperOsIsland.EXTRA_SHORT_CRITICAL_TEXT, content.title.take(8))
                builder.addExtras(extras)
            }
        }
        return builder.build()
    }
}
