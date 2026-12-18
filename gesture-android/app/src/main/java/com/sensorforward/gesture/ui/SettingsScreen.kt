package com.sensorforward.gesture.ui

import android.os.Build
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.sensorforward.gesture.AppPrefs
import com.sensorforward.gesture.GestureUiState
import com.sensorforward.gesture.service.GestureControlService
import kotlin.math.roundToInt

@Composable
fun SettingsScreen(
    state: GestureUiState,
    themeMode: Int,
    onThemeModeChange: (Int) -> Unit,
) {
    val context = LocalContext.current
    val resumeTick = rememberResumeTick()
    var overlayEnabled by remember { mutableStateOf(AppPrefs.getOverlayEnabled(context)) }
    var threshold by remember { mutableFloatStateOf(AppPrefs.getTriggerThreshold(context)) }
    val overlayGranted = remember(resumeTick) { Permissions.overlayGranted(context) }
    val notificationsGranted = remember(resumeTick) { Permissions.notificationsGranted(context) }
    val accessibilityGranted = remember(resumeTick) { Permissions.accessibilityGranted(context) }
    val batteryIgnored = remember(resumeTick) { Permissions.batteryIgnored(context) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .statusBarsPadding()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp)
            .padding(top = 14.dp, bottom = 120.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        ScreenHeader(overline = "SETTINGS", title = "设置", subtitle = "权限、外观与触发灵敏度")

        GlassCard {
            SectionHeader("权限检查", "按顺序开启即可后台常驻")
            Spacer(Modifier.height(10.dp))
            PermissionRow(
                title = "通知",
                detail = if (notificationsGranted) "已允许，前台常驻通知可显示" else "Android 13+ 需要允许通知",
                granted = notificationsGranted,
                actionText = if (notificationsGranted) "已开启" else "去开启",
                onAction = { Permissions.openAppSettings(context) },
            )
            PermissionRow(
                title = "悬浮窗",
                detail = if (overlayGranted) "已允许，顶部显示黑色胶囊" else "显示在其他应用上层，用于顶部胶囊",
                granted = overlayGranted,
                actionText = if (overlayGranted) "已开启" else "去开启",
                onAction = { Permissions.openOverlaySettings(context) },
            )
            PermissionRow(
                title = "无障碍服务",
                detail = if (accessibilityGranted) "已开启，可执行返回 / 主页 / 滑动 / 锁屏 / 截屏" else "返回、主页、滑动等系统操作需要",
                granted = accessibilityGranted,
                actionText = if (accessibilityGranted) "已开启" else "去开启",
                onAction = { Permissions.openAccessibilitySettings(context) },
            )
            PermissionRow(
                title = "忽略电池优化",
                detail = if (batteryIgnored) "已加入白名单，降低后台被杀概率" else "建议加入白名单以保持长连接",
                granted = batteryIgnored,
                actionText = if (batteryIgnored) "已开启" else "去开启",
                onAction = { Permissions.requestIgnoreBattery(context) },
                last = true,
            )
        }

        GlassCard {
            SectionHeader("外观")
            Spacer(Modifier.height(10.dp))
            listOf(
                AppPrefs.THEME_SYSTEM to "跟随系统",
                AppPrefs.THEME_LIGHT to "浅色",
                AppPrefs.THEME_DARK to "深色",
            ).forEach { (mode, label) ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { onThemeModeChange(mode) }
                        .padding(vertical = 5.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    RadioButton(selected = themeMode == mode, onClick = { onThemeModeChange(mode) })
                    Text(label, fontSize = 14.sp)
                }
            }
            Spacer(Modifier.height(6.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("悬浮胶囊", fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                    Text(
                        if (!overlayGranted) "需要先开启悬浮窗权限" else "运行时在屏幕顶部显示黑色胶囊",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(
                    checked = overlayEnabled,
                    onCheckedChange = { enabled ->
                        overlayEnabled = enabled
                        AppPrefs.setOverlayEnabled(context, enabled)
                        if (enabled && !overlayGranted) Permissions.openOverlaySettings(context)
                    },
                )
            }
        }

        GlassCard {
            Row(verticalAlignment = Alignment.CenterVertically) {
                SectionHeader("触发阈值", "连续 3 帧稳定且置信度达标才触发", Modifier.weight(1f))
                Text("${(threshold * 100).roundToInt()}%", fontWeight = FontWeight.Bold, fontSize = 15.sp)
            }
            Slider(
                value = threshold,
                onValueChange = {
                    threshold = it
                    AppPrefs.setTriggerThreshold(context, it)
                },
                valueRange = 0.35f..0.95f,
                steps = 11,
            )
            Text(
                "阈值越高误触越少，但手势需要更标准；当前防抖窗口 0.9s。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        GlassCard {
            SectionHeader("常驻与兼容", "与腕上 RPK 直连，不修改 RPK")
            Spacer(Modifier.height(8.dp))
            InfoLine("包名", "com.sensorforward.bridge")
            InfoLine("版本", "${state.config?.modelFile?.let { "2.0.0" } ?: "2.0.0"} · ${Build.MODEL}")
            InfoLine("采样链路", "手环 20ms 原始流 → 25Hz 重采样 → 20 帧窗口")
            InfoLine("标签窗口", "12 帧（0.48s）")
            InfoLine("通知样式", "常驻前台通知 + 胶囊布局")
            InfoLine("自启动", "开机后若上次处于运行状态会自动恢复")
            Spacer(Modifier.height(10.dp))
            Text(
                "部分系统（HyperOS / MIUI）还需要在系统设置中允许应用自启动与后台运行，才能获得最佳保活效果。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (state.message.isNotBlank()) {
                Spacer(Modifier.height(10.dp))
                Text(state.message, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}

@Composable
private fun PermissionRow(
    title: String,
    detail: String,
    granted: Boolean,
    actionText: String,
    onAction: () -> Unit,
    last: Boolean = false,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        StatusPill(if (granted) "已允许" else "未开启", if (granted) Color(0xFF34D399) else Color(0xFFFBBF24))
        Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f)) {
            Text(title, fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
            Text(detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Spacer(Modifier.width(8.dp))
        SmallActionButton(actionText, onClick = onAction, enabled = !granted)
    }
    if (!last) {
        Spacer(Modifier.height(2.dp))
    }
}

@Composable
private fun InfoLine(label: String, value: String) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.width(82.dp))
        Text(value, fontSize = 12.sp, fontWeight = FontWeight.Medium, modifier = Modifier.weight(1f))
    }
}
