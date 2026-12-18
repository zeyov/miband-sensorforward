package com.sensorforward.gesture.ui

import android.net.Uri
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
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
                    } ?: return@withContext "读取文件失败"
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
                notice = "已导入自定义模型，推理后端将自动选择 NPU 或 CPU"
            } else {
                notice = result
            }
        }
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
            overline = "MODEL",
            title = "模型",
            subtitle = "LiteRT · Qualcomm NPU 优先，自动回退 CPU",
        )

        GlassCard(padding = PaddingValues(20.dp)) {
            Row {
                Column(Modifier.weight(1f)) {
                    Text("当前模型", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Spacer(Modifier.height(4.dp))
                    Text(
                        if (state.modelSource == AppPrefs.SOURCE_CUSTOM) "自定义模型" else "内置手势模型",
                        style = MaterialTheme.typography.titleLarge,
                    )
                }
                StatusPill(
                    text = state.backend,
                    dot = if (state.backend.contains("NPU")) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Spacer(Modifier.height(16.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                StatTile("类别", "${cfg?.classes?.size ?: 7}", Modifier.weight(1f))
                StatTile("输入", "${cfg?.windowFrames ?: 20}×5", Modifier.weight(1f))
                StatTile("窗口", "${"%.2f".format(cfg?.windowSeconds ?: 0.8)}s", Modifier.weight(1f))
            }
            Spacer(Modifier.height(10.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                StatTile("标签窗", "${"%.2f".format(cfg?.labelWindowSeconds ?: 0.48)}s", Modifier.weight(1f))
                StatTile("采样", "${cfg?.sampleRateHz?.toInt() ?: 25} Hz", Modifier.weight(1f))
                StatTile("推理", if (state.inferenceMs > 0f) "${"%.1f".format(state.inferenceMs)} ms" else "—", Modifier.weight(1f))
            }
        }

        if (cfg != null) {
            GlassCard {
                SectionHeader("识别类别", "随内置配置加载，自定义模型需保持 7 类输出")
                Spacer(Modifier.height(12.dp))
                cfg.classes.chunked(2).forEach { pair ->
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        pair.forEach { name ->
                            TagChip(
                                text = name,
                                color = androidx.compose.ui.graphics.Color(cfg.colorFor(name)),
                                filled = true,
                                modifier = Modifier.weight(1f),
                            )
                        }
                        if (pair.size == 1) Spacer(Modifier.weight(1f))
                    }
                    Spacer(Modifier.height(8.dp))
                }
            }
        }

        GlassCard {
            SectionHeader("导入自定义模型", "选择 LiteRT .tflite 文件；导入前会先做 CPU 校验")
            Spacer(Modifier.height(12.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                MonochromeButton(
                    text = if (busy) "校验中…" else "选择模型文件",
                    onClick = { picker.launch(arrayOf("*/*")) },
                    modifier = Modifier.weight(1f),
                    enabled = !busy && !state.serviceRunning,
                )
                MonochromeButton(
                    text = "恢复内置",
                    onClick = {
                        AppPrefs.setModelSource(context, AppPrefs.SOURCE_BUNDLED)
                        GestureRepository.update { it.copy(message = "", modelSource = AppPrefs.SOURCE_BUNDLED) }
                        GestureControlService.reloadModel(context)
                        notice = "已切换回内置模型"
                    },
                    modifier = Modifier.weight(1f),
                    enabled = !busy && !state.serviceRunning && (state.modelSource == AppPrefs.SOURCE_CUSTOM || hasCustom),
                    inverted = true,
                )
            }
            if (state.serviceRunning) {
                Spacer(Modifier.height(8.dp))
                Text("请先停止手势控制再更换模型", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (notice.isNotBlank()) {
                Spacer(Modifier.height(10.dp))
                Text(notice, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }

        GlassCard(padding = PaddingValues(16.dp)) {
            Text("加速说明", fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
            Spacer(Modifier.height(6.dp))
            Text(
                "应用优先使用高通 NPU（QNN HTP，高性能模式）编译并推理，已内置 Hexagon v81 运行库以适配骁龙 8 Elite Gen 5（SM8850）。" +
                    "若设备 SoC、驱动或模型算子不被 NPU 支持，会自动回退到 LiteRT CPU 后端，功能不受影响。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (Build.VERSION.SDK_INT >= 31) {
                Spacer(Modifier.height(8.dp))
                Text("SoC: ${Build.SOC_MODEL} · ${Build.HARDWARE}", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Spacer(Modifier.height(6.dp))
            Text(
                "模型转换：gesture-android/tools/convert_model.py",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}
