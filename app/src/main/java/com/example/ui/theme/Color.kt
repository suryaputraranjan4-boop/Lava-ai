package com.example.ui.theme

import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color

// Core Volcanic Charcoal-Black & Molten Orange Palette
val ObsidianDeep = Color(0xFF080707)
val BasaltSurface = Color(0xFF110F0E)
val BasaltContainer = Color(0xFF1A1614)
val BasaltElevated = Color(0xFF241E1B)
val WarmAshOutline = Color(0xFF3A2D26)

val MoltenOrange = Color(0xFFFF5A1F)
val MoltenBright = Color(0xFFFF823A)
val MoltenDeepContainer = Color(0xFF431808)
val MagmaAmber = Color(0xFFFFB347)
val MagmaContainer = Color(0xFF36220B)
val EmberGold = Color(0xFFFFD580)

val WarmIvory = Color(0xFFF8F4F0)
val MutedStone = Color(0xFFAFA49B)
val SubtleAsh = Color(0xFF7B7068)

// Light fallback palette (warm mineral ash + molten accent)
val MineralPaper = Color(0xFFFAF6F2)
val MineralSurface = Color(0xFFF2ECE6)
val MineralCard = Color(0xFFE9E0D8)
val CharcoalInk = Color(0xFF1B1715)
val CharcoalMuted = Color(0xFF5D534B)
val MoltenDark = Color(0xFFD84315)
val MoltenLightContainer = Color(0xFFFFDBD0)

// Semantic runtime status accents
val StatusLiveMint = Color(0xFF2EE59D)
val StatusLiveMintContainer = Color(0xFF0E3526)
val StatusBargeInFlash = Color(0xFFFFC857)
val StatusBargeInContainer = Color(0xFF3D2E0A)
val StatusRestrictedRose = Color(0xFFFF5C77)
val StatusRestrictedContainer = Color(0xFF421520)
val StatusScreenCyan = Color(0xFF4DD0E1)
val StatusScreenCyanContainer = Color(0xFF10343B)

@Immutable
data class LavaExtendedColors(
    val liveMint: Color,
    val liveMintContainer: Color,
    val bargeInAmber: Color,
    val bargeInContainer: Color,
    val restrictedRose: Color,
    val restrictedContainer: Color,
    val screenCyan: Color,
    val screenCyanContainer: Color,
)

val DarkLavaExtendedColors = LavaExtendedColors(
    liveMint = StatusLiveMint,
    liveMintContainer = StatusLiveMintContainer,
    bargeInAmber = StatusBargeInFlash,
    bargeInContainer = StatusBargeInContainer,
    restrictedRose = StatusRestrictedRose,
    restrictedContainer = StatusRestrictedContainer,
    screenCyan = StatusScreenCyan,
    screenCyanContainer = StatusScreenCyanContainer,
)

val LightLavaExtendedColors = LavaExtendedColors(
    liveMint = Color(0xFF0E8A58),
    liveMintContainer = Color(0xFFD2F7E7),
    bargeInAmber = Color(0xFFB87900),
    bargeInContainer = Color(0xFFFFF0C7),
    restrictedRose = Color(0xFFC62847),
    restrictedContainer = Color(0xFFFFDCE2),
    screenCyan = Color(0xFF007A8C),
    screenCyanContainer = Color(0xFFD2F3F8),
)

val LocalLavaExtendedColors = staticCompositionLocalOf { DarkLavaExtendedColors }
