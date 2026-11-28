package com.example.ui.screens

import android.Manifest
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
import com.example.R
import com.example.domain.LocalRecipientPolicy
import com.example.domain.PhoneNormalizer
import com.example.domain.PushTargetType
import com.example.domain.SafetyLimits
import com.example.domain.ThemePreference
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

        // 2. Permissions & Dedicated Device Readiness
        item {
            GatewaySectionCard(
                title = "Permissions & Dedicated Device Readiness",
                subtitle = "Least-privilege permissions + battery optimization check"
            ) {
                PermissionStatusRow("SEND_SMS (Carrier SMS dispatch)", telemetry.smsPermissionGranted)
                HorizontalDivider(color = cs.outlineVariant)
                PermissionStatusRow("READ_PHONE_STATE (Dual-SIM & RF signal)", telemetry.phoneStatePermissionGranted)
                HorizontalDivider(color = cs.outlineVariant)
                PermissionStatusRow("POST_NOTIFICATIONS (Operational alerts)", telemetry.notificationPermissionGranted)
                HorizontalDivider(color = cs.outlineVariant)
                PermissionStatusRow("Battery Optimization Unrestricted", telemetry.isBatteryOptimizationIgnored)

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
                        try {
                            context.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
                        } catch (_: Exception) {
                            val fallback = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                                data = Uri.fromParts("package", context.packageName, null)
                            }
                            context.startActivity(fallback)
                        }
                    },
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Icon(Icons.Default.BatteryAlert, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("Open Battery Optimization Settings")
                }

                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    text = "Operational note: Keep the dedicated gateway phone powered on, unlocked at least once after reboot (for Android Keystore/DataStore Direct Boot unlock), and do not Force Stop the app.",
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
                        append("Version       : ${SafetyLimits.APP_VERSION} (versionCode ${SafetyLimits.APP_VERSION_CODE})\n")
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
private fun PermissionStatusRow(label: String, granted: Boolean) {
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
            text = if (granted) "GRANTED" else "DENIED",
            containerColor = if (granted) cs.primaryContainer else cs.errorContainer,
            contentColor = if (granted) cs.onPrimaryContainer else cs.onErrorContainer
        )
    }
}
