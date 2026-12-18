package com.sensorforward.gesture.ui

import android.Manifest
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Accessibility
import androidx.compose.material.icons.rounded.AutoMode
import androidx.compose.material.icons.rounded.BatteryFull
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.DarkMode
import androidx.compose.material.icons.rounded.Layers
import androidx.compose.material.icons.rounded.LightMode
import androidx.compose.material.icons.rounded.Notifications
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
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
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.sensorforward.gesture.AppPrefs
import com.sensorforward.gesture.GestureUiState
import kotlin.math.roundToInt

@Composable
fun SettingsScreen(
    state: GestureUiState,
    themeMode: Int,
    onThemeModeChange: (Int) -> Unit,
) {
    val context = LocalContext.current
    val resumeTick = rememberResumeTick()
    var threshold by remember { mutableFloatStateOf(AppPrefs.getTriggerThreshold(context)) }
    var triggerMode by remember { mutableStateOf(AppPrefs.getTriggerMode(context)) }
    var intervalSec by remember { mutableFloatStateOf(AppPrefs.getTriggerIntervalMs(context) / 1000f) }
    val notificationsGranted = remember(resumeTick) { Permissions.notificationsGranted(context) }
    val accessibilityGranted = remember(resumeTick) { Permissions.accessibilityReady(context) }
    val batteryIgnored = remember(resumeTick) { Permissions.batteryIgnored(context) }
    val focusGranted = remember(resumeTick) { Permissions.islandReady(context) }
    val notificationPermission = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .statusBarsPadding()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp)
            .padding(top = 14.dp, bottom = 120.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        ScreenHeader(title = "设置")

        GlassCard(padding = PaddingValues(horizontal = 14.dp, vertical = 8.dp)) {
            PermissionRow(
                icon = Icons.Rounded.Notifications,
                title = "通知",
                granted = notificationsGranted,
                onAction = {
                    if (Build.VERSION.SDK_INT >= 33) notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
                    else Permissions.openAppSettings(context)
                },
            )
            PermissionRow(
                icon = Icons.Rounded.Layers,
                title = "焦点通知",
                granted = focusGranted,
                onAction = { Permissions.openIslandSettings(context) },
            )
            PermissionRow(
                icon = Icons.Rounded.Accessibility,
                title = "无障碍服务",
                granted = accessibilityGranted,
                onAction = { Permissions.openAccessibilitySettings(context) },
            )
            PermissionRow(
                icon = Icons.Rounded.BatteryFull,
                title = "电池优化",
                granted = batteryIgnored,
                onAction = { Permissions.requestIgnoreBattery(context) },
            )
        }

        GlassCard(padding = PaddingValues(horizontal = 18.dp, vertical = 14.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Rounded.AutoMode, contentDescription = null, modifier = Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                Spacer(Modifier.width(12.dp))
                Text("主题", fontWeight = FontWeight.SemiBold, fontSize = 15.sp, modifier = Modifier.weight(1f))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    CircleIconButton(
                        icon = Icons.Rounded.AutoMode,
                        contentDescription = "跟随系统",
                        selected = themeMode == AppPrefs.THEME_SYSTEM,
                        onClick = { onThemeModeChange(AppPrefs.THEME_SYSTEM) },
                    )
                    CircleIconButton(
                        icon = Icons.Rounded.LightMode,
                        contentDescription = "浅色",
                        selected = themeMode == AppPrefs.THEME_LIGHT,
                        onClick = { onThemeModeChange(AppPrefs.THEME_LIGHT) },
                    )
                    CircleIconButton(
                        icon = Icons.Rounded.DarkMode,
                        contentDescription = "深色",
                        selected = themeMode == AppPrefs.THEME_DARK,
                        onClick = { onThemeModeChange(AppPrefs.THEME_DARK) },
                    )
                }
            }
        }

        GlassCard(padding = PaddingValues(horizontal = 18.dp, vertical = 14.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("触发阈值", fontWeight = FontWeight.SemiBold, fontSize = 15.sp, modifier = Modifier.weight(1f))
                Text("${(threshold * 100).roundToInt()}%", fontWeight = FontWeight.Bold, fontSize = 15.sp)
            }
            Slider(
                value = threshold,
                onValueChange = {
                    threshold = it
                    AppPrefs.setTriggerThreshold(context, it)
                },
                valueRange = 0.3f..0.9f,
                steps = 11,
            )
        }

        GlassCard(padding = PaddingValues(horizontal = 18.dp, vertical = 14.dp)) {
            Text("触发方式", fontWeight = FontWeight.SemiBold, fontSize = 15.sp)
            Spacer(Modifier.height(10.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                MonochromeButton(
                    text = "边沿触发",
                    onClick = {
                        triggerMode = AppPrefs.TRIGGER_EDGE
                        AppPrefs.setTriggerMode(context, AppPrefs.TRIGGER_EDGE)
                    },
                    modifier = Modifier.weight(1f),
                    inverted = triggerMode != AppPrefs.TRIGGER_EDGE,
                )
                MonochromeButton(
                    text = "状态触发",
                    onClick = {
                        triggerMode = AppPrefs.TRIGGER_STATE
                        AppPrefs.setTriggerMode(context, AppPrefs.TRIGGER_STATE)
                    },
                    modifier = Modifier.weight(1f),
                    inverted = triggerMode != AppPrefs.TRIGGER_STATE,
                )
            }
            Spacer(Modifier.height(8.dp))
            Text(
                if (triggerMode == AppPrefs.TRIGGER_STATE) "识别结果保持在该手势时，按下方间隔重复触发动作"
                else "识别结果切换到该手势的那一刻触发一次动作",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (triggerMode == AppPrefs.TRIGGER_STATE) {
                Spacer(Modifier.height(12.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("触发间隔", fontWeight = FontWeight.SemiBold, fontSize = 15.sp, modifier = Modifier.weight(1f))
                    Text("${"%.1f".format(intervalSec)} s", fontWeight = FontWeight.Bold, fontSize = 15.sp)
                }
                Slider(
                    value = intervalSec,
                    onValueChange = { raw ->
                        val snapped = (raw * 10f).roundToInt().coerceIn(2, 50) / 10f
                        intervalSec = snapped
                        AppPrefs.setTriggerIntervalMs(context, (snapped * 1000f).roundToInt())
                    },
                    valueRange = 0.2f..5.0f,
                    steps = 47,
                )
            }
        }

        if (state.message.isNotBlank()) {
            val isError = state.message.contains("失败") || state.message.contains("错误") || state.message.contains("异常") || state.message.contains("无法")
            Text(
                state.message,
                style = MaterialTheme.typography.bodySmall,
                color = if (isError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 4.dp),
            )
        }

        Text(
            "v2.0.0",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f),
            modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
            textAlign = androidx.compose.ui.text.style.TextAlign.Center,
        )
    }
}

@Composable
private fun PermissionRow(
    icon: ImageVector,
    title: String,
    granted: Boolean,
    onAction: () -> Unit,
) {
    val cs = MaterialTheme.colorScheme
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .clickable(enabled = !granted, onClick = onAction)
            .padding(vertical = 8.dp, horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .size(36.dp)
                .clip(RoundedCornerShape(12.dp))
                .background(cs.surfaceVariant),
            contentAlignment = Alignment.Center,
        ) {
            Icon(icon, contentDescription = null, tint = cs.onSurface, modifier = Modifier.size(18.dp))
        }
        Spacer(Modifier.width(12.dp))
        Text(title, fontWeight = FontWeight.SemiBold, fontSize = 15.sp, modifier = Modifier.weight(1f))
        if (granted) {
            Icon(Icons.Rounded.CheckCircle, contentDescription = "已开启", tint = Color(0xFF34D399), modifier = Modifier.size(20.dp))
        } else {
            Icon(Icons.Rounded.ChevronRight, contentDescription = "去开启", tint = cs.onSurfaceVariant)
        }
    }
}
