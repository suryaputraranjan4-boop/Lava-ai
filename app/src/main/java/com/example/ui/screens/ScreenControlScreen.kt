package com.example.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CameraAlt
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.GppMaybe
import androidx.compose.material.icons.filled.ScreenShare
import androidx.compose.material.icons.filled.StopScreenShare
import androidx.compose.material.icons.filled.TouchApp
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.execution.ExecutionProgressSnapshot
import com.example.execution.VerificationStatus
import com.example.model.CommandExecutionStatus
import com.example.model.LavaAssistantUiState
import com.example.model.LavaCommand
import com.example.model.ScreenOverlayTarget
import com.example.model.ScrollDirection
import com.example.model.ToolExecutionLogEntry
import com.example.ui.theme.LavaMonoBodyStyle
import com.example.ui.theme.LavaMonoLabelStyle
import com.example.ui.theme.LavaThemeTokens

@Composable
fun ScreenControlScreen(
    uiState: LavaAssistantUiState,
    onRequestScreenShare: () -> Unit,
    onStopScreenShare: () -> Unit,
    onCaptureFrameNow: () -> Unit,
    onSetContinuousObserve: (Boolean) -> Unit,
    onExecuteDirectCommand: (LavaCommand) -> Unit,
    modifier: Modifier = Modifier,
) {
    val colorScheme = MaterialTheme.colorScheme
    val extended = LavaThemeTokens.extendedColors

    Box(
        contentAlignment = Alignment.TopCenter,
        modifier = modifier.fillMaxSize(),
    ) {
        LazyColumn(
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
            modifier = Modifier
                .fillMaxWidth()
                .widthIn(max = 680.dp),
        ) {
            item {
                Column {
                    Text(
                        text = "Screen Vision & Coordinate Control",
                        style = MaterialTheme.typography.headlineSmall,
                        color = colorScheme.onBackground,
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = "MediaProjection screen sharing, dynamic orientation-aware coordinate scaling, and transparent Android execution verification.",
                        style = MaterialTheme.typography.bodySmall,
                        color = colorScheme.onSurfaceVariant,
                    )
                }
            }

            // Live Universal Execution Progress Card (Phase 14)
            uiState.executionProgress?.let { progress ->
                item {
                    LiveExecutionProgressCard(progress = progress)
                }
            }

            // Screen Share Controls Card
            item {
                Card(
                    colors = CardDefaults.cardColors(containerColor = colorScheme.surfaceContainer),
                    border = BorderStroke(
                        1.dp,
                        if (uiState.isScreenSharing) extended.screenCyan.copy(alpha = 0.5f) else colorScheme.outline.copy(alpha = 0.45f)
                    ),
                ) {
                    Column(modifier = Modifier.padding(16.dp)) {
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            if (!uiState.isScreenSharing) {
                                Button(
                                    onClick = onRequestScreenShare,
                                    modifier = Modifier
                                        .weight(1f)
                                        .heightIn(min = 48.dp)
                                        .testTag("start_screen_share_button"),
                                ) {
                                    Icon(
                                        imageVector = Icons.Filled.ScreenShare,
                                        contentDescription = null,
                                        modifier = Modifier.size(18.dp),
                                    )
                                    Spacer(modifier = Modifier.width(8.dp))
                                    Text(text = stringResource(R.string.action_share_screen))
                                }
                            } else {
                                OutlinedButton(
                                    onClick = onStopScreenShare,
                                    border = BorderStroke(1.dp, extended.restrictedRose.copy(alpha = 0.65f)),
                                    colors = ButtonDefaults.outlinedButtonColors(
                                        contentColor = extended.restrictedRose
                                    ),
                                    modifier = Modifier
                                        .weight(1f)
                                        .heightIn(min = 48.dp)
                                        .testTag("stop_screen_share_button"),
                                ) {
                                    Icon(
                                        imageVector = Icons.Filled.StopScreenShare,
                                        contentDescription = null,
                                        modifier = Modifier.size(18.dp),
                                    )
                                    Spacer(modifier = Modifier.width(8.dp))
                                    Text(text = stringResource(R.string.action_stop_screen))
                                }
                            }

                            FilledTonalButton(
                                onClick = onCaptureFrameNow,
                                enabled = uiState.isScreenSharing,
                                modifier = Modifier
                                    .heightIn(min = 48.dp)
                                    .testTag("capture_frame_now_button"),
                            ) {
                                Icon(
                                    imageVector = Icons.Filled.CameraAlt,
                                    contentDescription = null,
                                    modifier = Modifier.size(18.dp),
                                )
                                Spacer(modifier = Modifier.width(6.dp))
                                Text(text = stringResource(R.string.action_capture_now))
                            }
                        }

                        Spacer(modifier = Modifier.height(12.dp))

                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "Periodic Screen Observation",
                                    style = MaterialTheme.typography.titleSmall,
                                    color = colorScheme.onSurface,
                                )
                                Text(
                                    text = "Captures throttled frames every ${uiState.preferences.screenIntervalMs / 1000.0}s to conserve bandwidth.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = colorScheme.onSurfaceVariant,
                                )
                            }
                            Switch(
                                checked = uiState.preferences.continuousScreenObserve,
                                onCheckedChange = onSetContinuousObserve,
                                modifier = Modifier.testTag("continuous_screen_observe_switch"),
                            )
                        }

                        // Live Preview Viewport with Coordinate Overlay
                        Spacer(modifier = Modifier.height(14.dp))
                        ScreenPreviewViewport(
                            uiState = uiState,
                            overlay = uiState.latestOverlayTarget,
                        )
                    }
                }
            }

            // Quick Executor Verification Buttons
            item {
                Card(
                    colors = CardDefaults.cardColors(containerColor = colorScheme.surfaceContainer),
                    border = BorderStroke(1.dp, colorScheme.outline.copy(alpha = 0.4f)),
                ) {
                    Column(modifier = Modifier.padding(16.dp)) {
                        Text(
                            text = "Test Coordinate & Command Executor",
                            style = MaterialTheme.typography.titleMedium,
                            color = colorScheme.onSurface,
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = "Verify dynamic coordinate scaling, MediaProjection verification capture, and Android security boundary reporting.",
                            style = MaterialTheme.typography.bodySmall,
                            color = colorScheme.onSurfaceVariant,
                        )
                        Spacer(modifier = Modifier.height(12.dp))

                        Row(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            FilledTonalButton(
                                onClick = { onExecuteDirectCommand(LavaCommand.PressHome) },
                                modifier = Modifier
                                    .weight(1f)
                                    .heightIn(min = 48.dp)
                                    .testTag("test_press_home_button"),
                            ) {
                                Text("PRESS_HOME")
                            }
                            FilledTonalButton(
                                onClick = {
                                    onExecuteDirectCommand(LavaCommand.Touch(0.5f, 0.5f, normalized = true))
                                },
                                modifier = Modifier
                                    .weight(1f)
                                    .heightIn(min = 48.dp)
                                    .testTag("test_touch_center_button"),
                            ) {
                                Text("TOUCH (0.5,0.5)")
                            }
                        }

                        Spacer(modifier = Modifier.height(8.dp))

                        Row(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            FilledTonalButton(
                                onClick = {
                                    onExecuteDirectCommand(LavaCommand.Scroll(ScrollDirection.DOWN, 520))
                                },
                                modifier = Modifier
                                    .weight(1f)
                                    .heightIn(min = 48.dp)
                                    .testTag("test_scroll_down_button"),
                            ) {
                                Text("SCROLL DOWN")
                            }
                            FilledTonalButton(
                                onClick = {
                                    onExecuteDirectCommand(
                                        LavaCommand.Swipe(0.5f, 0.75f, 0.5f, 0.25f, 360L, normalized = true)
                                    )
                                },
                                modifier = Modifier
                                    .weight(1f)
                                    .heightIn(min = 48.dp)
                                    .testTag("test_swipe_up_button"),
                            ) {
                                Text("SWIPE UP")
                            }
                        }
                    }
                }
            }

            // Honest Android Control Capability Boundary Card
            item {
                Card(
                    colors = CardDefaults.cardColors(containerColor = colorScheme.surfaceContainerLow),
                    border = BorderStroke(1.dp, extended.bargeInAmber.copy(alpha = 0.35f)),
                ) {
                    Column(modifier = Modifier.padding(16.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(
                                imageVector = Icons.Filled.GppMaybe,
                                contentDescription = "Android security boundary",
                                tint = extended.bargeInAmber,
                                modifier = Modifier.size(20.dp),
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                text = "Android Platform Control Boundaries",
                                style = MaterialTheme.typography.titleMedium,
                                color = colorScheme.onSurface,
                            )
                        }
                        Spacer(modifier = Modifier.height(8.dp))
                        Text(
                            text = if (uiState.isAccessibilityEnabled) {
                                "• LAVA Accessibility Service: ACTIVE — Gemini-authorized TOUCH, DOUBLE_TAP, LONG_PRESS, SWIPE, SCROLL, TYPE_TEXT, PRESS_BACK, and PRESS_HOME execute via Android Accessibility gesture dispatch."
                            } else {
                                "• LAVA Accessibility Service: INACTIVE — Standard Android APIs execute OPEN_APP, PRESS_HOME, and CAPTURE_SCREEN directly. Enable LAVA Accessibility Service in Permissions Setup to authorize cross-app touch gestures and text entry."
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = if (uiState.isAccessibilityEnabled) extended.liveMint else colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }

            // Execution & Verification Audit Log Header
            item {
                Text(
                    text = "Tool Execution & Verification Log (${uiState.toolLogs.size})",
                    style = MaterialTheme.typography.titleMedium,
                    color = colorScheme.onBackground,
                )
            }

            if (uiState.toolLogs.isEmpty()) {
                item {
                    Surface(
                        shape = MaterialTheme.shapes.medium,
                        color = colorScheme.surfaceContainer,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            text = "No commands executed yet. Trigger a command above or from the Live tab to inspect dynamic coordinate scaling and post-action screen verification.",
                            style = MaterialTheme.typography.bodySmall,
                            color = colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(16.dp),
                        )
                    }
                }
            } else {
                items(uiState.toolLogs, key = { it.id }) { log ->
                    ToolLogCard(entry = log)
                }
            }
        }
    }
}

