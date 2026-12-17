package com.sensorforward.bridge.ui

import android.content.Context
import android.content.Intent
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.FileProvider
import com.sensorforward.bridge.SensorViewModel
import com.sensorforward.bridge.UiState
import com.sensorforward.bridge.WaveBuffer
import com.sensorforward.bridge.net.NetworkForwarder.Transport
import com.sensorforward.bridge.ui.theme.AccentAmber
import com.sensorforward.bridge.ui.theme.AccentBlue
import com.sensorforward.bridge.ui.theme.AccentCyan
import com.sensorforward.bridge.ui.theme.AccentGreen
import com.sensorforward.bridge.ui.theme.AccentRed
import com.sensorforward.bridge.ui.theme.AccentViolet
import com.sensorforward.bridge.ui.theme.TextPrimary
import com.sensorforward.bridge.ui.theme.TextSecondary
import java.io.File
import java.util.Locale

private enum class SensorTab(val label: String) {
    Live("实时"),
    Control("控制"),
    Forward("转发"),
    Logs("日志")
}

private fun fmt(v: Double, digits: Int = 2): String = String.format(Locale.US, "%.${digits}f", v)
private fun signed(v: Double): String = String.format(Locale.US, "%+.2f", v)

private fun fmtBytes(b: Long): String = when {
    b < 1024L -> "$b B"
    b < 1_048_576L -> String.format(Locale.US, "%.1f KB", b / 1024.0)
    else -> String.format(Locale.US, "%.2f MB", b / 1_048_576.0)
}

private fun fmtDuration(ms: Long): String {
    val sec = ms / 1000L
    return String.format(Locale.US, "%02d:%02d", sec / 60L, sec % 60L)
}

@Composable
fun SensorScreen(vm: SensorViewModel) {
    val s = vm.state
    val context = LocalContext.current
    val logs = vm.logs
    var tab by remember { mutableStateOf(SensorTab.Live) }
    val liveScroll = rememberScrollState()
    val controlScroll = rememberScrollState()
    val forwardScroll = rememberScrollState()

    Box(Modifier.fillMaxSize()) {
        AmbientBackground(Modifier.matchParentSize())
        Column(Modifier.fillMaxSize().statusBarsPadding()) {
            Box(Modifier.fillMaxWidth().padding(horizontal = 16.dp).padding(top = 10.dp)) {
                Header(s)
            }
            AnimatedContent(
                targetState = tab,
                transitionSpec = {
                    val dir = if (targetState.ordinal > initialState.ordinal) 1 else -1
                    (slideInHorizontally(tween(220)) { dir * it / 6 } + fadeIn(tween(220))) togetherWith
                        (slideOutHorizontally(tween(160)) { -dir * it / 6 } + fadeOut(tween(140)))
                },
                label = "tab-content",
                modifier = Modifier.weight(1f).fillMaxWidth()
            ) { current ->
                when (current) {
                    SensorTab.Live -> LiveTab(s, vm.wave, liveScroll)
                    SensorTab.Control -> ControlTab(s, vm, controlScroll) {
                        shareCsv(context, vm.latestCsvFile())
                    }
                    SensorTab.Forward -> ForwardTab(s, vm, forwardScroll)
                    SensorTab.Logs -> LogsTab(logs, onClear = vm::clearLogs)
                }
            }
        }
        GlassTabBar(
            current = tab,
            onSelect = { tab = it },
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .navigationBarsPadding()
                .padding(horizontal = 18.dp, vertical = 10.dp)
        )
    }
}

// ---------------- Bottom glass tab bar ----------------

