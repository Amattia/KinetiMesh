package com.kinetimesh.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

object Scan3DColors {
    val BgDeep = Color(0xFF090F1A)
    val SurfaceCard = Color(0xFF111C2D)
    val SurfaceElevated = Color(0xFF17253B)
    val BorderSubtle = Color(0xFF233856)
    val CyanPrimary = Color(0xFF29D8FF)
    val CyanGlow = Color(0xFF7CEEFF)
    val EmeraldOk = Color(0xFF00E676)
    val TextPrimary = Color(0xFFF0F6FC)
    val TextSecondary = Color(0xFF93ADC6)
}

private val Scan3DColorScheme = darkColorScheme(
    primary = Scan3DColors.CyanPrimary,
    onPrimary = Color(0xFF04131D),
    primaryContainer = Color(0xFF10354D),
    onPrimaryContainer = Scan3DColors.CyanGlow,
    secondary = Color(0xFF538DFF),
    onSecondary = Color.White,
    secondaryContainer = Color(0xFF192B47),
    onSecondaryContainer = Color(0xFFD0E2FF),
    background = Scan3DColors.BgDeep,
    onBackground = Scan3DColors.TextPrimary,
    surface = Scan3DColors.SurfaceCard,
    onSurface = Scan3DColors.TextPrimary,
    surfaceVariant = Scan3DColors.SurfaceElevated,
    onSurfaceVariant = Scan3DColors.TextSecondary,
    outline = Scan3DColors.BorderSubtle
)

@Composable
fun Scan3DTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = Scan3DColorScheme,
        content = content
    )
}