@Composable
private fun ScreenPreviewViewport(
    uiState: LavaAssistantUiState,
    overlay: ScreenOverlayTarget?,
) {
    val colorScheme = MaterialTheme.colorScheme
    val extended = LavaThemeTokens.extendedColors
    val bmp = uiState.latestScreenPreview

    Column {
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(16f / 10f)
                .clip(RoundedCornerShape(14.dp))
                .background(colorScheme.surfaceContainerLowest),
        ) {
            if (bmp != null && !bmp.isRecycled) {
                Image(
                    bitmap = bmp.asImageBitmap(),
                    contentDescription = "Captured Android screen frame",
                    contentScale = ContentScale.Fit,
                    modifier = Modifier.fillMaxSize(),
                )
            } else {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    modifier = Modifier.padding(16.dp),
                ) {
                    Icon(
                        imageVector = Icons.Filled.TouchApp,
                        contentDescription = null,
                        tint = colorScheme.outlineVariant,
                        modifier = Modifier.size(32.dp),
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        text = if (uiState.isScreenSharing) {
                            "Waiting for display redraw…"
                        } else {
                            "Screen preview inactive — tap Share Screen"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = colorScheme.onSurfaceVariant,
                    )
                }
            }

            // Dynamic coordinate target & gesture trajectory overlay
            if (overlay != null) {
                Canvas(modifier = Modifier.fillMaxSize()) {
                    val startPt = Offset(
                        x = (overlay.startNormX.coerceIn(0f, 1f)) * size.width,
                        y = (overlay.startNormY.coerceIn(0f, 1f)) * size.height,
                    )
                    drawCircle(
                        color = colorScheme.primary.copy(alpha = 0.25f),
                        radius = 18.dp.toPx(),
                        center = startPt,
                    )
                    drawCircle(
                        color = colorScheme.primary,
                        radius = 10.dp.toPx(),
                        center = startPt,
                        style = Stroke(width = 2.5.dp.toPx()),
                    )
                    drawCircle(
                        color = extended.bargeInAmber,
                        radius = 3.5.dp.toPx(),
                        center = startPt,
                    )

                    if (overlay.endNormX != null && overlay.endNormY != null) {
                        val endPt = Offset(
                            x = (overlay.endNormX.coerceIn(0f, 1f)) * size.width,
                            y = (overlay.endNormY.coerceIn(0f, 1f)) * size.height,
                        )
                        drawLine(
                            color = extended.bargeInAmber,
                            start = startPt,
                            end = endPt,
                            strokeWidth = 3.dp.toPx(),
                            cap = StrokeCap.Round,
                        )
                        drawCircle(
                            color = extended.bargeInAmber,
                            radius = 6.dp.toPx(),
                            center = endPt,
                        )
                    }
                }
            }
        }

        Spacer(modifier = Modifier.height(8.dp))

        Row(
            horizontalArrangement = Arrangement.SpaceBetween,
            modifier = Modifier.fillMaxWidth(),
        ) {
            val meta = uiState.latestScreenMeta
            Text(
                text = if (meta != null) {
                    "${meta.widthPx}×${meta.heightPx} • ${meta.densityDpi}dpi • ${meta.rotationDegrees}° • ${meta.jpegByteSize / 1024}KB"
                } else {
                    "No frame captured yet"
                },
                style = LavaMonoLabelStyle,
                color = colorScheme.onSurfaceVariant,
            )
            if (overlay != null) {
                Text(
                    text = "${overlay.commandLabel}: ${overlay.pixelLabel}",
                    style = LavaMonoLabelStyle,
                    color = colorScheme.primary,
                )
            }
        }
    }
}

