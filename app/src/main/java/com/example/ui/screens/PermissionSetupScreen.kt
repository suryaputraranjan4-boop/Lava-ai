package com.example.ui.screens

import androidx.compose.animation.AnimatedContent
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.filled.AccessibilityNew
import androidx.compose.material.icons.filled.Bolt
import androidx.compose.material.icons.filled.CalendarMonth
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Contacts
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.Layers
import androidx.compose.material.icons.filled.MarkEmailUnread
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.NotificationsActive
import androidx.compose.material.icons.filled.ScreenShare
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.model.LavaSessionPhase
import com.example.model.PermissionGrantState
import com.example.ui.components.LavaAudioWaveform
import com.example.ui.components.LavaVoiceOrb
import com.example.ui.theme.LavaMonoLabelStyle
import com.example.ui.theme.LavaThemeTokens
import kotlinx.coroutines.delay

data class LavaPermissionStates(
    val microphone: PermissionGrantState,
    val accessibility: PermissionGrantState,
    val screenSharing: PermissionGrantState,
    val displayOverlay: PermissionGrantState,
    val notifications: PermissionGrantState,
    val backgroundService: PermissionGrantState,
    val notificationListener: PermissionGrantState = PermissionGrantState.REQUIRES_MANUAL_SETTINGS,
    val fileAccess: PermissionGrantState = PermissionGrantState.NOT_REQUESTED,
    val grantedFoldersCount: Int = 0,
    val contacts: PermissionGrantState = PermissionGrantState.NOT_REQUESTED,
    val calendar: PermissionGrantState = PermissionGrantState.NOT_REQUESTED,
)

/**
 * First-launch (and drawer-accessible) LAVA Permission Setup & Initialization experience.
 * Styled in LAVA's obsidian + molten-orange glassmorphism language and backed 100% by
 * real Android runtime permissions, Accessibility Settings, Notification Listener Settings,
 * Storage Access Framework (SAF) folder picker, Display Over Other Apps, and MediaProjection consent.
 */
@Composable
fun PermissionSetupScreen(
    states: LavaPermissionStates,
    isFirstLaunch: Boolean,
    onRequestMicrophone: () -> Unit,
    onOpenAccessibilitySettings: () -> Unit,
    onRequestScreenSharing: () -> Unit,
    onOpenOverlaySettings: () -> Unit,
    onRequestNotifications: () -> Unit,
    onOpenNotificationListenerSettings: () -> Unit,
    onRequestFolderAccess: () -> Unit,
    onRequestContacts: () -> Unit,
    onRequestCalendar: () -> Unit,
    onOpenAppSettings: () -> Unit,
    onFinishSetup: () -> Unit,
    modifier: Modifier = Modifier,
) {
    PermissionChecklistContent(
        states = states,
        isFirstLaunch = isFirstLaunch,
        onRequestMicrophone = onRequestMicrophone,
        onOpenAccessibilitySettings = onOpenAccessibilitySettings,
        onRequestScreenSharing = onRequestScreenSharing,
        onOpenOverlaySettings = onOpenOverlaySettings,
        onRequestNotifications = onRequestNotifications,
        onOpenNotificationListenerSettings = onOpenNotificationListenerSettings,
        onRequestFolderAccess = onRequestFolderAccess,
        onRequestContacts = onRequestContacts,
        onRequestCalendar = onRequestCalendar,
        onOpenAppSettings = onOpenAppSettings,
        onInitializeClick = onFinishSetup,
        modifier = modifier,
    )
}