@Composable
private fun GlassTabBar(
    current: SensorTab,
    onSelect: (SensorTab) -> Unit,
    modifier: Modifier = Modifier
) {
    val shape = RoundedCornerShape(32.dp)
    Row(
        modifier = modifier
            .fillMaxWidth()
            .height(66.dp)
            .shadow(
                elevation = 22.dp,
                shape = shape,
                clip = false,
                ambientColor = Color.Black.copy(alpha = 0.6f),
                spotColor = AccentBlue.copy(alpha = 0.38f)
            )
            .clip(shape)
            .background(Brush.verticalGradient(listOf(Color(0xF01A2438), Color(0xF00B1322))))
            .border(
                width = 1.dp,
                brush = Brush.linearGradient(
                    listOf(
                        Color.White.copy(alpha = 0.52f),
                        Color.White.copy(alpha = 0.10f),
                        AccentCyan.copy(alpha = 0.28f),
                        Color.White.copy(alpha = 0.06f)
                    )
                ),
                shape = shape
            )
            .padding(6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        SensorTab.entries.forEach { t ->
            val selected = t == current
            val pill = RoundedCornerShape(26.dp)
            val pillModifier = if (selected) {
                Modifier
                    .background(
                        Brush.horizontalGradient(
                            listOf(Color(0xFF2E7BFF).copy(alpha = 0.92f), Color(0xFF28C8F0).copy(alpha = 0.78f))
                        )
                    )
                    .border(1.dp, Color.White.copy(alpha = 0.36f), pill)
            } else {
                Modifier
            }
            Box(
                modifier = Modifier
                    .weight(1f)
                    .height(54.dp)
                    .clip(pill)
                    .then(pillModifier)
                    .clickable { onSelect(t) },
                contentAlignment = Alignment.Center
            ) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center
                ) {
                    TabGlyph(t, if (selected) Color.White else TextSecondary)
                    Spacer(Modifier.height(3.dp))
                    Text(
                        t.label,
                        color = if (selected) Color.White else TextSecondary,
                        fontSize = 11.sp,
                        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                        letterSpacing = 0.6.sp
                    )
                }
            }
        }
    }
}

@Composable
private fun TabGlyph(tab: SensorTab, color: Color) {
    Canvas(Modifier.size(19.dp)) {
        val w = size.width
        val h = size.height
        val sw = 1.8.dp.toPx()
        val stroke = Stroke(width = sw, cap = StrokeCap.Round, join = StrokeJoin.Round)
        when (tab) {
            SensorTab.Live -> {
                val p = Path()
                p.moveTo(w * 0.04f, h * 0.56f)
                p.lineTo(w * 0.26f, h * 0.56f)
                p.lineTo(w * 0.39f, h * 0.20f)
                p.lineTo(w * 0.55f, h * 0.82f)
                p.lineTo(w * 0.68f, h * 0.44f)
                p.lineTo(w * 0.78f, h * 0.56f)
                p.lineTo(w * 0.96f, h * 0.56f)
                drawPath(p, color, style = stroke)
            }
            SensorTab.Control -> {
                val ys = floatArrayOf(0.24f, 0.5f, 0.76f)
                val kx = floatArrayOf(0.64f, 0.34f, 0.72f)
                for (i in ys.indices) {
                    val y = h * ys[i]
                    drawLine(color, Offset(w * 0.10f, y), Offset(w * 0.90f, y), sw, StrokeCap.Round)
                    val c = Offset(w * kx[i], y)
                    drawCircle(Color(0xFF101A2C), radius = 3.0.dp.toPx(), center = c)
                    drawCircle(color, radius = 2.4.dp.toPx(), center = c, style = Stroke(width = 1.5.dp.toPx()))
                }
            }
            SensorTab.Forward -> {
                val p1 = Path()
                p1.moveTo(w * 0.08f, h * 0.33f)
                p1.lineTo(w * 0.88f, h * 0.33f)
                p1.moveTo(w * 0.67f, h * 0.13f)
                p1.lineTo(w * 0.89f, h * 0.33f)
                p1.lineTo(w * 0.67f, h * 0.53f)
                drawPath(p1, color, style = stroke)
                val p2 = Path()
                p2.moveTo(w * 0.92f, h * 0.67f)
                p2.lineTo(w * 0.12f, h * 0.67f)
                p2.moveTo(w * 0.33f, h * 0.47f)
                p2.lineTo(w * 0.11f, h * 0.67f)
                p2.lineTo(w * 0.33f, h * 0.87f)
                drawPath(p2, color, style = stroke)
            }
            SensorTab.Logs -> {
                val ys = floatArrayOf(0.28f, 0.5f, 0.72f)
                for (i in ys.indices) {
                    val y = h * ys[i]
                    drawCircle(color, radius = 1.3.dp.toPx(), center = Offset(w * 0.15f, y))
                    drawLine(
                        color,
                        Offset(w * 0.32f, y),
                        Offset(w * (if (i == 2) 0.70f else 0.90f), y),
                        sw,
                        StrokeCap.Round
                    )
                }
            }
        }
    }
}

