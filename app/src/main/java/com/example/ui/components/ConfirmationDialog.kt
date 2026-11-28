package com.example.ui.components

import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Phone
import androidx.compose.material.icons.filled.SimCard
import androidx.compose.material.icons.filled.Sms
import androidx.compose.material.icons.filled.VerifiedUser
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.domain.SimSlotInfo
import com.example.ui.theme.JetBrainsMonoFontFamily

/**
 * Immutable summary passed to [ConfirmationDialog] before invoking Android [android.telephony.SmsManager].
 */
@Immutable
data class SmsConfirmationDetails(
    val recipientE164: String,
    val selectedSim: SimSlotInfo?,
    val segmentCount: Int,
    val encodingLabel: String,
    val messagePreview: String,
    val estimatedChargeLabel: String? = null,
    val dailyCapSummary: String? = null
)

/**
 * Reusable Material 3 SMS authorization dialog for the SMS Playground.
 *
 * Displays the normalized recipient number, selected SIM details (slot, carrier, Android subId,
 * backend zero-based slot index), segment count/encoding, optional carrier charge, and message
 * preview. The confirm action remains disabled until the administrator explicitly checks the
 * manual authorization consent box, preventing accidental or unconfirmed [android.telephony.SmsManager]
 * invocations.
 */
@Composable
fun ConfirmationDialog(
    details: SmsConfirmationDetails,
    isSubmitting: Boolean,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    title: String = stringResource(R.string.playground_confirm_real_title),
    description: String = stringResource(R.string.playground_confirm_real_body),
    authorizationPrompt: String = stringResource(R.string.playground_confirm_auth_checkbox),
    confirmButtonLabel: String = stringResource(R.string.action_confirm_send),
    dismissButtonLabel: String = stringResource(R.string.action_cancel)
) {
    // Always require fresh explicit manual authorization whenever recipient, SIM, or message changes.
    var isAuthorized by remember(details) { mutableStateOf(false) }

    val cs = MaterialTheme.colorScheme
    val consentContainerColor by animateColorAsState(
        targetValue = if (isAuthorized) cs.primaryContainer.copy(alpha = 0.55f) else cs.surfaceVariant.copy(alpha = 0.45f),
        label = "consent_container_color"
    )
    val consentBorderColor by animateColorAsState(
        targetValue = if (isAuthorized) cs.primary else cs.outlineVariant,
        label = "consent_border_color"
    )

    val simSummary = details.selectedSim?.let { sim ->
        "SIM ${sim.displaySlotNumber} • ${sim.carrierName} (subId=${sim.subscriptionId}, slot=${sim.backendSimSlotIndex})"
    } ?: "No active SIM selected"

    val canConfirm = isAuthorized && !isSubmitting && details.selectedSim != null

    AlertDialog(
        modifier = modifier.testTag("sms_confirmation_dialog"),
        onDismissRequest = onDismiss,
        icon = {
            Surface(
                shape = MaterialTheme.shapes.medium,
                color = cs.errorContainer,
                contentColor = cs.onErrorContainer
            ) {
                Icon(
                    imageVector = Icons.Default.VerifiedUser,
                    contentDescription = "Manual SMS authorization required",
                    modifier = Modifier
                        .padding(10.dp)
                        .size(24.dp)
                )
            }
        },
        title = {
            Text(
                text = title,
                style = MaterialTheme.typography.titleLarge
            )
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text(
                    text = description,
                    style = MaterialTheme.typography.bodySmall,
                    color = cs.onSurfaceVariant
                )

                // Structured dispatch review summary
                Surface(
                    shape = MaterialTheme.shapes.medium,
                    color = cs.surfaceVariant.copy(alpha = 0.6f),
                    border = BorderStroke(1.dp, cs.outlineVariant),
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("confirm_details_card")
                ) {
                    Column(
                        modifier = Modifier.padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        ConfirmationDetailRow(
                            icon = Icons.Default.Phone,
                            label = "Recipient",
                            value = details.recipientE164,
                            valueTestTag = "confirm_recipient_value"
                        )
                        ConfirmationDetailRow(
                            icon = Icons.Default.SimCard,
                            label = "Selected SIM",
                            value = simSummary,
                            valueTestTag = "confirm_sim_value"
                        )
                        ConfirmationDetailRow(
                            icon = Icons.Default.Sms,
                            label = "Segments",
                            value = "${details.segmentCount} segment(s) • ${details.encodingLabel}",
                            valueTestTag = "confirm_segments_value"
                        )

                        HorizontalDivider(color = cs.outlineVariant)

                        Text(
                            text = "Charge: ${details.estimatedChargeLabel ?: "Standard carrier SMS charges may apply"}",
                            style = MaterialTheme.typography.labelSmall.copy(fontFamily = JetBrainsMonoFontFamily),
                            color = cs.onSurfaceVariant,
                            modifier = Modifier.testTag("confirm_charge_value")
                        )

                        if (details.dailyCapSummary != null) {
                            Text(
                                text = "Daily cap: ${details.dailyCapSummary}",
                                style = MaterialTheme.typography.labelSmall.copy(fontFamily = JetBrainsMonoFontFamily),
                                color = cs.onSurfaceVariant,
                                modifier = Modifier.testTag("confirm_daily_cap_value")
                            )
                        }

                        HorizontalDivider(color = cs.outlineVariant)

                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(max = 110.dp)
                                .verticalScroll(rememberScrollState())
                        ) {
                            Text(
                                text = details.messagePreview,
                                style = MaterialTheme.typography.bodySmall,
                                color = cs.onSurface,
                                modifier = Modifier.testTag("confirm_message_preview")
                            )
                        }
                    }
                }

                // Explicit manual authorization toggle
                Surface(
                    shape = MaterialTheme.shapes.medium,
                    color = consentContainerColor,
                    border = BorderStroke(1.dp, consentBorderColor),
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable(
                            role = Role.Checkbox,
                            onClick = { isAuthorized = !isAuthorized }
                        )
                        .testTag("confirm_auth_checkbox_row")
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 8.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Checkbox(
                            checked = isAuthorized,
                            onCheckedChange = { isAuthorized = it },
                            modifier = Modifier
                                .minimumInteractiveComponentSize()
                                .testTag("confirm_auth_checkbox")
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(
                            text = authorizationPrompt,
                            style = MaterialTheme.typography.bodySmall,
                            fontWeight = FontWeight.Medium,
                            color = cs.onSurface
                        )
                    }
                }
            }
        },
        confirmButton = {
            Button(
                onClick = onConfirm,
                enabled = canConfirm,
                colors = ButtonDefaults.buttonColors(
                    containerColor = cs.error,
                    contentColor = cs.onError
                ),
                modifier = Modifier
                    .minimumInteractiveComponentSize()
                    .testTag("confirm_real_sms_button")
            ) {
                Text(confirmButtonLabel)
            }
        },
        dismissButton = {
            TextButton(
                onClick = onDismiss,
                modifier = Modifier
                    .minimumInteractiveComponentSize()
                    .testTag("cancel_real_sms_button")
            ) {
                Text(dismissButtonLabel)
            }
        }
    )
}

@Composable
private fun ConfirmationDetailRow(
    icon: ImageVector,
    label: String,
    value: String,
    valueTestTag: String
) {
    val cs = MaterialTheme.colorScheme
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.Top,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = cs.primary,
            modifier = Modifier
                .padding(top = 2.dp)
                .size(16.dp)
        )
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall,
                color = cs.onSurfaceVariant
            )
            Text(
                text = value,
                style = MaterialTheme.typography.labelMedium.copy(fontFamily = JetBrainsMonoFontFamily),
                fontWeight = FontWeight.Medium,
                color = cs.onSurface,
                modifier = Modifier.testTag(valueTestTag)
            )
        }
    }
}
