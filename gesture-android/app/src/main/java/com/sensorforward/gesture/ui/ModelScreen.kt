package com.sensorforward.gesture.ui

import android.net.Uri
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.material.icons.rounded.Category
import androidx.compose.material.icons.rounded.FileOpen
import androidx.compose.material.icons.rounded.Memory
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Timer
import androidx.compose.material.icons.rounded.Widgets
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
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
import com.sensorforward.gesture.GestureRepository
import com.sensorforward.gesture.GestureUiState
import com.sensorforward.gesture.model.GestureEngine
import com.sensorforward.gesture.service.GestureControlService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

@Composable
fun ModelScreen(state: GestureUiState) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val cfg = state.config
    var busy by remember { mutableStateOf(false) }
    var notice by remember { mutableStateOf("") }
    val customFile = remember { AppPrefs.customModelFile(context) }
    var hasCustom by remember { mutableStateOf(customFile.exists()) }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        busy = true
        notice = ""
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                try {
                    val tmp = File(context.cacheDir, "import_model.tflite")
                    context.contentResolver.openInputStream(uri)?.use { input ->
                        tmp.outputStream().use { out -> input.copyTo(out) }
                    } ?: return@withContext "读取失败"
                    if (tmp.length() <= 0L) return@withContext "文件为空"
                    val problem = GestureEngine.validateCustomFile(context, tmp)
                    if (problem != null) {
                        tmp.delete()
                        return@withContext problem
                    }
                    customFile.parentFile?.mkdirs()
                    tmp.copyTo(customFile, overwrite = true)
                    tmp.delete()
                    null
                } catch (t: Throwable) {
                    "导入失败：${t.message ?: t.javaClass.simpleName}"
                }
            }
            busy = false
            if (result == null) {
                hasCustom = true
                AppPrefs.setModelSource(context, AppPrefs.SOURCE_CUSTOM)
                GestureRepository.update { it.copy(message = "", modelSource = AppPrefs.SOURCE_CUSTOM) }
                GestureControlService.reloadModel(context)
                notice = "已切换自定义模型"
            } else {
                notice = result
            }
        }
    }

    val backendShort = when {
        state.backend.contains("NPU") -> "NPU"
        state.backend == "CPU" -> "CPU"
        else -> "—"
    }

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
            title = "模型",
            subtitle = if (state.modelSource == AppPrefs.SOURCE_CUSTOM) "自定义" else "内置",
            trailing = {
                Row(
                    modifier = Modifier
                        .clip(RoundedCornerShape(50))
                        .background(MaterialTheme.colorScheme.onSurface)
                        .padding(horizontal = 11.dp, vertical = 7.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(Icons.Rounded.Memory, contentDescription = null, modifier = Modifier.size(16.dp), tint = MaterialTheme.colorScheme.surface)
                    Spacer(Modifier.width(5.dp))
                    Text(backendShort, fontSize = 13.sp, fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.surface)
                }
            },
        )

        GlassCard(padding = PaddingValues(20.dp)) {
            Row {
                Column(Modifier.weight(1f)) {
                    Text(
                        if (state.modelSource == AppPrefs.SOURCE_CUSTOM) "自定义模型" else "内置手势模型",
                        style = MaterialTheme.typography.titleLarge,
                    )
                }
            }
            Spacer(Modifier.height(14.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                MiniStat(icon = Icons.Rounded.Category, text = "${cfg?.classes?.size ?: 7} 类", modifier = Modifier.weight(1f))
                MiniStat(icon = Icons.Rounded.Widgets, text = "${cfg?.windowFrames ?: 20}×5", modifier = Modifier.weight(1f))
                MiniStat(icon = Icons.Rounded.Timer, text = if (state.inferenceMs > 0f) "${"%.1f".format(state.inferenceMs)}ms" else "${"%.2f".format(cfg?.windowSeconds ?: 0.8)}s", modifier = Modifier.weight(1f))
            }
        }

        if (cfg != null) {
            GlassCard {
                cfg.classes.chunked(2).forEachIndexed { rowIndex, pair ->
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        pair.forEach { name ->
                            TagChip(
                                text = name,
                                color = Color(cfg.colorFor(name)),
                                filled = true,
                                modifier = Modifier.weight(1f),
                            )
                        }
                        if (pair.size == 1) Spacer(Modifier.weight(1f))
                    }
                    if (rowIndex != cfg.classes.chunked(2).lastIndex) Spacer(Modifier.height(8.dp))
                }
            }
        }

        GlassCard {
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                MonochromeButton(
                    text = if (busy) "校验中…" else "导入",
                    onClick = { picker.launch(arrayOf("*/*")) },
                    modifier = Modifier.weight(1f),
                    enabled = !busy && !state.gestureActive,
                    leadingIcon = Icons.Rounded.FileOpen,
                )
                MonochromeButton(
                    text = "内置",
                    onClick = {
                        AppPrefs.setModelSource(context, AppPrefs.SOURCE_BUNDLED)
                        GestureRepository.update { it.copy(message = "", modelSource = AppPrefs.SOURCE_BUNDLED) }
                        GestureControlService.reloadModel(context)
                        notice = "已切换内置模型"
                    },
                    modifier = Modifier.weight(1f),
                    enabled = !busy && !state.gestureActive && (state.modelSource == AppPrefs.SOURCE_CUSTOM || hasCustom),
                    inverted = true,
                    leadingIcon = Icons.Rounded.Refresh,
                )
            }
            if (state.gestureActive) {
                Spacer(Modifier.height(8.dp))
                Text("识别中不可更换", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (notice.isNotBlank()) {
                Spacer(Modifier.height(8.dp))
                Text(notice, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(Icons.Rounded.Memory, contentDescription = null, modifier = Modifier.size(14.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(Modifier.width(6.dp))
            Text(
                "NPU 优先 · 自动回退 CPU" + if (Build.VERSION.SDK_INT >= 31) " · ${Build.SOC_MODEL}" else "",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun MiniStat(icon: androidx.compose.ui.graphics.vector.ImageVector, text: String, modifier: Modifier = Modifier) {
    Row(
        modifier = modifier
            .padding(vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(15.dp))
        Spacer(Modifier.width(5.dp))
        Text(text, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
    }
}
