package com.smartprint.app.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

val BrandIndigo = Color(0xFF4B5F92)
val BrandBlue = Color(0xFF1D4ED8)
val BrandPeriwinkle = Color(0xFFB5C7F7)
val BrandNavy = Color(0xFF18264B)
val BrandSky = Color(0xFF0EA5E9)
val BrandGreen = Color(0xFF10B981)
val BrandAmber = Color(0xFFF59E0B)
val BrandRed = Color(0xFFEF4444)

val SoftCardBg = Color(0xFFF2F4F9)
val SoftCardBorder = Color(0xFFBFC7D8)
val SoftPillBg = Color(0xFFE6EBF3)
val SoftNavBg = Color(0xFFECEFF6)

private val LightColors = lightColorScheme(
    primary = BrandIndigo,
    onPrimary = Color.White,
    primaryContainer = Color(0xFFDBEAFE),
    onPrimaryContainer = BrandNavy,
    secondary = BrandSky,
    onSecondary = Color.White,
    secondaryContainer = Color(0xFFE0F2FE),
    onSecondaryContainer = Color(0xFF0C4A6E),
    background = Color(0xFFF9FAFD),
    onBackground = Color(0xFF181C24),
    surface = Color.White,
    onSurface = Color(0xFF181C24),
    surfaceVariant = SoftCardBg,
    onSurfaceVariant = Color(0xFF5A6475),
    outline = SoftCardBorder,
    error = BrandRed
)

private val DarkColors = darkColorScheme(
    primary = Color(0xFF8AA8F8),
    onPrimary = Color(0xFF0F172A),
    primaryContainer = Color(0xFF1E3A8A),
    onPrimaryContainer = Color(0xFFDBEAFE),
    secondary = Color(0xFF38BDF8),
    onSecondary = Color(0xFF082F49),
    secondaryContainer = Color(0xFF0C4A6E),
    onSecondaryContainer = Color(0xFFE0F2FE),
    background = Color(0xFF0E131F),
    onBackground = Color(0xFFF1F5F9),
    surface = Color(0xFF151C2C),
    onSurface = Color(0xFFF1F5F9),
    surfaceVariant = Color(0xFF1E273B),
    onSurfaceVariant = Color(0xFF94A3B8),
    outline = Color(0xFF334155),
    error = Color(0xFFF87171)
)

@Composable
fun SmartPrintTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    content: @Composable () -> Unit
) {
    MaterialTheme(
        colorScheme = if (darkTheme) DarkColors else LightColors,
        content = content
    )
}
