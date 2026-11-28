package com.example.ui.screens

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
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.SimCard
import androidx.compose.material.icons.filled.VerifiedUser
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.R
import com.example.domain.PhoneNormalizer
import com.example.domain.PhoneValidationResult
import com.example.domain.SafetyLimits
import com.example.domain.SmsSegmentCalculator
import com.example.ui.GatewayViewModel
import com.example.ui.components.ConfirmationDialog
import com.example.ui.components.GatewaySectionCard
import com.example.ui.components.SignalStrengthIndicator
import com.example.ui.components.SmsConfirmationDetails
import com.example.ui.components.StatusPill
import com.example.ui.components.WarningBanner
import com.example.ui.theme.JetBrainsMonoFontFamily
import java.util.Locale

@Composable
fun SimsScreen(
    viewModel: GatewayViewModel,
    onOpenMessageDetail: (String) -> Unit,
    onNavigateToSettings: () -> Unit,
    modifier: Modifier = Modifier
) {
    val settings by viewModel.settings.collectAsStateWithLifecycle()
    val telemetry by viewModel.telemetry.collectAsStateWithLifecycle()
    val simUsage by viewModel.simSegmentUsage.collectAsStateWithLifecycle()
    val manualState by viewModel.manualSmsState.collectAsStateWithLifecycle()

    val cs = MaterialTheme.colorScheme
    val selectedPrimarySim = telemetry.activeSims.firstOrNull { it.subscriptionId == settings.selectedSimSubscriptionId }
    val alternateSims = telemetry.activeSims.filter { it.subscriptionId != settings.selectedSimSubscriptionId }

    var recipientInput by rememberSaveable { mutableStateOf("") }
    var messageInput by rememberSaveable { mutableStateOf("") }
    var showConfirmDialog by rememberSaveable { mutableStateOf(false) }

    val phoneValidation = remember(recipientInput) { PhoneNormalizer.normalizeBangladeshiMobile(recipientInput) }
    val segmentEstimate = remember(messageInput) { SmsSegmentCalculator.estimate(messageInput) }
    val unitCostBdt = remember(settings.estimatedSegmentCostBdt) {
        settings.estimatedSegmentCostBdt.toDoubleOrNull()?.takeIf { it > 0.0 }
    }

    LazyColumn(
        modifier = modifier
            .fillMaxSize()
            .testTag("sims_screen"),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        item {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(stringResource(R.string.sims_title), style = MaterialTheme.typography.headlineSmall)
                Text(
                    text = stringResource(R.string.sims_subtitle),
                    style = MaterialTheme.typography.bodySmall,
                    color = cs.onSurfaceVariant
                )
            }
        }

        // 1. Primary SIM Selection
        item {
            GatewaySectionCard(
                title = "Primary Gateway SIM",
                subtitle = "Explicit subscription selection • Zero silent SIM switching",
                trailing = {
                    TextButton(onClick = { viewModel.refreshTelemetry() }) {
                        Text("Refresh")
                    }
                }
            ) {
                if (telemetry.activeSims.isEmpty()) {
                    WarningBanner(
                        title = "No Active SIM Detected",
                        message = telemetry.simDetectionLimitation ?: "Insert an active SIM and grant READ_PHONE_STATE permission."
                    )
                } else {
                    telemetry.activeSims.forEach { sim ->
                        val isPrimary = settings.selectedSimSubscriptionId == sim.subscriptionId
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            RadioButton(
                                selected = isPrimary,
                                onClick = { viewModel.selectSim(sim.subscriptionId, sim.simSlotIndex) },
                                modifier = Modifier.testTag("sims_primary_radio_${sim.simSlotIndex}")
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Icon(Icons.Default.SimCard, contentDescription = null, tint = cs.primary, modifier = Modifier.size(20.dp))
                            Spacer(modifier = Modifier.width(8.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "SIM ${sim.displaySlotNumber} — ${sim.carrierName}",
                                    style = MaterialTheme.typography.titleSmall
                                )
                                Text(
                                    text = "subId=${sim.subscriptionId} • slot=${sim.backendSimSlotIndex} • ${sim.statusDescription}",
                                    style = MaterialTheme.typography.labelSmall.copy(fontFamily = JetBrainsMonoFontFamily),
                                    color = cs.onSurfaceVariant
                                )
                            }
                            if (isPrimary) {
                                StatusPill("PRIMARY", cs.primaryContainer, cs.onPrimaryContainer)
                            }
                        }
                    }
                }
            }
        }

        // 2. Optional Separately Authorized Backup SIM
        item {
            GatewaySectionCard(
                title = "Optional Backup SIM (Pre-Begin Only)",
                subtitle = "Used ONLY before /begin if Primary SIM is unavailable. Never switches after /begin or for retries."
            ) {
                if (alternateSims.isEmpty()) {
                    Text(
                        text = "Dual-SIM hardware with a second active SIM is required to authorize a Backup SIM.",
                        style = MaterialTheme.typography.bodySmall,
                        color = cs.onSurfaceVariant
                    )
                } else {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("Authorize Backup SIM Fallback", style = MaterialTheme.typography.titleSmall)
                            Text(
                                text = "When enabled, passes the Backup SIM slot index to /begin if Primary SIM is absent.",
                                style = MaterialTheme.typography.bodySmall,
                                color = cs.onSurfaceVariant
                            )
                        }
                        Switch(
                            checked = settings.backupSimAuthorized,
                            onCheckedChange = { enabled ->
                                if (enabled) {
                                    val defaultBackup = alternateSims.firstOrNull {
                                        it.subscriptionId == settings.backupSimSubscriptionId
                                    } ?: alternateSims.first()
                                    viewModel.setBackupSim(defaultBackup.subscriptionId, defaultBackup.simSlotIndex, true)
                                } else {
                                    viewModel.setBackupSim(null, null, false)
                                }
                            },
                            modifier = Modifier.testTag("sims_backup_authorize_switch")
                        )
                    }

                    if (settings.backupSimAuthorized) {
                        Spacer(modifier = Modifier.height(8.dp))
                        alternateSims.forEach { sim ->
                            val isBackup = settings.backupSimSubscriptionId == sim.subscriptionId
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                RadioButton(
                                    selected = isBackup,
                                    onClick = { viewModel.setBackupSim(sim.subscriptionId, sim.simSlotIndex, true) },
                                    modifier = Modifier.testTag("sims_backup_radio_${sim.simSlotIndex}")
                                )
                                Spacer(modifier = Modifier.width(6.dp))
                                Column(modifier = Modifier.weight(1f)) {
                                    Text("SIM ${sim.displaySlotNumber} — ${sim.carrierName}", style = MaterialTheme.typography.titleSmall)
                                    Text(
                                        text = "subId=${sim.subscriptionId} • slot=${sim.backendSimSlotIndex}",
                                        style = MaterialTheme.typography.labelSmall.copy(fontFamily = JetBrainsMonoFontFamily),
                                        color = cs.onSurfaceVariant
                                    )
                                }
                                if (isBackup) {
                                    StatusPill("BACKUP", cs.tertiaryContainer, cs.onTertiaryContainer)
                                }
                            }
                        }
                    }
                }
            }
        }

        // 3. Live Signal Telemetry for Selected SIM
        item {
            SignalStrengthIndicator(
                telemetry = telemetry,
                selectedSim = selectedPrimarySim,
                onSelectSim = { subId, slotIdx -> viewModel.selectSim(subId, slotIdx) }
            )
        }

        // 4. Monthly Segment Usage & Estimated Bundle Spend
        item {
            GatewaySectionCard(
                title = "Monthly Real SMS Usage (UTC)",
                subtitle = if (unitCostBdt != null) {
                    "Estimated rate: BDT ${String.format(Locale.US, "%.2f", unitCostBdt)} / segment"
                } else {
                    "Configure optional BDT/segment rate in Settings to estimate spend"
                }
            ) {
                if (simUsage.isEmpty()) {
                    Text(
                        text = "No real SMS segments dispatched this month.",
                        style = MaterialTheme.typography.bodySmall,
                        color = cs.onSurfaceVariant
                    )
                } else {
                    simUsage.forEachIndexed { idx, row ->
                        if (idx > 0) HorizontalDivider(color = cs.outlineVariant)
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 8.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = row.simDisplayName ?: "SIM subId=${row.simSubscriptionId ?: "?"}",
                                    style = MaterialTheme.typography.titleSmall
                                )
                                Text(
                                    text = "${row.totalMessages} message(s) • ${row.totalSegments} segment(s)",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = cs.onSurfaceVariant
                                )
                            }
                            if (unitCostBdt != null) {
                                val totalBdt = unitCostBdt * row.totalSegments
                                Text(
                                    text = "BDT ${String.format(Locale.US, "%.2f", totalBdt)}",
                                    style = MaterialTheme.typography.labelLarge.copy(fontFamily = JetBrainsMonoFontFamily),
                                    color = cs.primary
                                )
                            }
                        }
                    }
                }
            }
        }

        // 5. Administrator-Only Manual Real SMS Verification Utility
        item {
            GatewaySectionCard(
                title = stringResource(R.string.admin_manual_sms_title),
                subtitle = stringResource(R.string.admin_manual_sms_subtitle),
                trailing = {
                    Icon(Icons.Default.VerifiedUser, contentDescription = null, tint = cs.primary)
                }
            ) {
                OutlinedTextField(
                    value = recipientInput,
                    onValueChange = {
                        recipientInput = it
                        viewModel.clearManualSmsFeedback()
                    },
                    label = { Text(stringResource(R.string.playground_recipient_label)) },
                    placeholder = { Text(stringResource(R.string.playground_recipient_hint)) },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Phone),
                    supportingText = {
                        when {
                            recipientInput.isBlank() -> Text("Bangladeshi mobile format (+8801[3-9]XXXXXXXX)")
                            phoneValidation is PhoneValidationResult.Valid -> Text(
                                "Normalized: ${phoneValidation.e164}",
                                color = cs.primary
                            )
                            phoneValidation is PhoneValidationResult.Invalid -> Text(
                                phoneValidation.reason,
                                color = cs.error
                            )
                        }
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("admin_manual_recipient_input")
                )

                Spacer(modifier = Modifier.height(10.dp))

                OutlinedTextField(
                    value = messageInput,
                    onValueChange = {
                        messageInput = it
                        viewModel.clearManualSmsFeedback()
                    },
                    label = { Text(stringResource(R.string.playground_message_label)) },
                    minLines = 3,
                    maxLines = 5,
                    supportingText = {
                        Text(
                            text = "${segmentEstimate.encoding.label} • ${segmentEstimate.characterCount} chars • ${segmentEstimate.segmentCount}/${SafetyLimits.MAX_SMS_SEGMENTS} segments",
                            color = if (segmentEstimate.exceedsSafetyLimit) cs.error else cs.onSurfaceVariant
                        )
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("admin_manual_message_input")
                )

                if (manualState.lastFeedbackError != null) {
                    Spacer(modifier = Modifier.height(8.dp))
                    WarningBanner(
                        title = "Manual SMS Blocked",
                        message = manualState.lastFeedbackError!!,
                        isError = true
                    )
                } else if (manualState.lastFeedbackSuccess != null) {
                    Spacer(modifier = Modifier.height(8.dp))
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = MaterialTheme.shapes.medium,
                        color = cs.primaryContainer,
                        contentColor = cs.onPrimaryContainer
                    ) {
                        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text(manualState.lastFeedbackSuccess!!, style = MaterialTheme.typography.bodySmall)
                            if (manualState.lastDispatchedMessageId != null) {
                                OutlinedButton(
                                    onClick = { onOpenMessageDetail(manualState.lastDispatchedMessageId!!) }
                                ) {
                                    Text("Inspect Callback Timeline")
                                }
                            }
                        }
                    }
                }

                Spacer(modifier = Modifier.height(10.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Button(
                        onClick = {
                            viewModel.requestManualSmsConfirmation(
                                recipient = recipientInput,
                                message = messageInput,
                                selectedSubscriptionId = settings.selectedSimSubscriptionId,
                                onReadyForConfirmation = { showConfirmDialog = true }
                            )
                        },
                        enabled = !manualState.isSending && recipientInput.isNotBlank() && messageInput.isNotBlank(),
                        modifier = Modifier
                            .weight(1f)
                            .testTag("admin_manual_send_button")
                    ) {
                        Icon(Icons.AutoMirrored.Filled.Send, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Review & Send Real SMS")
                    }
                    OutlinedButton(onClick = onNavigateToSettings) {
                        Text("Policy")
                    }
                }
            }
        }
    }

    if (showConfirmDialog) {
        val validPhone = phoneValidation as? PhoneValidationResult.Valid
        val chargeLabel = unitCostBdt?.let { rate ->
            "Est. BDT ${String.format(Locale.US, "%.2f", rate * segmentEstimate.segmentCount)} (${segmentEstimate.segmentCount} seg)"
        }
        ConfirmationDialog(
            details = SmsConfirmationDetails(
                recipientE164 = validPhone?.e164 ?: recipientInput,
                selectedSim = selectedPrimarySim,
                segmentCount = segmentEstimate.segmentCount.coerceAtLeast(1),
                encodingLabel = segmentEstimate.encoding.label,
                messagePreview = messageInput,
                estimatedChargeLabel = chargeLabel,
                dailyCapSummary = null
            ),
            isSubmitting = manualState.isSending,
            onConfirm = {
                showConfirmDialog = false
                viewModel.sendAdminManualSms(
                    recipient = recipientInput,
                    message = messageInput,
                    selectedSubscriptionId = settings.selectedSimSubscriptionId,
                    explicitUserConfirmedReal = true,
                    explicitRecipientAuthorized = true
                )
            },
            onDismiss = {
                showConfirmDialog = false
                viewModel.onManualSmsConfirmationCancelled()
            }
        )
    }
}
