package com.example.ui.screens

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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AccountCircle
import androidx.compose.material.icons.filled.CalendarMonth
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Cloud
import androidx.compose.material.icons.filled.Contacts
import androidx.compose.material.icons.filled.Email
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.PhotoLibrary
import androidx.compose.material.icons.filled.StickyNote2
import androidx.compose.material.icons.filled.TaskAlt
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.model.GoogleConnectorService
import com.example.model.GoogleServiceStatus

@Composable
fun ConnectorsScreen(
    connectedEmail: String?,
    serviceStatuses: List<GoogleServiceStatus>,
    onConnectService: (GoogleConnectorService) -> Unit,
    onDisconnectService: (GoogleConnectorService) -> Unit,
    modifier: Modifier = Modifier,
) {
    val primary = MaterialTheme.colorScheme.primary
    val connectedCount = serviceStatuses.count { it.isConnected }

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background),
        contentAlignment = Alignment.TopCenter,
    ) {
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .widthIn(max = 640.dp)
                .testTag("connectors_list"),
            contentPadding = PaddingValues(horizontal = 20.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item(key = "connectors_header") {
                Surface(
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("connectors_account_header"),
                    shape = RoundedCornerShape(22.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    border = BorderStroke(1.2.dp, primary.copy(alpha = 0.50f)),
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(
                                Brush.horizontalGradient(
                                    listOf(primary.copy(alpha = 0.14f), Color.Transparent),
                                ),
                            )
                            .padding(18.dp),
                    ) {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(
                                text = "GOOGLE CONNECTORS",
                                style = MaterialTheme.typography.labelSmall,
                                letterSpacing = 1.6.sp,
                                color = primary,
                            )
                            Text(
                                text = connectedEmail?.takeIf { it.isNotBlank() }
                                    ?: "No Google Account connected",
                                style = MaterialTheme.typography.titleLarge,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                            Text(
                                text = if (connectedCount > 0) {
                                    "$connectedCount Google service${if (connectedCount == 1) "" else "s"} authorized via official Google OAuth."
                                } else {
                                    "Connect only the Google services you want LAVA to access. Each service uses official Google OAuth with least-privilege scopes."
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }

            items(
                items = serviceStatuses,
                key = { it.service.key },
            ) { status ->
                GoogleConnectorCard(
                    status = status,
                    onConnect = { onConnectService(status.service) },
                    onDisconnect = { onDisconnectService(status.service) },
                )
            }

            item(key = "connectors_footer") {
                Spacer(modifier = Modifier.height(16.dp))
            }
        }
    }
}

@Composable
private fun GoogleConnectorCard(
    status: GoogleServiceStatus,
    onConnect: () -> Unit,
    onDisconnect: () -> Unit,
) {
    val primary = MaterialTheme.colorScheme.primary
    val service = status.service
    val icon = connectorIconFor(service)
    val borderColor = when {
        status.isConnected -> Color(0xFF4ADE80).copy(alpha = 0.55f)
        !service.isSupportedForPersonalAccounts -> MaterialTheme.colorScheme.outline.copy(alpha = 0.22f)
        else -> MaterialTheme.colorScheme.outline.copy(alpha = 0.30f)
    }

    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("connector_card_${service.key}"),
        shape = RoundedCornerShape(18.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(1.dp, borderColor),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(44.dp)
                        .clip(CircleShape)
                        .background(
                            if (status.isConnected) Color(0xFF4ADE80).copy(alpha = 0.16f)
                            else primary.copy(alpha = 0.14f),
                        ),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = icon,
                        contentDescription = service.displayName,
                        tint = if (status.isConnected) Color(0xFF4ADE80) else primary,
                        modifier = Modifier.size(22.dp),
                    )
                }

                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(
                            text = service.displayName,
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        if (status.isConnected) {
                            Icon(
                                imageVector = Icons.Filled.CheckCircle,
                                contentDescription = "${service.displayName} connected",
                                tint = Color(0xFF4ADE80),
                                modifier = Modifier.size(16.dp),
                            )
                        }
                    }
                    Text(
                        text = status.statusDetail,
                        style = MaterialTheme.typography.labelSmall,
                        color = if (status.isConnected) Color(0xFF4ADE80) else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }

                if (service.isSupportedForPersonalAccounts) {
                    if (status.isBusy) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(24.dp),
                            strokeWidth = 2.dp,
                            color = primary,
                        )
                    } else if (status.isConnected) {
                        OutlinedButton(
                            onClick = onDisconnect,
                            modifier = Modifier.testTag("connector_disconnect_${service.key}"),
                            shape = RoundedCornerShape(12.dp),
                        ) {
                            Text("Disconnect")
                        }
                    } else {
                        Button(
                            onClick = onConnect,
                            modifier = Modifier.testTag("connector_connect_${service.key}"),
                            shape = RoundedCornerShape(12.dp),
                            colors = ButtonDefaults.buttonColors(containerColor = primary),
                        ) {
                            Text("Connect")
                        }
                    }
                }
            }

            Text(
                text = service.subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            val noteText = status.lastError?.takeIf { it.isNotBlank() } ?: service.limitationNote
            if (!noteText.isNullOrBlank()) {
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = if (!status.lastError.isNullOrBlank() && service.isSupportedForPersonalAccounts) {
                        MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.25f)
                    } else {
                        MaterialTheme.colorScheme.surfaceContainerHigh
                    },
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.Top,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Info,
                            contentDescription = "Connector details",
                            tint = primary,
                            modifier = Modifier
                                .padding(top = 1.dp)
                                .size(16.dp),
                        )
                        Text(
                            text = noteText,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }
    }
}

private fun connectorIconFor(service: GoogleConnectorService): ImageVector = when (service) {
    GoogleConnectorService.ACCOUNT -> Icons.Filled.AccountCircle
    GoogleConnectorService.GMAIL -> Icons.Filled.Email
    GoogleConnectorService.DRIVE -> Icons.Filled.Cloud
    GoogleConnectorService.CONTACTS -> Icons.Filled.Contacts
    GoogleConnectorService.CALENDAR -> Icons.Filled.CalendarMonth
    GoogleConnectorService.PHOTOS -> Icons.Filled.PhotoLibrary
    GoogleConnectorService.TASKS -> Icons.Filled.TaskAlt
    GoogleConnectorService.KEEP -> Icons.Filled.StickyNote2
}
