package com.sensorforward.bridge.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp

val Ink = Color(0xFF04060E)
val TextPrimary = Color(0xFFF2F7FF)
val TextSecondary = Color(0xFF9FB0CC)
val AccentCyan = Color(0xFF6FE3FF)
val AccentBlue = Color(0xFF4C8DFF)
val AccentViolet = Color(0xFFA78BFA)
val AccentGreen = Color(0xFF5BF0B0)
val AccentRed = Color(0xFFFF6B7A)
val AccentAmber = Color(0xFFFFC76B)

private val GlassScheme = darkColorScheme(
    primary = AccentCyan,
    onPrimary = Color(0xFF031420),
    secondary = AccentViolet,
    onSecondary = Color(0xFF130A24),
    background = Ink,
    onBackground = TextPrimary,
    surface = Color(0xFF0C1426),
    onSurface = TextPrimary,
    surfaceVariant = Color(0xFF111C33),
    onSurfaceVariant = TextSecondary,
    outline = Color(0x33FFFFFF),
    error = AccentRed,
    onError = Color(0xFF1B0508)
)

private val GlassTypography = Typography(
    bodyLarge = TextStyle(fontSize = 15.sp, lineHeight = 20.sp),
    bodyMedium = TextStyle(fontSize = 13.sp, lineHeight = 18.sp),
    bodySmall = TextStyle(fontSize = 11.sp, lineHeight = 15.sp),
    labelSmall = TextStyle(fontSize = 10.sp, fontWeight = FontWeight.SemiBold, letterSpacing = 1.sp),
    titleMedium = TextStyle(fontSize = 16.sp, fontWeight = FontWeight.SemiBold),
    titleLarge = TextStyle(fontSize = 22.sp, fontWeight = FontWeight.Bold)
)

@Composable
fun SensorForwardTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = GlassScheme,
        typography = GlassTypography,
        content = content
    )
}
