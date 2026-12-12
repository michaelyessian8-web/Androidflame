package com.flametv.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp

val FlameRed = Color(0xFFE50914)
val FlameOrange = Color(0xFFFF6B00)
val BackgroundBlack = Color(0xFF0B0B0F)
val SurfaceDark = Color(0xFF17171C)
val SurfaceLight = Color(0xFF23232B)
val TextPrimary = Color.White
val TextSecondary = Color(0xFFB3B3B3)
val FocusYellow = Color(0xFFFFD600)

private val DarkColors = darkColorScheme(
    primary = FlameRed,
    onPrimary = Color.White,
    secondary = FlameOrange,
    background = BackgroundBlack,
    onBackground = TextPrimary,
    surface = SurfaceDark,
    onSurface = TextPrimary,
    surfaceVariant = SurfaceLight,
    onSurfaceVariant = TextSecondary
)

private val FlameTypography = Typography(
    displayLarge = TextStyle(fontSize = 48.sp, fontWeight = FontWeight.Bold),
    headlineLarge = TextStyle(fontSize = 34.sp, fontWeight = FontWeight.Bold),
    headlineMedium = TextStyle(fontSize = 26.sp, fontWeight = FontWeight.SemiBold),
    titleLarge = TextStyle(fontSize = 20.sp, fontWeight = FontWeight.SemiBold),
    titleMedium = TextStyle(fontSize = 16.sp, fontWeight = FontWeight.Medium),
    bodyLarge = TextStyle(fontSize = 16.sp),
    bodyMedium = TextStyle(fontSize = 14.sp),
    labelLarge = TextStyle(fontSize = 15.sp, fontWeight = FontWeight.Bold)
)

@Composable
fun FlameTVTheme(content: @Composable () -> Unit) {
    // Netflix-style dark theme for TV (tv-material is provided by the
    // androidx.tv:tv-material dependency; Material3 dark scheme drives the custom UI).
    @Suppress("UNUSED_EXPRESSION") isSystemInDarkTheme()
    MaterialTheme(colorScheme = DarkColors, typography = FlameTypography, content = content)
}