@Composable
private fun ToolLogCard(entry: ToolExecutionLogEntry) {
    val colorScheme = MaterialTheme.colorScheme
    val extended = LavaThemeTokens.extendedColors

    val (badgeText, badgeColor, badgeBg) = when (entry.status) {
        CommandExecutionStatus.EXECUTED -> Triple("EXECUTED", extended.liveMint, extended.liveMintContainer)
        CommandExecutionStatus.RESTRICTED_BY_ANDROID -> Triple("OS RESTRICTED", extended.bargeInAmber, extended.bargeInContainer)
        CommandExecutionStatus.FAILED -> Triple("FAILED", extended.restrictedRose, extended.restrictedContainer)
    }

    Card(
        colors = CardDefaults.cardColors(containerColor = colorScheme.surfaceContainer),
        border = BorderStroke(1.dp, colorScheme.outline.copy(alpha = 0.4f)),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(12.dp)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    text = "${entry.commandName} (${entry.parametersSummary})",
                    style = LavaMonoBodyStyle,
                    color = colorScheme.onSurface,
                    modifier = Modifier.weight(1f),
                )
                Spacer(modifier = Modifier.width(8.dp))
                Surface(
                    shape = CircleShape,
                    color = badgeBg,
                ) {
                    Text(
                        text = badgeText,
                        style = LavaMonoLabelStyle,
                        color = badgeColor,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                    )
                }
            }

            if (entry.coordinatesSummary != null) {
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = "Scaled: ${entry.coordinatesSummary}",
                    style = LavaMonoLabelStyle,
                    color = colorScheme.primary,
                )
            }

            Spacer(modifier = Modifier.height(4.dp))

            Text(
                text = entry.detail,
                style = MaterialTheme.typography.bodySmall,
                color = colorScheme.onSurfaceVariant,
            )

            val metaParts = buildList {
                entry.executionMethod?.takeIf { it.isNotBlank() && it != "NONE" }?.let { add("Route: $it") }
                entry.recognitionMethod?.takeIf { it.isNotBlank() && it != "NONE" }?.let { add("Recog: $it") }
                entry.verificationStatus?.takeIf { it.isNotBlank() }?.let { add("Verify: $it") }
            }
            if (metaParts.isNotEmpty()) {
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = metaParts.joinToString(" • "),
                    style = LavaMonoLabelStyle,
                    color = colorScheme.primary,
                )
            }

            if (entry.verifiedWithFreshFrame) {
                Spacer(modifier = Modifier.height(6.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        imageVector = Icons.Filled.CheckCircle,
                        contentDescription = null,
                        tint = extended.screenCyan,
                        modifier = Modifier.size(14.dp),
                    )
                    Spacer(modifier = Modifier.width(4.dp))
                    Text(
                        text = "Post-action screen frame captured",
                        style = LavaMonoLabelStyle,
                        color = extended.screenCyan,
                    )
                }
            }
        }
    }
}

