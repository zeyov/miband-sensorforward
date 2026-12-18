package com.sensorforward.gesture.ui

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.core.content.ContextCompat
import com.sensorforward.gesture.actions.GestureAccessibilityService
import com.sensorforward.gesture.notification.HyperOsIsland

object Permissions {
    fun notificationsGranted(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < 33) return true
        return ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
    }

    // ---------------- Accessibility ----------------

    /** Service switch is on in system settings. */
    fun accessibilityEnabled(context: Context): Boolean = GestureAccessibilityService.isEnabled(context)

    /** System actually bound our accessibility service in this process. */
    fun accessibilityConnected(context: Context): Boolean = GestureAccessibilityService.isConnected()

    /**
     * Ready to execute mapped system actions. Execution only depends on the system
     * having bound our accessibility service (the instance is cleared on unbind/destroy).
     * When the switch is on in settings but the service is not bound (stale after process
     * restart / revoked by security center), this is false and the UI keeps showing the
     * accessibility button so the user can re-toggle it.
     */
    fun accessibilityReady(context: Context): Boolean = accessibilityConnected(context)

    fun accessibilityNeedsReconnect(context: Context): Boolean =
        accessibilityEnabled(context) && !accessibilityConnected(context)

    fun openAccessibilitySettings(context: Context) {
        try {
            context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (_: Exception) {
        }
    }

    // ---------------- HyperOS native island / focus notification ----------------

    fun islandCapability(context: Context): HyperOsIsland.Capability = HyperOsIsland.capability(context)

    fun islandReady(context: Context): Boolean = HyperOsIsland.capability(context).nativeIslandReady

    fun islandApplicable(context: Context): Boolean = HyperOsIsland.capability(context).islandApplicable

    fun islandStatusText(context: Context): String = HyperOsIsland.statusText(HyperOsIsland.capability(context))

    /**
     * Opens the closest system page for focus notification / Super Island / Live Updates:
     * Android 16+ promotion settings -> app notification settings -> app details.
     */
    fun openIslandSettings(context: Context) {
        val pkg = context.packageName
        val candidates = ArrayList<Intent>()
        if (Build.VERSION.SDK_INT >= 36) {
            candidates.add(
                Intent(Settings.ACTION_APP_NOTIFICATION_PROMOTION_SETTINGS)
                    .putExtra(Settings.EXTRA_APP_PACKAGE, pkg)
            )
        }
        candidates.add(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, pkg))
        candidates.add(
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$pkg"))
        )
        for (intent in candidates) {
            try {
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                if (intent.resolveActivity(context.packageManager) != null) {
                    context.startActivity(intent)
                    return
                }
            } catch (_: Exception) {
            }
        }
    }

    // ---------------- Battery ----------------

    fun batteryIgnored(context: Context): Boolean {
        return try {
            val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
            pm.isIgnoringBatteryOptimizations(context.packageName)
        } catch (_: Exception) {
            false
        }
    }

    fun requestIgnoreBattery(context: Context) {
        try {
            val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:${context.packageName}"))
            context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (_: Exception) {
            try {
                context.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            } catch (_: Exception) {
            }
        }
    }

    fun openAppSettings(context: Context) {
        try {
            context.startActivity(
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}"))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        } catch (_: Exception) {
        }
    }
}