@Composable
private fun TabColumn(scroll: ScrollState, content: @Composable ColumnScope.() -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(scroll)
            .padding(horizontal = 16.dp)
            .padding(top = 12.dp)
            .padding(bottom = 112.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
        content = content
    )
}

// ---------------- Tabs ----------------

@Composable
private fun LiveTab(s: UiState, wave: WaveBuffer, scroll: ScrollState) {
    TabColumn(scroll) {
        HeroCard(s)
        WaveCard(s, wave)
        MetricsCard(s)
    }
}

@Composable
private fun ControlTab(s: UiState, vm: SensorViewModel, scroll: ScrollState, onShare: () -> Unit) {
    TabColumn(scroll) {
        LinkCard(s, vm)
        ControlCard(s, vm, onShare)
    }
}

@Composable
private fun ForwardTab(s: UiState, vm: SensorViewModel, scroll: ScrollState) {
    TabColumn(scroll) {
        NetworkCard(s, vm)
        StreamFormatCard()
    }
}

@Composable
private fun LogsTab(logs: List<String>, onClear: () -> Unit) {
    val listState = rememberLazyListState()
    LaunchedEffect(logs.size) {
        if (logs.isNotEmpty()) listState.scrollToItem(logs.size - 1)
    }
    GlassCard(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 16.dp)
            .padding(top = 12.dp)
            .padding(bottom = 112.dp)
    ) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            SectionLabel("运行日志", Modifier.weight(1f))
            Text("${logs.size} 行", color = TextSecondary, fontSize = 10.sp)
            Spacer(Modifier.width(8.dp))
            GlassChip("清空日志", false, onClear, Modifier)
        }
        Spacer(Modifier.height(10.dp))
        if (logs.isEmpty()) {
            Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
                Text("暂无日志", color = TextSecondary, fontSize = 12.sp)
            }
        } else {
            LazyColumn(
                state = listState,
                modifier = Modifier.fillMaxWidth().weight(1f),
                verticalArrangement = Arrangement.spacedBy(5.dp)
            ) {
                items(logs) { line ->
                    Text(
                        line,
                        color = Color(0xFFB9C7DF),
                        fontSize = 11.sp,
                        fontFamily = FontFamily.Monospace,
                        lineHeight = 16.sp
                    )
                }
            }
        }
    }
}

// ---------------- Header ----------------

@Composable
private fun Header(s: UiState) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(
                "SENSOR FORWARD",
                color = AccentCyan.copy(alpha = 0.9f),
                fontSize = 10.sp,
                letterSpacing = 2.4.sp,
                fontWeight = FontWeight.SemiBold
            )
            Text(
                "传感器中继",
                color = TextPrimary,
                fontSize = 25.sp,
                fontWeight = FontWeight.Bold,
                letterSpacing = 0.5.sp
            )
            Spacer(Modifier.height(2.dp))
            val subtitle = when {
                s.nodeName.isNotBlank() -> s.nodeName + if (s.wearAppInstalled == false) " · 手环未装应用" else " · 已发现"
                s.listening -> "监听手环消息中"
                else -> "等待连接小米运动健康"
            }
            Text(
                subtitle,
                color = if (s.listening) AccentGreen else TextSecondary,
                fontSize = 12.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
        Spacer(Modifier.width(10.dp))
        StatusPill(s)
    }
}

