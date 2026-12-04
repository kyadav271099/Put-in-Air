package com.putair.putair.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp

@Immutable
data class PutAirSemanticColors(
    val torAccent: Color,
    val torContainer: Color,
    val onTorContainer: Color,
    val directAccent: Color,
    val directContainer: Color,
    val warningAccent: Color,
    val warningContainer: Color,
    val chunkVerified: Color,
    val chunkUploading: Color,
    val chunkFailed: Color,
    val chunkPending: Color,
    val cardBorder: Color,
    val terminalSurface: Color
)

private val DarkSemanticColors = PutAirSemanticColors(
    torAccent = TorVioletBright,
    torContainer = TorVioletContainer,
    onTorContainer = OnTorVioletContainer,
    directAccent = DirectEmerald,
    directContainer = DirectEmeraldContainer,
    warningAccent = DiagnosticAmber,
    warningContainer = DiagnosticAmberContainer,
    chunkVerified = DirectEmerald,
    chunkUploading = AirborneCyan,
    chunkFailed = ErrorCrimson,
    chunkPending = ObsidianOutline,
    cardBorder = ObsidianOutline,
    terminalSurface = ObsidianCanvas
)

private val LightSemanticColors = PutAirSemanticColors(
    torAccent = TorVioletDeep,
    torContainer = LightVioletContainer,
    onTorContainer = TorVioletContainer,
    directAccent = DirectEmerald,
    directContainer = LightEmeraldContainer,
    warningAccent = DiagnosticAmber,
    warningContainer = LightAmberContainer,
    chunkVerified = DirectEmerald,
    chunkUploading = AirborneCyanDeep,
    chunkFailed = ErrorCrimson,
    chunkPending = AlabasterOutline,
    cardBorder = AlabasterOutline,
    terminalSurface = AlabasterSurfaceHigh
)

val LocalPutAirColors = staticCompositionLocalOf { DarkSemanticColors }

private val DarkColorScheme = darkColorScheme(
    primary = AirborneCyan,
    onPrimary = OnAirborneCyan,
    primaryContainer = AirborneCyanContainer,
    onPrimaryContainer = OnAirborneCyanContainer,
    secondary = TorVioletBright,
    onSecondary = OnTorViolet,
    secondaryContainer = TorVioletContainer,
    onSecondaryContainer = OnTorVioletContainer,
    tertiary = DirectEmerald,
    onTertiary = ObsidianCanvas,
    tertiaryContainer = DirectEmeraldContainer,
    onTertiaryContainer = DirectEmerald,
    background = ObsidianCanvas,
    onBackground = TextPrimaryDark,
    surface = ObsidianSurface,
    onSurface = TextPrimaryDark,
    surfaceVariant = ObsidianSurfaceHigh,
    onSurfaceVariant = TextSecondaryDark,
    surfaceContainerLowest = ObsidianCanvas,
    surfaceContainerLow = ObsidianSurface,
    surfaceContainer = ObsidianSurfaceHigh,
    surfaceContainerHigh = ObsidianSurfaceHighest,
    surfaceContainerHighest = ObsidianSurfaceHighest,
    outline = ObsidianOutline,
    outlineVariant = ObsidianOutlineSubtle,
    error = ErrorCrimson,
    onError = Color.White,
    errorContainer = ErrorCrimsonContainer,
    onErrorContainer = ErrorCrimson
)

private val LightColorScheme = lightColorScheme(
    primary = AirborneCyanDeep,
    onPrimary = Color.White,
    primaryContainer = LightCyanContainer,
    onPrimaryContainer = AirborneCyanContainer,
    secondary = TorVioletDeep,
    onSecondary = Color.White,
    secondaryContainer = LightVioletContainer,
    onSecondaryContainer = TorVioletContainer,
    tertiary = DirectEmerald,
    onTertiary = Color.White,
    tertiaryContainer = LightEmeraldContainer,
    onTertiaryContainer = DirectEmeraldContainer,
    background = AlabasterCanvas,
    onBackground = TextPrimaryLight,
    surface = AlabasterSurface,
    onSurface = TextPrimaryLight,
    surfaceVariant = AlabasterSurfaceHigh,
    onSurfaceVariant = TextSecondaryLight,
    surfaceContainerLowest = AlabasterSurface,
    surfaceContainerLow = AlabasterCanvas,
    surfaceContainer = AlabasterSurfaceHigh,
    surfaceContainerHigh = AlabasterSurfaceHigh,
    outline = AlabasterOutline,
    outlineVariant = AlabasterOutline,
    error = ErrorCrimson,
    onError = Color.White,
    errorContainer = LightCrimsonContainer,
    onErrorContainer = ErrorCrimsonContainer
)

val PutAirShapes = Shapes(
    extraSmall = RoundedCornerShape(6.dp),
    small = RoundedCornerShape(10.dp),
    medium = RoundedCornerShape(14.dp),
    large = RoundedCornerShape(20.dp),
    extraLarge = RoundedCornerShape(28.dp)
)

@Composable
fun PutInAirTheme(
    darkTheme: Boolean = true,
    followSystemTheme: Boolean = false,
    content: @Composable () -> Unit
) {
    val useDark = if (followSystemTheme) isSystemInDarkTheme() else darkTheme
    val colorScheme = if (useDark) DarkColorScheme else LightColorScheme
    val semanticColors = if (useDark) DarkSemanticColors else LightSemanticColors

    CompositionLocalProvider(LocalPutAirColors provides semanticColors) {
        MaterialTheme(
            colorScheme = colorScheme,
            typography = PutInAirTypography,
            shapes = PutAirShapes,
            content = content
        )
    }
}