@Composable
private fun PermissionChecklistContent(
    states: LavaPermissionStates,
    isFirstLaunch: Boolean,
    onRequestMicrophone: () -> Unit,
    onOpenAccessibilitySettings: () -> Unit,
    onRequestScreenSharing: () -> Unit,
    onOpenOverlaySettings: () -> Unit,
    onRequestNotifications: () -> Unit,
    onOpenNotificationListenerSettings: () -> Unit,
    onRequestFolderAccess: () -> Unit,
    onRequestContacts: () -> Unit,
    onRequestCalendar: () -> Unit,
    onOpenAppSettings: () -> Unit,
    onInitializeClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colorScheme = MaterialTheme.colorScheme
    val grantedCount = listOf(
        states.microphone,
        states.accessibility,
        states.screenSharing,
        states.displayOverlay,
        states.notifications,
        states.backgroundService,
        states.notificationListener,
        states.fileAccess,
        states.contacts,
        states.calendar,
    ).count { it == PermissionGrantState.GRANTED }

    Box(
        contentAlignment = Alignment.TopCenter,
        modifier = modifier
            .fillMaxSize()
            .background(colorScheme.background)
            .statusBarsPadding()
            .navigationBarsPadding(),
    ) {
        // Subtle top molten glow
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(260.dp)
                .background(
                    Brush.radialGradient(
                        colors = listOf(
                            colorScheme.primary.copy(alpha = 0.20f),
                            Color.Transparent,
                        )
                    )
                )
        )

        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            modifier = Modifier
                .fillMaxSize()
                .widthIn(max = 640.dp),
        ) {
            LazyColumn(
                contentPadding = PaddingValues(horizontal = 20.dp, vertical = 16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
                modifier = Modifier.weight(1f),
            ) {
                item {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        LavaVoiceOrb(
                            phase = LavaSessionPhase.IDLE,
                            isSessionActive = false,
                            isMuted = false,
                            micAmplitude = 0f,
                            speechAmplitude = 0f,
                            onPrimaryTap = {},
                            showScientificGrid = false,
                            modifier = Modifier.size(112.dp),
                        )
                        Spacer(modifier = Modifier.height(6.dp))
                        Text(
                            text = "LAVA",
                            style = MaterialTheme.typography.headlineMedium.copy(
                                letterSpacing = 6.sp,
                                fontWeight = FontWeight.Bold,
                            ),
                            color = colorScheme.onBackground,
                        )
                        Text(
                            text = if (isFirstLaunch) "STEP 1 OF 2 • SYSTEM PERMISSIONS" else "SYSTEM PERMISSIONS SETUP",
                            style = LavaMonoLabelStyle.copy(letterSpacing = 2.5.sp),
                            color = colorScheme.primary,
                        )
                        Spacer(modifier = Modifier.height(8.dp))
                        Text(
                            text = "Grant the permissions LAVA needs before starting live voice, screen vision, and authorized device control. Status updates automatically when you return from Settings.",
                            style = MaterialTheme.typography.bodySmall,
                            color = colorScheme.onSurfaceVariant,
                            textAlign = TextAlign.Center,
                        )
                        Spacer(modifier = Modifier.height(8.dp))
                        Surface(
                            shape = CircleShape,
                            color = colorScheme.surfaceContainer,
                            border = BorderStroke(1.dp, colorScheme.primary.copy(alpha = 0.35f)),
                        ) {
                            Text(
                                text = "$grantedCount / 10 READY",
                                style = LavaMonoLabelStyle,
                                color = colorScheme.secondary,
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 5.dp),
                            )
                        }
                    }
                }

                // 1. Microphone
                item {
                    PermissionGlassCard(
                        icon = Icons.Filled.Mic,
                        title = "Microphone",
                        description = "Enables live two-way voice conversations with Gemini Live and instant voice barge-in interruption.",
                        deniedLimitation = "Without microphone access, live voice conversation and barge-in cannot start.",
                        state = states.microphone,
                        actionLabel = when (states.microphone) {
                            PermissionGrantState.REQUIRES_MANUAL_SETTINGS -> "App Settings"
                            PermissionGrantState.DENIED -> "Retry"
                            else -> "Allow Mic"
                        },
                        testTag = "setup_permission_microphone",
                        onAction = {
                            if (states.microphone == PermissionGrantState.REQUIRES_MANUAL_SETTINGS) {
                                onOpenAppSettings()
                            } else {
                                onRequestMicrophone()
                            }
                        },
                    )
                }

                // 2. Accessibility Service
                item {
                    PermissionGlassCard(
                        icon = Icons.Filled.AccessibilityNew,
                        title = "Accessibility Service",
                        description = "Enables Gemini-authorized coordinate touch gestures, scrolling, and text entry across apps. Used strictly to execute Gemini commands—never acts independently or scrapes unrelated data.",
                        deniedLimitation = "Without Accessibility enabled, cross-app touches, swipes, scrolls, and typing are blocked by Android.",
                        state = states.accessibility,
                        actionLabel = "Open Settings",
                        testTag = "setup_permission_accessibility",
                        onAction = onOpenAccessibilitySettings,
                    )
                }

                // 3. Screen Sharing (MediaProjection)
                item {
                    PermissionGlassCard(
                        icon = Icons.Filled.ScreenShare,
                        title = "Screen Sharing",
                        description = "Uses Android MediaProjection so Gemini can see the active screen, understand articles or apps, and build topic-specific live explanations.",
                        deniedLimitation = "Without screen sharing, Gemini cannot inspect your screen or generate live visual explanations.",
                        state = states.screenSharing,
                        actionLabel = "Approve Share",
                        testTag = "setup_permission_screen_share",
                        onAction = onRequestScreenSharing,
                    )
                }

                // 4. Display Over Other Apps (Live Visualization Overlay)
                item {
                    PermissionGlassCard(
                        icon = Icons.Filled.Layers,
                        title = "Display Over Other Apps",
                        description = "Allows LAVA to render Jarvis-style animated drawing pointers, interactive 3D models, floating explanation blocks, and tap guidance directly above Chrome, Wikipedia, YouTube, or any app without leaving your screen.",
                        deniedLimitation = "Without overlay permission, LAVA cannot draw live visual explanations over other apps.",
                        state = states.displayOverlay,
                        actionLabel = "Allow Overlay",
                        testTag = "setup_permission_overlay",
                        onAction = onOpenOverlaySettings,
                    )
                }

                // 4. Notifications
                item {
                    PermissionGlassCard(
                        icon = Icons.Filled.NotificationsActive,
                        title = "Notifications",
                        description = "Displays the persistent LAVA background status notification with quick Interrupt, Mute, and End controls.",
                        deniedLimitation = "Without notifications, background status controls will not appear in your shade.",
                        state = states.notifications,
                        actionLabel = if (states.notifications == PermissionGrantState.REQUIRES_MANUAL_SETTINGS) {
                            "App Settings"
                        } else {
                            "Allow"
                        },
                        testTag = "setup_permission_notifications",
                        onAction = {
                            if (states.notifications == PermissionGrantState.REQUIRES_MANUAL_SETTINGS) {
                                onOpenAppSettings()
                            } else {
                                onRequestNotifications()
                            }
                        },
                    )
                }

                // 6. Background Operation (Foreground Service)
                item {
                    PermissionGlassCard(
                        icon = Icons.Filled.Bolt,
                        title = "Background Operation",
                        description = "Keeps your Gemini Live session active via Android's Microphone & MediaProjection Foreground Service with a persistent notification when switching apps.",
                        deniedLimitation = "Grant Microphone and Notifications above so Android permits uninterrupted background voice sessions.",
                        state = states.backgroundService,
                        actionLabel = "App Info",
                        testTag = "setup_permission_background",
                        onAction = onOpenAppSettings,
                    )
                }

                // 7. Notification Access (NotificationListenerService)
                item {
                    PermissionGlassCard(
                        icon = Icons.Filled.MarkEmailUnread,
                        title = "Notification Access",
                        description = "Allows LAVA to read active notifications, identify the originating app, open notifications, trigger notification actions, and send quick replies.",
                        deniedLimitation = "Without Notification Access, LAVA cannot read incoming notifications or send direct notification quick replies.",
                        state = states.notificationListener,
                        actionLabel = "Open Settings",
                        testTag = "setup_permission_notification_listener",
                        onAction = onOpenNotificationListenerSettings,
                    )
                }

                // 8. File & Folder Access (Android SAF)
                item {
                    PermissionGlassCard(
                        icon = Icons.Filled.FolderOpen,
                        title = if (states.grantedFoldersCount > 0) {
                            "File & Folder Access (${states.grantedFoldersCount} granted)"
                        } else {
                            "File & Folder Access"
                        },
                        description = "Uses Android's official Storage Access Framework folder picker so LAVA can search, read, analyze (PDF/DOCX/TXT/JSON/XML/HTML/ZIP), create, edit, rename, move, copy, and organize files in folders you choose.",
                        deniedLimitation = "Without folder access, LAVA cannot browse or manage your local files.",
                        state = states.fileAccess,
                        actionLabel = if (states.grantedFoldersCount > 0) "Add Folder" else "Grant Folder",
                        testTag = "setup_permission_file_access",
                        allowActionWhenGranted = true,
                        onAction = onRequestFolderAccess,
                    )
                }

                // 9. Contacts Access
                item {
                    PermissionGlassCard(
                        icon = Icons.Filled.Contacts,
                        title = "Contacts",
                        description = "Resolves contact names and phone numbers accurately when you ask LAVA to message on WhatsApp, prepare SMS, or open the phone dialer.",
                        deniedLimitation = "Without Contacts access, you will need to speak or type full phone numbers (or connect Google Contacts in Connectors).",
                        state = states.contacts,
                        actionLabel = if (states.contacts == PermissionGrantState.REQUIRES_MANUAL_SETTINGS) "App Settings" else "Allow Contacts",
                        testTag = "setup_permission_contacts",
                        onAction = {
                            if (states.contacts == PermissionGrantState.REQUIRES_MANUAL_SETTINGS) {
                                onOpenAppSettings()
                            } else {
                                onRequestContacts()
                            }
                        },
                    )
                }

                // 10. Calendar Access
                item {
                    PermissionGlassCard(
                        icon = Icons.Filled.CalendarMonth,
                        title = "Calendar",
                        description = "Allows LAVA to read upcoming device calendar events and create schedule entries locally when Google Calendar OAuth is not connected.",
                        deniedLimitation = "Without Calendar access, device calendar lookup and creation require Google Calendar OAuth in Connectors.",
                        state = states.calendar,
                        actionLabel = if (states.calendar == PermissionGrantState.REQUIRES_MANUAL_SETTINGS) "App Settings" else "Allow Calendar",
                        testTag = "setup_permission_calendar",
                        onAction = {
                            if (states.calendar == PermissionGrantState.REQUIRES_MANUAL_SETTINGS) {
                                onOpenAppSettings()
                            } else {
                                onRequestCalendar()
                            }
                        },
                    )
                }

                item {
                    Text(
                        text = "Google account services (Gmail, Drive, Google Contacts, Google Calendar, Google Photos Picker, Google Tasks) are authorized separately via OAuth inside Hamburger Menu → Connectors.",
                        style = MaterialTheme.typography.labelSmall,
                        color = colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 8.dp, vertical = 4.dp),
                    )
                }
            }

            // Bottom primary CTA
            Surface(
                color = colorScheme.background.copy(alpha = 0.94f),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 20.dp, vertical = 14.dp),
                ) {
                    Button(
                        onClick = onInitializeClick,
                        shape = RoundedCornerShape(18.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = colorScheme.primary,
                            contentColor = colorScheme.onPrimary,
                        ),
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 52.dp)
                            .testTag("initialize_lava_button"),
                    ) {
                        Text(
                            text = if (isFirstLaunch) "Next: Gemini API Key" else "Return to LAVA",
                            style = MaterialTheme.typography.titleMedium,
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.ArrowForward,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun PermissionGlassCard(
    icon: ImageVector,
    title: String,
    description: String,
    deniedLimitation: String,
    state: PermissionGrantState,
    actionLabel: String,
    testTag: String,
    allowActionWhenGranted: Boolean = false,
    onAction: () -> Unit,
) {
    val colorScheme = MaterialTheme.colorScheme
    val extended = LavaThemeTokens.extendedColors

    val (badgeColor, badgeBg) = when (state) {
        PermissionGrantState.GRANTED -> extended.liveMint to extended.liveMintContainer
        PermissionGrantState.AWAITING_APPROVAL -> extended.screenCyan to extended.screenCyanContainer
        PermissionGrantState.DENIED -> extended.restrictedRose to extended.restrictedContainer
        PermissionGrantState.REQUIRES_MANUAL_SETTINGS -> extended.bargeInAmber to extended.bargeInContainer
        PermissionGrantState.NOT_REQUESTED -> colorScheme.onSurfaceVariant to colorScheme.surfaceContainerHigh
    }

    val borderBrush = if (state == PermissionGrantState.GRANTED) {
        BorderStroke(1.dp, extended.liveMint.copy(alpha = 0.35f))
    } else {
        BorderStroke(1.dp, colorScheme.primary.copy(alpha = 0.25f))
    }

    Surface(
        shape = RoundedCornerShape(20.dp),
        color = colorScheme.surfaceContainer.copy(alpha = 0.78f),
        border = borderBrush,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(14.dp)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.weight(1f),
                ) {
                    Surface(
                        shape = CircleShape,
                        color = colorScheme.primary.copy(alpha = 0.14f),
                        modifier = Modifier.size(36.dp),
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(
                                imageVector = icon,
                                contentDescription = null,
                                tint = colorScheme.primary,
                                modifier = Modifier.size(19.dp),
                            )
                        }
                    }
                    Spacer(modifier = Modifier.width(10.dp))
                    Column {
                        Text(
                            text = title,
                            style = MaterialTheme.typography.titleMedium,
                            color = colorScheme.onSurface,
                        )
                        Surface(
                            shape = CircleShape,
                            color = badgeBg,
                        ) {
                            Text(
                                text = state.label.uppercase(),
                                style = LavaMonoLabelStyle,
                                color = badgeColor,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                            )
                        }
                    }
                }

                Spacer(modifier = Modifier.width(8.dp))

                if (state == PermissionGrantState.GRANTED && !allowActionWhenGranted) {
                    Icon(
                        imageVector = Icons.Filled.CheckCircle,
                        contentDescription = "$title granted",
                        tint = extended.liveMint,
                        modifier = Modifier.size(26.dp),
                    )
                } else {
                    FilledTonalButton(
                        onClick = onAction,
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier
                            .heightIn(min = 48.dp)
                            .testTag(testTag),
                    ) {
                        Text(
                            text = actionLabel,
                            style = MaterialTheme.typography.labelLarge,
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(8.dp))

            Text(
                text = description,
                style = MaterialTheme.typography.bodySmall,
                color = colorScheme.onSurfaceVariant,
            )

            if (state == PermissionGrantState.DENIED || state == PermissionGrantState.REQUIRES_MANUAL_SETTINGS) {
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    text = deniedLimitation,
                    style = MaterialTheme.typography.bodySmall,
                    color = extended.bargeInAmber,
                )
            }
        }
    }
}

