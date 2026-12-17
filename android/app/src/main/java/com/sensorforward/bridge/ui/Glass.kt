package com.sensorforward.bridge.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.sensorforward.bridge.ui.theme.AccentCyan
import com.sensorforward.bridge.ui.theme.TextPrimary
import com.sensorforward.bridge.ui.theme.TextSecondary

/**
 * Animated ambient backdrop: deep gradient with slowly drifting colored orbs.
 * All glass surfaces sit on top of this layer and let it show through.
 */
@Composable
fun AmbientBackground(modifier: Modifier = Modifier) {
    // Time in seconds, updated at ~15 fps: slow drifting orbs do not need 60 fps redraws
    // of full-screen radial gradients (saves GPU/battery on low-end phones).
    var seconds by remember { mutableFloatStateOf(0f) }
    LaunchedEffect(Unit) {
        while (isActive) {
            delay(66L)
            seconds += 0.066f
        }
    }
    Canvas(modifier) {
        val s = seconds
        fun tri(period: Float): Float {
            val x = (s / period) % 2f
            return if (x <= 1f) x else 2f - x
        }
        val t1 = tri(14f)
        val t2 = tri(19f)
        val t3 = tri(24f)
        drawRect(
            brush = Brush.verticalGradient(
                listOf(Color(0xFF04060E), Color(0xFF0A1226), Color(0xFF05070F))
            )
        )
        val w = size.width
        val h = size.height
        fun orb(cx: Float, cy: Float, r: Float, color: Color, alpha: Float) {
            val center = Offset(cx, cy)
            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(color.copy(alpha = alpha), color.copy(alpha = alpha * 0.32f), Color.Transparent),
                    center = center,
                    radius = r
                ),
                radius = r,
                center = center
            )
        }
        orb(w * (0.12f + 0.22f * t1), h * (0.10f + 0.07f * t2), w * 0.68f, Color(0xFF2B6CFF), 0.55f)
        orb(w * (0.92f - 0.24f * t2), h * (0.28f + 0.12f * t1), w * 0.62f, Color(0xFF7C3AED), 0.44f)
        orb(w * (0.22f + 0.52f * t3), h * (0.86f - 0.12f * t1), w * 0.74f, Color(0xFF00C2E8), 0.30f)
        orb(w * (0.86f - 0.22f * t3), h * (0.80f + 0.10f * t2), w * 0.52f, Color(0xFF3DDC97), 0.16f)
    }
}

@Composable
fun GlassCard(
    modifier: Modifier = Modifier,
    radius: Dp = 28.dp,
    padding: Dp = 18.dp,
    accent: Color? = null,
    content: @Composable ColumnScope.() -> Unit
) {
    val shape = RoundedCornerShape(radius)
    val borderBrush = Brush.linearGradient(
        colors = listOf(
            Color.White.copy(alpha = 0.55f),
            Color.White.copy(alpha = 0.10f),
            (accent ?: Color.White).copy(alpha = 0.34f),
            Color.White.copy(alpha = 0.06f)
        )
    )
    Column(
        modifier = modifier
            .shadow(
                elevation = 18.dp,
                shape = shape,
                clip = false,
                ambientColor = Color.Black.copy(alpha = 0.55f),
                spotColor = (accent ?: Color(0xFF4C8DFF)).copy(alpha = 0.32f)
            )
            .clip(shape)
            .background(
                Brush.verticalGradient(
                    listOf(
                        Color.White.copy(alpha = 0.16f),
                        Color.White.copy(alpha = 0.065f),
                        Color.White.copy(alpha = 0.035f)
                    )
                )
            )
            .border(1.dp, borderBrush, shape)
            .padding(padding),
        content = content
    )
}

@Composable
fun SectionLabel(text: String, modifier: Modifier = Modifier) {
    Text(
        text = text,
        color = TextSecondary,
        fontSize = 10.sp,
        letterSpacing = 1.6.sp,
        fontWeight = FontWeight.SemiBold,
        modifier = modifier
    )
}

