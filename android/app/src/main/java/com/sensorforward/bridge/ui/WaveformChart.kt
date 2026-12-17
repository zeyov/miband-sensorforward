package com.sensorforward.bridge.ui

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.sensorforward.bridge.WaveBuffer
import com.sensorforward.bridge.model.AutoRange
import com.sensorforward.bridge.ui.theme.AccentCyan
import com.sensorforward.bridge.ui.theme.AccentGreen
import com.sensorforward.bridge.ui.theme.AccentViolet
import com.sensorforward.bridge.ui.theme.TextPrimary
import com.sensorforward.bridge.ui.theme.TextSecondary
import java.util.Locale

/**
 * Three stacked waveform lanes (X / Y / Z). Every axis has its own auto-scaling
 * y range derived from the visible window peak, so all three channels are
 * always visible without clipping and without wasting resolution on quiet axes.
 */
@Composable
fun WaveformChannels(
    wave: WaveBuffer,
    xValue: Double,
    yValue: Double,
    zValue: Double,
    modifier: Modifier = Modifier
) {
    val rev = wave.revision
    val data = remember(rev) { wave.snapshot() }
    val targetX = remember(data) { AutoRange.forValues(data[0]) }
    val targetY = remember(data) { AutoRange.forValues(data[1]) }
    val targetZ = remember(data) { AutoRange.forValues(data[2]) }
    val rangeX by animateFloatAsState(targetX, tween(320), label = "rangeX")
    val rangeY by animateFloatAsState(targetY, tween(320), label = "rangeY")
    val rangeZ by animateFloatAsState(targetZ, tween(320), label = "rangeZ")

    Column(modifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        WaveLane("X", xValue, AccentCyan, data[0], rangeX)
        WaveLane("Y", yValue, AccentGreen, data[1], rangeY)
        WaveLane("Z", zValue, AccentViolet, data[2], rangeZ)
    }
}

@Composable
private fun WaveLane(
    name: String,
    value: Double,
    color: Color,
    data: FloatArray,
    range: Float
) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.width(64.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(6.dp).clip(CircleShape).background(color))
                Spacer(Modifier.width(4.dp))
                Text(name, color = TextSecondary, fontSize = 10.sp, fontWeight = FontWeight.SemiBold)
                Spacer(Modifier.width(4.dp))
                Text(
                    String.format(Locale.US, "%+.2f", value),
                    color = TextPrimary,
                    fontSize = 11.sp,
                    fontFamily = FontFamily.Monospace,
                    maxLines = 1
                )
            }
            Spacer(Modifier.height(2.dp))
            Text(
                "±" + String.format(Locale.US, "%.2f", range) + " g",
                color = TextSecondary.copy(alpha = 0.8f),
                fontSize = 9.sp,
                fontFamily = FontFamily.Monospace,
                maxLines = 1
            )
        }
        Spacer(Modifier.width(8.dp))
        Canvas(
            Modifier
                .weight(1f)
                .height(46.dp)
                .clip(RoundedCornerShape(10.dp))
                .background(Color.Black.copy(alpha = 0.22f))
        ) {
            val w = size.width
            val h = size.height
            val mid = h / 2f
            val safeRange = if (range > 0f) range else AutoRange.MIN_RANGE_G

            // Grid: zero line + half-range lines + vertical quarter lines
            drawLine(Color.White.copy(alpha = 0.16f), Offset(0f, mid), Offset(w, mid), strokeWidth = 1f)
            for (level in intArrayOf(-1, 1)) {
                val y = mid - level * (h * 0.25f)
                drawLine(Color.White.copy(alpha = 0.06f), Offset(0f, y), Offset(w, y), strokeWidth = 1f)
            }
            for (i in 1..3) {
                val x = w * i / 4f
                drawLine(Color.White.copy(alpha = 0.045f), Offset(x, 0f), Offset(x, h), strokeWidth = 1f)
            }

            val n = data.size
            if (n < 2) return@Canvas
            val amp = mid - 2f
            val path = Path()
            var lastX = 0f
            var lastY = mid
            for (i in 0 until n) {
                val px = w * i / (n - 1).toFloat()
                val v = data[i].coerceIn(-safeRange, safeRange)
                val py = mid - (v / safeRange) * amp
                if (i == 0) path.moveTo(px, py) else path.lineTo(px, py)
                lastX = px
                lastY = py
            }
            drawPath(
                path = path,
                color = color.copy(alpha = 0.24f),
                style = Stroke(width = 5.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
            )
            drawPath(
                path = path,
                color = color.copy(alpha = 0.95f),
                style = Stroke(width = 1.8.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
            )
            // Latest sample marker
            drawCircle(color, radius = 2.4.dp.toPx(), center = Offset(lastX, lastY))
            drawCircle(Color.White.copy(alpha = 0.9f), radius = 1.0.dp.toPx(), center = Offset(lastX, lastY))
        }
    }
}
