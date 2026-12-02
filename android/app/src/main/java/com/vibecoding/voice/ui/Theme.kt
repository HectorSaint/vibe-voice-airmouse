package com.vibecoding.voice.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

object VibeColors {
    val ObsidianBg = Color(0xFF06080F)
    val ObsidianElevated = Color(0xFF0E1320)
    val GlassSurface = Color(0xE0131A2B)
    val GlassSurfacePressed = Color(0xF01C263D)
    val SpecularTop = Color(0x2BFFFFFF)
    val SpecularBottom = Color(0x08FFFFFF)
    val HairlineBorder = Color(0x1FFFFFFF)

    val SapphireCore = Color(0xFF2563EB)
    val SapphireBright = Color(0xFF60A5FA)
    val CyanGlow = Color(0xFF38BDF8)

    val CoralCore = Color(0xFFDC2626)
    val CoralBright = Color(0xFFFB7185)
    val AmberWarm = Color(0xFFF59E0B)
    val EmeraldOk = Color(0xFF34D399)

    val TextPrimary = Color(0xFFF8FAFC)
    val TextSecondary = Color(0xFF94A3B8)
    val TextMuted = Color(0xFF64748B)
}

private val DarkScheme = darkColorScheme(
    primary = VibeColors.SapphireBright,
    onPrimary = Color.White,
    background = VibeColors.ObsidianBg,
    onBackground = VibeColors.TextPrimary,
    surface = VibeColors.ObsidianElevated,
    onSurface = VibeColors.TextPrimary
)

@Composable
fun VibeVoiceTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = DarkScheme,
        content = content
    )
}
