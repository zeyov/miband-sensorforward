package com.sensorforward.gesture.ui

import android.Manifest
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Accessibility
import androidx.compose.material.icons.rounded.BatteryFull
import androidx.compose.material.icons.rounded.Layers
import androidx.compose.material.icons.rounded.Link
import androidx.compose.material.icons.rounded.Memory
import androidx.compose.material.icons.rounded.Notifications
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Speed
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.sensorforward.gesture.GestureUiState
import kotlin.math.roundToInt

@Composable
fun ControlScreen(
    state: GestureUiState,
    onStart: () -> Unit,
    onStop: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val resumeTick = rememberResumeTick()
    val scroll = rememberScrollState()
    val cfg = state.config
    val dark = MaterialTheme.colorScheme.background.luminanceIsDark()
    val notificationPermission = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { }
    val missing = remember(resumeTick) {
        buildList {
            if (!Permissions.notificationsGranted(context)) add("notify")
            if (Permissions.islandApplicable(context) && !Permissions.islandReady(context)) add("island")
            if (!Permissions.accessibilityReady(context)) add("accessibility")
            if (!Permissions.batteryIgnored(context)) add("battery")
        }
    }
    val backendShort = when {
        state.backend.contains("NPU") -> "NPU"
        state.backend == "CPU" -> "CPU"
        else -> "—"
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .statusBarsPadding()
            .verticalScroll(scroll)
            .padding(horizontal = 20.dp)
            .padding(top = 14.dp, bottom = 120.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        ScreenHeader(
            title = "手势控制",
            subtitle = when {
                state.bandReady -> state.deviceName.ifBlank { "手环已连接" }
                else -> state.bandStatus
            },
        )

        GlassCard(padding = PaddingValues(20.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(
                        if (state.gestureActive) "识别中" else "待机",
                        style = MaterialTheme.typography.titleLarge,
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        if (state.gestureActive) "保持手环 RPK 在前台" else "启动后保持手环 RPK 在前台",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            Spacer(Modifier.height(14.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                MiniStat(
                    icon = Icons.Rounded.Link,
                    text = if (state.bandReady) "已连接" else "等待",
                    modifier = Modifier.weight(1f),
                )
                MiniStat(
                    icon = Icons.Rounded.Speed,
                    text = if (state.inferenceMs > 0f) "${"%.1f".format(state.inferenceMs)}ms" else "—",
                    modifier = Modifier.weight(1f),
                )
                MiniStat(
                    icon = Icons.Rounded.Memory,
                    text = backendShort,
                    modifier = Modifier.weight(1f),
                )
            }
            if (state.message.isNotBlank()) {
                Spacer(Modifier.height(10.dp))
                val isError = state.message.contains("失败") || state.message.contains("错误") || state.message.contains("异常") || state.message.contains("无法") || state.message.contains("未连接") || state.message.contains("需要")
                Text(
                    state.message,
                    color = if (isError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            if (state.lastAction.isNotBlank()) {
                Spacer(Modifier.height(6.dp))
                Text(
                    "上次动作：${state.lastAction}",
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            Spacer(Modifier.height(16.dp))
            MonochromeButton(
                text = if (state.gestureActive) "停止" else "启动",
                onClick = if (state.gestureActive) onStop else onStart,
                modifier = Modifier.fillMaxWidth(),
                inverted = state.gestureActive,
                leadingIcon = if (state.gestureActive) Icons.Rounded.Stop else Icons.Rounded.PlayArrow,
            )
        }

        if (missing.isNotEmpty()) {
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                missing.forEach { key ->
                    when (key) {
                        "notify" -> CircleIconButton(
                            icon = Icons.Rounded.Notifications,
                            contentDescription = "开启通知权限",
                            onClick = {
                                if (Build.VERSION.SDK_INT >= 33) notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
                                else Permissions.openAppSettings(context)
                            },
                        )
                        "island" -> CircleIconButton(
                            icon = Icons.Rounded.Layers,
                            contentDescription = "开启超级岛 / 焦点通知",
                            onClick = { Permissions.openIslandSettings(context) },
                        )
                        "accessibility" -> CircleIconButton(
                            icon = Icons.Rounded.Accessibility,
                            contentDescription = "开启无障碍服务",
                            onClick = { Permissions.openAccessibilitySettings(context) },
                        )
                        "battery" -> CircleIconButton(
                            icon = Icons.Rounded.BatteryFull,
                            contentDescription = "忽略电池优化",
                            onClick = { Permissions.requestIgnoreBattery(context) },
                        )
                    }
                }
            }
        }

        GlassCard {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("实时分布", style = MaterialTheme.typography.titleMedium)
                Spacer(Modifier.weight(1f))
                if (cfg != null) {
                    Text("${"%.1f".format(cfg.windowSeconds)}s", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            Spacer(Modifier.height(14.dp))
            if (cfg == null) {
                Text("—", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            } else {
                val probs = state.probabilities
                Row(verticalAlignment = Alignment.CenterVertically) {
                    DonutChart(
                        classes = cfg.classes,
                        probs = probs,
                        colorFor = { cfg.colorFor(it) },
                        dark = dark,
                        modifier = Modifier.size(120.dp),
                    )
                    Spacer(Modifier.width(16.dp))
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        cfg.classes.forEachIndexed { index, name ->
                            val p = probs.getOrElse(index) { 0f }
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Box(Modifier.size(7.dp).clip(CircleShape).background(Color(cfg.colorFor(name))))
                                Spacer(Modifier.width(7.dp))
                                Text(name, fontSize = 12.sp, modifier = Modifier.weight(1f), maxLines = 1)
                                Text(
                                    "${(p * 100).roundToInt()}%",
                                    fontSize = 12.sp,
                                    fontWeight = if (name == state.topLabel) FontWeight.Bold else FontWeight.Normal,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun MiniStat(icon: ImageVector, text: String, modifier: Modifier = Modifier) {
    Row(
        modifier = modifier
            .clip(RoundedCornerShape(14.dp))
            .background(MaterialTheme.colorScheme.surfaceVariant)
            .padding(horizontal = 10.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(15.dp))
        Spacer(Modifier.width(6.dp))
        Text(text, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
    }
}

@Composable
fun DonutChart(
    classes: List<String>,
    probs: List<Float>,
    colorFor: (String) -> Int,
    dark: Boolean,
    modifier: Modifier = Modifier,
) {
    val track = if (dark) Color(0xFF232327) else Color(0xFFE4E4E7)
    Canvas(modifier = modifier) {
        val stroke = size.minDimension * 0.16f
        val inset = stroke / 2f
        val arcSize = Size(size.width - stroke, size.height - stroke)
        drawArc(track, 0f, 360f, false, Offset(inset, inset), arcSize, style = Stroke(stroke, cap = StrokeCap.Round))
        val total = probs.sum().takeIf { it > 0f } ?: return@Canvas
        var start = -90f
        classes.forEachIndexed { i, name ->
            val p = probs.getOrElse(i) { 0f }
            if (p > 0.005f) {
                val sweep = 360f * (p / total)
                drawArc(
                    color = Color(colorFor(name)),
                    startAngle = start,
                    sweepAngle = (sweep - 2.5f).coerceAtLeast(0f),
                    useCenter = false,
                    topLeft = Offset(inset, inset),
                    size = arcSize,
                    style = Stroke(stroke, cap = StrokeCap.Round),
                )
                start += sweep
            }
        }
    }
}
