package com.sensorforward.gesture.actions

enum class PhoneAction(val label: String, val requiresAccessibility: Boolean = false, val requiresApi: Int = 0) {
    NONE("无操作"),
    MEDIA_PLAY_PAUSE("播放 / 暂停"),
    MEDIA_NEXT("下一首"),
    MEDIA_PREV("上一首"),
    VOLUME_UP("音量 +"),
    VOLUME_DOWN("音量 −"),
    MUTE_TOGGLE("静音切换"),
    BACK("返回", requiresAccessibility = true),
    HOME("主页", requiresAccessibility = true),
    RECENTS("最近任务", requiresAccessibility = true),
    NOTIFICATIONS("通知栏", requiresAccessibility = true),
    LOCK_SCREEN("锁屏", requiresAccessibility = true, requiresApi = 28),
    SCROLL_UP("向上滑动", requiresAccessibility = true),
    SCROLL_DOWN("向下滑动", requiresAccessibility = true),
    CLICK_CENTER("点击屏幕中心", requiresAccessibility = true),
    FLASHLIGHT("手电筒开关"),
    SCREENSHOT("截屏", requiresAccessibility = true, requiresApi = 34);

    companion object {
        fun fromId(id: String): PhoneAction = entries.firstOrNull { it.name == id } ?: NONE
        fun selectable(): List<PhoneAction> = entries.toList()
    }
}