@Composable
private fun StatusPill(s: UiState) {
    val pulse by rememberInfiniteTransition(label = "pulse").animateFloat(
        0.35f, 1f,
        infiniteRepeatable(tween(1100, easing = FastOutSlowInEasing), RepeatMode.Reverse),
        label = "pulseAlpha"
    )
    val shape = RoundedCornerShape(50)
    val color = when {
        s.listening -> AccentGreen
        s.statusText.contains("授权") || s.statusText.contains("等待") || s.statusText.contains("搜索") -> AccentAmber
        else -> AccentRed
    }
    Row(
        modifier = Modifier
            .clip(shape)
            .background(Color.White.copy(alpha = 0.08f))
            .border(
                1.dp,
                Brush.linearGradient(listOf(Color.White.copy(alpha = 0.42f), Color.White.copy(alpha = 0.08f))),
                shape
            )
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            Modifier
                .size(8.dp)
                .clip(RoundedCornerShape(50))
                .background(color.copy(alpha = if (s.listening) 1f else pulse))
        )
        Spacer(Modifier.width(6.dp))
        Text(s.statusText, color = TextPrimary, fontSize = 11.sp, fontWeight = FontWeight.Medium, maxLines = 1)
    }
}

// ---------------- Live tab cards ----------------

@Composable
private fun HeroCard(s: UiState) {
    GlassCard(Modifier.fillMaxWidth(), accent = AccentCyan) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                SectionLabel("合加速度 · |a|")
                Spacer(Modifier.height(2.dp))
                Row(verticalAlignment = Alignment.Bottom) {
                    Text(
                        fmt(s.magnitude, 2),
                        color = TextPrimary,
                        fontSize = 46.sp,
                        fontWeight = FontWeight.Light,
                        fontFamily = FontFamily.Monospace,
                        lineHeight = 50.sp
                    )
                    Text(
                        " g",
                        color = TextSecondary,
                        fontSize = 15.sp,
                        modifier = Modifier.padding(bottom = 9.dp)
                    )
                }
            }
            MagnitudeRing(s.magnitude)
        }
        Spacer(Modifier.height(12.dp))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            AxisTile("X", s.lastSampleX, AccentCyan, Modifier.weight(1f))
            AxisTile("Y", s.lastSampleY, AccentGreen, Modifier.weight(1f))
            AxisTile("Z", s.lastSampleZ, AccentViolet, Modifier.weight(1f))
        }
        Spacer(Modifier.height(12.dp))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            MiniStat("速率", String.format(Locale.US, "%.1f Hz", s.hz), Modifier.weight(1f))
            MiniStat("样本", String.format(Locale.US, "%,d", s.sampleCount), Modifier.weight(1f))
            MiniStat("载荷", "${s.payloadCount} 包", Modifier.weight(1f))
        }
    }
}

@Composable
private fun MagnitudeRing(magnitude: Double) {
    val fraction = (magnitude / 2.0).coerceIn(0.0, 1.0).toFloat()
    Box(Modifier.size(78.dp), contentAlignment = Alignment.Center) {
        Canvas(Modifier.fillMaxSize()) {
            val stroke = 6.dp.toPx()
            val inset = stroke / 2f
            val arcSize = Size(size.width - stroke, size.height - stroke)
            val topLeft = Offset(inset, inset)
            drawArc(
                color = Color.White.copy(alpha = 0.10f),
                startAngle = 140f,
                sweepAngle = 260f,
                useCenter = false,
                topLeft = topLeft,
                size = arcSize,
                style = Stroke(width = stroke, cap = StrokeCap.Round)
            )
            drawArc(
                brush = Brush.sweepGradient(listOf(AccentCyan, AccentBlue, AccentViolet, AccentCyan)),
                startAngle = 140f,
                sweepAngle = 260f * fraction,
                useCenter = false,
                topLeft = topLeft,
                size = arcSize,
                style = Stroke(width = stroke, cap = StrokeCap.Round)
            )
        }
        Text("±2g", color = TextSecondary, fontSize = 10.sp, fontFamily = FontFamily.Monospace)
    }
}

@Composable
private fun AxisTile(axis: String, value: Double, color: Color, modifier: Modifier = Modifier) {
    val shape = RoundedCornerShape(16.dp)
    Column(
        modifier = modifier
            .clip(shape)
            .background(Color.White.copy(alpha = 0.055f))
            .border(1.dp, Color.White.copy(alpha = 0.10f), shape)
            .padding(horizontal = 10.dp, vertical = 8.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(6.dp).clip(RoundedCornerShape(50)).background(color))
            Spacer(Modifier.width(5.dp))
            Text(axis, color = TextSecondary, fontSize = 10.sp, fontWeight = FontWeight.SemiBold)
        }
        Spacer(Modifier.height(2.dp))
        Text(signed(value), color = TextPrimary, fontSize = 17.sp, fontFamily = FontFamily.Monospace, maxLines = 1)
    }
}

