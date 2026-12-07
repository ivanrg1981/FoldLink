package com.foldlink.app.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

object FoldLinkColors {
    // Authentic Googlebook OS App Cast frosted dark palette
    val LauncherBg = Color(0xFF1C1F26)
    val SearchPillBg = Color(0xFF282C36)
    val ChevronCircleBg = Color(0xFF363C4A)
    val CanvasBg = Color(0xFF12151B)
    val SidebarBg = Color(0xFF171A21)
    val SurfaceCard = Color(0xFF232732)
    val SurfaceElevated = Color(0xFF2C3240)
    val BorderSubtle = Color(0xFF343B4B)
    val PrimaryCyan = Color(0xFF8AB4F8)
    val AccentIndigo = Color(0xFFA8C7FA)
    val SamsungBlue = Color(0xFF38BDF8)
    val FoldGold = Color(0xFFFBBF24)
    val SuccessGreen = Color(0xFF34D399)
    val DangerRed = Color(0xFFF87171)
    val TextPrimary = Color(0xFFE8EAED)
    val TextSecondary = Color(0xFF9AA0A6)
}

private val DarkPalette = darkColorScheme(
    primary = FoldLinkColors.PrimaryCyan,
    onPrimary = Color(0xFF062E6F),
    primaryContainer = Color(0xFF0842A0),
    onPrimaryContainer = Color(0xFFD3E3FD),
    secondary = FoldLinkColors.SamsungBlue,
    onSecondary = Color(0xFF041E30),
    secondaryContainer = Color(0xFF1F3352),
    onSecondaryContainer = Color(0xFFD3E3FD),
    tertiary = FoldLinkColors.SuccessGreen,
    background = FoldLinkColors.LauncherBg,
    onBackground = FoldLinkColors.TextPrimary,
    surface = FoldLinkColors.SurfaceCard,
    onSurface = FoldLinkColors.TextPrimary,
    surfaceVariant = FoldLinkColors.SurfaceElevated,
    onSurfaceVariant = FoldLinkColors.TextSecondary,
    outline = FoldLinkColors.BorderSubtle,
    error = FoldLinkColors.DangerRed,
    onError = Color.White
)

@Composable
fun FoldLinkTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = DarkPalette,
        content = content
    )
}
