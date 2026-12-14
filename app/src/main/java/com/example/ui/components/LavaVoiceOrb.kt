package com.example.ui.components

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.example.model.LavaSessionPhase
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

private data class OrbParticle(
    val baseRadiusRatio: Float,
    val baseAngleRad: Float,
    val angularSpeed: Float,
    val radialWobble: Float,
    val sizeDp: Float,
    val phaseOffset: Float,
    val insideSphere: Boolean,
)

/**
 * Cinematic 60 FPS holographic molten-orange energy orb for LAVA.
 *
 * Visual layers:
 * 1. Subtle radial scientific grid & calibration arcs behind the orb
 * 2. Soft molten-orange ambient illumination into the charcoal-black backdrop
 * 3. Multiple thin tilted orbital rings rotating at distinct speeds
 * 4. Transparent spherical glass outer shell with specular rim highlights
 * 5. Circulating internal molten-orange energy strands & glowing plasma core
 * 6. Floating voice-reactive orange particles inside and around the sphere
 */
@Composable
fun LavaVoiceOrb(
    phase: LavaSessionPhase,
    isSessionActive: Boolean,
    isMuted: Boolean,
    micAmplitude: Float,
    speechAmplitude: Float,
    onPrimaryTap: () -> Unit,
    modifier: Modifier = Modifier,
    showScientificGrid: Boolean = true,
) {
    val colorScheme = MaterialTheme.colorScheme
    val moltenPrimary = colorScheme.primary
    val magmaAmber = colorScheme.secondary
    val hotGold = colorScheme.tertiary

    // Smooth state-driven brightness, speed, and energy targets
    val targetBrightness = when {
        phase == LavaSessionPhase.DISCONNECTED || phase == LavaSessionPhase.ERROR -> 0.34f
        isMuted && isSessionActive -> 0.50f
        phase == LavaSessionPhase.IDLE -> 0.72f
        phase == LavaSessionPhase.CONNECTING -> 0.84f
        phase == LavaSessionPhase.LISTENING -> 0.94f
        phase == LavaSessionPhase.THINKING || phase == LavaSessionPhase.EXECUTING_TOOL -> 1.05f
        phase == LavaSessionPhase.SPEAKING -> 1.04f
        phase == LavaSessionPhase.INTERRUPTED -> 1.12f
        else -> 0.78f
    }

    val targetSpeed = when {
        phase == LavaSessionPhase.DISCONNECTED || phase == LavaSessionPhase.ERROR -> 0.30f
        phase == LavaSessionPhase.IDLE -> 0.65f
        phase == LavaSessionPhase.CONNECTING -> 1.35f
        phase == LavaSessionPhase.LISTENING -> 1.05f + micAmplitude * 1.15f
        phase == LavaSessionPhase.THINKING || phase == LavaSessionPhase.EXECUTING_TOOL -> 2.15f
        phase == LavaSessionPhase.SPEAKING -> 1.45f + speechAmplitude * 1.65f
        phase == LavaSessionPhase.INTERRUPTED -> 1.80f
        else -> 0.75f
    }

    val rawAudioEnergy = when (phase) {
        LavaSessionPhase.SPEAKING -> speechAmplitude.coerceIn(0f, 1f)
        LavaSessionPhase.LISTENING -> if (isMuted) 0f else micAmplitude.coerceIn(0f, 1f)
        LavaSessionPhase.INTERRUPTED -> 0.75f
        LavaSessionPhase.THINKING, LavaSessionPhase.EXECUTING_TOOL -> 0.42f
        else -> 0f
    }

    val brightness by animateFloatAsState(
        targetValue = targetBrightness,
        animationSpec = tween(durationMillis = if (phase == LavaSessionPhase.INTERRUPTED) 90 else 320),
        label = "orbBrightness",
    )

    val audioEnergy by animateFloatAsState(
        targetValue = rawAudioEnergy,
        animationSpec = spring(dampingRatio = 0.68f, stiffness = 420f),
        label = "orbAudioEnergy",
    )

    // Continuous smooth monotonic phase accumulator (prevents jumps on state transitions)
    var animTimeSec by remember { mutableFloatStateOf(0f) }
    var ringTimeSec by remember { mutableFloatStateOf(0f) }
    val latestSpeed = remember { floatArrayOf(targetSpeed) }
    latestSpeed[0] = targetSpeed

    LaunchedEffect(Unit) {
        var lastFrameNs = 0L
        while (true) {
            withFrameNanos { frameNs ->
                if (lastFrameNs != 0L) {
                    val dt = ((frameNs - lastFrameNs) / 1_000_000_000f).coerceIn(0f, 0.05f)
                    animTimeSec += dt * latestSpeed[0]
                    ringTimeSec += dt * (0.45f + latestSpeed[0] * 0.42f)
                }
                lastFrameNs = frameNs
            }
        }
    }

    // Pre-allocated deterministic floating particles (zero per-frame allocations)
    val particles = remember {
        List(22) { idx ->
            val inside = idx < 12
            OrbParticle(
                baseRadiusRatio = if (inside) 0.22f + (idx % 6) * 0.11f else 1.06f + (idx % 5) * 0.08f,
                baseAngleRad = (idx * 1.618f * PI.toFloat()),
                angularSpeed = (if (idx % 2 == 0) 1f else -1f) * (0.28f + (idx % 4) * 0.14f),
                radialWobble = 0.035f + (idx % 3) * 0.018f,
                sizeDp = if (inside) 1.6f + (idx % 3) * 0.9f else 1.3f + (idx % 3) * 0.7f,
                phaseOffset = idx * 0.73f,
                insideSphere = inside,
            )
        }
    }

    val sphereClipPath = remember { Path() }
    val strandPath = remember { Path() }
    val dashedGridEffect = remember { PathEffect.dashPathEffect(floatArrayOf(6f, 10f), 0f) }
    val ringConfigs = remember {
        arrayOf(
            floatArrayOf(-24f, 1.26f, 0.40f, 14f, 0.34f),
            floatArrayOf(30f, 1.33f, 0.34f, -19f, 0.26f),
            floatArrayOf(76f, 1.19f, 0.36f, 11f, 0.22f),
        )
    }

    val accessibilityLabel = when (phase) {
        LavaSessionPhase.SPEAKING -> "LAVA is speaking. Tap to interrupt immediately."
        LavaSessionPhase.LISTENING -> "LAVA is listening."
        LavaSessionPhase.THINKING, LavaSessionPhase.EXECUTING_TOOL -> "LAVA is thinking."
        LavaSessionPhase.DISCONNECTED, LavaSessionPhase.ERROR -> "LAVA disconnected. Tap to reconnect."
        else -> "Start LAVA live assistant"
    }

    Box(
        contentAlignment = Alignment.Center,
        modifier = modifier,
    ) {
        Canvas(
            modifier = Modifier
                .fillMaxSize()
                .testTag("lava_voice_orb_canvas"),
        ) {
            val minDim = size.minDimension
            if (minDim <= 2f) return@Canvas
            val center = Offset(size.width / 2f, size.height / 2f)
            val breath = sin(animTimeSec * 1.45f) * 0.022f
            val thinkingPulse = if (phase == LavaSessionPhase.THINKING || phase == LavaSessionPhase.EXECUTING_TOOL) {
                sin(animTimeSec * 3.8f) * 0.036f
            } else {
                0f
            }
            val shellExpand = (audioEnergy * 0.065f) + breath + thinkingPulse
            val sphereRadius = (minDim * 0.295f * (1f + shellExpand)).coerceAtLeast(1f)
            val ambientRadius = (minDim * 0.56f).coerceAtLeast(1f)
            val safeBright = brightness.coerceIn(0.25f, 1.15f)

            // 1. Soft warm molten-orange ambient illumination into dark charcoal background
            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(
                        moltenPrimary.copy(alpha = (0.30f * safeBright).coerceAtMost(0.45f)),
                        moltenPrimary.copy(alpha = (0.14f * safeBright).coerceAtMost(0.24f)),
                        magmaAmber.copy(alpha = (0.04f * safeBright).coerceAtMost(0.09f)),
                        Color.Transparent,
                    ),
                    center = center,
                    radius = ambientRadius,
                ),
                radius = ambientRadius,
                center = center,
            )

            // 2. Subtle scientific radial grid & interface markings behind orb
            if (showScientificGrid) {
                val gridAlpha = 0.14f * safeBright
                val outerGridR = minDim * 0.45f
                val midGridR = minDim * 0.385f
                val innerGridR = minDim * 0.34f

                drawCircle(
                    color = moltenPrimary.copy(alpha = gridAlpha * 0.85f),
                    radius = outerGridR,
                    center = center,
                    style = Stroke(width = 0.8.dp.toPx(), pathEffect = dashedGridEffect),
                )
                drawCircle(
                    color = magmaAmber.copy(alpha = gridAlpha * 0.65f),
                    radius = midGridR,
                    center = center,
                    style = Stroke(width = 0.7.dp.toPx()),
                )

                // Cardinal & 24-degree scientific calibration ticks
                for (i in 0 until 24) {
                    val angleRad = (i * 15.0) * PI / 180.0
                    val isCardinal = i % 6 == 0
                    val rStart = if (isCardinal) innerGridR else midGridR
                    val rEnd = if (isCardinal) outerGridR + 10.dp.toPx() else midGridR + 5.dp.toPx()
                    val cosA = cos(angleRad).toFloat()
                    val sinA = sin(angleRad).toFloat()
                    drawLine(
                        color = moltenPrimary.copy(alpha = if (isCardinal) gridAlpha * 1.45f else gridAlpha * 0.9f),
                        start = Offset(center.x + cosA * rStart, center.y + sinA * rStart),
                        end = Offset(center.x + cosA * rEnd, center.y + sinA * rEnd),
                        strokeWidth = if (isCardinal) 1.dp.toPx() else 0.7.dp.toPx(),
                    )
                }

                // Rotating thin segmented scientific calibration arcs
                rotate(degrees = ringTimeSec * 8f, pivot = center) {
                    val arcRect = Rect(
                        center.x - outerGridR * 0.96f,
                        center.y - outerGridR * 0.96f,
                        center.x + outerGridR * 0.96f,
                        center.y + outerGridR * 0.96f,
                    )
                    drawArc(
                        color = magmaAmber.copy(alpha = 0.24f * safeBright),
                        startAngle = -28f,
                        sweepAngle = 52f,
                        useCenter = false,
                        topLeft = arcRect.topLeft,
                        size = arcRect.size,
                        style = Stroke(width = 1.2.dp.toPx(), cap = StrokeCap.Round),
                    )
                    drawArc(
                        color = moltenPrimary.copy(alpha = 0.22f * safeBright),
                        startAngle = 152f,
                        sweepAngle = 48f,
                        useCenter = false,
                        topLeft = arcRect.topLeft,
                        size = arcRect.size,
                        style = Stroke(width = 1.2.dp.toPx(), cap = StrokeCap.Round),
                    )
                }
            }

            // 3. Back half of rotating thin tilted orbital rings
            for (cfg in ringConfigs) {
                val tiltDeg = cfg[0]
                val rx = sphereRadius * cfg[1]
                val ry = sphereRadius * cfg[2]
                val rotSpeed = cfg[3]
                val alphaBase = cfg[4] * safeBright

                rotate(degrees = tiltDeg + ringTimeSec * rotSpeed * 0.35f, pivot = center) {
                    drawOval(
                        color = magmaAmber.copy(alpha = alphaBase),
                        topLeft = Offset(center.x - rx, center.y - ry),
                        size = Size(rx * 2f, ry * 2f),
                        style = Stroke(width = 1.15.dp.toPx()),
                    )
                    // Small luminous orbital node travelling along the ring
                    val nodeAngle = ringTimeSec * (rotSpeed * 0.08f)
                    val nodePos = Offset(
                        x = center.x + cos(nodeAngle) * rx,
                        y = center.y + sin(nodeAngle) * ry,
                    )
                    drawCircle(
                        color = hotGold.copy(alpha = (0.78f * safeBright).coerceAtMost(0.95f)),
                        radius = 2.4.dp.toPx(),
                        center = nodePos,
                    )
                }
            }

            // 4. Transparent holographic glass sphere interior (clipped strictly to sphereRadius)
            sphereClipPath.reset()
            sphereClipPath.addOval(
                Rect(
                    center.x - sphereRadius,
                    center.y - sphereRadius,
                    center.x + sphereRadius,
                    center.y + sphereRadius,
                )
            )

            clipPath(sphereClipPath) {
                // Dark translucent volcanic glass core base
                drawCircle(
                    brush = Brush.radialGradient(
                        colors = listOf(
                            moltenPrimary.copy(alpha = (0.34f * safeBright).coerceAtMost(0.55f)),
                            colorScheme.surfaceContainerLowest.copy(alpha = 0.86f),
                            moltenPrimary.copy(alpha = (0.16f * safeBright).coerceAtMost(0.28f)),
                        ),
                        center = center,
                        radius = sphereRadius,
                    ),
                    radius = sphereRadius,
                    center = center,
                )

                // Incandescent central energy core
                val coreR = (sphereRadius * (0.38f + audioEnergy * 0.20f + thinkingPulse * 2f)).coerceAtLeast(1f)
                drawCircle(
                    brush = Brush.radialGradient(
                        colors = listOf(
                            hotGold.copy(alpha = (0.72f * safeBright).coerceAtMost(0.95f)),
                            moltenPrimary.copy(alpha = (0.55f * safeBright).coerceAtMost(0.78f)),
                            Color.Transparent,
                        ),
                        center = Offset(
                            center.x + cos(animTimeSec * 0.9f) * sphereRadius * 0.08f,
                            center.y + sin(animTimeSec * 1.1f) * sphereRadius * 0.08f,
                        ),
                        radius = coreR,
                    ),
                    radius = coreR,
                    center = center,
                )

                // 5 glowing molten-orange energy strands circulating organically inside the sphere
                val strandCount = 5
                val segments = 32
                for (s in 0 until strandCount) {
                    val strandPhase = animTimeSec * (0.78f + s * 0.14f) + s * 1.25f
                    val freqX = 1.0f + (s % 2) * 0.5f
                    val freqY = 1.5f + ((s + 1) % 3) * 0.45f
                    val amp = sphereRadius * (0.56f + (s % 3) * 0.11f + audioEnergy * 0.08f)

                    strandPath.reset()
                    for (step in 0..segments) {
                        val t = (step.toFloat() / segments.toFloat()) * (2f * PI.toFloat())
                        val localX = cos(t * freqX + strandPhase) * amp * (0.85f + 0.15f * sin(t * 2f - strandPhase))
                        val localY = sin(t * freqY + strandPhase * 0.85f) * amp * 0.72f
                        val px = center.x + localX
                        val py = center.y + localY
                        if (step == 0) {
                            strandPath.moveTo(px, py)
                        } else {
                            strandPath.lineTo(px, py)
                        }
                    }

                    val strandColor = when (s % 3) {
                        0 -> moltenPrimary
                        1 -> magmaAmber
                        else -> hotGold
                    }

                    // Soft plasma glow layer
                    drawPath(
                        path = strandPath,
                        color = strandColor.copy(alpha = (0.28f * safeBright).coerceAtMost(0.48f)),
                        style = Stroke(width = (5.5f + audioEnergy * 3.5f).dp.toPx(), cap = StrokeCap.Round),
                    )
                    // Sharp luminous filament layer
                    drawPath(
                        path = strandPath,
                        color = strandColor.copy(alpha = (0.78f * safeBright).coerceAtMost(0.95f)),
                        style = Stroke(width = (1.6f + audioEnergy * 0.9f).dp.toPx(), cap = StrokeCap.Round),
                    )
                }

                // Floating interior orange particles
                for (p in particles) {
                    if (!p.insideSphere) continue
                    val a = p.baseAngleRad + animTimeSec * p.angularSpeed
                    val r = sphereRadius * (p.baseRadiusRatio + sin(animTimeSec * 1.8f + p.phaseOffset) * p.radialWobble + audioEnergy * 0.08f)
                    val pos = Offset(center.x + cos(a) * r, center.y + sin(a) * r)
                    val pAlpha = (0.45f + 0.45f * sin(animTimeSec * 2.4f + p.phaseOffset)) * safeBright
                    drawCircle(
                        color = hotGold.copy(alpha = pAlpha.coerceIn(0.08f, 0.95f)),
                        radius = p.sizeDp.dp.toPx(),
                        center = pos,
                    )
                }

                // Specular glass crescent reflection (top-left of sphere)
                drawArc(
                    brush = Brush.linearGradient(
                        colors = listOf(
                            Color.White.copy(alpha = 0.24f * safeBright),
                            magmaAmber.copy(alpha = 0.08f * safeBright),
                            Color.Transparent,
                        ),
                        start = Offset(center.x - sphereRadius, center.y - sphereRadius),
                        end = Offset(center.x, center.y),
                    ),
                    startAngle = 200f,
                    sweepAngle = 72f,
                    useCenter = false,
                    topLeft = Offset(center.x - sphereRadius * 0.90f, center.y - sphereRadius * 0.90f),
                    size = Size(sphereRadius * 1.80f, sphereRadius * 1.80f),
                    style = Stroke(width = 4.dp.toPx(), cap = StrokeCap.Round),
                )
            }

            // 5. Holographic transparent outer shell rim (Fresnel glow)
            drawCircle(
                brush = Brush.sweepGradient(
                    colors = listOf(
                        moltenPrimary.copy(alpha = (0.72f * safeBright).coerceAtMost(0.95f)),
                        hotGold.copy(alpha = (0.85f * safeBright).coerceAtMost(0.98f)),
                        moltenPrimary.copy(alpha = (0.35f * safeBright).coerceAtMost(0.65f)),
                        magmaAmber.copy(alpha = (0.78f * safeBright).coerceAtMost(0.95f)),
                        moltenPrimary.copy(alpha = (0.72f * safeBright).coerceAtMost(0.95f)),
                    ),
                    center = center,
                ),
                radius = sphereRadius,
                center = center,
                style = Stroke(width = (1.8f + audioEnergy * 0.8f).dp.toPx()),
            )

            // 6. Floating outer orange particles orbiting around the glass shell
            for (p in particles) {
                if (p.insideSphere) continue
                val a = p.baseAngleRad + ringTimeSec * p.angularSpeed
                val reactBoost = audioEnergy * 0.12f
                val r = sphereRadius * (p.baseRadiusRatio + sin(animTimeSec * 1.5f + p.phaseOffset) * p.radialWobble + reactBoost)
                val pos = Offset(center.x + cos(a) * r, center.y + sin(a) * r)
                val pAlpha = (0.35f + 0.50f * (0.5f + 0.5f * sin(animTimeSec * 2.1f + p.phaseOffset))) * safeBright
                drawCircle(
                    color = moltenPrimary.copy(alpha = (pAlpha * 0.45f).coerceIn(0.05f, 0.5f)),
                    radius = (p.sizeDp * 2.1f).dp.toPx(),
                    center = pos,
                )
                drawCircle(
                    color = hotGold.copy(alpha = pAlpha.coerceIn(0.10f, 0.92f)),
                    radius = p.sizeDp.dp.toPx(),
                    center = pos,
                )
            }
        }

        // Invisible accessible 60% touch hotspot over the sphere itself
        Box(
            modifier = Modifier
                .fillMaxSize(0.62f)
                .clip(CircleShape)
                .testTag("lava_voice_orb_button")
                .semantics { contentDescription = accessibilityLabel }
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = ripple(bounded = true, color = moltenPrimary),
                    onClick = onPrimaryTap,
                ),
        )
    }
}

