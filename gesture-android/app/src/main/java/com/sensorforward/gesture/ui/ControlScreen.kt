package com.sensorforward.gesture.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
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
import androidx.compose.material.icons.rounded.PlayArrow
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.sensorforward.gesture.GestureUiState
import com.sensorforward.gesture.service.GestureControlService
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
    val missing = remember(resumeTick, state.serviceRunning) {
        buildList {
            if (!Permissions.notificationsGranted(context)) add("通知")
            if (!Permissions.overlayGranted(context)) add("悬浮窗")
            if (!Permissions.accessibilityGranted(context)) add("无障碍")
            if (!Permissions.batteryIgnored(context)) add("电池")
        }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .statusBarsPadding()
            .verticalScroll(scroll)
            .padding(horizontal = 20.dp)
            .padding(top = 14.dp, bottom = 120.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        ScreenHeader(
            overline = "GESTURE",
            title = "手势控制",
            subtitle = if (state.serviceRunning) "前台运行中" else "未启动",
            trailing = {
                StatusPill(
                    text = if (state.overlayActive) "悬浮胶囊" else if (state.serviceRunning) "通知胶囊" else "离线",
                    dot = when {
                        !state.serviceRunning -> Color(0xFF9CA3AF)
                        state.bandReady -> Color(0xFF34D399)
                        else -> Color(0xFFFBBF24)
                    },
                )
            },
        )

        // Dynamic-island style preview capsule.
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(56.dp)
                .clip(RoundedCornerShape(28.dp))
                .background(Color(0xFF0A0A0C)),
            contentAlignment = Alignment.Center,
        ) {
            val isDefault = state.topLabel == "待机" || state.topLabel == cfg?.defaultClass || state.topLabel.isBlank()
            val label = if (isDefault) "手势待机" else state.topLabel
            val dotColor = if (isDefault || cfg == null) Color(0xFF9CA3AF) else Color(cfg.colorFor(state.topLabel))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(9.dp).clip(CircleShape).background(dotColor))
                Spacer(Modifier.width(10.dp))
                Text(label, color = Color.White, fontWeight = FontWeight.Bold, fontSize = 15.sp)
                if (!isDefault) {
                    Spacer(Modifier.width(8.dp))
                    Text("${(state.topConfidence * 100).roundToInt()}%", color = Color(0xB3FFFFFF), fontSize = 12.sp)
                }
                if (state.lastAction.isNotBlank()) {
                    Spacer(Modifier.width(10.dp))
                    Text("· ${state.lastAction}", color = Color(0xB3FFFFFF), fontSize = 12.sp, maxLines = 1)
                }
            }
        }

        // Primary control card.
        GlassCard(padding = androidx.compose.foundation.layout.PaddingValues(20.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(
                        if (state.serviceRunning) "识别中" else "准备就绪",
                        style = MaterialTheme.typography.titleLarge,
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        when {
                            state.serviceRunning && state.bandReady -> "手环已连接 · ${state.deviceName.ifBlank { "小米手环" }}"
                            state.serviceRunning -> state.bandStatus
                            else -> "启动后保持手环 RPK 在前台"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                InfoBadge("后端", state.backend)
            }
            Spacer(Modifier.height(16.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                StatTile("连接", if (state.bandReady) "在线" else "等待", Modifier.weight(1f))
                StatTile("推理", if (state.inferenceMs > 0f) "${"%.1f".format(state.inferenceMs)} ms" else "—", Modifier.weight(1f))
                StatTile("来源", if (state.modelSource == "custom") "自定义" else "内置", Modifier.weight(1f))
            }
            if (state.message.isNotBlank()) {
                Spacer(Modifier.height(12.dp))
                val isError = state.message.contains("失败") || state.message.contains("错误") || state.message.contains("异常") || state.message.contains("无法")
                Text(
                    state.message,
                    color = if (isError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            Spacer(Modifier.height(18.dp))
            MonochromeButton(
                text = if (state.serviceRunning) "停止手势控制" else "启动手势控制",
                onClick = if (state.serviceRunning) onStop else onStart,
                modifier = Modifier.fillMaxWidth(),
                inverted = state.serviceRunning,
                leadingIcon = if (state.serviceRunning) Icons.Rounded.Stop else Icons.Rounded.PlayArrow,
            )
        }

        if (missing.isNotEmpty()) {
            GlassCard(padding = androidx.compose.foundation.layout.PaddingValues(16.dp)) {
                Text("待开启", style = MaterialTheme.typography.titleMedium)
                Spacer(Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    missing.forEach { name ->
                        SmallActionButton(text = name) {
                            when (name) {
                                "悬浮窗" -> Permissions.openOverlaySettings(context)
                                "无障碍" -> Permissions.openAccessibilitySettings(context)
                                "电池" -> Permissions.requestIgnoreBattery(context)
                                "通知" -> Permissions.openAppSettings(context)
                            }
                        }
                    }
                }
                Spacer(Modifier.height(6.dp))
                Text(
                    "悬浮窗用于顶部黑色胶囊；无障碍用于返回、滑动、锁屏等系统操作；电池白名单用于后台常驻。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        // Live probabilities.
        GlassCard {
            Row(verticalAlignment = Alignment.CenterVertically) {
                SectionHeader("实时分布", "最近 0.48s 标签窗口", Modifier.weight(1f))
                if (cfg != null) {
                    Text("${cfg.windowFrames} 帧 · ${"%.1f".format(cfg.windowSeconds)}s", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            Spacer(Modifier.height(16.dp))
            if (cfg == null) {
                Text("模型配置未加载", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            } else {
                val probs = state.probabilities
                Row(verticalAlignment = Alignment.CenterVertically) {
                    DonutChart(
                        classes = cfg.classes,
                        probs = probs,
                        colorFor = { cfg.colorFor(it) },
                        dark = dark,
                        modifier = Modifier.size(124.dp),
                    )
                    Spacer(Modifier.width(18.dp))
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(7.dp)) {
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

        // Device information.
        GlassCard {
            SectionHeader("设备", state.deviceName.ifBlank { "尚未发现手环" })
            Spacer(Modifier.height(10.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                StatTile("手环", state.bandStatus, Modifier.weight(1f))
                StatTile("RPK", when (state.wearAppInstalled) { true -> "已安装"; false -> "未检测到"; null -> "—" }, Modifier.weight(1f))
            }
        }
    }
}

@Composable
fun StatusPill(text: String, dot: Color) {
    Row(
        modifier = Modifier
            .clip(RoundedCornerShape(50))
            .background(MaterialTheme.colorScheme.surfaceVariant)
            .padding(horizontal = 11.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(7.dp).clip(CircleShape).background(dot))
        Spacer(Modifier.width(6.dp))
        Text(text, fontSize = 11.sp, fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
fun InfoBadge(title: String, value: String) {
    Column(horizontalAlignment = Alignment.End) {
        Text(title, fontSize = 10.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(value, fontSize = 13.sp, fontWeight = FontWeight.Bold)
    }
}

@Composable
fun StatTile(label: String, value: String, modifier: Modifier = Modifier) {
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(16.dp))
            .background(MaterialTheme.colorScheme.surfaceVariant)
            .padding(horizontal = 12.dp, vertical = 10.dp),
    ) {
        Text(label, fontSize = 10.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.height(2.dp))
        Text(value, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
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
