package com.sensorforward.gesture.actions

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.accessibilityservice.GestureDescription
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Path
import android.os.Build
import android.provider.Settings
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityManager

/**
 * Performs mapped system operations (back/home/recents/scroll/tap/lock/screenshot).
 * Only runs when the user explicitly enables it in system accessibility settings;
 * it never reads screen content.
 *
 * The service instance is registered as early as [onCreate] (not only in
 * [onServiceConnected]) because some Android 15/16 builds rebind the process without a
 * fresh `onServiceConnected` callback; relying on that callback alone left [instance]
 * null while the system still listed the service as enabled, so every mapped system
 * action silently failed.
 */
class GestureAccessibilityService : AccessibilityService() {
    override fun onCreate() {
        super.onCreate()
        instance = this
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        Log.i(TAG, "accessibility service connected")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit
    override fun onInterrupt() = Unit

    override fun onUnbind(intent: Intent?): Boolean {
        if (instance === this) instance = null
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        super.onDestroy()
    }

    private fun swipe(fromYFraction: Float, toYFraction: Float): Boolean {
        val dm = resources.displayMetrics
        val x = dm.widthPixels / 2f
        val y0 = dm.heightPixels * fromYFraction
        val y1 = dm.heightPixels * toYFraction
        val path = Path().apply {
            moveTo(x, y0)
            lineTo(x, y1)
        }
        val stroke = GestureDescription.StrokeDescription(path, 0L, 240L)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        return dispatchGesture(gesture, null, null)
    }

    private fun tapCenter(): Boolean {
        val dm = resources.displayMetrics
        val x = dm.widthPixels / 2f
        val y = dm.heightPixels / 2f
        val path = Path().apply { moveTo(x, y) }
        val stroke = GestureDescription.StrokeDescription(path, 0L, 60L)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        return dispatchGesture(gesture, null, null)
    }

    fun execute(action: PhoneAction): Boolean {
        return when (action) {
            PhoneAction.BACK -> performGlobalAction(GLOBAL_ACTION_BACK)
            PhoneAction.HOME -> performGlobalAction(GLOBAL_ACTION_HOME)
            PhoneAction.RECENTS -> performGlobalAction(GLOBAL_ACTION_RECENTS)
            PhoneAction.NOTIFICATIONS -> performGlobalAction(GLOBAL_ACTION_NOTIFICATIONS)
            PhoneAction.LOCK_SCREEN -> if (Build.VERSION.SDK_INT >= 28) performGlobalAction(GLOBAL_ACTION_LOCK_SCREEN) else false
            PhoneAction.SCROLL_UP -> swipe(0.68f, 0.32f)
            PhoneAction.SCROLL_DOWN -> swipe(0.35f, 0.70f)
            PhoneAction.CLICK_CENTER -> tapCenter()
            PhoneAction.SCREENSHOT -> if (Build.VERSION.SDK_INT >= 34) performGlobalAction(GLOBAL_ACTION_TAKE_SCREENSHOT) else false
            else -> false
        }
    }

    companion object {
        private const val TAG = "GestureA11y"

        @Volatile
        var instance: GestureAccessibilityService? = null
            private set

        /** True while the system has bound our accessibility service in this process. */
        fun isConnected(): Boolean = instance != null

        /**
         * Whether the service is turned on in system settings. Uses AccessibilityManager
         * (reliable on Android 16+, where the secure-settings string is no longer a
         * trustworthy source) and falls back to ENABLED_ACCESSIBILITY_SERVICES.
         */
        fun isEnabled(context: Context): Boolean {
            val expected = ComponentName(context, GestureAccessibilityService::class.java)
            try {
                val am = context.getSystemService(Context.ACCESSIBILITY_SERVICE) as? AccessibilityManager
                val enabled = am?.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)
                if (enabled != null) {
                    for (info in enabled) {
                        val si = info.resolveInfo?.serviceInfo ?: continue
                        if (si.packageName == expected.packageName && si.name == expected.className) return true
                    }
                }
            } catch (_: Throwable) {
            }
            return isListedInSettings(context, expected)
        }

        private fun isListedInSettings(context: Context, expected: ComponentName): Boolean {
            return try {
                val enabled = Settings.Secure.getString(
                    context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
                ) ?: return false
                enabled.split(':').any { ComponentName.unflattenFromString(it) == expected }
            } catch (_: Throwable) {
                false
            }
        }
    }
}
