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
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Accessibility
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
            title = "手势映射",
            subtitle = if (cfg != null) "${cfg.classes.size} 类" else null,
            trailing = {
                if (!accessibility) {
                    CircleIconButton(
                        icon = Icons.Rounded.Accessibility,
                        contentDescription = "开启无障碍服务",
                        onClick = { Permissions.openAccessibilitySettings(context) },
                    )
                }
            },
        )

        if (cfg != null) {
            GlassCard(padding = PaddingValues(6.dp)) {
                cfg.classes.forEachIndexed { index, gesture ->
                    val actionId = mappings[gesture] ?: "NONE"
                    val action = PhoneAction.fromId(actionId)
                    val color = Color(cfg.colorFor(gesture))
                    val unavailable = (action.requiresAccessibility && !accessibility) || action.requiresApi > android.os.Build.VERSION.SDK_INT
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { editingGesture = gesture }
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        TagChip(text = gesture, color = color, filled = true)
                        Spacer(Modifier.weight(1f))
                        Icon(
                            action.icon(),
                            contentDescription = null,
                            tint = if (unavailable) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(18.dp),
                        )
                        Spacer(Modifier.width(6.dp))
                        Text(action.label, fontWeight = FontWeight.SemiBold, fontSize = 14.sp, maxLines = 1)
                        Spacer(Modifier.width(4.dp))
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

            SmallActionButton(
                text = "恢复默认",
                modifier = Modifier.fillMaxWidth(),
                onClick = {
                    AppPrefs.resetMappings(context, cfg.classes)
                    mappings = AppPrefs.getMappings(context, cfg.classes)
                },
            )
        } else {
            GlassCard {
                Text("—", style = MaterialTheme.typography.bodySmall)
            }
        }
    }

    val editing = editingGesture
    if (editing != null && cfg != null) {
        val current = mappings[editing] ?: "NONE"
        AlertDialog(
            onDismissRequest = { editingGesture = null },
            title = { TagChip(text = editing, color = Color(cfg.colorFor(editing)), filled = true) },
            text = {
                Column(
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(0.dp),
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
                                .padding(vertical = 2.dp),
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
                            Icon(
                                option.icon(),
                                contentDescription = null,
                                tint = if (unsupported) MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f) else MaterialTheme.colorScheme.onSurface,
                                modifier = Modifier.size(18.dp),
                            )
                            Spacer(Modifier.width(10.dp))
                            Text(
                                option.label + if (unsupported) " (Android ${option.requiresApi}+)" else "",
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
