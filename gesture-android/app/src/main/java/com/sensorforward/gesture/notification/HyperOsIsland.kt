package com.sensorforward.gesture.notification

import android.app.NotificationManager
import android.content.Context
import android.graphics.drawable.Icon
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import com.sensorforward.gesture.R
import org.json.JSONObject

/**
 * Native Xiaomi HyperOS "Super Island" / focus notification integration
 * (official Xiaomi HyperOS developer protocol, `miui.focus.param`).
 *
 * Reference: https://dev.mi.com/xiaomihyperos/documentation/detail?pId=2131
 *
 *  - HyperOS 2: focus notification card in the shade / status bar (param_v2, protocol 1).
 *  - HyperOS 3: + `param_island` rendered by SystemUI as the native Super Island
 *    (summary pill = small island, expanded = big island).
 *  - Android 16+: the same foreground notification additionally requests the AOSP
 *    promoted "Live Updates" treatment (short critical text chip) when allowed.
 *
 * The system only renders the island when the app has focus-notification permission
 * (`canShowFocus`), the notification permission is granted and the OS reports island
 * support; otherwise the notification stays a normal Android notification.
 */
object HyperOsIsland {
    const val PIC_KEY = "miui.focus.pic_app"
    const val FOCUS_PARAM_KEY = "miui.focus.param"
    const val FOCUS_PICS_KEY = "miui.focus.pics"

    /** Platform extra keys for Android 16+ promoted ongoing notifications (Live Updates). */
    const val EXTRA_SHORT_CRITICAL_TEXT = "android.shortCriticalText"

    private const val FOCUS_PROVIDER = "content://miui.statusbar.notification.public"
    private const val KEY_PROTOCOL = "notification_focus_protocol"
    private const val PROP_ISLAND = "persist.sys.feature.island"
    private const val BUSINESS = "gesture_control"

    /**
     * Visual state pushed into the native island / focus card.
     * Kept short on purpose: the island recommends <= 4 CJK characters per text slot.
     */
    data class Content(
        /** Main short text, e.g. "手势待机", "顺时针", "上下晃动". */
        val title: String,
        /** Secondary line for the notification card, e.g. "92% · 高通 NPU". */
        val detail: String,
        /** Short trailing text in the big island, e.g. "NPU", "92%", "→ 返回". */
        val tail: String,
        /** Title color (#RRGGBB), usually the recognized gesture's pastel color. */
        val colorHex: String = DEFAULT_COLOR,
        /** Ask SystemUI to auto-expand the island for this update (fired gesture). */
        val expand: Boolean = false,
    ) {
        companion object {
            const val DEFAULT_COLOR = "#9CA3AF"
        }
    }

    data class Capability(
        /** `Settings.System.notification_focus_protocol`: 0 none, 1 OS1, 2 OS2, 3 OS3+. */
        val protocolVersion: Int,
        /** `persist.sys.feature.island`: SystemUI island feature enabled. */
        val islandSupported: Boolean,
        /** App has focus-notification permission (`canShowFocus`). */
        val focusPermission: Boolean,
        val notificationsEnabled: Boolean,
        /** Android 16+ user/system allows promoted ongoing (Live Update) notifications. */
        val liveUpdateAllowed: Boolean,
    ) {
        val isHyperOs: Boolean get() = protocolVersion > 0 || islandSupported
        /** System understands `miui.focus.param` v2 focus notifications. */
        val supportsFocus: Boolean get() = protocolVersion >= 2
        /** System renders the native Super Island (`param_island`). */
        val supportsIsland: Boolean get() = protocolVersion >= 3 && islandSupported
        /** Focus notification / Super Island is usable right now. */
        val focusIslandReady: Boolean get() = supportsIsland && focusPermission && notificationsEnabled
        /** AOSP Live Updates chip is usable right now. */
        val liveUpdateReady: Boolean get() = liveUpdateAllowed && notificationsEnabled
        /**
         * Some native system-surface treatment (Super Island, focus notification or
         * Android Live Updates chip) is available for our ongoing gesture notification.
         */
        val nativeIslandReady: Boolean get() = focusIslandReady || liveUpdateReady
        /** Worth showing a "island" permission/fix button in the UI. */
        val islandApplicable: Boolean
            get() = supportsIsland || protocolVersion == 2 || Build.VERSION.SDK_INT >= 36
    }

    fun protocolVersion(context: Context): Int = runCatching {
        Settings.System.getInt(context.contentResolver, KEY_PROTOCOL, 0)
    }.getOrDefault(0)

    fun isIslandSupported(): Boolean = runCatching {
        val cls = Class.forName("android.os.SystemProperties")
        val method = cls.getDeclaredMethod("getBoolean", String::class.java, Boolean::class.javaPrimitiveType)
        (method.invoke(null, PROP_ISLAND, false) as? Boolean) ?: false
    }.getOrDefault(false)

    fun hasFocusPermission(context: Context): Boolean = runCatching {
        val extras = Bundle().apply { putString("package", context.packageName) }
        val result = context.contentResolver.call(Uri.parse(FOCUS_PROVIDER), "canShowFocus", null, extras)
        result?.getBoolean("canShowFocus", false) == true
    }.getOrDefault(false)