@Composable
fun GlassButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    accent: Color? = null,
    accentEnd: Color? = null,
    height: Dp = 48.dp,
    fontSize: Int = 14
) {
    val shape = RoundedCornerShape(height / 2)
    val bg = if (accent != null) {
        Brush.horizontalGradient(listOf(accent.copy(alpha = 0.92f), (accentEnd ?: accent).copy(alpha = 0.78f)))
    } else {
        Brush.horizontalGradient(listOf(Color.White.copy(alpha = 0.16f), Color.White.copy(alpha = 0.07f)))
    }
    val clickModifier = if (enabled) Modifier.clickable(onClick = onClick) else Modifier
    Box(
        modifier = modifier
            .height(height)
            .shadow(
                elevation = if (accent != null) 12.dp else 6.dp,
                shape = shape,
                clip = false,
                ambientColor = (accent ?: Color.Black).copy(alpha = 0.45f),
                spotColor = (accent ?: Color.Black).copy(alpha = 0.55f)
            )
            .clip(shape)
            .background(bg)
            .border(
                width = 1.dp,
                brush = Brush.linearGradient(
                    listOf(
                        Color.White.copy(alpha = if (accent != null) 0.55f else 0.40f),
                        Color.White.copy(alpha = 0.10f)
                    )
                ),
                shape = shape
            )
            .then(clickModifier)
            .padding(horizontal = 12.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = text,
            color = if (enabled) Color.White else Color.White.copy(alpha = 0.35f),
            fontSize = fontSize.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            textAlign = TextAlign.Center
        )
    }
}

@Composable
fun GlassChip(
    text: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true
) {
    val shape = RoundedCornerShape(50)
    val bg = if (selected) {
        Brush.horizontalGradient(listOf(Color(0xFF3B82F6).copy(alpha = 0.85f), Color(0xFF22D3EE).copy(alpha = 0.62f)))
    } else {
        Brush.horizontalGradient(listOf(Color.White.copy(alpha = 0.11f), Color.White.copy(alpha = 0.05f)))
    }
    val border = if (selected) {
        Brush.linearGradient(listOf(Color.White.copy(alpha = 0.75f), AccentCyan.copy(alpha = 0.45f)))
    } else {
        Brush.linearGradient(listOf(Color.White.copy(alpha = 0.30f), Color.White.copy(alpha = 0.08f)))
    }
    Box(
        modifier = modifier
            .height(36.dp)
            .clip(shape)
            .background(bg)
            .border(1.dp, border, shape)
            .then(if (enabled) Modifier.clickable(onClick = onClick) else Modifier)
            .padding(horizontal = 8.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = text,
            color = if (!enabled) Color.White.copy(alpha = 0.35f) else if (selected) Color.White else TextSecondary,
            fontSize = 12.sp,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
            maxLines = 1
        )
    }
}

@Composable
fun GlassField(
    value: String,
    onValueChange: (String) -> Unit,
    label: String,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    keyboardType: KeyboardType = KeyboardType.Text
) {
    val shape = RoundedCornerShape(16.dp)
    Column(
        modifier = modifier
            .clip(shape)
            .background(Color.White.copy(alpha = if (enabled) 0.07f else 0.035f))
            .border(
                1.dp,
                Brush.linearGradient(listOf(Color.White.copy(alpha = 0.32f), Color.White.copy(alpha = 0.08f))),
                shape
            )
            .padding(horizontal = 14.dp, vertical = 9.dp)
    ) {
        Text(label, color = TextSecondary, fontSize = 10.sp, letterSpacing = 1.sp)
        Spacer(Modifier.height(2.dp))
        BasicTextField(
            value = value,
            onValueChange = onValueChange,
            enabled = enabled,
            singleLine = true,
            textStyle = TextStyle(
                color = if (enabled) TextPrimary else TextSecondary.copy(alpha = 0.6f),
                fontSize = 15.sp,
                fontFamily = FontFamily.Monospace
            ),
            keyboardOptions = KeyboardOptions(keyboardType = keyboardType),
            cursorBrush = SolidColor(AccentCyan),
            modifier = Modifier.fillMaxWidth()
        )
    }
}

@Composable
fun LegendDot(label: String, color: Color) {
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(start = 8.dp)) {
        Box(Modifier.size(7.dp).clip(RoundedCornerShape(50)).background(color))
        Spacer(Modifier.width(4.dp))
        Text(label, color = TextSecondary, fontSize = 10.sp, fontWeight = FontWeight.Medium)
    }
}