@Composable
private fun MiniStat(label: String, value: String, modifier: Modifier = Modifier) {
    Column(modifier.padding(vertical = 2.dp)) {
        Text(label, color = TextSecondary, fontSize = 10.sp, letterSpacing = 0.8.sp)
        Spacer(Modifier.height(1.dp))
        Text(value, color = TextPrimary, fontSize = 13.sp, fontFamily = FontFamily.Monospace, maxLines = 1)
    }
}

@Composable
private fun WaveCard(s: UiState, wave: WaveBuffer) {
    GlassCard(Modifier.fillMaxWidth(), accent = AccentViolet) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            SectionLabel("实时波形", Modifier.weight(1f))
            Text("三轴独立自动量程", color = TextSecondary, fontSize = 10.sp)
        }
        Spacer(Modifier.height(8.dp))
        val shape = RoundedCornerShape(18.dp)
        Box(
            Modifier
                .fillMaxWidth()
                .clip(shape)
                .background(Color.Black.copy(alpha = 0.20f))
                .border(1.dp, Color.White.copy(alpha = 0.08f), shape)
                .padding(10.dp)
        ) {
            WaveformChannels(
                wave = wave,
                xValue = s.lastSampleX,
                yValue = s.lastSampleY,
                zValue = s.lastSampleZ,
                modifier = Modifier.fillMaxWidth()
            )
        }
        Spacer(Modifier.height(8.dp))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text("窗口 ${wave.capacity} 点", color = TextSecondary, fontSize = 10.sp)
            Text("基准 ${s.watchIntervalMs} ms", color = TextSecondary, fontSize = 10.sp)
            Text(
                if (s.watchRunning) "手表采样中" else "手表未采样",
                color = if (s.watchRunning) AccentGreen else TextSecondary,
                fontSize = 10.sp
            )
        }
    }
}

@Composable
private fun MetricsCard(s: UiState) {
    GlassCard(Modifier.fillMaxWidth(), accent = AccentBlue) {
        SectionLabel("运动指标")
        Spacer(Modifier.height(10.dp))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            MetricTile(
                "运动状态", s.activity,
                String.format(Locale.US, "%d 步 · %.0f spm", s.steps, s.cadence),
                AccentGreen, Modifier.weight(1f)
            )
            MetricTile("信号强度", "RMS ${fmt(s.rms)}", "峰值 ${fmt(s.peak)} g", AccentCyan, Modifier.weight(1f))
        }
        Spacer(Modifier.height(10.dp))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            MetricTile(
                "姿态", "俯仰 ${fmt(s.pitch, 0)}°", "横滚 ${fmt(s.roll, 0)}°", AccentViolet, Modifier.weight(1f)
            )
            MetricTile(
                "数据链路", "${s.frames} 帧",
                "丢帧 ${s.lostFrames} · 间隔异常 ${s.gaps}",
                if (s.lostFrames > 0 || s.linkStale) AccentAmber else AccentBlue,
                Modifier.weight(1f)
            )
        }
        if (s.linkStale) {
            Spacer(Modifier.height(10.dp))
            Text(
                "超过 3 秒未收到新手环帧，请检查手环页面是否仍在采样。",
                color = AccentAmber,
                fontSize = 11.sp,
                lineHeight = 15.sp
            )
        }
    }
}

@Composable
private fun MetricTile(
    title: String,
    big: String,
    small: String,
    accent: Color,
    modifier: Modifier = Modifier
) {
    val shape = RoundedCornerShape(18.dp)
    Column(
        modifier = modifier
            .clip(shape)
            .background(Color.White.copy(alpha = 0.055f))
            .border(1.dp, Color.White.copy(alpha = 0.10f), shape)
            .padding(horizontal = 12.dp, vertical = 10.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(5.dp).clip(RoundedCornerShape(50)).background(accent))
            Spacer(Modifier.width(5.dp))
            Text(title, color = TextSecondary, fontSize = 10.sp, letterSpacing = 0.8.sp)
        }
        Spacer(Modifier.height(4.dp))
        Text(big, color = TextPrimary, fontSize = 16.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
        Spacer(Modifier.height(2.dp))
        Text(small, color = TextSecondary, fontSize = 11.sp, maxLines = 1)
    }
}

