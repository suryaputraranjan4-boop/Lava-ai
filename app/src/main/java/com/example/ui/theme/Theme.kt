package com.example.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.unit.dp

private val LavaDarkColorScheme = darkColorScheme(
    primary = MoltenOrange,
    onPrimary = WarmIvory,
    primaryContainer = MoltenDeepContainer,
    onPrimaryContainer = MoltenBright,
    secondary = MagmaAmber,
    onSecondary = ObsidianDeep,
    secondaryContainer = MagmaContainer,
    onSecondaryContainer = EmberGold,
    tertiary = EmberGold,
    onTertiary = ObsidianDeep,
    background = ObsidianDeep,
    onBackground = WarmIvory,
    surface = BasaltSurface,
    onSurface = WarmIvory,
    surfaceVariant = BasaltContainer,
    onSurfaceVariant = MutedStone,
    surfaceContainerLowest = ObsidianDeep,
    surfaceContainerLow = BasaltSurface,
    surfaceContainer = BasaltContainer,
    surfaceContainerHigh = BasaltElevated,
    outline = WarmAshOutline,
    outlineVariant = SubtleAsh,
    error = StatusRestrictedRose,
    onError = ObsidianDeep,
    errorContainer = StatusRestrictedContainer,
    onErrorContainer = WarmIvory,
)

private val LavaLightColorScheme = lightColorScheme(
    primary = MoltenDark,
    onPrimary = MineralPaper,
    primaryContainer = MoltenLightContainer,
    onPrimaryContainer = MoltenDeepContainer,
    secondary = MagmaAmber,
    onSecondary = CharcoalInk,
    tertiary = EmberGold,
    onTertiary = CharcoalInk,
    background = MineralPaper,
    onBackground = CharcoalInk,
    surface = MineralSurface,
    onSurface = CharcoalInk,
    surfaceVariant = MineralCard,
    onSurfaceVariant = CharcoalMuted,
    outline = CharcoalMuted,
    error = StatusRestrictedRose,
    onError = MineralPaper,
)

val LavaShapes = Shapes(
    small = RoundedCornerShape(10.dp),
    medium = RoundedCornerShape(16.dp),
    large = RoundedCornerShape(22.dp),
    extraLarge = RoundedCornerShape(28.dp),
)

object LavaThemeTokens {
    val extendedColors: LavaExtendedColors
        @Composable
        get() = LocalLavaExtendedColors.current
}

@Composable
fun LavaTheme(
    darkTheme: Boolean = true,
    content: @Composable () -> Unit,
) {
    val colorScheme = if (darkTheme) LavaDarkColorScheme else LavaLightColorScheme
    val extendedColors = if (darkTheme) DarkLavaExtendedColors else LightLavaExtendedColors

    CompositionLocalProvider(LocalLavaExtendedColors provides extendedColors) {
        MaterialTheme(
            colorScheme = colorScheme,
            typography = Typography,
            shapes = LavaShapes,
            content = content,
        )
    }
}
