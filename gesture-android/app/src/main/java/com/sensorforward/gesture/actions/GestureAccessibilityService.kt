package com.sensorforward.gesture.actions

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ComponentName
import android.content.Context
import android.graphics.Path
import android.os.Build
import android.provider.Settings
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo

/**
 * Performs mapped system operations (back/home/recents/scroll/tap/lock/screenshot).
 * Only runs when the user explicitly enables it in system accessibility settings;
 * it never reads screen content.
 */
class GestureAccessibilityService : AccessibilityService() {
    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit
    override fun onInterrupt() = Unit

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
        @Volatile
        var instance: GestureAccessibilityService? = null

        fun isEnabled(context: Context): Boolean {
            if (instance != null) return true
            return try {
                val expected = ComponentName(context, GestureAccessibilityService::class.java)
                val enabled = Settings.Secure.getString(
                    context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
                ) ?: return false
                enabled.split(':').any {
                    val cn = ComponentName.unflattenFromString(it)
                    cn == expected
                }
            } catch (_: Exception) { false }
        }
    }
}