@Composable
internal fun LavaInitializationView(
    states: LavaPermissionStates,
    onComplete: () -> Unit,
) {
    val colorScheme = MaterialTheme.colorScheme
    var stepIndex by remember { mutableIntStateOf(0) }
    val initSteps = remember(states) {
        listOf(
            "Verifying Android permissions…",
            "Initializing audio & barge-in pipeline…",
            "Preparing LAVA Live Interface…",
        )
    }

    LaunchedEffect(Unit) {
        delay(150)
        stepIndex = 1
        delay(150)
        stepIndex = 2
        delay(150)
        onComplete()
    }

    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier
            .fillMaxSize()
            .background(colorScheme.background)
            .statusBarsPadding()
            .navigationBarsPadding(),
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            modifier = Modifier.padding(24.dp),
        ) {
            Text(
                text = "LAVA",
                style = MaterialTheme.typography.displaySmall.copy(letterSpacing = 8.sp),
                color = colorScheme.onBackground,
            )
            Text(
                text = "AI ASSISTANT",
                style = LavaMonoLabelStyle.copy(letterSpacing = 4.sp),
                color = colorScheme.primary,
            )
            Spacer(modifier = Modifier.height(24.dp))
            LavaVoiceOrb(
                phase = LavaSessionPhase.THINKING,
                isSessionActive = true,
                isMuted = false,
                micAmplitude = 0.4f,
                speechAmplitude = 0.5f,
                onPrimaryTap = {},
                modifier = Modifier.size(240.dp),
            )
            Spacer(modifier = Modifier.height(24.dp))
            LavaAudioWaveform(
                phase = LavaSessionPhase.THINKING,
                micAmplitude = 0.4f,
                speechAmplitude = 0.5f,
                isMuted = false,
            )
            Spacer(modifier = Modifier.height(14.dp))
            Text(
                text = initSteps[stepIndex.coerceIn(0, initSteps.lastIndex)],
                style = MaterialTheme.typography.bodyMedium,
                color = colorScheme.onSurfaceVariant,
            )
        }
    }
}
