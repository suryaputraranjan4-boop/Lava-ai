package com.example.screen

/**
 * Physical display dimensions and system inset metadata used by screen capture
 * and coordinate mapping. Pixel dimensions represent the full physical display.
 */
data class DisplayGeometry(
    val widthPx: Int,
    val heightPx: Int,
    val densityDpi: Int = 420,
    val rotationDegrees: Int = 0,
    val densityScale: Float = densityDpi / 160f,
    val statusBarInsetTop: Int = 0,
    val navBarInsetBottom: Int = 0,
    val navBarInsetLeft: Int = 0,
    val navBarInsetRight: Int = 0,
)

/**
 * A validated point expressed in physical pixels and normalized display space.
 */
data class ScaledPoint(
    val pixelX: Int,
    val pixelY: Int,
    val normX: Float,
    val normY: Float,
)
