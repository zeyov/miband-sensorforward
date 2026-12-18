package com.sensorforward.gesture.ui

import android.content.Context
import android.content.Intent
import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.BarChart
import androidx.compose.material.icons.rounded.Block
import androidx.compose.material.icons.rounded.CloudUpload
import androidx.compose.material.icons.rounded.DeleteSweep
import androidx.compose.material.icons.rounded.Description
import androidx.compose.material.icons.rounded.DirectionsWalk
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.Explore
import androidx.compose.material.icons.rounded.FiberManualRecord
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.Link
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material.icons.rounded.Speed
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material.icons.rounded.SwapHoriz
import androidx.compose.material.icons.rounded.Wifi
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.FileProvider
import com.sensorforward.gesture.GestureRepository
import com.sensorforward.gesture.GestureUiState
import com.sensorforward.gesture.service.GestureControlService
import java.io.File
import java.util.Locale
import kotlin.math.roundToInt

private fun f2(v: Double, digits: Int = 2): String = String.format(Locale.US, "%.${digits}f", v)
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
fun ForwardScreen(state: GestureUiState) {
    val context = LocalContext.current
    val wave = GestureRepository.wave
    var showLogs by remember { mutableStateOf(false) }
    var showInfo by remember { mutableStateOf(false) }
    val dark = MaterialTheme.colorScheme.background.luminanceIsDark()

    Column(
        modifier = Modifier
            .fillMaxSize()
            .statusBarsPadding()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp)
            .padding(top = 14.dp, bottom = 120.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        ScreenHeader(
            title = "传感转发",
            subtitle = if (state.bandReady) (if (state.watchRunning) "采样中" else "监听中") else state.bandStatus,
            trailing = {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    CircleIconButton(
                        icon = Icons.Rounded.Info,
                        contentDescription = "设备信息",
                        onClick = { showInfo = true },
                    )
                    CircleIconButton(
                        icon = Icons.Rounded.Description,
                        contentDescription = "运行日志",
                        onClick = { showLogs = true },
                    )
                }
            },
        )

        // ---- Live acceleration ----
        GlassCard(padding = PaddingValues(20.dp)) {
            Row(verticalAlignment = Alignment.Bottom) {
                Column(Modifier.weight(1f)) {
                    Text("|a|", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Row(verticalAlignment = Alignment.Bottom) {
                        Text(
                            f2(state.magnitude),
                            fontFamily = FontFamily.Monospace,
                            fontWeight = FontWeight.Bold,
                            fontSize = 40.sp,
                            lineHeight = 44.sp,
                        )
                        Text(
                            " g",
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            fontSize = 14.sp,
                            modifier = Modifier.padding(bottom = 7.dp),
                        )
                    }
                }
                StatusPill(
                    text = if (state.watchRunning) "采样中" else "已停止",
                    dot = if (state.watchRunning) Color(0xFF34D399) else MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Spacer(Modifier.height(12.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                AxisTile("X", state.lastSampleX, Modifier.weight(1f))
                AxisTile("Y", state.lastSampleY, Modifier.weight(1f))
                AxisTile("Z", state.lastSampleZ, Modifier.weight(1f))
            }
            Spacer(Modifier.height(10.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                ForwardMiniStat(Icons.Rounded.Speed, "${f2(state.hz, 1)}Hz", Modifier.weight(1f))
                ForwardMiniStat(Icons.Rounded.BarChart, "${state.frames}帧", Modifier.weight(1f))
                ForwardMiniStat(Icons.Rounded.Link, "${state.sampleCount}", Modifier.weight(1f))
            }
        }

        // ---- Waveform ----
        GlassCard {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("实时波形", style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                Text("${state.watchIntervalMs}ms · ${wave.capacity}", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Spacer(Modifier.height(12.dp))
            ForwardWaveform(
                wave = wave,
                xValue = state.lastSampleX,
                yValue = state.lastSampleY,
                zValue = state.lastSampleZ,
                modifier = Modifier.fillMaxWidth(),
            )
        }

        // ---- Motion metrics ----
        GlassCard {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    MetricTile(
                        title = "运动",
                        big = state.activity,
                        small = "${state.steps} 步 · ${state.cadence.roundToInt()} spm",
                        modifier = Modifier.weight(1f),
                    )
                    MetricTile(
                        title = "信号",
                        big = "RMS ${f2(state.rms)}",
                        small = "峰值 ${f2(state.peak)} g",
                        modifier = Modifier.weight(1f),
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    MetricTile(
                        title = "姿态",
                        big = "俯仰 ${f2(state.pitch, 0)}°",
                        small = "横滚 ${f2(state.roll, 0)}°",
                        modifier = Modifier.weight(1f),
                    )
                    MetricTile(
                        title = "链路",
                        big = "${state.frames} 帧",
                        small = "丢帧 ${state.lostFrames} · 异常 ${state.gaps}",
                        modifier = Modifier.weight(1f),
                    )
                }
            }
            if (state.linkStale) {
                Spacer(Modifier.height(8.dp))
                Text(
                    "3 秒无新帧",
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }

        // ---- Watch sampling + CSV recording ----
        GlassCard {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("采样与录制", style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                Text(
                    if (state.recording) "录制中 ${state.recordRows} 行 · ${fmtDuration(state.recordDurationMs)}" else "",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Spacer(Modifier.height(12.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                MonochromeButton(
                    text = "开始采样",
                    onClick = { GestureControlService.sendStart(context) },
                    modifier = Modifier.weight(1f),
                    leadingIcon = Icons.Rounded.PlayArrow,
                )
                MonochromeButton(
                    text = "停止采样",
                    onClick = { GestureControlService.sendStop(context) },
                    modifier = Modifier.weight(1f),
                    inverted = true,
                    leadingIcon = Icons.Rounded.Stop,
                )
            }
            Spacer(Modifier.height(10.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                GestureControlService.RATE_OPTIONS.forEach { ms ->
                    SelectChip(
                        text = "$ms ms",
                        selected = state.watchIntervalMs == ms,
                        onClick = { GestureControlService.sendRate(context, ms) },
                        modifier = Modifier.weight(1f),
                    )
                }
            }
            Spacer(Modifier.height(10.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                MonochromeButton(
                    text = if (state.recording) "停止录制" else "录制 CSV",
                    onClick = { GestureControlService.toggleRecording(context) },
                    modifier = Modifier.weight(1f),
                    inverted = state.recording,
                    leadingIcon = if (state.recording) Icons.Rounded.Stop else Icons.Rounded.FiberManualRecord,
                )
                if (!state.recording && state.recordFile.isNotBlank()) {
                    CircleIconButton(
                        icon = Icons.Rounded.Share,
                        contentDescription = "分享 CSV",
                        onClick = { shareCsv(context, state.recordFile) },
                    )
                }
                CircleIconButton(
                    icon = Icons.Rounded.Wifi,
                    contentDescription = "Ping 手环",
                    onClick = { GestureControlService.sendPing(context) },
                )
                CircleIconButton(
                    icon = Icons.Rounded.DeleteSweep,
                    contentDescription = "清空统计",
                    onClick = { GestureControlService.clearSession(context) },
                )
            }
            if (state.recordFile.isNotBlank()) {
                Spacer(Modifier.height(8.dp))
                Text(
                    state.recordFile.substringAfterLast('/'),
                    fontFamily = FontFamily.Monospace,
                    fontSize = 11.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                )
            }
        }

        // ---- Network forwarding ----
        GlassCard {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("网络转发", style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                ForwardPill(state)
            }
            Spacer(Modifier.height(12.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                SelectChip(
                    text = "UDP",
                    selected = state.forwardTransport == "UDP",
                    enabled = !state.forwardEnabled,
                    onClick = { GestureControlService.updateForwardTransport(context, "UDP") },
                    modifier = Modifier.weight(1f),
                )
                SelectChip(
                    text = "TCP",
                    selected = state.forwardTransport == "TCP",
                    enabled = !state.forwardEnabled,
                    onClick = { GestureControlService.updateForwardTransport(context, "TCP") },
                    modifier = Modifier.weight(1f),
                )
            }
            Spacer(Modifier.height(10.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = state.forwardHost,
                    onValueChange = { GestureControlService.updateForwardHost(context, it) },
                    modifier = Modifier.weight(1.55f),
                    enabled = !state.forwardEnabled,
                    singleLine = true,
                    label = { Text("主机") },
                    shape = RoundedCornerShape(14.dp),
                    textStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace),
                )
                OutlinedTextField(
                    value = state.forwardPort,
                    onValueChange = { GestureControlService.updateForwardPort(context, it) },
                    modifier = Modifier.weight(1f),
                    enabled = !state.forwardEnabled,
                    singleLine = true,
                    label = { Text("端口") },
                    shape = RoundedCornerShape(14.dp),
                    textStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace),
                )
            }
            Spacer(Modifier.height(10.dp))
            MonochromeButton(
                text = if (state.forwardEnabled) "停止转发" else "开始转发",
                onClick = { GestureControlService.toggleForwarding(context) },
                modifier = Modifier.fillMaxWidth(),
                inverted = state.forwardEnabled,
                leadingIcon = if (state.forwardEnabled) Icons.Rounded.Stop else Icons.Rounded.SwapHoriz,
            )
            Spacer(Modifier.height(10.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                ForwardMiniStat(Icons.Rounded.SwapHoriz, "${state.forwardChunks}", Modifier.weight(1f))
                ForwardMiniStat(Icons.Rounded.CloudUpload, fmtBytes(state.forwardBytes), Modifier.weight(1.2f))
                ForwardMiniStat(Icons.Rounded.ErrorOutline, "${state.forwardErrors}", Modifier.weight(1f))
                ForwardMiniStat(Icons.Rounded.Block, "${state.forwardDropped}", Modifier.weight(1f))
            }
            if (state.forwardLastError.isNotBlank()) {
                Spacer(Modifier.height(8.dp))
                Text(
                    state.forwardLastError,
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodySmall,
                    maxLines = 2,
                )
            }
            Spacer(Modifier.height(8.dp))
            Text(
                "python tools/receiver.py --mode ${state.forwardTransport.lowercase()} --port ${state.forwardPort.ifBlank { "9000" }} --out session.csv",
                fontFamily = FontFamily.Monospace,
                fontSize = 10.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2,
            )
        }
    }

    if (showLogs) {
        AlertDialog(
            onDismissRequest = { showLogs = false },
            title = {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("运行日志", style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                    SmallActionButton(text = "清空", onClick = { GestureControlService.clearLogs(context) })
                }
            },
            text = {
                if (state.logs.isEmpty()) {
                    Text("—", style = MaterialTheme.typography.bodySmall)
                } else {
                    LazyColumn(
                        modifier = Modifier.heightIn(max = 360.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        items(state.logs) { line ->
                            Text(
                                line,
                                fontFamily = FontFamily.Monospace,
                                fontSize = 11.sp,
                                lineHeight = 16.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showLogs = false }) { Text("关闭") }
            },
        )
    }

    if (showInfo) {
        val wear = when (state.wearAppInstalled) {
            true -> "已安装"
            false -> "未安装"
            null -> "—"
        }
        AlertDialog(
            onDismissRequest = { showInfo = false },
            title = { Text("设备信息", style = MaterialTheme.typography.titleMedium) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                    InfoLine("状态", state.bandStatus + if (state.listening) " · 监听中" else "")
                    InfoLine("节点", state.nodeName.ifBlank { state.nodeId.ifBlank { "—" } })
                    InfoLine("手环应用", wear)
                    InfoLine("签名", (state.apkCertShort.ifBlank { "—" }) + "…")
                    InfoLine("设备", listOf(state.deviceBrand, state.deviceModel).filter { it.isNotBlank() }.joinToString(" ").ifBlank { "—" })
                    InfoLine("系统", listOf(state.deviceOs, state.devicePlatform, state.deviceType).filter { it.isNotBlank() }.joinToString(" · ").ifBlank { "—" })
                    InfoLine("采样", "${state.watchIntervalMs} ms · ${if (state.watchRunning) "运行中" else "已停止"}")
                    InfoLine("载荷", "${state.payloadCount} 包 · ${state.lastPayloadSize} B")
                    InfoLine("样本", "${state.frames} 帧 / ${state.sampleCount}")
                    InfoLine("链路", when {
                        state.linkStale -> "3 秒无新帧"
                        state.lastFrameAt > 0L -> "正常"
                        else -> "等待首帧"
                    })
                }
            },
            confirmButton = {
                Row {
                    TextButton(onClick = { GestureControlService.reconnect(context) }) { Text("重连") }
                    TextButton(onClick = { showInfo = false }) { Text("关闭") }
                }
            },
        )
    }
}

@Composable
private fun ForwardPill(state: GestureUiState) {
    if (!state.forwardEnabled) {
        StatusPill("未开启", MaterialTheme.colorScheme.onSurfaceVariant)
        return
    }
    val (label, dot) = when (state.forwardState) {
        "CONNECTED" -> "已连接" to Color(0xFF34D399)
        "CONNECTING" -> "连接中" to Color(0xFFFBBF24)
        "RETRYING" -> "重试中" to Color(0xFFFBBF24)
        else -> state.forwardState to Color(0xFFF87171)
    }
    StatusPill("${state.forwardTransport} · $label", dot)
}

@Composable
private fun AxisTile(label: String, value: Double, modifier: Modifier = Modifier) {
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(14.dp))
            .background(MaterialTheme.colorScheme.surfaceVariant)
            .padding(horizontal = 10.dp, vertical = 7.dp),
    ) {
        Text(label, fontSize = 10.sp, fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(
            signed(value),
            fontFamily = FontFamily.Monospace,
            fontSize = 15.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
        )
    }
}

@Composable
private fun ForwardMiniStat(icon: ImageVector, text: String, modifier: Modifier = Modifier) {
    Row(
        modifier = modifier
            .clip(RoundedCornerShape(12.dp))
            .background(MaterialTheme.colorScheme.surfaceVariant)
            .padding(horizontal = 8.dp, vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(14.dp))
        Spacer(Modifier.width(5.dp))
        Text(text, fontSize = 11.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
    }
}

@Composable
private fun MetricTile(title: String, big: String, small: String, modifier: Modifier = Modifier) {
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(16.dp))
            .background(MaterialTheme.colorScheme.surfaceVariant)
            .padding(horizontal = 12.dp, vertical = 9.dp),
    ) {
        Text(title, color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 10.sp, fontWeight = FontWeight.SemiBold)
        Spacer(Modifier.height(3.dp))
        Text(big, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
        Spacer(Modifier.height(2.dp))
        Text(small, color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 11.sp, maxLines = 1)
    }
}

@Composable
private fun SelectChip(
    text: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    val cs = MaterialTheme.colorScheme
    Box(
        modifier = modifier
            .height(40.dp)
            .clip(RoundedCornerShape(14.dp))
            .background(if (selected) cs.primary else cs.surfaceVariant)
            .then(
                if (selected) Modifier else Modifier.border(1.dp, cs.outlineVariant, RoundedCornerShape(14.dp))
            )
            .clickable(enabled = enabled, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text,
            fontSize = 13.sp,
            fontWeight = FontWeight.SemiBold,
            color = when {
                !enabled && selected -> cs.onPrimary.copy(alpha = 0.6f)
                selected -> cs.onPrimary
                !enabled -> cs.onSurfaceVariant.copy(alpha = 0.5f)
                else -> cs.onSurface
            },
        )
    }
}

@Composable
private fun InfoLine(label: String, value: String) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(
            label,
            fontSize = 12.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.width(76.dp),
        )
        Text(
            value,
            fontSize = 12.sp,
            fontFamily = FontFamily.Monospace,
            modifier = Modifier.weight(1f),
            maxLines = 2,
        )
    }
}

private fun shareCsv(context: Context, path: String) {
    val file = if (path.isNotBlank()) File(path) else GestureControlService.latestCsvFile(context)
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
