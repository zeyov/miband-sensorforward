package com.sensorforward.gesture.ui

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
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.sensorforward.gesture.AppPrefs
import com.sensorforward.gesture.GestureUiState
import com.sensorforward.gesture.actions.PhoneAction

@Composable
fun GestureMapScreen(state: GestureUiState) {
    val context = LocalContext.current
    val cfg = state.config
    val resumeTick = rememberResumeTick()
    val accessibility = remember(resumeTick) { Permissions.accessibilityGranted(context) }
    var mappings by remember(cfg, resumeTick) {
        mutableStateOf(cfg?.let { AppPrefs.getMappings(context, it.classes) } ?: emptyMap())
    }
    var editingGesture by remember { mutableStateOf<String?>(null) }
    val scroll = rememberScrollState()

    Column(
        modifier = Modifier
            .fillMaxSize()
            .statusBarsPadding()
            .verticalScroll(scroll)
            .padding(horizontal = 20.dp)
            .padding(top = 14.dp, bottom = 120.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        ScreenHeader(
            overline = "MAPPING",
            title = "手势映射",
            subtitle = if (cfg != null) "${cfg.classes.size} 个类别 · 触发后执行一次" else "等待模型",
        )

        if (!accessibility) {
            GlassCard(padding = PaddingValues(14.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("无障碍未开启", fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                        Text(
                            "返回、主页、滑动、锁屏、截屏等操作需要无障碍服务",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Spacer(Modifier.width(10.dp))
                    SmallActionButton("去开启") { Permissions.openAccessibilitySettings(context) }
                }
            }
        }

        if (cfg != null) {
            GlassCard(padding = PaddingValues(6.dp)) {
                cfg.classes.forEachIndexed { index, gesture ->
                    val actionId = mappings[gesture] ?: "NONE"
                    val action = PhoneAction.fromId(actionId)
                    val color = Color(cfg.colorFor(gesture))
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { editingGesture = gesture }
                            .padding(horizontal = 12.dp, vertical = 11.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        TagChip(text = gesture, color = color, filled = true)
                        Spacer(Modifier.width(10.dp))
                        Column(Modifier.weight(1f)) {
                            Text(action.label, fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                            if (action.requiresAccessibility && !accessibility) {
                                Text("需要无障碍", fontSize = 11.sp, color = MaterialTheme.colorScheme.error)
                            } else if (action.requiresApi > android.os.Build.VERSION.SDK_INT) {
                                Text("当前系统版本不支持", fontSize = 11.sp, color = MaterialTheme.colorScheme.error)
                            }
                        }
                        Icon(
                            Icons.Rounded.ChevronRight,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    if (index != cfg.classes.lastIndex) {
                        HorizontalDivider(
                            modifier = Modifier.padding(horizontal = 12.dp),
                            thickness = 1.dp,
                            color = MaterialTheme.colorScheme.outlineVariant,
                        )
                    }
                }
            }

            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                SmallActionButton("恢复默认映射", modifier = Modifier.weight(1f)) {
                    AppPrefs.resetMappings(context, cfg.classes)
                    mappings = AppPrefs.getMappings(context, cfg.classes)
                }
            }
            Text(
                "提示：默认把「静止」设为无操作，其他类别可按习惯自由替换；同一手势在回到静止前只触发一次，并带有 0.9s 防抖。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        } else {
            GlassCard {
                Text("模型尚未加载，无法读取手势类别。", style = MaterialTheme.typography.bodySmall)
            }
        }
    }

    val editing = editingGesture
    if (editing != null && cfg != null) {
        val current = mappings[editing] ?: "NONE"
        AlertDialog(
            onDismissRequest = { editingGesture = null },
            title = {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    TagChip(text = editing, color = Color(cfg.colorFor(editing)), filled = true)
                    Spacer(Modifier.width(8.dp))
                    Text("映射操作", style = MaterialTheme.typography.titleMedium)
                }
            },
            text = {
                Column(
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    PhoneAction.selectable().forEach { option ->
                        val unsupported = option.requiresApi > android.os.Build.VERSION.SDK_INT
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable(enabled = !unsupported) {
                                    AppPrefs.setMapping(context, editing, option.name)
                                    mappings = mappings.toMutableMap().also { it[editing] = option.name }
                                    editingGesture = null
                                }
                                .padding(vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            RadioButton(
                                selected = current == option.name,
                                onClick = {
                                    AppPrefs.setMapping(context, editing, option.name)
                                    mappings = mappings.toMutableMap().also { it[editing] = option.name }
                                    editingGesture = null
                                },
                                enabled = !unsupported,
                            )
                            Text(
                                option.label + if (unsupported) "（需 Android ${option.requiresApi}+）" else "",
                                fontSize = 14.sp,
                                color = if (unsupported) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface,
                            )
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { editingGesture = null }) { Text("关闭") }
            },
        )
    }
}
