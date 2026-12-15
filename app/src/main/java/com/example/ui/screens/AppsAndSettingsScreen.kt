package com.example.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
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
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.filled.Apps
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Security
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.model.InstalledAppInfo
import com.example.model.LanguageMode
import com.example.model.LavaAssistantUiState
import com.example.model.LavaCommand
import com.example.ui.theme.LavaMonoLabelStyle
import com.example.ui.theme.LavaThemeTokens
import kotlin.math.roundToInt

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun AppsAndSettingsScreen(
    uiState: LavaAssistantUiState,
    hasMicPermission: Boolean,
    hasNotificationPermission: Boolean,
    onRequestMicPermission: () -> Unit,
    onRequestNotificationPermission: () -> Unit,
    onSetLanguageMode: (LanguageMode) -> Unit,
    onSetBargeInSensitivity: (Float) -> Unit,
    onSetContinuousListening: (Boolean) -> Unit,
    onSetVoiceRepliesEnabled: (Boolean) -> Unit,
    onSetScreenIntervalMs: (Long) -> Unit,
    onSetWaitingOperationIntervalMs: (Long) -> Unit = {},
    onRefreshApps: () -> Unit,
    onLaunchApp: (InstalledAppInfo) -> Unit,
    modifier: Modifier = Modifier,
) {
    val colorScheme = MaterialTheme.colorScheme
    val extended = LavaThemeTokens.extendedColors
    var searchQuery by rememberSaveable { mutableStateOf("") }

    val filteredApps = remember(uiState.installedApps, searchQuery) {
        val q = searchQuery.trim().lowercase()
        if (q.isEmpty()) {
            uiState.installedApps
        } else {
            uiState.installedApps.filter {
                it.label.lowercase().contains(q) || it.packageName.lowercase().contains(q)
            }
        }
    }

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
                        text = "Voice Settings & Installed Apps",
                        style = MaterialTheme.typography.headlineSmall,
                        color = colorScheme.onBackground,
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = "Configure barge-in priority, Hindi/Hinglish/English speech, runtime permissions, and dynamically resolved launchable apps.",
                        style = MaterialTheme.typography.bodySmall,
                        color = colorScheme.onSurfaceVariant,
                    )
                }
            }

            // Permissions & Background Foreground Service Status
            item {
                Card(
                    colors = CardDefaults.cardColors(containerColor = colorScheme.surfaceContainer),
                    border = BorderStroke(1.dp, colorScheme.outline.copy(alpha = 0.45f)),
                ) {
                    Column(modifier = Modifier.padding(16.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(
                                imageVector = Icons.Filled.Security,
                                contentDescription = null,
                                tint = colorScheme.primary,
                                modifier = Modifier.size(20.dp),
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                text = "Permissions & Foreground Service",
                                style = MaterialTheme.typography.titleMedium,
                                color = colorScheme.onSurface,
                            )
                        }
                        Spacer(modifier = Modifier.height(12.dp))

                        PermissionStatusRow(
                            title = "Microphone (RECORD_AUDIO)",
                            subtitle = "Required for continuous voice listening & barge-in.",
                            granted = hasMicPermission,
                            actionLabel = "Grant",
                            testTag = "request_mic_permission_button",
                            onAction = onRequestMicPermission,
                        )
                        Spacer(modifier = Modifier.height(8.dp))
                        PermissionStatusRow(
                            title = "Notifications (POST_NOTIFICATIONS)",
                            subtitle = "Shows persistent Interrupt / Mute / End controls in background.",
                            granted = hasNotificationPermission,
                            actionLabel = "Grant",
                            testTag = "request_notification_permission_button",
                            onAction = onRequestNotificationPermission,
                        )
                        Spacer(modifier = Modifier.height(10.dp))
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(
                                text = "Background Foreground Service",
                                style = MaterialTheme.typography.bodyMedium,
                                color = colorScheme.onSurface,
                            )
                            Surface(
                                shape = CircleShape,
                                color = if (uiState.isForegroundServiceRunning) {
                                    extended.liveMintContainer
                                } else {
                                    colorScheme.surfaceContainerHigh
                                },
                            ) {
                                Text(
                                    text = if (uiState.isForegroundServiceRunning) "ACTIVE" else "STANDBY",
                                    style = LavaMonoLabelStyle,
                                    color = if (uiState.isForegroundServiceRunning) {
                                        extended.liveMint
                                    } else {
                                        colorScheme.onSurfaceVariant
                                    },
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                                )
                            }
                        }
                    }
                }
            }

            // Voice, Language & Barge-In Tuning Card
            item {
                Card(
                    colors = CardDefaults.cardColors(containerColor = colorScheme.surfaceContainer),
                    border = BorderStroke(1.dp, colorScheme.outline.copy(alpha = 0.45f)),
                ) {
                    Column(modifier = Modifier.padding(16.dp)) {
                        Text(
                            text = "Voice & Barge-In Priority",
                            style = MaterialTheme.typography.titleMedium,
                            color = colorScheme.onSurface,
                        )
                        Spacer(modifier = Modifier.height(10.dp))

                        Text(
                            text = "Conversation Language",
                            style = MaterialTheme.typography.titleSmall,
                            color = colorScheme.onSurfaceVariant,
                        )
                        Spacer(modifier = Modifier.height(6.dp))
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            LanguageMode.entries.forEach { mode ->
                                FilterChip(
                                    selected = uiState.preferences.languageMode == mode,
                                    onClick = { onSetLanguageMode(mode) },
                                    label = { Text(mode.displayName) },
                                    modifier = Modifier.testTag("lang_chip_${mode.name.lowercase()}"),
                                )
                            }
                        }

                        Spacer(modifier = Modifier.height(14.dp))

                        val sensitivityPct = (uiState.preferences.bargeInSensitivity * 100).roundToInt()
                        Row(
                            horizontalArrangement = Arrangement.SpaceBetween,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(
                                text = "Barge-In Sensitivity",
                                style = MaterialTheme.typography.titleSmall,
                                color = colorScheme.onSurface,
                            )
                            Text(
                                text = "$sensitivityPct%",
                                style = LavaMonoLabelStyle,
                                color = extended.bargeInAmber,
                            )
                        }
                        Slider(
                            value = uiState.preferences.bargeInSensitivity,
                            onValueChange = onSetBargeInSensitivity,
                            valueRange = 0.15f..0.95f,
                            modifier = Modifier.testTag("barge_in_sensitivity_slider"),
                        )
                        Text(
                            text = "Higher sensitivity interrupts assistant speech faster when you start speaking.",
                            style = MaterialTheme.typography.bodySmall,
                            color = colorScheme.onSurfaceVariant,
                        )

                        Spacer(modifier = Modifier.height(10.dp))
                        ToggleSettingRow(
                            title = "Continuous Listening",
                            subtitle = "Keep listening for new voice turns without pressing a button.",
                            checked = uiState.preferences.continuousListening,
                            testTag = "continuous_listening_switch",
                            onCheckedChange = onSetContinuousListening,
                        )

                        Spacer(modifier = Modifier.height(8.dp))
                        ToggleSettingRow(
                            title = "Spoken Assistant Replies",
                            subtitle = "Play Gemini Live's native 24 kHz conversational voice audio.",
                            checked = uiState.preferences.voiceRepliesEnabled,
                            testTag = "voice_replies_switch",
                            onCheckedChange = onSetVoiceRepliesEnabled,
                        )

                        Spacer(modifier = Modifier.height(12.dp))
                        val intervalSec = uiState.preferences.screenIntervalMs / 1000f
                        Row(
                            horizontalArrangement = Arrangement.SpaceBetween,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(
                                text = "Normal Execution Interval",
                                style = MaterialTheme.typography.titleSmall,
                                color = colorScheme.onSurface,
                            )
                            Text(
                                text = "${"%.1f".format(intervalSec)}s",
                                style = LavaMonoLabelStyle,
                                color = extended.screenCyan,
                            )
                        }
                        Slider(
                            value = uiState.preferences.screenIntervalMs.toFloat(),
                            onValueChange = { onSetScreenIntervalMs(it.toLong()) },
                            valueRange = 1000f..5000f,
                            steps = 7,
                            modifier = Modifier.testTag("screen_cadence_slider"),
                        )
                        Text(
                            text = "Screen inspection cadence during active step execution (1s–5s).",
                            style = MaterialTheme.typography.bodySmall,
                            color = colorScheme.onSurfaceVariant,
                        )

                        Spacer(modifier = Modifier.height(12.dp))
                        val waitingIntervalSec = uiState.preferences.waitingOperationIntervalMs / 1000f
                        Row(
                            horizontalArrangement = Arrangement.SpaceBetween,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(
                                text = "Waiting Operation Interval",
                                style = MaterialTheme.typography.titleSmall,
                                color = colorScheme.onSurface,
                            )
                            Text(
                                text = "${"%.0f".format(waitingIntervalSec)}s",
                                style = LavaMonoLabelStyle,
                                color = extended.bargeInAmber,
                            )
                        }
                        Slider(
                            value = uiState.preferences.waitingOperationIntervalMs.toFloat(),
                            onValueChange = { raw ->
                                val snappedMs = ((raw / 1000f).roundToInt() * 1000L).coerceIn(2000L, 30000L)
                                onSetWaitingOperationIntervalMs(snappedMs)
                            },
                            valueRange = 2000f..30000f,
                            steps = 27,
                            modifier = Modifier.testTag("waiting_operation_interval_slider"),
                        )
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            listOf(3000L, 5000L, 10000L, 15000L, 30000L).forEach { presetMs ->
                                FilterChip(
                                    selected = uiState.preferences.waitingOperationIntervalMs == presetMs,
                                    onClick = { onSetWaitingOperationIntervalMs(presetMs) },
                                    label = { Text("${presetMs / 1000L}s") },
                                    modifier = Modifier.testTag("waiting_interval_chip_${presetMs / 1000L}s"),
                                )
                            }
                        }
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = "Independent check cadence while waiting for downloads, installs, uploads, or AI generation (default 5s).",
                            style = MaterialTheme.typography.bodySmall,
                            color = colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }

            // Dynamic PackageManager Installed Apps Section
            item {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            imageVector = Icons.Filled.Apps,
                            contentDescription = null,
                            tint = colorScheme.primary,
                            modifier = Modifier.size(20.dp),
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = "Launchable Apps (${uiState.installedApps.size})",
                            style = MaterialTheme.typography.titleMedium,
                            color = colorScheme.onBackground,
                        )
                    }
                    FilledTonalIconButton(
                        onClick = onRefreshApps,
                        modifier = Modifier
                            .size(48.dp)
                            .testTag("refresh_installed_apps_button"),
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Refresh,
                            contentDescription = "Refresh installed applications list",
                        )
                    }
                }
            }

            item {
                OutlinedTextField(
                    value = searchQuery,
                    onValueChange = { searchQuery = it },
                    leadingIcon = {
                        Icon(
                            imageVector = Icons.Filled.Search,
                            contentDescription = null,
                        )
                    },
                    placeholder = { Text("Filter dynamically discovered apps…") },
                    singleLine = true,
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("installed_apps_search_input"),
                )
            }

            if (filteredApps.isEmpty()) {
                item {
                    Surface(
                        shape = MaterialTheme.shapes.medium,
                        color = colorScheme.surfaceContainer,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            text = "No matching launchable apps found via PackageManager.",
                            style = MaterialTheme.typography.bodySmall,
                            color = colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(16.dp),
                        )
                    }
                }
            } else {
                items(filteredApps, key = { it.packageName }) { app ->
                    InstalledAppRow(
                        app = app,
                        onLaunch = { onLaunchApp(app) },
                    )
                }
            }
        }
    }
}

