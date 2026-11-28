package com.example.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.BatteryChargingFull
import androidx.compose.material.icons.filled.CloudDone
import androidx.compose.material.icons.filled.CloudOff
import androidx.compose.material.icons.filled.CloudUpload
import androidx.compose.material.icons.filled.Link
import androidx.compose.material.icons.filled.LinkOff
import androidx.compose.material.icons.filled.NotificationsActive
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.PowerSettingsNew
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Security
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.SimCard
import androidx.compose.material.icons.filled.StopCircle
import androidx.compose.material.icons.filled.Sync
import androidx.compose.material.icons.filled.Terminal
import androidx.compose.material.icons.filled.WorkHistory
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.R
import com.example.domain.PushRegistrationState
import com.example.domain.SafetyLimits
import com.example.ui.GatewayViewModel
import com.example.ui.components.GatewaySectionCard
import com.example.ui.components.MetricCounterTile
import com.example.ui.components.SignalStrengthIndicator
import com.example.ui.components.StatusPill
import com.example.ui.components.TelemetryInfoRow
import com.example.ui.components.WarningBanner
import com.example.ui.components.formatTimeOnly
import com.example.ui.theme.JetBrainsMonoFontFamily
import com.example.ui.theme.LocalGatewayColors

@Composable
fun DashboardScreen(
    viewModel: GatewayViewModel,
    onNavigateToSims: () -> Unit,
    onNavigateToDiagnostics: () -> Unit,
    onNavigateToSettings: () -> Unit,
    modifier: Modifier = Modifier
) {
    val settings by viewModel.settings.collectAsStateWithLifecycle()
    val telemetry by viewModel.telemetry.collectAsStateWithLifecycle()
    val session by viewModel.sessionStatus.collectAsStateWithLifecycle()
    val creds by viewModel.pairedCredentials.collectAsStateWithLifecycle()
    val todayCounts by viewModel.todayStatusCounts.collectAsStateWithLifecycle()
    val pendingUploads by viewModel.pendingUploadCount.collectAsStateWithLifecycle()
    val feedback by viewModel.gatewayFeedback.collectAsStateWithLifecycle()

    val cs = MaterialTheme.colorScheme
    val semantic = LocalGatewayColors.current

    var showPairDialog by rememberSaveable { mutableStateOf(false) }
    var showEmergencyStopDialog by rememberSaveable { mutableStateOf(false) }
    var showDisconnectDialog by rememberSaveable { mutableStateOf(false) }

    val selectedSim = telemetry.activeSims.firstOrNull { it.subscriptionId == settings.selectedSimSubscriptionId }
    val backupSim = if (settings.backupSimAuthorized) {
        telemetry.activeSims.firstOrNull { it.subscriptionId == settings.backupSimSubscriptionId }
    } else null

    LaunchedEffect(settings.selectedSimSubscriptionId) {
        viewModel.syncMonitoredSubscription(settings.selectedSimSubscriptionId)
    }

    LazyColumn(
        modifier = modifier
            .fillMaxSize()
            .testTag("dashboard_screen"),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        // 1. Operational Header & Persistent Gateway Control Card
        item {
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = MaterialTheme.shapes.extraLarge,
                color = if (session.gatewayEnabled) {
                    cs.primaryContainer.copy(alpha = 0.52f)
                } else {
                    cs.surfaceVariant.copy(alpha = 0.65f)
                },
                border = BorderStroke(
                    width = 1.dp,
                    color = if (session.gatewayEnabled) cs.primary.copy(alpha = 0.45f) else cs.outlineVariant
                )
            ) {
                Column(
                    modifier = Modifier.padding(18.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = stringResource(R.string.dashboard_title),
                                style = MaterialTheme.typography.headlineSmall,
                                color = cs.onSurface
                            )
                            Text(
                                text = if (creds != null) {
                                    "${creds!!.deviceName} • ID ${creds!!.deviceId.take(8)}…"
                                } else {
                                    "Unpaired • v${SafetyLimits.APP_VERSION}"
                                },
                                style = MaterialTheme.typography.bodySmall.copy(fontFamily = JetBrainsMonoFontFamily),
                                color = cs.onSurfaceVariant
                            )
                        }
                        StatusPill(
                            text = when {
                                session.tokenRevoked -> "REVOKED"
                                session.gatewayEnabled -> "ENABLED"
                                session.isPaired -> "DISABLED"
                                else -> "UNPAIRED"
                            },
                            containerColor = when {
                                session.tokenRevoked -> cs.errorContainer
                                session.gatewayEnabled -> semantic.positive.copy(alpha = 0.18f)
                                else -> cs.surface
                            },
                            contentColor = when {
                                session.tokenRevoked -> cs.onErrorContainer
                                session.gatewayEnabled -> semantic.positive
                                else -> cs.onSurfaceVariant
                            },
                            modifier = Modifier.testTag("dashboard_gateway_state_pill")
                        )
                    }

                    Text(
                        text = if (session.gatewayEnabled) {
                            "Persistent background gateway active. Processes authorized real SMS jobs via FCM wake-ups and ${session.workerHealth.recoveryIntervalSeconds / 60}m WorkManager recovery."
                        } else if (session.isPaired) {
                            "Gateway is disabled locally. No background workers or remote job claims are running."
                        } else {
                            "Pair this dedicated Android device with your Tukri Cloudflare backend to enable background SMS dispatch."
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = cs.onSurfaceVariant
                    )

                    // Primary Operator Actions
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        if (!session.isPaired || session.tokenRevoked) {
                            Button(
                                onClick = { showPairDialog = true },
                                modifier = Modifier
                                    .weight(1f)
                                    .testTag("dashboard_pair_button")
                            ) {
                                Icon(Icons.Default.Link, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(modifier = Modifier.width(6.dp))
                                Text(if (session.tokenRevoked) stringResource(R.string.action_repair) else stringResource(R.string.action_pair_device))
                            }
                        } else if (!session.gatewayEnabled) {
                            Button(
                                onClick = { viewModel.enableGateway() },
                                enabled = !feedback.isBusy,
                                modifier = Modifier
                                    .weight(1f)
                                    .testTag("dashboard_enable_gateway_button")
                            ) {
                                Icon(Icons.Default.PlayArrow, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(modifier = Modifier.width(6.dp))
                                Text(stringResource(R.string.action_enable_gateway))
                            }
                        } else {
                            FilledTonalButton(
                                onClick = { viewModel.disableGateway() },
                                enabled = !feedback.isBusy,
                                modifier = Modifier
                                    .weight(1f)
                                    .testTag("dashboard_disable_gateway_button")
                            ) {
                                Icon(Icons.Default.PowerSettingsNew, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(modifier = Modifier.width(6.dp))
                                Text(stringResource(R.string.action_disable_gateway))
                            }
                        }

                        OutlinedButton(
                            onClick = { viewModel.manualSyncNow() },
                            enabled = session.isPaired && !feedback.isBusy,
                            modifier = Modifier.testTag("dashboard_sync_now_button")
                        ) {
                            if (feedback.isBusy || session.isSyncing) {
                                CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                            } else {
                                Icon(Icons.Default.Sync, contentDescription = null, modifier = Modifier.size(18.dp))
                            }
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(stringResource(R.string.action_manual_sync))
                        }
                    }

                    // Secondary Safety Controls: Emergency Stop, Re-pair, Disconnect
                    if (session.isPaired) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            if (session.gatewayEnabled) {
                                Button(
                                    onClick = { showEmergencyStopDialog = true },
                                    colors = ButtonDefaults.buttonColors(
                                        containerColor = cs.error,
                                        contentColor = cs.onError
                                    ),
                                    modifier = Modifier
                                        .weight(1f)
                                        .testTag("dashboard_emergency_stop_button")
                                ) {
                                    Icon(Icons.Default.StopCircle, contentDescription = null, modifier = Modifier.size(18.dp))
                                    Spacer(modifier = Modifier.width(6.dp))
                                    Text(stringResource(R.string.action_emergency_stop))
                                }
                            } else {
                                OutlinedButton(
                                    onClick = { showPairDialog = true },
                                    modifier = Modifier
                                        .weight(1f)
                                        .testTag("dashboard_repair_button")
                                ) {
                                    Icon(Icons.Default.Link, contentDescription = null, modifier = Modifier.size(16.dp))
                                    Spacer(modifier = Modifier.width(6.dp))
                                    Text(stringResource(R.string.action_repair))
                                }
                            }
                            OutlinedButton(
                                onClick = { showDisconnectDialog = true },
                                colors = ButtonDefaults.outlinedButtonColors(contentColor = cs.error),
                                modifier = Modifier.testTag("dashboard_disconnect_button")
                            ) {
                                Icon(Icons.Default.LinkOff, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(modifier = Modifier.width(4.dp))
                                Text(stringResource(R.string.action_disconnect))
                            }
                        }
                    }
                }
            }
        }

        // Action Feedback Banner
        if (feedback.errorMessage != null || feedback.successMessage != null) {
            item {
                if (feedback.errorMessage != null) {
                    WarningBanner(
                        title = "Gateway Notice",
                        message = feedback.errorMessage!!,
                        isError = true
                    )
                } else if (feedback.successMessage != null) {
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = MaterialTheme.shapes.medium,
                        color = cs.primaryContainer,
                        contentColor = cs.onPrimaryContainer
                    ) {
                        Text(
                            text = feedback.successMessage!!,
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.padding(12.dp)
                        )
                    }
                }
            }
        }

        // Critical Safety Warnings
        if (session.tokenRevoked || session.backendConfig.paused || !telemetry.smsPermissionGranted || selectedSim == null) {
            item {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (session.tokenRevoked) {
                        WarningBanner(
                            title = "Device Token Revoked (401)",
                            message = "Backend rejected this device token. Background sync was stopped; re-pair this device.",
                            isError = true
                        )
                    }
                    if (session.backendConfig.paused) {
                        WarningBanner(
                            title = "Backend Emergency Pause Active",
                            message = "The backend currently has remote SMS paused. Jobs will resume once backend pause is lifted."
                        )
                    }
                    if (!telemetry.smsPermissionGranted) {
                        WarningBanner(
                            title = "SEND_SMS Permission Missing",
                            message = "Grant SEND_SMS permission in Settings before the gateway can dispatch real SMS.",
                            isError = true
                        )
                    }
                    if (selectedSim == null) {
                        WarningBanner(
                            title = "No Active Primary SIM Selected",
                            message = "Select an active SIM on the SIMs tab. Silent SIM switching is disabled."
                        )
                    }
                }
            }
        }

        // 2. Backend Connection, Background Workers & Operational Timestamps
        item {
            val worker = session.workerHealth
            GatewaySectionCard(
                title = "Backend Connection & Background Sync",
                subtitle = creds?.backendBaseUrl ?: settings.backendBaseUrl,
                trailing = {
                    StatusPill(
                        text = when {
                            !session.isPaired -> "UNPAIRED"
                            session.tokenRevoked -> "REVOKED"
                            session.isConnected -> "CONNECTED"
                            else -> "OFFLINE"
                        },
                        containerColor = if (session.isConnected && !session.tokenRevoked) {
                            cs.primaryContainer
                        } else {
                            cs.errorContainer
                        },
                        contentColor = if (session.isConnected && !session.tokenRevoked) {
                            cs.onPrimaryContainer
                        } else {
                            cs.onErrorContainer
                        },
                        modifier = Modifier.testTag("dashboard_backend_status_pill")
                    )
                }
            ) {
                TelemetryInfoRow(
                    icon = Icons.Default.WorkHistory,
                    label = "Background Worker Scheduled",
                    value = if (worker.periodicRecoveryScheduled) {
                        "Scheduled (${worker.recoveryIntervalSeconds / 60}m recovery)"
                    } else {
                        "Not Scheduled"
                    },
                    valueColor = if (worker.periodicRecoveryScheduled) semantic.positive else cs.onSurfaceVariant
                )
                HorizontalDivider(color = cs.outlineVariant)
                TelemetryInfoRow(
                    icon = Icons.Default.NotificationsActive,
                    label = "Last Push-Triggered Sync",
                    value = formatTimeOnly(worker.lastPushSyncEpochMs)
                )
                HorizontalDivider(color = cs.outlineVariant)
                TelemetryInfoRow(
                    icon = Icons.Default.Refresh,
                    label = "Last Recovery-Triggered Sync",
                    value = formatTimeOnly(worker.lastRecoverySyncEpochMs)
                )
                HorizontalDivider(color = cs.outlineVariant)
                TelemetryInfoRow(
                    icon = Icons.Default.Sync,
                    label = "Last SMS Job Claim",
                    value = formatTimeOnly(worker.lastJobClaimEpochMs)
                )
                HorizontalDivider(color = cs.outlineVariant)
                TelemetryInfoRow(
                    icon = Icons.Default.CloudDone,
                    label = "Last Successful SMS Submission",
                    value = formatTimeOnly(worker.lastSmsSubmittedEpochMs)
                )
                HorizontalDivider(color = cs.outlineVariant)
                TelemetryInfoRow(
                    icon = Icons.Default.CloudDone,
                    label = "Last Delivery Callback",
                    value = formatTimeOnly(worker.lastDeliveryCallbackEpochMs)
                )
                HorizontalDivider(color = cs.outlineVariant)
                TelemetryInfoRow(
                    icon = Icons.Default.CloudUpload,
                    label = "Pending Event Uploads",
                    value = pendingUploads.toString(),
                    valueColor = if (pendingUploads > 0) semantic.warning else semantic.positive
                )

                if (pendingUploads > 0) {
                    Spacer(modifier = Modifier.height(8.dp))
                    OutlinedButton(
                        onClick = { viewModel.retryPendingEventUploads() },
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("dashboard_retry_uploads_button")
                    ) {
                        Icon(Icons.Default.CloudUpload, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Retry $pendingUploads Pending Upload(s)")
                    }
                }

                if (session.lastErrorCode != null || session.lastErrorMessage != null) {
                    Spacer(modifier = Modifier.height(8.dp))
                    WarningBanner(
                        title = "Last Operational Error (${session.lastErrorCode ?: "ERROR"})",
                        message = session.lastErrorMessage ?: "Unknown error",
                        isError = true
                    )
                }
            }
        }

        // 3. Firebase & Modern FID Push Registration Health (4-Stage Distinction)
        item {
            val push = session.pushHealth
            val (pushBg, pushFg) = when (push.state) {
                PushRegistrationState.REGISTERED -> semantic.positive.copy(alpha = 0.16f) to semantic.positive
                PushRegistrationState.REGISTERING,
                PushRegistrationState.FCM_REGISTERED_UNPAIRED,
                PushRegistrationState.FCM_REGISTERED_BACKEND_PENDING ->
                    cs.tertiaryContainer to cs.onTertiaryContainer
                PushRegistrationState.UNCONFIGURED, PushRegistrationState.NOT_REGISTERED ->
                    cs.surfaceVariant to cs.onSurfaceVariant
                PushRegistrationState.FAILED, PushRegistrationState.REVOKED ->
                    cs.errorContainer to cs.onErrorContainer
            }

            GatewaySectionCard(
                title = "Firebase & FCM FID Registration",
                subtitle = "Project: ${push.firebaseProjectId ?: "Not loaded"} • Mode: FID (onRegistered)",
                trailing = {
                    StatusPill(
                        text = push.state.name,
                        containerColor = pushBg,
                        contentColor = pushFg,
                        modifier = Modifier.testTag("dashboard_push_status_pill")
                    )
                }
            ) {
                TelemetryInfoRow(
                    icon = Icons.Default.Security,
                    label = "Firebase Config Loaded",
                    value = if (push.firebaseConfigLoaded) {
                        "Loaded (${push.firebaseProjectId ?: "OK"})"
                    } else {
                        "Missing / Invalid"
                    },
                    valueColor = if (push.firebaseConfigLoaded) semantic.positive else cs.error
                )
                HorizontalDivider(color = cs.outlineVariant)
                TelemetryInfoRow(
                    icon = Icons.Default.CloudDone,
                    label = "Firebase Initialized",
                    value = if (push.firebaseInitialized) "Successful" else "Not Initialized",
                    valueColor = if (push.firebaseInitialized) semantic.positive else cs.error
                )
                HorizontalDivider(color = cs.outlineVariant)
                TelemetryInfoRow(
                    icon = Icons.Default.NotificationsActive,
                    label = "FCM FID Registration",
                    value = if (push.fcmRegistered) {
                        "Confirmed (${formatTimeOnly(push.lastFcmRegisteredEpochMs)})"
                    } else {
                        "Pending onRegistered"
                    },
                    valueColor = if (push.fcmRegistered) semantic.positive else semantic.warning
                )
                HorizontalDivider(color = cs.outlineVariant)
                TelemetryInfoRow(
                    icon = Icons.Default.CloudUpload,
                    label = "Backend Registration Ack",
                    value = if (push.backendRegistered) {
                        "Acknowledged (${formatTimeOnly(push.lastRegisteredEpochMs)})"
                    } else if (!session.isPaired) {
                        "Awaiting Pairing"
                    } else {
                        "Not Acknowledged"
                    },
                    valueColor = if (push.backendRegistered) semantic.positive else semantic.warning
                )
                HorizontalDivider(color = cs.outlineVariant)
                TelemetryInfoRow(
                    icon = Icons.Default.Refresh,
                    label = "Last FCM Wake-up",
                    value = formatTimeOnly(push.lastWakeUpEpochMs)
                )

                if (push.state == PushRegistrationState.UNCONFIGURED) {
                    Spacer(modifier = Modifier.height(8.dp))
                    WarningBanner(
                        title = "Firebase Configuration Mismatch / Missing",
                        message = push.lastError ?: "Verify app/google-services.json matches project tukri-sms-gateway (#785150209403) and package bd.tukri.smsgateway.prototype.",
                        isError = true
                    )
                } else if (push.lastError != null) {
                    Spacer(modifier = Modifier.height(8.dp))
                    WarningBanner(
                        title = "Push Registration Issue",
                        message = push.lastError,
                        isError = push.state == PushRegistrationState.FAILED || push.state == PushRegistrationState.REVOKED
                    )
                }

                if (push.isFirebaseConfigured) {
                    Spacer(modifier = Modifier.height(8.dp))
                    OutlinedButton(
                        onClick = { viewModel.retryPushRegistration() },
                        enabled = !feedback.isBusy,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("dashboard_retry_push_button")
                    ) {
                        Icon(Icons.Default.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Refresh FCM FID Registration")
                    }
                }
            }
        }

        // 4. Today's Real Operational Metrics (Room-backed, zero demo numbers)
        item {
            GatewaySectionCard(
                title = "Today's SMS Metrics (UTC)",
                subtitle = "Real carrier dispatches recorded locally in Room"
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    MetricCounterTile("Sent Today", todayCounts.sentToday.toString(), cs.primary, Modifier.weight(1f))
                    MetricCounterTile("Delivered", todayCounts.deliveredToday.toString(), semantic.positive, Modifier.weight(1f))
                }
                Spacer(modifier = Modifier.height(8.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    MetricCounterTile("Failed", todayCounts.failedToday.toString(), cs.error, Modifier.weight(1f))
                    MetricCounterTile("Unknown", todayCounts.unknownToday.toString(), semantic.warning, Modifier.weight(1f))
                }
            }
        }

        // 5. Live Signal Strength & Network Stability Badge
        item {
            SignalStrengthIndicator(
                telemetry = telemetry,
                selectedSim = selectedSim,
                onSelectSim = { subId, slotIdx -> viewModel.selectSim(subId, slotIdx) }
            )
        }

        // 6. Device & Telephony Readiness Summary
        item {
            GatewaySectionCard(
                title = "Device Readiness",
                subtitle = "Dedicated gateway hardware & permission checks",
                trailing = {
                    TextButton(onClick = { viewModel.refreshTelemetry() }) {
                        Text("Refresh")
                    }
                }
            ) {
                TelemetryInfoRow(
                    icon = Icons.Default.SimCard,
                    label = "Primary SIM",
                    value = selectedSim?.let { "SIM ${it.displaySlotNumber} • ${it.carrierName}" } ?: "Not Selected",
                    valueColor = if (selectedSim != null) semantic.positive else cs.error
                )
                HorizontalDivider(color = cs.outlineVariant)
                TelemetryInfoRow(
                    icon = Icons.Default.SimCard,
                    label = "Authorized Backup SIM",
                    value = backupSim?.let { "SIM ${it.displaySlotNumber} • ${it.carrierName}" } ?: "Disabled"
                )
                HorizontalDivider(color = cs.outlineVariant)
                TelemetryInfoRow(
                    icon = Icons.Default.Security,
                    label = "SEND_SMS Permission",
                    value = if (telemetry.smsPermissionGranted) "Granted" else "Missing",
                    valueColor = if (telemetry.smsPermissionGranted) semantic.positive else cs.error
                )
                HorizontalDivider(color = cs.outlineVariant)
                TelemetryInfoRow(
                    icon = Icons.Default.BatteryChargingFull,
                    label = "Battery & Optimization",
                    value = "${telemetry.batteryLevel}% • ${if (telemetry.isBatteryOptimizationIgnored) "Unrestricted" else "Optimized"}",
                    valueColor = if (telemetry.isBatteryOptimizationIgnored) semantic.positive else semantic.warning
                )

                Spacer(modifier = Modifier.height(10.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedButton(
                        onClick = onNavigateToSims,
                        modifier = Modifier.weight(1f)
                    ) {
                        Icon(Icons.Default.SimCard, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("SIMs")
                    }
                    OutlinedButton(
                        onClick = onNavigateToDiagnostics,
                        modifier = Modifier.weight(1f)
                    ) {
                        Icon(Icons.Default.Terminal, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Logs")
                    }
                    OutlinedButton(
                        onClick = onNavigateToSettings,
                        modifier = Modifier.weight(1f)
                    ) {
                        Icon(Icons.Default.Settings, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Setup")
                    }
                }
            }
        }
    }

    // Secure Pairing Dialog
    if (showPairDialog) {
        PairDeviceDialog(
            initialUrl = settings.backendBaseUrl,
            initialDeviceName = settings.deviceName,
            isBusy = feedback.isBusy,
            onTestConnection = { url -> viewModel.testBackendConnection(url) },
            onPair = { url, name, code ->
                viewModel.pairDevice(url, name, code) {
                    showPairDialog = false
                }
            },
            onDismiss = { showPairDialog = false }
        )
    }

    if (showEmergencyStopDialog) {
        AlertDialog(
            onDismissRequest = { showEmergencyStopDialog = false },
            title = { Text("Confirm Emergency Stop") },
            text = {
                Text("This immediately disables the gateway persistently, cancels all background WorkManager sync jobs, and notifies the backend to stop assigning jobs.")
            },
            confirmButton = {
                Button(
                    onClick = {
                        showEmergencyStopDialog = false
                        viewModel.emergencyStopGateway()
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = cs.error, contentColor = cs.onError),
                    modifier = Modifier.testTag("confirm_emergency_stop_button")
                ) {
                    Text("Emergency Stop")
                }
            },
            dismissButton = {
                TextButton(onClick = { showEmergencyStopDialog = false }) {
                    Text(stringResource(R.string.action_cancel))
                }
            }
        )
    }

    if (showDisconnectDialog) {
        AlertDialog(
            onDismissRequest = { showDisconnectDialog = false },
            title = { Text("Disconnect Gateway Device?") },
            text = {
                Text("This stops background sync, removes the Android Keystore-encrypted device token, and clears local FCM registration state. You will need a new pairing code to reconnect.")
            },
            confirmButton = {
                Button(
                    onClick = {
                        showDisconnectDialog = false
                        viewModel.disconnectDevice()
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = cs.error, contentColor = cs.onError)
                ) {
                    Text("Disconnect")
                }
            },
            dismissButton = {
                TextButton(onClick = { showDisconnectDialog = false }) {
                    Text(stringResource(R.string.action_cancel))
                }
            }
        )
    }
}

@Composable
private fun PairDeviceDialog(
    initialUrl: String,
    initialDeviceName: String,
    isBusy: Boolean,
    onTestConnection: (String) -> Unit,
    onPair: (url: String, deviceName: String, pairingCode: String) -> Unit,
    onDismiss: () -> Unit
) {
    var url by rememberSaveable { mutableStateOf(initialUrl) }
    var deviceName by rememberSaveable { mutableStateOf(initialDeviceName) }
    var pairingCode by rememberSaveable { mutableStateOf("") }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Pair Gateway Device") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    text = "Enter your HTTPS Tukri backend origin and a one-time pairing code generated by the backend administrator.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                OutlinedTextField(
                    value = url,
                    onValueChange = { url = it },
                    label = { Text(stringResource(R.string.gateway_url_label)) },
                    placeholder = { Text(stringResource(R.string.gateway_url_placeholder)) },
                    singleLine = true,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("pair_url_input")
                )
                OutlinedTextField(
                    value = deviceName,
                    onValueChange = { deviceName = it },
                    label = { Text(stringResource(R.string.gateway_device_name_label)) },
                    singleLine = true,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("pair_device_name_input")
                )
                OutlinedTextField(
                    value = pairingCode,
                    onValueChange = { pairingCode = it },
                    label = { Text(stringResource(R.string.gateway_pairing_code_label)) },
                    singleLine = true,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("pair_code_input")
                )
                OutlinedButton(
                    onClick = { onTestConnection(url) },
                    enabled = !isBusy,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(stringResource(R.string.action_test_connection))
                }
            }
        },
        confirmButton = {
            Button(
                onClick = { onPair(url, deviceName, pairingCode) },
                enabled = !isBusy && pairingCode.isNotBlank(),
                modifier = Modifier.testTag("pair_confirm_button")
            ) {
                Text(stringResource(R.string.action_pair_device))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.action_cancel))
            }
        }
    )
}