@Composable
private fun LiveExecutionProgressCard(progress: ExecutionProgressSnapshot) {
    val colorScheme = MaterialTheme.colorScheme
    val extended = LavaThemeTokens.extendedColors

    val (verifyLabel, verifyColor, verifyBg) = when (progress.verificationStatus) {
        VerificationStatus.VERIFIED -> Triple("VERIFIED", extended.liveMint, extended.liveMintContainer)
        VerificationStatus.FAILED -> Triple("FAILED", extended.restrictedRose, extended.restrictedContainer)
        VerificationStatus.UNKNOWN -> Triple("CHECKING", extended.bargeInAmber, extended.bargeInContainer)
    }

    Card(
        colors = CardDefaults.cardColors(containerColor = colorScheme.surfaceContainerHigh),
        border = BorderStroke(
            1.dp,
            if (progress.isBlockedWaitingUser) extended.bargeInAmber.copy(alpha = 0.65f) else colorScheme.primary.copy(alpha = 0.45f),
        ),
        modifier = Modifier
            .fillMaxWidth()
            .testTag("live_execution_progress_card"),
    ) {
        Column(modifier = Modifier.padding(14.dp)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    text = "Live Execution Progress",
                    style = MaterialTheme.typography.titleSmall,
                    color = colorScheme.onSurface,
                )
                Surface(shape = CircleShape, color = verifyBg) {
                    Text(
                        text = verifyLabel,
                        style = LavaMonoLabelStyle,
                        color = verifyColor,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                    )
                }
            }

            Spacer(modifier = Modifier.height(6.dp))
            Text(
                text = "Task: ${progress.taskCommand}",
                style = MaterialTheme.typography.bodySmall,
                color = colorScheme.onSurface,
            )
            Text(
                text = "Goal: ${progress.currentGoalTitle}",
                style = MaterialTheme.typography.bodySmall,
                color = colorScheme.primary,
            )
            if (progress.currentAction.isNotBlank()) {
                Text(
                    text = "Action: ${progress.currentAction}",
                    style = LavaMonoLabelStyle,
                    color = colorScheme.onSurfaceVariant,
                )
            }

            Spacer(modifier = Modifier.height(6.dp))
            Text(
                text = "Method: ${progress.executionMethod.name} • Recognition: ${progress.recognitionMethod.name} • Done: ${progress.completedGoals.size} • Pending: ${progress.pendingGoals.size}",
                style = LavaMonoLabelStyle,
                color = extended.screenCyan,
            )

            if (progress.completedGoals.isNotEmpty()) {
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = "Completed: ${progress.completedGoals.joinToString(" -> ")}",
                    style = MaterialTheme.typography.bodySmall,
                    color = extended.liveMint,
                )
            }

            if (!progress.recoveryStatus.isNullOrBlank()) {
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = "Recovery: ${progress.recoveryStatus}",
                    style = MaterialTheme.typography.bodySmall,
                    color = extended.bargeInAmber,
                )
            }

            if (progress.isBlockedWaitingUser && !progress.blockerPrompt.isNullOrBlank()) {
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = progress.blockerPrompt,
                    style = MaterialTheme.typography.bodySmall,
                    color = extended.restrictedRose,
                )
            }
        }
    }
}
