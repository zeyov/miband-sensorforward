package com.sensorforward.gesture.overlay

import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import com.sensorforward.gesture.MainActivity
import com.sensorforward.gesture.model.GestureModelConfig
import kotlin.math.roundToInt

/**
 * "Dynamic-island"-style floating capsule (black pill, top center) shown while
 * gesture control is running. Requires the user to grant "display over other
 * apps"; when not granted the foreground notification capsule is still used.
 */
class OverlayCapsule(private val context: Context) {
    private val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private var root: LinearLayout? = null
    private var dot: View? = null
    private var title: TextView? = null
    private var subtitle: TextView? = null
    private var currentColor: Int = Color.WHITE

    private fun dp(v: Int): Int = (v * context.resources.displayMetrics.density).roundToInt()

    fun canShow(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.M || Settings.canDrawOverlays(context)

    fun isShowing(): Boolean = root != null

    fun show() {
        if (root != null || !canShow()) return
        try {
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(14), dp(8), dp(16), dp(8))
                background = GradientDrawable().apply {
                    cornerRadius = dp(28).toFloat()
                    setColor(Color.parseColor("#F20A0A0C"))
                    setStroke(dp(1), Color.parseColor("#55FFFFFF"))
                }
                elevation = dp(12).toFloat()
                setOnClickListener {
                    context.startActivity(Intent(context, MainActivity::class.java).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                    })
                }
            }
            dot = View(context).apply {
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(currentColor)
                }
                layoutParams = LinearLayout.LayoutParams(dp(8), dp(8)).apply { marginEnd = dp(8) }
            }
            title = TextView(context).apply {
                text = "手势待机"
                setTextColor(Color.WHITE)
                textSize = 13f
                typeface = Typeface.create("sans-serif", Typeface.BOLD)
            }
            subtitle = TextView(context).apply {
                text = ""
                setTextColor(Color.parseColor("#B3FFFFFF"))
                textSize = 11f
                setPadding(dp(8), 0, 0, 0)
            }
            row.addView(dot); row.addView(title); row.addView(subtitle)
            val y = statusBarHeight() + dp(8)
            val params = WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
                    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                else @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_PHONE,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT,
            ).apply {
                gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
                this.y = y
            }
            wm.addView(row, params)
            root = row
        } catch (_: Exception) {
            root = null
        }
    }

    private fun statusBarHeight(): Int {
        val id = context.resources.getIdentifier("status_bar_height", "dimen", "android")
        return if (id > 0) context.resources.getDimensionPixelSize(id) else dp(24)
    }

    fun update(label: String?, confidence: Float, actionText: String?, config: GestureModelConfig?, backend: String, pulse: Boolean = false) {
        val t = title ?: return
        val cls = label ?: "待机"
        t.text = cls
        val color = if (label != null && config != null) config.colorFor(label) else Color.parseColor("#9CA3AF")
        currentColor = color
        dot?.background?.mutate()?.let { d ->
            (d as GradientDrawable).setColor(color)
        }
        subtitle?.text = when {
            actionText != null -> "→ $actionText"
            !label.isNullOrEmpty() && label != config?.defaultClass -> "${(confidence * 100).roundToInt()}%"
            else -> backend
        }
        if (pulse) {
            root?.animate()?.scaleX(1.07f)?.scaleY(1.07f)?.setDuration(110)?.withEndAction {
                root?.animate()?.scaleX(1f)?.scaleY(1f)?.setDuration(180)?.start()
            }?.start()
        }
    }

    fun hide() {
        val r = root ?: return
        root = null; dot = null; title = null; subtitle = null
        try { wm.removeView(r) } catch (_: Exception) {}
    }
}
