package com.example.ui.screens

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.CallEnd
import androidx.compose.material.icons.filled.Layers
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.MicOff
import androidx.compose.material.icons.filled.PanTool
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.ScreenShare
import androidx.compose.material.icons.filled.StopScreenShare
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.min
import androidx.compose.ui.unit.sp
import com.example.R
import com.example.model.CommandExecutionStatus
import com.example.model.ConversationMessage
import com.example.model.ConversationRole
import com.example.model.LavaAssistantUiState
import com.example.model.LavaSessionPhase
import com.example.ui.components.LavaAudioWaveform
import com.example.ui.components.LavaVoiceOrb
import com.example.ui.theme.LavaMonoLabelStyle
import com.example.ui.theme.LavaThemeTokens

/**
 * Minimal, cinematic LAVA Home Screen:
 * - Upper-left Hamburger menu + centered LAVA / AI ASSISTANT header
 * - Full centerpiece animated holographic molten-orange orb
 * - Wide rounded translucent glass bottom listening panel with state, context, and live waveform
 * - Minimal bottom gesture margin with bottom-right floating interaction symbol opening the live console sheet
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun VoiceStageScreen(
    uiState: LavaAssistantUiState,
    onOpenDrawer: () -> Unit,
    onStartSession: () -> Unit,
    onReconnectSession: () -> Unit,
    onStopSession: () -> Unit,
    onInterruptNow: () -> Unit,
    onToggleMute: () -> Unit,
    onRequestScreenShare: () -> Unit,
    onStopScreenShare: () -> Unit,
    onToggleLiveVisualization: () -> Unit = {},
    onSubmitCommand: (String) -> Unit,
    onOpenApiKeySetup: () -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val colorScheme = MaterialTheme.colorScheme
    val extended = LavaThemeTokens.extendedColors
    var showAssistantSheet by rememberSaveable { mutableStateOf(false) }

    val (stateTitle, stateSubtitle) = resolveListeningPanelCopy(uiState)
    val isDisconnected = uiState.phase == LavaSessionPhase.DISCONNECTED ||
        uiState.phase == LavaSessionPhase.ERROR ||
        !uiState.isApiKeyConfigured

    val ambientGlowAlpha by animateFloatAsState(
        targetValue = if (isDisconnected) 0.07f else if (uiState.phase == LavaSessionPhase.SPEAKING) 0.21f else 0.16f,
        animationSpec = tween(420, easing = FastOutSlowInEasing),
        label = "home_ambient_glow_alpha",
    )
    val panelBorderAlpha by animateFloatAsState(
        targetValue = if (isDisconnected) 0.22f else 0.55f,
        animationSpec = tween(360, easing = FastOutSlowInEasing),
        label = "home_panel_border_alpha",
    )

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(colorScheme.background),
    ) {
        // Subtle warm charcoal-black & ambient molten-orange atmospheric glow
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(
                    Brush.radialGradient(
                        colors = listOf(
                            colorScheme.primary.copy(alpha = ambientGlowAlpha),
                            colorScheme.primary.copy(alpha = ambientGlowAlpha * 0.32f),
                            Color.Transparent,
                        ),
                        radius = 950f,
                    )
                )
        )

        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .navigationBarsPadding(),
        ) {
            // A. Top Header: Upper-left Hamburger, Centered LAVA / AI ASSISTANT, Minimal Status Dot
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .widthIn(max = 680.dp)
                    .padding(horizontal = 12.dp, vertical = 12.dp),
            ) {
                IconButton(
                    onClick = onOpenDrawer,
                    modifier = Modifier
                        .align(Alignment.CenterStart)
                        .size(48.dp)
                        .testTag("open_navigation_drawer_button"),
                ) {
                    Icon(
                        imageVector = Icons.Filled.Menu,
                        contentDescription = "Open LAVA navigation menu",
                        tint = colorScheme.onBackground.copy(alpha = 0.88f),
                        modifier = Modifier.size(26.dp),
                    )
                }

                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    modifier = Modifier.align(Alignment.Center),
                ) {
                    Text(
                        text = stringResource(R.string.lava_wordmark),
                        style = MaterialTheme.typography.displaySmall.copy(
                            fontSize = 28.sp,
                            letterSpacing = 7.sp,
                            fontWeight = FontWeight.Bold,
                        ),
                        color = colorScheme.onBackground,
                    )
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                        text = stringResource(R.string.lava_subtitle),
                        style = LavaMonoLabelStyle.copy(
                            fontSize = 10.sp,
                            letterSpacing = 4.sp,
                        ),
                        color = colorScheme.primary.copy(alpha = 0.92f),
                    )
                }

                // Minimal connection/status indicator at top-right (tap to reconnect if disconnected)
                val targetStatusDotColor = when {
                    isDisconnected -> extended.restrictedRose
                    uiState.isScreenSharing -> extended.screenCyan
                    uiState.isSessionActive -> colorScheme.primary
                    else -> colorScheme.outlineVariant
                }
                val statusDotColor by animateColorAsState(
                    targetValue = targetStatusDotColor,
                    animationSpec = tween(320, easing = FastOutSlowInEasing),
                    label = "home_status_dot_color",
                )
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier
                        .align(Alignment.CenterEnd)
                        .size(48.dp)
                        .clip(CircleShape)
                        .testTag("status_indicator_button")
                        .clickable {
                            if (isDisconnected) onReconnectSession() else showAssistantSheet = true
                        },
                ) {
                    Box(
                        modifier = Modifier
                            .size(10.dp)
                            .clip(CircleShape)
                            .background(statusDotColor)
                    )
                }
            }

            // B. Central Animated Holographic Orb (responsive, zero hardcoded device dimensions)
            BoxWithConstraints(
                contentAlignment = Alignment.Center,
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
            ) {
                val orbDimension = min(maxWidth * 0.88f, maxHeight * 0.88f).coerceIn(220.dp, 380.dp)

                LavaVoiceOrb(
                    phase = uiState.phase,
                    isSessionActive = uiState.isSessionActive,
                    isMuted = uiState.isMuted,
                    micAmplitude = uiState.micAmplitude,
                    speechAmplitude = uiState.speechAmplitude,
                    onPrimaryTap = {
                        when {
                            !uiState.isApiKeyConfigured -> onOpenApiKeySetup()
                            uiState.phase == LavaSessionPhase.SPEAKING -> onInterruptNow()
                            !uiState.isSessionActive -> onStartSession()
                            uiState.phase == LavaSessionPhase.DISCONNECTED ||
                                uiState.phase == LavaSessionPhase.ERROR -> onReconnectSession()
                            else -> onInterruptNow()
                        }
                    },
                    modifier = Modifier.size(orbDimension),
                )
            }

            // Subtle inline warning chip ONLY when disconnected / missing API key
            AnimatedVisibility(visible = !uiState.isApiKeyConfigured || (isDisconnected && uiState.lastError != null)) {
                Surface(
                    onClick = {
                        if (!uiState.isApiKeyConfigured) onOpenApiKeySetup() else onReconnectSession()
                    },
                    shape = CircleShape,
                    color = colorScheme.surfaceContainer.copy(alpha = 0.82f),
                    border = BorderStroke(1.dp, extended.restrictedRose.copy(alpha = 0.45f)),
                    modifier = Modifier
                        .padding(horizontal = 24.dp, vertical = 6.dp)
                        .testTag("reconnect_warning_pill"),
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 7.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Refresh,
                            contentDescription = "Reconnect LAVA",
                            tint = colorScheme.primary,
                            modifier = Modifier.size(14.dp),
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(
                            text = if (!uiState.isApiKeyConfigured) {
                                "Tap to enter Gemini API Key"
                            } else {
                                "Connection lost • Tap to reconnect"
                            },
                            style = LavaMonoLabelStyle,
                            color = colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }

            // C. Bottom Listening Interface: Wide Rounded Translucent Glass Panel
            Surface(
                onClick = {
                    when {
                        !uiState.isApiKeyConfigured -> onOpenApiKeySetup()
                        uiState.phase == LavaSessionPhase.SPEAKING -> onInterruptNow()
                        isDisconnected -> onReconnectSession()
                        !uiState.isSessionActive -> onStartSession()
                        else -> showAssistantSheet = true
                    }
                },
                shape = RoundedCornerShape(26.dp),
                color = colorScheme.surfaceContainer.copy(alpha = 0.72f),
                border = BorderStroke(
                    width = 1.dp,
                    brush = Brush.horizontalGradient(
                        colors = listOf(
                            colorScheme.primary.copy(alpha = panelBorderAlpha),
                            colorScheme.secondary.copy(alpha = panelBorderAlpha * 0.64f),
                            colorScheme.primary.copy(alpha = panelBorderAlpha * 0.92f),
                        )
                    )
                ),
                modifier = Modifier
                    .fillMaxWidth()
                    .widthIn(max = 620.dp)
                    .padding(horizontal = 20.dp)
                    .testTag("bottom_listening_glass_panel"),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 20.dp, vertical = 18.dp),
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        AnimatedContent(
                            targetState = stateTitle,
                            transitionSpec = {
                                (fadeIn(tween(220, easing = FastOutSlowInEasing)) +
                                    slideInVertically(tween(220, easing = FastOutSlowInEasing)) { it / 4 }) togetherWith
                                    (fadeOut(tween(150, easing = FastOutSlowInEasing)) +
                                        slideOutVertically(tween(150, easing = FastOutSlowInEasing)) { -it / 4 })
                            },
                            label = "home_state_title_transition",
                        ) { titleText ->
                            Text(
                                text = titleText,
                                style = MaterialTheme.typography.titleLarge.copy(
                                    fontWeight = FontWeight.SemiBold,
                                ),
                                color = if (isDisconnected) {
                                    colorScheme.onSurface.copy(alpha = 0.72f)
                                } else {
                                    colorScheme.onBackground
                                },
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        Spacer(modifier = Modifier.height(3.dp))
                        AnimatedContent(
                            targetState = stateSubtitle,
                            transitionSpec = {
                                fadeIn(tween(220, easing = FastOutSlowInEasing)) togetherWith
                                    fadeOut(tween(140, easing = FastOutSlowInEasing))
                            },
                            label = "home_state_subtitle_transition",
                        ) { subtitleText ->
                            Text(
                                text = subtitleText,
                                style = MaterialTheme.typography.bodyMedium,
                                color = colorScheme.onSurfaceVariant,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }

                    Spacer(modifier = Modifier.width(14.dp))

                    LavaAudioWaveform(
                        phase = uiState.phase,
                        micAmplitude = uiState.micAmplitude,
                        speechAmplitude = uiState.speechAmplitude,
                        isMuted = uiState.isMuted,
                    )
                }
            }

            // D. Minimal Bottom Area with Floating Assistant Interaction Symbol at Bottom-Right
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .widthIn(max = 680.dp)
                    .padding(horizontal = 20.dp, vertical = 14.dp),
            ) {
                // Subtle session caption on left when screen share / visualization / background live is running
                if (uiState.isScreenSharing || uiState.isForegroundServiceRunning || uiState.isVisualizationOverlayActive) {
                    Text(
                        text = buildString {
                            if (uiState.isForegroundServiceRunning) append("LIVE BG")
                            if (uiState.isScreenSharing) {
                                if (isNotEmpty()) append(" • ")
                                append("SCREEN ON")
                            }
                            if (uiState.isVisualizationOverlayActive) {
                                if (isNotEmpty()) append(" • ")
                                append("VISUAL ON")
                            }
                        },
                        style = LavaMonoLabelStyle,
                        color = colorScheme.primary.copy(alpha = 0.72f),
                        modifier = Modifier.align(Alignment.CenterStart),
                    )
                }

                // Floating assistant interaction symbol at bottom-right matching reference
                Surface(
                    onClick = { showAssistantSheet = true },
                    shape = CircleShape,
                    color = colorScheme.surfaceContainer.copy(alpha = 0.80f),
                    border = BorderStroke(1.dp, colorScheme.primary.copy(alpha = 0.55f)),
                    modifier = Modifier
                        .align(Alignment.CenterEnd)
                        .size(48.dp)
                        .testTag("floating_assistant_sheet_button"),
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            imageVector = Icons.Filled.AutoAwesome,
                            contentDescription = "Open LAVA command and transcript panel",
                            tint = colorScheme.primary,
                            modifier = Modifier.size(20.dp),
                        )
                    }
                }
            }
        }
    }

    // Slide-up LAVA Command & Transcript Sheet (keeps Home uncluttered while preserving full live controls)
    if (showAssistantSheet) {
        val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        ModalBottomSheet(
            onDismissRequest = { showAssistantSheet = false },
            sheetState = sheetState,
            containerColor = colorScheme.surface,
            contentColor = colorScheme.onSurface,
        ) {
            LavaQuickInteractionSheet(
                uiState = uiState,
                onStartSession = onStartSession,
                onStopSession = onStopSession,
                onInterruptNow = onInterruptNow,
                onToggleMute = onToggleMute,
                onRequestScreenShare = onRequestScreenShare,
                onStopScreenShare = onStopScreenShare,
                onToggleLiveVisualization = onToggleLiveVisualization,
                onSubmitCommand = onSubmitCommand,
            )
        }
    }
}

@Composable
private fun resolveListeningPanelCopy(uiState: LavaAssistantUiState): Pair<String, String> {
    val latestSpeech = uiState.messages.lastOrNull {
        it.role == ConversationRole.USER || it.role == ConversationRole.ASSISTANT
    }?.text?.takeIf { it.isNotBlank() }

    return when (uiState.phase) {
        LavaSessionPhase.LISTENING ->
            stringResource(R.string.home_state_listening) to (
                if (uiState.isMuted) "Microphone muted" else latestSpeech ?: stringResource(R.string.home_prompt_default)
            )

        LavaSessionPhase.INTERRUPTED ->
            stringResource(R.string.home_state_listening) to "Interrupted — listening to you"

        LavaSessionPhase.THINKING, LavaSessionPhase.EXECUTING_TOOL ->
            stringResource(R.string.home_state_thinking) to (
                if (uiState.phase == LavaSessionPhase.EXECUTING_TOOL) "Executing authorized action..." else "Processing your request..."
            )

        LavaSessionPhase.SPEAKING ->
            stringResource(R.string.home_state_speaking) to (latestSpeech ?: "Speak anytime to interrupt")

        LavaSessionPhase.CONNECTING ->
            "Connecting..." to "Opening Gemini Live audio stream"

        LavaSessionPhase.DISCONNECTED, LavaSessionPhase.ERROR ->
            stringResource(R.string.home_state_disconnected) to (
                uiState.lastError ?: "Tap to reconnect LAVA"
            )

        LavaSessionPhase.IDLE ->
            if (!uiState.isApiKeyConfigured) {
                stringResource(R.string.home_state_disconnected) to "Tap to enter your Gemini API Key"
            } else {
                stringResource(R.string.home_state_listening) to stringResource(R.string.home_prompt_default)
            }
    }
}

@Composable
private fun LavaQuickInteractionSheet(
    uiState: LavaAssistantUiState,
    onStartSession: () -> Unit,
    onStopSession: () -> Unit,
    onInterruptNow: () -> Unit,
    onToggleMute: () -> Unit,
    onRequestScreenShare: () -> Unit,
    onStopScreenShare: () -> Unit,
    onToggleLiveVisualization: () -> Unit,
    onSubmitCommand: (String) -> Unit,
) {
    val colorScheme = MaterialTheme.colorScheme
    val extended = LavaThemeTokens.extendedColors
    var commandText by rememberSaveable { mutableStateOf("") }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .imePadding()
            .navigationBarsPadding()
            .padding(horizontal = 20.dp, vertical = 8.dp),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column {
                Text(
                    text = "LAVA Live Console",
                    style = MaterialTheme.typography.titleLarge,
                    color = colorScheme.onSurface,
                )
                Text(
                    text = if (uiState.isSessionActive) {
                        "${uiState.activeModelLabel} • Barge-ins: ${uiState.bargeInCount}"
                    } else {
                        "Tap Start to begin two-way voice stream"
                    },
                    style = LavaMonoLabelStyle,
                    color = colorScheme.onSurfaceVariant,
                )
            }

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilledTonalIconButton(
                    onClick = onToggleMute,
                    enabled = uiState.isSessionActive,
                    modifier = Modifier
                        .size(48.dp)
                        .testTag("sheet_mute_button"),
                ) {
                    Icon(
                        imageVector = if (uiState.isMuted) Icons.Filled.MicOff else Icons.Filled.Mic,
                        contentDescription = if (uiState.isMuted) "Unmute microphone" else "Mute microphone",
                    )
                }

                FilledTonalIconButton(
                    onClick = if (uiState.isScreenSharing) onStopScreenShare else onRequestScreenShare,
                    modifier = Modifier
                        .size(48.dp)
                        .testTag("sheet_screen_share_button"),
                ) {
                    Icon(
                        imageVector = if (uiState.isScreenSharing) Icons.Filled.StopScreenShare else Icons.Filled.ScreenShare,
                        contentDescription = if (uiState.isScreenSharing) "Stop screen sharing" else "Start screen sharing",
                    )
                }

                FilledTonalIconButton(
                    onClick = onToggleLiveVisualization,
                    colors = if (uiState.isVisualizationOverlayActive) {
                        IconButtonDefaults.filledTonalIconButtonColors(
                            containerColor = colorScheme.primary,
                            contentColor = colorScheme.onPrimary,
                        )
                    } else {
                        IconButtonDefaults.filledTonalIconButtonColors()
                    },
                    modifier = Modifier
                        .size(48.dp)
                        .testTag("sheet_live_visualization_button"),
                ) {
                    Icon(
                        imageVector = Icons.Filled.Layers,
                        contentDescription = if (uiState.isVisualizationOverlayActive) {
                            "Close live screen visualization overlay"
                        } else {
                            "Start live screen visualization overlay"
                        },
                    )
                }
            }
        }

        Spacer(modifier = Modifier.height(12.dp))

        Row(
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            modifier = Modifier.fillMaxWidth(),
        ) {
            FilledTonalButton(
                onClick = if (uiState.isSessionActive) onStopSession else onStartSession,
                modifier = Modifier
                    .weight(1f)
                    .heightIn(min = 48.dp)
                    .testTag("sheet_session_toggle_button"),
            ) {
                Icon(
                    imageVector = if (uiState.isSessionActive) Icons.Filled.CallEnd else Icons.Filled.Mic,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                )
                Spacer(modifier = Modifier.width(6.dp))
                Text(if (uiState.isSessionActive) "End Session" else "Start Live")
            }

            FilledTonalButton(
                onClick = onInterruptNow,
                enabled = uiState.isSessionActive,
                modifier = Modifier
                    .weight(1f)
                    .heightIn(min = 48.dp)
                    .testTag("sheet_interrupt_button"),
            ) {
                Icon(
                    imageVector = Icons.Filled.PanTool,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                )
                Spacer(modifier = Modifier.width(6.dp))
                Text("Interrupt")
            }
        }

        Spacer(modifier = Modifier.height(14.dp))

        if (uiState.messages.isEmpty()) {
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = colorScheme.surfaceContainer,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    text = "Live transcripts and Gemini tool execution updates will appear here.",
                    style = MaterialTheme.typography.bodySmall,
                    color = colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(14.dp),
                )
            }
        } else {
            LazyColumn(
                verticalArrangement = Arrangement.spacedBy(8.dp),
                contentPadding = PaddingValues(vertical = 4.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 260.dp)
                    .testTag("conversation_message_list"),
            ) {
                items(uiState.messages, key = { it.id }) { msg ->
                    SheetTranscriptRow(message = msg)
                }
            }
        }

        Spacer(modifier = Modifier.height(12.dp))

        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier
                .fillMaxWidth()
                .padding(bottom = 12.dp),
        ) {
            OutlinedTextField(
                value = commandText,
                onValueChange = { commandText = it },
                placeholder = {
                    Text(
                        text = stringResource(R.string.command_input_hint),
                        style = MaterialTheme.typography.bodySmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                },
                singleLine = true,
                shape = RoundedCornerShape(16.dp),
                colors = OutlinedTextFieldDefaults.colors(
                    focusedContainerColor = colorScheme.surfaceContainer,
                    unfocusedContainerColor = colorScheme.surfaceContainer,
                    focusedBorderColor = colorScheme.primary,
                    unfocusedBorderColor = colorScheme.outline,
                ),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                keyboardActions = KeyboardActions(
                    onSend = {
                        if (commandText.isNotBlank()) {
                            onSubmitCommand(commandText)
                            commandText = ""
                        }
                    }
                ),
                modifier = Modifier
                    .weight(1f)
                    .testTag("command_text_input"),
            )

            FilledTonalIconButton(
                onClick = {
                    if (commandText.isNotBlank()) {
                        onSubmitCommand(commandText)
                        commandText = ""
                    }
                },
                enabled = commandText.isNotBlank(),
                colors = IconButtonDefaults.filledTonalIconButtonColors(
                    containerColor = colorScheme.primary,
                    contentColor = colorScheme.onPrimary,
                ),
                modifier = Modifier
                    .size(52.dp)
                    .testTag("send_command_button"),
            ) {
                Icon(
                    imageVector = Icons.AutoMirrored.Filled.Send,
                    contentDescription = "Send command",
                )
            }
        }
    }
}

@Composable
private fun SheetTranscriptRow(message: ConversationMessage) {
    val colorScheme = MaterialTheme.colorScheme
    val extended = LavaThemeTokens.extendedColors
    val isUser = message.role == ConversationRole.USER
    val isTool = message.role == ConversationRole.TOOL

    Surface(
        shape = RoundedCornerShape(14.dp),
        color = when {
            isUser -> colorScheme.primaryContainer.copy(alpha = 0.72f)
            isTool && message.toolStatus == CommandExecutionStatus.EXECUTED -> extended.liveMintContainer.copy(alpha = 0.6f)
            isTool -> colorScheme.surfaceContainerHigh
            else -> colorScheme.surfaceContainer
        },
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                if (isTool) {
                    Icon(
                        imageVector = Icons.Filled.Build,
                        contentDescription = null,
                        tint = colorScheme.secondary,
                        modifier = Modifier.size(12.dp),
                    )
                }
                Text(
                    text = message.role.name,
                    style = LavaMonoLabelStyle,
                    color = colorScheme.secondary,
                )
                if (message.wasInterrupted) {
                    Text(
                        text = "• INTERRUPTED",
                        style = LavaMonoLabelStyle,
                        color = extended.bargeInAmber,
                    )
                }
            }
            Spacer(modifier = Modifier.height(3.dp))
            Text(
                text = message.text,
                style = MaterialTheme.typography.bodySmall,
                color = colorScheme.onSurface,
            )
        }
    }
}