// ---------------- Control tab cards ----------------

@Composable
private fun LinkCard(s: UiState, vm: SensorViewModel) {
    GlassCard(Modifier.fillMaxWidth(), accent = AccentBlue) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            SectionLabel("连接与设备", Modifier.weight(1f))
            GlassChip("重新连接", false, { vm.reconnect() }, Modifier)
        }
        Spacer(Modifier.height(8.dp))
        InfoRow("状态", s.statusText + if (s.listening) " · 监听中" else "")
        InfoRow(
            "节点",
            if (s.nodeName.isBlank() && s.nodeId.isBlank()) "—"
            else s.nodeName.ifBlank { "未命名节点" } + if (s.nodeId.isNotBlank()) "  (${s.nodeId.take(20)})" else ""
        )
        InfoRow(
            "手环应用",
            when (s.wearAppInstalled) {
                true -> "已安装"
                false -> "未安装 / 包名不一致"
                null -> "未知"
            }
        )
        InfoRow("手机签名", s.apkCertShort.ifBlank { "—" } + "…")
        InfoRow(
            "设备",
            listOf(s.deviceBrand, s.deviceModel).filter { it.isNotBlank() }.joinToString(" ").ifBlank { "—" }
        )
        InfoRow(
            "系统",
            listOf(s.deviceOs, s.devicePlatform, s.deviceType).filter { it.isNotBlank() }.joinToString(" · ").ifBlank { "—" }
        )
        InfoRow("采样间隔", "${s.watchIntervalMs} ms" + if (s.watchRunning) " · 采样中" else " · 已停止")
        InfoRow("载荷 / 末包", "${s.payloadCount} 包 · ${s.lastPayloadSize} B")
        InfoRow("帧 / 样本", "${s.frames} 帧 / ${String.format(Locale.US, "%,d", s.sampleCount)} 样本")
        InfoRow("丢帧 / 间隔异常", "${s.lostFrames} / ${s.gaps}")
        InfoRow(
            "链路",
            when {
                s.linkStale -> "超过 3 秒无新帧"
                s.lastFrameAt > 0L -> "正常"
                else -> "等待首帧"
            },
            last = true
        )
    }
}

@Composable
private fun InfoRow(key: String, value: String, last: Boolean = false) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(key, color = TextSecondary, fontSize = 11.sp, modifier = Modifier.width(104.dp))
        Text(
            value,
            color = TextPrimary,
            fontSize = 12.sp,
            fontFamily = FontFamily.Monospace,
            modifier = Modifier.weight(1f),
            maxLines = 2,
            overflow = TextOverflow.Ellipsis
        )
    }
    if (!last) {
        Box(Modifier.fillMaxWidth().height(1.dp).background(Color.White.copy(alpha = 0.06f)))
    }
}

