package com.cyclink.app.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable

private val CyclinkColorScheme = darkColorScheme(
    primary = Green700,
    onPrimary = TextPrimary,
    primaryContainer = Green800,
    secondary = Green400,
    background = DarkBackground,
    surface = DarkSurface,
    surfaceVariant = DarkSurfaceVariant,
    onBackground = TextPrimary,
    onSurface = TextPrimary,
    onSurfaceVariant = TextSecondary,
    error = ErrorRed
)

@Composable
fun CyclinkTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = CyclinkColorScheme,
        typography = CyclinkTypography,
        content = content
    )
}