@Composable
private fun PermissionStatusRow(
    title: String,
    subtitle: String,
    granted: Boolean,
    actionLabel: String,
    testTag: String,
    onAction: () -> Unit,
) {
    val colorScheme = MaterialTheme.colorScheme
    val extended = LavaThemeTokens.extendedColors

    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleSmall,
                color = colorScheme.onSurface,
            )
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = colorScheme.onSurfaceVariant,
            )
        }
        Spacer(modifier = Modifier.width(10.dp))
        if (granted) {
            Surface(
                shape = CircleShape,
                color = extended.liveMintContainer,
            ) {
                Text(
                    text = "GRANTED",
                    style = LavaMonoLabelStyle,
                    color = extended.liveMint,
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                )
            }
        } else {
            FilledTonalButton(
                onClick = onAction,
                modifier = Modifier
                    .heightIn(min = 48.dp)
                    .testTag(testTag),
            ) {
                Text(actionLabel)
            }
        }
    }
}

@Composable
private fun ToggleSettingRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    testTag: String,
    onCheckedChange: (Boolean) -> Unit,
) {
    val colorScheme = MaterialTheme.colorScheme
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleSmall,
                color = colorScheme.onSurface,
            )
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = colorScheme.onSurfaceVariant,
            )
        }
        Spacer(modifier = Modifier.width(8.dp))
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            modifier = Modifier.testTag(testTag),
        )
    }
}

@Composable
private fun InstalledAppRow(
    app: InstalledAppInfo,
    onLaunch: () -> Unit,
) {
    val colorScheme = MaterialTheme.colorScheme
    Card(
        colors = CardDefaults.cardColors(containerColor = colorScheme.surfaceContainer),
        border = BorderStroke(1.dp, colorScheme.outline.copy(alpha = 0.35f)),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 10.dp),
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = app.label,
                    style = MaterialTheme.typography.titleSmall,
                    color = colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = app.packageName,
                    style = LavaMonoLabelStyle,
                    color = colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Spacer(modifier = Modifier.width(8.dp))
            FilledTonalButton(
                onClick = onLaunch,
                modifier = Modifier
                    .heightIn(min = 48.dp)
                    .testTag("launch_app_${app.packageName}"),
            ) {
                Icon(
                    imageVector = Icons.AutoMirrored.Filled.OpenInNew,
                    contentDescription = "Launch ${app.label}",
                    modifier = Modifier.size(16.dp),
                )
                Spacer(modifier = Modifier.width(6.dp))
                Text("Open")
            }
        }
    }
}