@Composable
private fun ControlCard(s: UiState, vm: SensorViewModel, onShare: () -> Unit) {
    GlassCard(Modifier.fillMaxWidth(), accent = AccentGreen) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            SectionLabel("手表控制", Modifier.weight(1f))
            Text(
                if (s.watchRunning) "采样中" else "已停止",
                color = if (s.watchRunning) AccentGreen else TextSecondary,
                fontSize = 11.sp,
                fontWeight = FontWeight.Medium
            )
        }
        Spacer(Modifier.height(10.dp))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            GlassButton(
                "开始采样", { vm.sendStartCommand() }, Modifier.weight(1f),
                accent = Color(0xFF1E88FF), accentEnd = Color(0xFF36D1FF)
            )
            GlassButton(
                "停止采样", { vm.sendStopCommand() }, Modifier.weight(1f),
                accent = Color(0xFFE5484D), accentEnd = Color(0xFFFF7A6B)
            )
        }
        Spacer(Modifier.height(12.dp))
        SectionLabel("采样间隔")
        Spacer(Modifier.height(6.dp))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            SensorViewModel.RATE_OPTIONS.forEach { ms ->
                GlassChip(
                    text = "$ms ms",
                    selected = s.watchIntervalMs == ms,
                    onClick = { vm.sendRate(ms) },
                    modifier = Modifier.weight(1f)
                )
            }
        }
        Spacer(Modifier.height(12.dp))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            GlassButton(
                if (s.recording) "停止记录" else "记录 CSV",
                { vm.toggleRecording() },
                Modifier.weight(1.35f),
                accent = if (s.recording) Color(0xFFE5484D) else Color(0xFF0FA97A),
                accentEnd = if (s.recording) Color(0xFFFF7A6B) else Color(0xFF3DDC97),
                height = 44.dp,
                fontSize = 13
            )
            GlassButton("PING", { vm.sendPingCommand() }, Modifier.weight(0.8f), height = 44.dp, fontSize = 12)
            GlassButton("清空", { vm.clearSession() }, Modifier.weight(0.8f), height = 44.dp, fontSize = 12)
        }
        if (s.recording || s.recordFile.isNotBlank()) {
            Spacer(Modifier.height(10.dp))
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(
                        if (s.recording) "正在记录" else "最近文件",
                        color = TextSecondary, fontSize = 10.sp, letterSpacing = 1.sp
                    )
                    Text(
                        s.recordFile.substringAfterLast('/').ifBlank { "—" },
                        color = TextPrimary,
                        fontSize = 12.sp,
                        fontFamily = FontFamily.Monospace,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        if (s.recording) "${s.recordRows} 行 · ${fmtDuration(s.recordDurationMs)}" else "${s.recordRows} 行",
                        color = AccentGreen.copy(alpha = 0.9f),
                        fontSize = 11.sp,
                        fontFamily = FontFamily.Monospace
                    )
                }
                if (!s.recording && s.recordFile.isNotBlank()) {
                    Spacer(Modifier.width(10.dp))
                    GlassChip("分享 CSV", false, onShare, Modifier)
                }
            }
        }
        Spacer(Modifier.height(8.dp))
        Text(
            "手机端需与手环应用同包名同签名 · 采集中保持手环端页面常亮",
            color = TextSecondary.copy(alpha = 0.75f),
            fontSize = 10.sp,
            lineHeight = 14.sp
        )
    }
}

// ---------------- Forward tab cards ----------------

@Composable
private fun NetworkCard(s: UiState, vm: SensorViewModel) {
    GlassCard(Modifier.fillMaxWidth(), accent = AccentViolet) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            SectionLabel("网络转发", Modifier.weight(1f))
            ForwardPill(s)
        }
        Spacer(Modifier.height(10.dp))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            GlassChip(
                "UDP", selected = s.forwardTransport == Transport.UDP,
                onClick = { vm.updateForwardTransport(Transport.UDP) },
                modifier = Modifier.weight(1f), enabled = !s.forwardEnabled
            )
            GlassChip(
                "TCP", selected = s.forwardTransport == Transport.TCP,
                onClick = { vm.updateForwardTransport(Transport.TCP) },
                modifier = Modifier.weight(1f), enabled = !s.forwardEnabled
            )
        }
        Spacer(Modifier.height(10.dp))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            GlassField(
                value = s.forwardHost,
                onValueChange = vm::updateForwardHost,
                label = "目标主机",
                modifier = Modifier.weight(1.6f),
                enabled = !s.forwardEnabled
            )
            GlassField(
                value = s.forwardPort,
                onValueChange = vm::updateForwardPort,
                label = "端口",
                modifier = Modifier.weight(1f),
                enabled = !s.forwardEnabled
            )
        }
        Spacer(Modifier.height(10.dp))
        GlassButton(
            text = if (s.forwardEnabled) "停止网络转发" else "开始网络转发",
            onClick = { vm.toggleForwarding() },
            modifier = Modifier.fillMaxWidth(),
            accent = if (s.forwardEnabled) Color(0xFFE5484D) else Color(0xFF5B5BF6),
            accentEnd = if (s.forwardEnabled) Color(0xFFFF7A6B) else Color(0xFF9B6BFF),
            height = 46.dp,
            fontSize = 13
        )
        Spacer(Modifier.height(10.dp))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            MiniStat("数据包", s.forwardChunks.toString(), Modifier.weight(1f))
            MiniStat("流量", fmtBytes(s.forwardBytes), Modifier.weight(1f))
            MiniStat("错误", s.forwardErrors.toString(), Modifier.weight(1f))
            MiniStat("丢弃", s.forwardDropped.toString(), Modifier.weight(1f))
        }
        if (s.forwardLastError.isNotBlank()) {
            Spacer(Modifier.height(6.dp))
            Text(s.forwardLastError, color = AccentRed, fontSize = 10.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
        Spacer(Modifier.height(6.dp))
        Text(
            "每帧按 CSV 行转发，首包为 # 注释头；TCP 断线自动重试，UDP 无连接。",
            color = TextSecondary.copy(alpha = 0.75f),
            fontSize = 10.sp,
            lineHeight = 14.sp
        )
        Spacer(Modifier.height(4.dp))
        Text(
            "收不到/超时排查：电脑防火墙放行该端口（专用网络），目标填电脑 WLAN 局域网 IP，手机与电脑连同一 Wi-Fi 且未开 AP 隔离。",
            color = AccentAmber.copy(alpha = 0.9f),
            fontSize = 10.sp,
            lineHeight = 14.sp
        )
    }
}

