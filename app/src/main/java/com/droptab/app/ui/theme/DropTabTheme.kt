package com.droptab.app.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

private val LightColors = lightColorScheme(
    primary = Color(0xFF245D68),
    onPrimary = Color.White,
    secondary = Color(0xFF52616B),
    background = Color(0xFFF4F6F8),
    onBackground = Color(0xFF18212B),
    surface = Color(0xFFFCFDFE),
    onSurface = Color(0xFF18212B),
    surfaceVariant = Color(0xFFE7EBEF),
    onSurfaceVariant = Color(0xFF47515D),
    outline = Color(0xFF89939E),
)

private val DarkColors = darkColorScheme(
    primary = Color(0xFF8CCBD5),
    onPrimary = Color(0xFF00363E),
    secondary = Color(0xFFB7C9D0),
    background = Color(0xFF111827),
    onBackground = Color(0xFFE7EDF3),
    surface = Color(0xFF1F2937),
    onSurface = Color(0xFFE7EDF3),
    surfaceVariant = Color(0xFF2D3745),
    onSurfaceVariant = Color(0xFFBCC6D1),
    outline = Color(0xFF667382),
)

@Composable
fun DropTabTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    content: @Composable () -> Unit,
) {
    MaterialTheme(
        colorScheme = if (darkTheme) DarkColors else LightColors,
        content = content,
    )
}