    fun notificationsEnabled(context: Context): Boolean = runCatching {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
        nm?.areNotificationsEnabled() ?: false
    }.getOrDefault(false)

    fun canPostPromotedNotifications(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < 36) return false
        return runCatching {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            nm?.canPostPromotedNotifications() == true
        }.getOrDefault(false)
    }

    fun capability(context: Context): Capability {
        val notifications = notificationsEnabled(context)
        val live = Build.VERSION.SDK_INT >= 36 && canPostPromotedNotifications(context)
        return Capability(
            protocolVersion = protocolVersion(context),
            islandSupported = isIslandSupported(),
            focusPermission = hasFocusPermission(context),
            notificationsEnabled = notifications,
            liveUpdateAllowed = live,
        )
    }

    /** Human readable readiness text for the settings screen. */
    fun statusText(cap: Capability): String = when {
        !cap.notificationsEnabled -> "通知权限未开启"
        cap.focusIslandReady -> "小米超级岛已就绪（焦点通知已授权）"
        cap.supportsIsland && !cap.focusPermission && cap.liveUpdateReady ->
            "系统实时更新已开启；焦点通知未授权"
        cap.supportsIsland && !cap.focusPermission ->
            "焦点通知未授权，请在系统通知设置中允许"
        cap.protocolVersion >= 3 && !cap.islandSupported ->
            if (cap.liveUpdateReady) "系统实时更新已开启" else "系统未开启超级岛"
        cap.protocolVersion == 2 && cap.focusPermission -> "焦点通知已就绪（OS2）"
        cap.protocolVersion == 2 -> "焦点通知未授权"
        cap.liveUpdateReady -> "系统实时更新已开启"
        else -> "非澎湃 OS 设备，使用标准通知"
    }

    /**
     * Builds the JSON stored in `Notification.extras["miui.focus.param"]`.
     * Pure function (no Android framework calls) so it is unit-testable.
     *
     * Returns null when the system cannot consume focus notification params (protocol < 2).
     */
    fun buildParamJson(content: Content, protocolVersion: Int, islandSupported: Boolean): String? {
        if (protocolVersion < 2) return null
        val root = JSONObject()
        val param = JSONObject()
        param.put("protocol", 1)
        param.put("business", BUSINESS)
        param.put("updatable", true)
        // enableFloat: expand the island automatically when this update arrives.
        param.put("enableFloat", content.expand)
        param.put("islandFirstFloat", false)
        param.put("timeout", 720)
        param.put("filterWhenNoPermission", false)
        param.put("ticker", clip(content.title, 16))
        param.put("tickerPic", PIC_KEY)
        param.put("aodTitle", clip(content.title, 16))
        param.put("aodPic", PIC_KEY)

        val base = JSONObject()
        base.put("type", 1)
        base.put("title", clip(content.title, 24))
        base.put("content", clip(content.detail, 60))
        base.put("colorTitle", sanitizeColor(content.colorHex))
        param.put("baseInfo", base)

        if (protocolVersion >= 3 && islandSupported) {
            val island = JSONObject()
            island.put("islandProperty", 1)
            island.put("islandTimeout", 3600)
            island.put("dismissIsland", false)

            val big = JSONObject()
            val left = JSONObject()
            left.put("type", 1)
            left.put("picInfo", JSONObject().apply {
                put("type", 1)
                put("pic", PIC_KEY)
            })
            left.put("textInfo", JSONObject().apply {
                put("frontTitle", "手势控制")
                put("title", clip(content.title, 12))
                put("content", clip(content.tail, 12))
                put("showHighlightColor", false)
            })
            big.put("imageTextInfoLeft", left)
            island.put("bigIslandArea", big)

            val small = JSONObject()
            small.put("picInfo", JSONObject().apply {
                put("type", 1)
                put("pic", PIC_KEY)
            })
            island.put("smallIslandArea", small)

            param.put("param_island", island)
        }
        root.put("param_v2", param)
        return root.toString()
    }

    /**
     * Builds the extras bundle for a Notification (miui.focus.param + miui.focus.pics).
     * Returns null when focus notifications are not supported / not permitted, in which
     * case the caller simply posts a standard notification.
     */
    fun buildExtras(
        context: Context,
        content: Content,
        cap: Capability = capability(context),
    ): Bundle? {
        if (!cap.supportsFocus || !cap.focusPermission) return null
        val json = buildParamJson(content, cap.protocolVersion, cap.islandSupported) ?: return null
        val extras = Bundle()
        extras.putString(FOCUS_PARAM_KEY, json)
        val pics = Bundle()
        runCatching {
            val icon = Icon.createWithResource(context, R.drawable.ic_island)
            pics.putParcelable(PIC_KEY, icon)
            extras.putBundle(FOCUS_PICS_KEY, pics)
        }
        return extras
    }

    private fun sanitizeColor(raw: String): String {
        val hex = raw.trim()
        return if (Regex("^#[0-9a-fA-F]{6}$").matches(hex)) hex else Content.DEFAULT_COLOR
    }

    private fun clip(text: String, max: Int): String {
        val clean = text.replace('\n', ' ').trim()
        return if (clean.length <= max) clean else clean.substring(0, max)
    }
}
