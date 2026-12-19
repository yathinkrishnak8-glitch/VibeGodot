package com.vibegodot.app.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

private val VibeGodotDarkColors = darkColorScheme(
    primary = Color(0xFF57A5FF),
    onPrimary = Color(0xFF041A33),
    secondary = Color(0xFF7CE0C3),
    onSecondary = Color(0xFF052920),
    tertiary = Color(0xFFFFB74D),
    background = Color(0xFF0F1117),
    onBackground = Color(0xFFE6EAF2),
    surface = Color(0xFF171B24),
    onSurface = Color(0xFFE6EAF2),
    surfaceVariant = Color(0xFF212735),
    onSurfaceVariant = Color(0xFFADB6C8),
    outline = Color(0xFF333C50)
)

@Composable
fun VibeGodotTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = VibeGodotDarkColors,
        content = content
    )
}