@Composable
private fun StreamFormatCard() {
    GlassCard(Modifier.fillMaxWidth(), accent = AccentCyan) {
        SectionLabel("流格式 · 接收端示例")
        Spacer(Modifier.height(8.dp))
        Text(
            "# sensor-forward stream v1.1, format=csv\n" +
                "device_time_ms,seq,x_g,y_g,z_g,|a|_g,\n" +
                "lin_x,lin_y,lin_z,steps,activity",
            color = Color(0xFFB9C7DF),
            fontSize = 10.sp,
            fontFamily = FontFamily.Monospace,
            lineHeight = 15.sp
        )
        Spacer(Modifier.height(10.dp))
        Text(
            "python tools/receiver.py --mode udp --port 9000 --out session.csv",
            color = AccentCyan.copy(alpha = 0.9f),
            fontSize = 10.sp,
            fontFamily = FontFamily.Monospace,
            lineHeight = 15.sp
        )
        Spacer(Modifier.height(8.dp))
        Text(
            "数据与 CSV 文件内容一致；转发不受记录开关影响，可同时进行。",
            color = TextSecondary.copy(alpha = 0.75f),
            fontSize = 10.sp,
            lineHeight = 14.sp
        )
    }
}

@Composable
private fun ForwardPill(s: UiState) {
    val (label, color) = when {
        !s.forwardEnabled -> "未开启" to TextSecondary
        s.forwardState == "CONNECTED" -> "已连接" to AccentGreen
        s.forwardState == "CONNECTING" -> "连接中" to AccentAmber
        s.forwardState == "RETRYING" -> "重试中" to AccentAmber
        else -> s.forwardState to AccentRed
    }
    val shape = RoundedCornerShape(50)
    Row(
        modifier = Modifier
            .clip(shape)
            .background(Color.White.copy(alpha = 0.07f))
            .border(1.dp, Color.White.copy(alpha = 0.16f), shape)
            .padding(horizontal = 10.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(Modifier.size(6.dp).clip(RoundedCornerShape(50)).background(color))
        Spacer(Modifier.width(5.dp))
        Text(
            if (s.forwardEnabled) "${s.forwardTransport.name} · $label" else label,
            color = if (s.forwardEnabled) TextPrimary else TextSecondary,
            fontSize = 10.sp,
            fontWeight = FontWeight.Medium,
            maxLines = 1
        )
    }
}

// ---------------- Share ----------------

private fun shareCsv(context: Context, file: File?) {
    if (file == null || !file.exists()) return
    try {
        val uri = FileProvider.getUriForFile(context, context.packageName + ".files", file)
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/csv"
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, file.name)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        context.startActivity(Intent.createChooser(intent, "分享 CSV"))
    } catch (_: Exception) {
    }
}
