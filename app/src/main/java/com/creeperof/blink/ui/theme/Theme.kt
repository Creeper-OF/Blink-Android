package com.creeperof.blink.ui.theme

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import com.creeperof.blink.data.AppThemeMode

private val BlinkDarkColorScheme = darkColorScheme(
    primary = BlinkSky400,
    onPrimary = Color(0xFF041C2C),
    primaryContainer = Color(0xFF0E3A59),
    onPrimaryContainer = Color(0xFFC9ECFF),
    secondary = BlinkIndigo400,
    onSecondary = Color(0xFF101336),
    background = DarkBackground,
    onBackground = Color(0xFFF1F5F9),
    surface = DarkSurface,
    onSurface = Color(0xFFF1F5F9),
    surfaceVariant = DarkSurfaceVariant,
    onSurfaceVariant = Color(0xFF94A3B8),
    outline = DarkOutline
)

private val BlinkLightColorScheme = lightColorScheme(
    primary = BlinkSky600,
    onPrimary = Color.White,
    primaryContainer = Color(0xFFD9F1FF),
    onPrimaryContainer = Color(0xFF052E47),
    secondary = Color(0xFF4F46E5),
    onSecondary = Color.White,
    background = LightBackground,
    onBackground = Color(0xFF0F172A),
    surface = LightSurface,
    onSurface = Color(0xFF0F172A),
    surfaceVariant = LightSurfaceVariant,
    onSurfaceVariant = Color(0xFF475569),
    outline = LightOutline
)

@Composable
fun blinkGlassBorder(): BorderStroke =
    BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.42f))

@Composable
fun BlinkTheme(
    themeMode: AppThemeMode = AppThemeMode.SYSTEM,
    content: @Composable () -> Unit
) {
    val darkTheme = when (themeMode) {
        AppThemeMode.SYSTEM -> isSystemInDarkTheme()
        AppThemeMode.LIGHT -> false
        AppThemeMode.DARK -> true
    }
    val colorScheme = if (darkTheme) BlinkDarkColorScheme else BlinkLightColorScheme
    MaterialTheme(
        colorScheme = colorScheme,
        content = content
    )
}
