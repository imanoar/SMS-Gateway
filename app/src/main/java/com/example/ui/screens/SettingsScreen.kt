package com.example.ui.screens

import android.Manifest
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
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
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.BatteryAlert
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.DeveloperMode
import androidx.compose.material.icons.filled.NotificationsActive
import androidx.compose.material.icons.filled.Security
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.InputChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.BuildConfig
import com.example.R
import com.example.domain.LocalRecipientPolicy
import com.example.domain.PhoneNormalizer
import com.example.domain.PushRegistrationState
import com.example.domain.SafetyLimits
import com.example.domain.ThemePreference
import com.example.push.GatewayNotificationHelper
import com.example.ui.GatewayViewModel
import com.example.ui.components.GatewaySectionCard
import com.example.ui.components.StatusPill
import com.example.ui.components.WarningBanner
import com.example.ui.theme.JetBrainsMonoFontFamily
import com.example.ui.theme.LocalGatewayColors

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun SettingsScreen(
    viewModel: GatewayViewModel,
    onOpenDiagnostics: () -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val settings by viewModel.settings.collectAsStateWithLifecycle()
    val telemetry by viewModel.telemetry.collectAsStateWithLifecycle()
    val session by viewModel.sessionStatus.collectAsStateWithLifecycle()
    val creds by viewModel.pairedCredentials.collectAsStateWithLifecycle()

    var urlDraft by rememberSaveable(settings.backendBaseUrl) { mutableStateOf(settings.backendBaseUrl) }
    var deviceNameDraft by rememberSaveable(settings.deviceName) { mutableStateOf(settings.deviceName) }
    var segmentCostDraft by rememberSaveable(settings.estimatedSegmentCostBdt) {
        mutableStateOf(settings.estimatedSegmentCostBdt)
    }
    var allowNumberInput by rememberSaveable { mutableStateOf("") }
    var allowNumberError by rememberSaveable { mutableStateOf<String?>(null) }

    val permissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions()
    ) {
        viewModel.refreshTelemetry()
    }

    val cs = MaterialTheme.colorScheme
    val semantic = LocalGatewayColors.current

    LazyColumn(
        modifier = modifier
            .fillMaxSize()
            .testTag("settings_screen"),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        item {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(stringResource(R.string.settings_title), style = MaterialTheme.typography.headlineSmall)
                Text(
                    stringResource(R.string.settings_subtitle),
                    style = MaterialTheme.typography.bodySmall,
                    color = cs.onSurfaceVariant
                )
            }
        }

        // 1. Backend & Push Registration Mode
        item {
            GatewaySectionCard(
                title = "Backend & FCM Push Configuration",
                subtitle = "Pairing: ${if (creds != null) "Paired (${creds!!.deviceId.take(8)}…)" else "Unpaired"}",
                trailing = { Icon(Icons.Default.NotificationsActive, contentDescription = null, tint = cs.primary) }
            ) {
                OutlinedTextField(
                    value = urlDraft,
                    onValueChange = { urlDraft = it },
                    label = { Text(stringResource(R.string.gateway_url_label)) },
                    placeholder = { Text(stringResource(R.string.gateway_url_placeholder)) },
                    supportingText = { Text("Strict HTTPS only (e.g., https://sms.tukri.bd)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(modifier = Modifier.height(8.dp))
                OutlinedTextField(
                    value = deviceNameDraft,
                    onValueChange = { deviceNameDraft = it },
                    label = { Text(stringResource(R.string.gateway_device_name_label)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(modifier = Modifier.height(8.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedButton(
                        onClick = {
                            viewModel.updateBackendBaseUrl(urlDraft)
                            viewModel.updateDeviceName(deviceNameDraft)
                        },
                        modifier = Modifier.weight(1f)
                    ) {
                        Text("Save")
                    }
                    OutlinedButton(
                        onClick = { viewModel.testBackendConnection(urlDraft) },
                        modifier = Modifier.weight(1f)
                    ) {
                        Text(stringResource(R.string.action_test_connection))
                    }
                }

                Spacer(modifier = Modifier.height(14.dp))
                HorizontalDivider(color = cs.outlineVariant)
                Spacer(modifier = Modifier.height(10.dp))

                Text("FCM Registration Mode: Modern FID", style = MaterialTheme.typography.titleSmall)
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = "Uses FCM-registered Firebase Installation IDs (targetType=\"fid\") via firebase_messaging_installation_id_enabled=true and onRegistered(installationId). Legacy getToken/onNewToken APIs are disabled.",
                    style = MaterialTheme.typography.bodySmall,
                    color = cs.onSurfaceVariant
                )
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    text = buildString {
                        append("Firebase Project : ${session.pushHealth.firebaseProjectId ?: "Not loaded"}\n")
                        append("Push Status      : ${session.pushHealth.state.label}\n")
                        append("Periodic Recovery: ${settings.recoveryIntervalSeconds / 60}m")
                    },
                    style = MaterialTheme.typography.labelSmall.copy(fontFamily = JetBrainsMonoFontFamily),
                    color = cs.onSurfaceVariant
                )
                Spacer(modifier = Modifier.height(8.dp))
                OutlinedButton(
                    onClick = { viewModel.retryPushRegistration() },
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("settings_refresh_fid_button")
                ) {
                    Text("Refresh FCM FID Registration")
                }
            }
        }

        // 2. Dedicated Gateway Device Mode, Deep-Idle Readiness & Permissions (V2.0.3)
        item {
            val restrictions = telemetry.platformRestrictions
            val deepIdle = telemetry.deepIdleSnapshot
            GatewaySectionCard(
                title = "Dedicated Gateway Mode & Deep-Idle Readiness",
                subtitle = restrictions.deviceSummary,
                trailing = {
                    StatusPill(
                        text = if (settings.dedicatedDeviceMode) "DEDICATED" else "STANDARD",
                        containerColor = if (settings.dedicatedDeviceMode) cs.primaryContainer else cs.surfaceVariant,
                        contentColor = if (settings.dedicatedDeviceMode) cs.onPrimaryContainer else cs.onSurfaceVariant
                    )
                }
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Dedicated Gateway Device Mode", style = MaterialTheme.typography.titleSmall)
                        Text(
                            "Enables continuous external power alerts, deep-idle readiness diagnostics, and dedicated gateway operational checks.",
                            style = MaterialTheme.typography.bodySmall,
                            color = cs.onSurfaceVariant
                        )
                    }
                    Spacer(modifier = Modifier.width(8.dp))
                    Switch(
                        checked = settings.dedicatedDeviceMode,
                        onCheckedChange = { viewModel.setDedicatedDeviceMode(it) },
                        modifier = Modifier.testTag("settings_dedicated_mode_switch")
                    )
                }

                Spacer(modifier = Modifier.height(8.dp))
                HorizontalDivider(color = cs.outlineVariant)
                Spacer(modifier = Modifier.height(8.dp))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Urgent Operational Wake Alerts", style = MaterialTheme.typography.titleSmall)
                        Text(
                            "When the backend sends high-priority FCM wake-ups, posts a masked alert (zero customer data) so Android/FCM does not deprioritize future wake-ups.",
                            style = MaterialTheme.typography.bodySmall,
                            color = cs.onSurfaceVariant
                        )
                    }
                    Spacer(modifier = Modifier.width(8.dp))
                    Switch(
                        checked = settings.urgentWakeNotificationsEnabled,
                        onCheckedChange = { viewModel.setUrgentWakeNotificationsEnabled(it) },
                        modifier = Modifier.testTag("settings_urgent_notif_switch")
                    )
                }

                Spacer(modifier = Modifier.height(10.dp))
                HorizontalDivider(color = cs.outlineVariant)
                Spacer(modifier = Modifier.height(8.dp))

                val checkNotifPermitted = deepIdle.notificationsEnabled
                val checkUrgentSetting = settings.urgentWakeNotificationsEnabled
                val checkUrgentChannelHigh = (deepIdle.urgentChannelImportance ?: 0) >= NotificationManager.IMPORTANCE_HIGH
                val checkBatteryOptExempt = deepIdle.isIgnoringBatteryOptimizations
                val checkNotBgRestricted = !deepIdle.isBackgroundRestricted
                val checkStandbyBucket = deepIdle.appStandbyBucket != null && deepIdle.appStandbyBucket <= 20
                val checkDataSaverOff = !deepIdle.isDataSaverRestricting
                val readyCount = listOf(
                    checkNotifPermitted,
                    checkUrgentSetting,
                    checkUrgentChannelHigh,
                    checkBatteryOptExempt,
                    checkNotBgRestricted,
                    checkStandbyBucket,
                    checkDataSaverOff
                ).count { it }

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("settings_deep_idle_checklist"),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("Deep-Idle Readiness Checklist", style = MaterialTheme.typography.titleSmall)
                    StatusPill(
                        text = "$readyCount/7 READY",
                        containerColor = if (readyCount == 7) cs.primaryContainer else cs.errorContainer,
                        contentColor = if (readyCount == 7) cs.onPrimaryContainer else cs.onErrorContainer
                    )
                }
                Spacer(modifier = Modifier.height(4.dp))
                PermissionStatusRow(
                    label = "1. Notifications permitted",
                    granted = checkNotifPermitted,
                    grantedText = "OK",
                    deniedText = "FIX"
                )
                HorizontalDivider(color = cs.outlineVariant)
                PermissionStatusRow(
                    label = "2. Urgent alerts setting enabled",
                    granted = checkUrgentSetting,
                    grantedText = "OK",
                    deniedText = "FIX"
                )
                HorizontalDivider(color = cs.outlineVariant)
                PermissionStatusRow(
                    label = "3. Urgent channel importance HIGH",
                    granted = checkUrgentChannelHigh,
                    grantedText = "HIGH (${deepIdle.urgentChannelImportance})",
                    deniedText = "LOW (${deepIdle.urgentChannelImportance ?: 0})"
                )
                HorizontalDivider(color = cs.outlineVariant)
                PermissionStatusRow(
                    label = "4. Battery optimization exempt",
                    granted = checkBatteryOptExempt,
                    grantedText = "EXEMPT",
                    deniedText = "OPTIMIZED"
                )
                HorizontalDivider(color = cs.outlineVariant)
                PermissionStatusRow(
                    label = "5. Not background-restricted",
                    granted = checkNotBgRestricted,
                    grantedText = "UNRESTRICTED",
                    deniedText = "RESTRICTED"
                )
                HorizontalDivider(color = cs.outlineVariant)
                PermissionStatusRow(
                    label = "6. Standby bucket ≤ 20 (ACTIVE/WORKING_SET)",
                    granted = checkStandbyBucket,
                    grantedText = "${deepIdle.appStandbyBucketLabel} (${deepIdle.appStandbyBucket})",
                    deniedText = "${deepIdle.appStandbyBucketLabel} (${deepIdle.appStandbyBucket ?: "?"})"
                )
                HorizontalDivider(color = cs.outlineVariant)
                PermissionStatusRow(
                    label = "7. Data saver not restricting",
                    granted = checkDataSaverOff,
                    grantedText = "OFF / ALLOWED",
                    deniedText = "RESTRICTING"
                )

                Spacer(modifier = Modifier.height(10.dp))
                HorizontalDivider(color = cs.outlineVariant)
                Spacer(modifier = Modifier.height(8.dp))
                Text("Observable Android System States", style = MaterialTheme.typography.titleSmall)
                Spacer(modifier = Modifier.height(4.dp))

                PermissionStatusRow(
                    label = "External Power / Charging (Recommended for 24/7)",
                    granted = deepIdle.isCharging,
                    grantedText = "CHARGING (${deepIdle.chargingSourceLabel})",
                    deniedText = "UNPLUGGED (${telemetry.batteryLevel}%)"
                )
                HorizontalDivider(color = cs.outlineVariant)
                PermissionStatusRow(
                    label = "Android Deep Doze Idle Mode",
                    granted = !deepIdle.isDeviceIdleMode,
                    grantedText = "AWAKE",
                    deniedText = "DOZE IDLE"
                )
                HorizontalDivider(color = cs.outlineVariant)
                PermissionStatusRow(
                    label = "Android Power Saver",
                    granted = !deepIdle.isPowerSaveMode,
                    grantedText = "OFF",
                    deniedText = "ACTIVE"
                )
                HorizontalDivider(color = cs.outlineVariant)
                PermissionStatusRow(
                    label = "App Standby Bucket",
                    granted = deepIdle.appStandbyBucketLabel in setOf("EXEMPTED", "ACTIVE", "WORKING_SET"),
                    grantedText = deepIdle.appStandbyBucketLabel,
                    deniedText = deepIdle.appStandbyBucketLabel
                )
                HorizontalDivider(color = cs.outlineVariant)
                PermissionStatusRow("SEND_SMS (Carrier SMS dispatch)", telemetry.smsPermissionGranted)
                HorizontalDivider(color = cs.outlineVariant)
                PermissionStatusRow("READ_PHONE_STATE (Dual-SIM & RF signal)", telemetry.phoneStatePermissionGranted)
                HorizontalDivider(color = cs.outlineVariant)
                PermissionStatusRow(
                    label = "Notifications & Urgent Wake Channel",
                    granted = deepIdle.notificationsEnabled && deepIdle.urgentChannelEnabled,
                    grantedText = "READY",
                    deniedText = if (!deepIdle.notificationsEnabled) "DENIED" else "CHANNEL OFF"
                )
                HorizontalDivider(color = cs.outlineVariant)
                PermissionStatusRow(
                    label = "Battery Optimization Exemption",
                    granted = telemetry.isBatteryOptimizationIgnored,
                    grantedText = "UNRESTRICTED",
                    deniedText = "OPTIMIZED"
                )
                HorizontalDivider(color = cs.outlineVariant)
                PermissionStatusRow(
                    label = "Android Background Execution Unrestricted",
                    granted = !restrictions.isBackgroundRestricted,
                    grantedText = "UNRESTRICTED",
                    deniedText = "RESTRICTED"
                )
                HorizontalDivider(color = cs.outlineVariant)
                PermissionStatusRow(
                    label = "Data Saver Background Data",
                    granted = !restrictions.isDataSaverRestricting,
                    grantedText = "ALLOWED",
                    deniedText = "RESTRICTED"
                )
                HorizontalDivider(color = cs.outlineVariant)
                PermissionStatusRow(
                    label = "Validated Internet Connectivity",
                    granted = deepIdle.internetConnected && deepIdle.networkValidated,
                    grantedText = "VALIDATED (${deepIdle.networkType})",
                    deniedText = if (deepIdle.internetConnected) "UNVALIDATED" else "OFFLINE"
                )
                HorizontalDivider(color = cs.outlineVariant)
                PermissionStatusRow(
                    label = "Google Play Services (FID >= 26.12)",
                    granted = restrictions.playServicesSupportsFid,
                    grantedText = restrictions.playServicesVersionCode?.let { "OK ($it)" } ?: "OK",
                    deniedText = restrictions.playServicesVersionCode?.let { "OLD ($it)" } ?: "MISSING"
                )
                HorizontalDivider(color = cs.outlineVariant)
                PermissionStatusRow(
                    label = "FCM Backend Registration",
                    granted = session.pushHealth.state == PushRegistrationState.REGISTERED,
                    grantedText = "REGISTERED",
                    deniedText = session.pushHealth.state.name
                )

                Spacer(modifier = Modifier.height(10.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Button(
                        onClick = {
                            val perms = buildList {
                                add(Manifest.permission.SEND_SMS)
                                add(Manifest.permission.READ_PHONE_STATE)
                                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                                    add(Manifest.permission.POST_NOTIFICATIONS)
                                }
                            }.toTypedArray()
                            permissionLauncher.launch(perms)
                        },
                        modifier = Modifier
                            .weight(1f)
                            .testTag("settings_request_permissions_button")
                    ) {
                        Text("Request Perms")
                    }
                    OutlinedButton(
                        onClick = {
                            val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                                data = Uri.fromParts("package", context.packageName, null)
                            }
                            context.startActivity(intent)
                        },
                        modifier = Modifier.testTag("settings_open_app_info_button")
                    ) {
                        Icon(Icons.AutoMirrored.Filled.OpenInNew, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.width(4.dp))
                        Text("App Info")
                    }
                }

                Spacer(modifier = Modifier.height(8.dp))
                OutlinedButton(
                    onClick = {
                        val appDetailsFallback = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                            data = Uri.fromParts("package", context.packageName, null)
                        }
                        try {
                            val directRequest = Intent(
                                Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                                Uri.parse("package:${context.packageName}")
                            )
                            context.startActivity(directRequest)
                        } catch (_: Exception) {
                            try {
                                context.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
                            } catch (_: Exception) {
                                context.startActivity(appDetailsFallback)
                            }
                        }
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("settings_battery_opt_button")
                ) {
                    Icon(Icons.Default.BatteryAlert, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("Request Battery Optimization Exemption")
                }

                Spacer(modifier = Modifier.height(8.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedButton(
                        onClick = {
                            val appDetailsFallback = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                                data = Uri.fromParts("package", context.packageName, null)
                            }
                            try {
                                val miuiAutostart = Intent().apply {
                                    component = ComponentName(
                                        "com.miui.securitycenter",
                                        "com.miui.permcenter.autostart.AutoStartManagementActivity"
                                    )
                                }
                                context.startActivity(miuiAutostart)
                            } catch (_: Exception) {
                                context.startActivity(appDetailsFallback)
                            }
                        },
                        modifier = Modifier
                            .weight(1f)
                            .testTag("settings_miui_autostart_button")
                    ) {
                        Text("MIUI Autostart")
                    }
                    OutlinedButton(
                        onClick = {
                            val appDetailsFallback = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                                data = Uri.fromParts("package", context.packageName, null)
                            }
                            try {
                                val miuiPowerKeeper = Intent().apply {
                                    component = ComponentName(
                                        "com.miui.powerkeeper",
                                        "com.miui.powerkeeper.ui.HiddenAppsConfigActivity"
                                    )
                                    putExtra("package_name", context.packageName)
                                    putExtra("package_label", context.getString(R.string.app_name))
                                }
                                context.startActivity(miuiPowerKeeper)
                            } catch (_: Exception) {
                                context.startActivity(appDetailsFallback)
                            }
                        },
                        modifier = Modifier
                            .weight(1f)
                            .testTag("settings_miui_battery_saver_button")
                    ) {
                        Text("MIUI Battery Saver")
                    }
                }

                Spacer(modifier = Modifier.height(8.dp))
                OutlinedButton(
                    onClick = {
                        GatewayNotificationHelper.ensureChannelsCreated(context)
                        val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                            Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS).apply {
                                putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
                                putExtra(Settings.EXTRA_CHANNEL_ID, GatewayNotificationHelper.CHANNEL_URGENT_GATEWAY_WAKE)
                            }
                        } else {
                            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                                data = Uri.fromParts("package", context.packageName, null)
                            }
                        }
                        try {
                            context.startActivity(intent)
                        } catch (_: Exception) {
                            context.startActivity(
                                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                                    data = Uri.fromParts("package", context.packageName, null)
                                }
                            )
                        }
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("settings_urgent_channel_button")
                ) {
                    Icon(Icons.Default.NotificationsActive, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("Urgent Wake Notification Channel Settings")
                }

                Spacer(modifier = Modifier.height(8.dp))
                OutlinedButton(
                    onClick = { viewModel.captureDeepIdleDiagnosticSnapshot() },
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("settings_capture_deep_idle_snapshot_button")
                ) {
                    Icon(Icons.Default.DeveloperMode, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("Capture Deep-Idle Diagnostic Snapshot")
                }

                Spacer(modifier = Modifier.height(10.dp))
                HorizontalDivider(color = cs.outlineVariant)
                Spacer(modifier = Modifier.height(10.dp))

                Text(
                    text = if (restrictions.isXiaomiOrRedmi) {
                        "Manual OEM Verification (Xiaomi / Redmi HyperOS — Not Queryable by Android API)"
                    } else {
                        "Manual Dedicated Device Verification"
                    },
                    style = MaterialTheme.typography.titleSmall
                )
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = buildString {
                        append("Keep phone connected to continuous AC/USB external power for 24/7 deep-idle reliability (charging prevents Android Deep Doze).\n")
                        if (restrictions.isXiaomiOrRedmi) {
                            append("1. App Info → Autostart / Background autostart: ENABLED (cannot be verified programmatically).\n")
                            append("2. App Info → Battery saver: 'No restrictions' (never 'MIUI battery saver').\n")
                            append("3. App Info → Restrict data usage / Background data: Allow Wi-Fi & Mobile data.\n")
                            append("4. Security App → Boost speed / Lock apps: Lock Tukri SMS Gateway if HyperOS clears background apps; NEVER tap Force Stop.\n")
                        } else {
                            append("1. App Info → Battery: Set to 'Unrestricted'.\n")
                            append("2. App Info → Mobile data & Wi-Fi: Enable 'Background data' and 'Unrestricted data usage'.\n")
                            append("3. Never Force Stop the app (Force Stop suppresses FCM and WorkManager until next manual launch).\n")
                        }
                        append("5. Keep Google Play Services updated (>= 261200000) and unlock phone once after reboot.\n")
                        append("Honest Platform Note: When unplugged in deep Doze, Android intentionally defers normal-priority FCM and WorkManager until Doze maintenance windows. Use continuous power and/or backend-coordinated high-priority FCM wake-ups with Urgent Wake Alerts enabled.")
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = cs.onSurfaceVariant
                )

                if (telemetry.isRestrictedPermissionHintApplicable) {
                    Spacer(modifier = Modifier.height(10.dp))
                    WarningBanner(
                        title = stringResource(R.string.restricted_settings_title),
                        message = stringResource(R.string.restricted_settings_body)
                    )
                }
            }
        }

        // 3. Admin Manual SMS Utility Policy & Segment Rate
        item {
            val isManualPolicy = settings.localRecipientPolicy == LocalRecipientPolicy.MANUAL_AUTHORIZED
            GatewaySectionCard(
                title = "Admin Manual SMS Policy & Cost Rate",
                subtitle = "Applies strictly to Admin Manual Utility — remote authorization is governed solely by backend /begin",
                trailing = {
                    StatusPill(
                        text = if (isManualPolicy) "MANUAL" else "STRICT",
                        containerColor = if (isManualPolicy) cs.primaryContainer else cs.tertiaryContainer,
                        contentColor = if (isManualPolicy) cs.onPrimaryContainer else cs.onTertiaryContainer
                    )
                }
            ) {
                SingleChoiceSegmentedButtonRow(
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("settings_recipient_policy_selector")
                ) {
                    LocalRecipientPolicy.entries.forEachIndexed { index, policy ->
                        SegmentedButton(
                            selected = settings.localRecipientPolicy == policy,
                            onClick = { viewModel.setLocalRecipientPolicy(policy) },
                            shape = SegmentedButtonDefaults.itemShape(index, LocalRecipientPolicy.entries.size),
                            modifier = Modifier.testTag("settings_policy_${policy.name.lowercase()}")
                        ) {
                            Text(policy.shortLabel)
                        }
                    }
                }

                Spacer(modifier = Modifier.height(10.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedTextField(
                        value = segmentCostDraft,
                        onValueChange = { input ->
                            if (input.all { it.isDigit() || it == '.' }) {
                                segmentCostDraft = input
                            }
                        },
                        label = { Text("BDT per segment (optional)") },
                        placeholder = { Text("e.g. 0.50") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                        modifier = Modifier
                            .weight(1f)
                            .testTag("settings_segment_cost_input")
                    )
                    OutlinedButton(
                        onClick = { viewModel.setEstimatedSegmentCostBdt(segmentCostDraft) },
                        modifier = Modifier.testTag("settings_segment_cost_save_button")
                    ) {
                        Text("Save")
                    }
                }

                Spacer(modifier = Modifier.height(10.dp))
                HorizontalDivider(color = cs.outlineVariant)
                Spacer(modifier = Modifier.height(10.dp))

                Text(
                    text = "Saved Local Allowlist (${settings.localAllowedTestNumbers.size})",
                    style = MaterialTheme.typography.titleSmall
                )
                Spacer(modifier = Modifier.height(6.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.Top,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedTextField(
                        value = allowNumberInput,
                        onValueChange = {
                            allowNumberInput = it
                            allowNumberError = null
                        },
                        label = { Text("Add BD Number") },
                        placeholder = { Text("017XXXXXXXX") },
                        singleLine = true,
                        isError = allowNumberError != null,
                        supportingText = allowNumberError?.let { err -> { Text(err, color = cs.error) } },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Phone),
                        modifier = Modifier
                            .weight(1f)
                            .testTag("settings_allowlist_input")
                    )
                    Button(
                        onClick = {
                            val err = viewModel.addLocalAllowedNumber(allowNumberInput)
                            if (err == null) {
                                allowNumberInput = ""
                                allowNumberError = null
                            } else {
                                allowNumberError = err
                            }
                        },
                        modifier = Modifier.testTag("settings_allowlist_add_button")
                    ) {
                        Icon(Icons.Default.Add, contentDescription = "Add number")
                    }
                }

                if (settings.localAllowedTestNumbers.isNotEmpty()) {
                    Spacer(modifier = Modifier.height(8.dp))
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        settings.localAllowedTestNumbers.forEach { num ->
                            InputChip(
                                selected = true,
                                onClick = { viewModel.removeLocalAllowedNumber(num) },
                                label = {
                                    Text(
                                        text = PhoneNormalizer.maskRecipient(num),
                                        style = MaterialTheme.typography.labelMedium.copy(fontFamily = JetBrainsMonoFontFamily)
                                    )
                                },
                                trailingIcon = {
                                    Icon(Icons.Default.Close, contentDescription = "Remove $num", modifier = Modifier.size(16.dp))
                                }
                            )
                        }
                    }
                }
            }
        }

        // 4. Theme, History Retention & Diagnostics
        item {
            GatewaySectionCard(title = "Appearance, Retention & Diagnostics") {
                Text("Theme", style = MaterialTheme.typography.titleSmall)
                Spacer(modifier = Modifier.height(6.dp))
                SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                    ThemePreference.entries.forEachIndexed { index, pref ->
                        SegmentedButton(
                            selected = settings.themePreference == pref,
                            onClick = { viewModel.setThemePreference(pref) },
                            shape = SegmentedButtonDefaults.itemShape(index, ThemePreference.entries.size)
                        ) {
                            Text(pref.name.lowercase().replaceFirstChar { it.uppercase() })
                        }
                    }
                }

                Spacer(modifier = Modifier.height(14.dp))
                Text("Admin Manual History Retention", style = MaterialTheme.typography.titleSmall)
                Spacer(modifier = Modifier.height(6.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf(7, 30, 90).forEach { days ->
                        FilterChip(
                            selected = settings.localHistoryRetentionDays == days,
                            onClick = { viewModel.setLocalHistoryRetentionDays(days) },
                            label = { Text("$days days") }
                        )
                    }
                    Spacer(modifier = Modifier.weight(1f))
                    IconButton(onClick = { viewModel.clearLocalHistory() }) {
                        Icon(
                            imageVector = Icons.Default.DeleteOutline,
                            contentDescription = "Clear Admin Manual History",
                            tint = cs.error
                        )
                    }
                }

                Spacer(modifier = Modifier.height(10.dp))
                OutlinedButton(
                    onClick = onOpenDiagnostics,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("settings_open_diagnostics_button")
                ) {
                    Icon(Icons.Default.DeveloperMode, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(8.dp))
                    Text("Open Real-Time Diagnostics")
                }
            }
        }

        // 5. Application & Security Information
        item {
            GatewaySectionCard(
                title = "Application & Security Information",
                trailing = { Icon(Icons.Default.Security, contentDescription = null, tint = semantic.positive) }
            ) {
                Text(
                    text = buildString {
                        append("App Name      : Tukri SMS Gateway\n")
                        append("Application ID: ${SafetyLimits.EXPECTED_ANDROID_PACKAGE}\n")
                        append("Version       : ${BuildConfig.VERSION_NAME} (versionCode ${BuildConfig.VERSION_CODE})\n")
                        append("Firebase Proj : ${SafetyLimits.EXPECTED_FIREBASE_PROJECT_ID} (#${SafetyLimits.EXPECTED_FIREBASE_PROJECT_NUMBER})\n")
                        append("FCM Mode      : Modern FID (onRegistered)\n")
                        append("Architecture  : Event-Driven FCM + WorkManager (No FGS)\n")
                        append("API Contract  : v${SafetyLimits.EXPECTED_API_VERSION} (/sync, /push-registration, /begin, /events)\n")
                        append("Token Storage : Android Keystore AES-256-GCM\n")
                        append("Cloud Backup  : Excluded (allowBackup=false)\n")
                        append("Battery Opt   : ${if (telemetry.isBatteryOptimizationIgnored) "Unrestricted" else "System Optimized"}")
                    },
                    style = MaterialTheme.typography.labelMedium.copy(fontFamily = JetBrainsMonoFontFamily),
                    color = cs.onSurfaceVariant
                )
            }
        }
    }
}

@Composable
private fun PermissionStatusRow(
    label: String,
    granted: Boolean,
    grantedText: String = "GRANTED",
    deniedText: String = "DENIED"
) {
    val cs = MaterialTheme.colorScheme
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 6.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(text = label, style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
        Spacer(modifier = Modifier.width(8.dp))
        StatusPill(
            text = if (granted) grantedText else deniedText,
            containerColor = if (granted) cs.primaryContainer else cs.errorContainer,
            contentColor = if (granted) cs.onPrimaryContainer else cs.onErrorContainer
        )
    }
}