/**
 * Animated molten-orange audio waveform used inside LAVA's translucent bottom listening panel.
 * Responds dynamically to live microphone volume, Gemini speech amplitude, and thinking state.
 */
@Composable
fun LavaAudioWaveform(
    phase: LavaSessionPhase,
    micAmplitude: Float,
    speechAmplitude: Float,
    isMuted: Boolean,
    modifier: Modifier = Modifier,
) {
    val colorScheme = MaterialTheme.colorScheme
    val primaryColor = colorScheme.primary
    val accentColor = colorScheme.secondary

    val isDimmedPhase = phase == LavaSessionPhase.DISCONNECTED || phase == LavaSessionPhase.ERROR
    var waveTime by remember { mutableFloatStateOf(0f) }
    LaunchedEffect(isDimmedPhase) {
        if (isDimmedPhase) return@LaunchedEffect
        var lastNs = 0L
        while (true) {
            withFrameNanos { ns ->
                if (lastNs != 0L) {
                    val dt = ((ns - lastNs) / 1_000_000_000f).coerceIn(0f, 0.05f)
                    waveTime += dt
                }
                lastNs = ns
            }
        }
    }

    val liveLevel = when {
        isDimmedPhase -> 0.05f
        isMuted && phase == LavaSessionPhase.LISTENING -> 0.08f
        phase == LavaSessionPhase.SPEAKING -> speechAmplitude.coerceIn(0.12f, 1f)
        phase == LavaSessionPhase.LISTENING -> micAmplitude.coerceIn(0.14f, 1f)
        phase == LavaSessionPhase.INTERRUPTED -> 0.85f
        phase == LavaSessionPhase.THINKING || phase == LavaSessionPhase.EXECUTING_TOOL || phase == LavaSessionPhase.CONNECTING -> 0.55f
        else -> 0.16f
    }

    val smoothLevel by animateFloatAsState(
        targetValue = liveLevel,
        animationSpec = spring(dampingRatio = 0.62f, stiffness = 420f),
        label = "waveformLevel",
    )

    Canvas(
        modifier = modifier
            .width(66.dp)
            .height(32.dp)
            .testTag("lava_audio_waveform"),
    ) {
        if (size.width <= 2f || size.height <= 2f) return@Canvas
        val barCount = 9
        val barWidth = 3.2.dp.toPx()
        val gap = (size.width - barCount * barWidth) / (barCount - 1).coerceAtLeast(1)
        val centerY = size.height / 2f
        val maxBarH = size.height * 0.92f
        val minBarH = 4.dp.toPx()
        val isDimmed = phase == LavaSessionPhase.DISCONNECTED || phase == LavaSessionPhase.ERROR
        val isThinking = phase == LavaSessionPhase.THINKING ||
            phase == LavaSessionPhase.EXECUTING_TOOL ||
            phase == LavaSessionPhase.CONNECTING

        for (i in 0 until barCount) {
            val normalizedPos = (i - (barCount - 1) / 2f) / ((barCount - 1) / 2f)
            val envelope = 1f - 0.52f * (normalizedPos * normalizedPos)

            val harmonic = when {
                isDimmed -> 0.12f
                isThinking -> {
                    val pulse = 0.5f + 0.5f * sin(waveTime * 7.2f - i * 0.65f)
                    0.22f + pulse * 0.72f
                }
                phase == LavaSessionPhase.IDLE -> {
                    val calm = 0.5f + 0.5f * sin(waveTime * 2.2f + i * 0.55f)
                    0.18f + calm * 0.24f
                }
                else -> {
                    val motion = 0.5f + 0.5f * sin(waveTime * 8.5f + i * 0.92f)
                    (0.24f + smoothLevel * (0.48f + motion * 0.52f)) * envelope
                }
            }

            val barH = (minBarH + (maxBarH - minBarH) * harmonic.coerceIn(0f, 1f)).coerceAtMost(maxBarH)
            val x = i * (barWidth + gap)
            val top = centerY - barH / 2f

            drawRoundRect(
                brush = Brush.verticalGradient(
                    colors = if (isDimmed) {
                        listOf(
                            primaryColor.copy(alpha = 0.35f),
                            primaryColor.copy(alpha = 0.25f),
                        )
                    } else {
                        listOf(accentColor, primaryColor, accentColor)
                    },
                    startY = top,
                    endY = top + barH,
                ),
                topLeft = Offset(x, top),
                size = Size(barWidth, barH),
                cornerRadius = CornerRadius(barWidth / 2f, barWidth / 2f),
            )
        }
    }
}
