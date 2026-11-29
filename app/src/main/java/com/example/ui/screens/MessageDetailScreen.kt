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
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.CloudUpload
import androidx.compose.material.icons.filled.Timeline
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.domain.DeliveryConfirmationStatus
import com.example.domain.MessageStatus
import com.example.ui.GatewayViewModel
import com.example.ui.components.GatewaySectionCard
import com.example.ui.components.MessageStatusBadge
import com.example.ui.components.StatusPill
import com.example.ui.components.WarningBanner
import com.example.ui.components.formatDateTime
import com.example.ui.theme.JetBrainsMonoFontFamily
import com.example.ui.theme.LocalGatewayColors

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MessageDetailScreen(
    messageId: String,
    viewModel: GatewayViewModel,
    onBack: () -> Unit,
    modifier: Modifier = Modifier
) {
    val messageFlow = remember(messageId) { viewModel.observeMessage(messageId) }
    val segmentsFlow = remember(messageId) { viewModel.observeSegments(messageId) }
    val timelineFlow = remember(messageId) { viewModel.observeTimeline(messageId) }
    val remoteEventsFlow = remember(messageId) { viewModel.observeRemoteEvents(messageId) }

    val record by messageFlow.collectAsStateWithLifecycle(initialValue = null)
    val segments by segmentsFlow.collectAsStateWithLifecycle(initialValue = emptyList())
    val timeline by timelineFlow.collectAsStateWithLifecycle(initialValue = emptyList())
    val remoteEvents by remoteEventsFlow.collectAsStateWithLifecycle(initialValue = emptyList())

    val cs = MaterialTheme.colorScheme
    val semantic = LocalGatewayColors.current

    Scaffold(
        modifier = modifier
            .fillMaxSize()
            .testTag("message_detail_screen"),
        topBar = {
            TopAppBar(
                title = { Text("Message Details") },
                navigationIcon = {
                    IconButton(onClick = onBack, modifier = Modifier.testTag("detail_back_button")) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                    }
                }
            )
        }
    ) { innerPadding ->
        val msg = record
        if (msg == null) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding)
                    .padding(24.dp),
                verticalArrangement = Arrangement.Center,
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Text("Message record not found.", color = cs.onSurfaceVariant)
            }
        } else {
            val status = MessageStatus.fromWire(msg.status)
            val delivery = DeliveryConfirmationStatus.fromName(msg.deliveryConfirmationStatus)
            LazyColumn(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding),
                contentPadding = PaddingValues(16.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                item {
                    GatewaySectionCard(
                        title = msg.maskedRecipient,
                        subtitle = "${msg.source.uppercase()} • ${msg.mode.uppercase()} • ${msg.encoding}",
                        trailing = { MessageStatusBadge(status) }
                    ) {
                        Text(
                            text = buildString {
                                append("Message ID   : ${msg.id}\n")
                                if (msg.attemptId != null) append("Attempt ID   : ${msg.attemptId}\n")
                                append("Selected SIM : ${msg.simDisplayName ?: "None"}\n")
                                append("Segments     : ${msg.segmentCount} (sent=${msg.sentParts}, deliv=${msg.deliveredParts}, fail=${msg.failedParts})\n")
                                append("Intent Marker: ${if (msg.dispatchIntentCommitted) "COMMITTED (No Auto-Resend)" else "Not Committed"}\n")
                                append("Created At   : ${formatDateTime(msg.createdAtEpochMs)}\n")
                                append("Sent At      : ${formatDateTime(msg.sentAtEpochMs)}\n")
                                append("Delivered At : ${formatDateTime(msg.deliveredAtEpochMs)}\n")
                                append("Delivery Info: ${delivery.label}")
                            },
                            style = MaterialTheme.typography.labelMedium.copy(fontFamily = JetBrainsMonoFontFamily),
                            color = cs.onSurfaceVariant
                        )

                        if (msg.errorCode != null || msg.errorMessage != null) {
                            Spacer(modifier = Modifier.height(10.dp))
                            WarningBanner(
                                title = msg.errorCode ?: "Error",
                                message = msg.errorMessage ?: "Dispatch error recorded.",
                                isError = true
                            )
                        }
                    }
                }

                // Per-Segment Outcomes
                if (segments.isNotEmpty()) {
                    item {
                        GatewaySectionCard(
                            title = "Per-Segment Callback Evidence",
                            subtitle = "Tracked via native SmsManager PendingIntent callbacks"
                        ) {
                            segments.forEachIndexed { idx, seg ->
                                if (idx > 0) HorizontalDivider(color = cs.outlineVariant)
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(vertical = 8.dp),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        text = "Segment ${seg.partIndex + 1}/${msg.segmentCount}",
                                        style = MaterialTheme.typography.titleSmall
                                    )
                                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                        val sentText = when (seg.sentSuccess) {
                                            true -> "SENT OK"
                                            false -> "SEND FAIL (${seg.sentResultCode})"
                                            null -> "SENT PENDING"
                                        }
                                        StatusPill(
                                            text = sentText,
                                            containerColor = when (seg.sentSuccess) {
                                                true -> cs.primaryContainer
                                                false -> cs.errorContainer
                                                null -> cs.surfaceVariant
                                            },
                                            contentColor = when (seg.sentSuccess) {
                                                true -> cs.onPrimaryContainer
                                                false -> cs.onErrorContainer
                                                null -> cs.onSurfaceVariant
                                            }
                                        )
                                        val delivText = when (seg.deliveredSuccess) {
                                            true -> "DELIVERED"
                                            false -> "NO RECEIPT"
                                            null -> "DELIV N/A"
                                        }
                                        StatusPill(
                                            text = delivText,
                                            containerColor = if (seg.deliveredSuccess == true) {
                                                semantic.positive.copy(alpha = 0.16f)
                                            } else {
                                                cs.surfaceVariant
                                            },
                                            contentColor = if (seg.deliveredSuccess == true) {
                                                semantic.positive
                                            } else {
                                                cs.onSurfaceVariant
                                            }
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                // Remote Event Upload Queue (Idempotent eventId tracking)
                if (remoteEvents.isNotEmpty()) {
                    item {
                        GatewaySectionCard(
                            title = "Backend Event Uploads",
                            subtitle = "Retried with identical eventId — never triggers SMS resend",
                            trailing = {
                                if (remoteEvents.any { !it.uploaded }) {
                                    OutlinedButton(
                                        onClick = { viewModel.retryPendingEventUploads() },
                                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
                                    ) {
                                        Icon(Icons.Default.CloudUpload, contentDescription = null, modifier = Modifier.size(16.dp))
                                        Spacer(modifier = Modifier.width(4.dp))
                                        Text("Retry")
                                    }
                                }
                            }
                        ) {
                            remoteEvents.forEachIndexed { idx, ev ->
                                if (idx > 0) HorizontalDivider(color = cs.outlineVariant)
                                Column(modifier = Modifier.padding(vertical = 8.dp)) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Text(
                                            text = "Event ${ev.eventId.take(10)} • ${ev.status.uppercase()}",
                                            style = MaterialTheme.typography.labelMedium.copy(fontFamily = JetBrainsMonoFontFamily)
                                        )
                                        val isRejected = ev.uploaded && ev.lastError != null
                                        StatusPill(
                                            text = when {
                                                isRejected -> "REJECTED"
                                                ev.uploaded -> "UPLOADED"
                                                else -> "PENDING (${ev.retryCount} retries)"
                                            },
                                            containerColor = when {
                                                isRejected -> cs.errorContainer
                                                ev.uploaded -> cs.primaryContainer
                                                else -> cs.tertiaryContainer
                                            },
                                            contentColor = when {
                                                isRejected -> cs.onErrorContainer
                                                ev.uploaded -> cs.onPrimaryContainer
                                                else -> cs.onTertiaryContainer
                                            }
                                        )
                                    }
                                    if (ev.lastError != null) {
                                        Text(
                                            text = "Last error: ${ev.lastError}",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = cs.error
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                // Chronological Event Timeline
                item {
                    GatewaySectionCard(
                        title = "Chronological Timeline",
                        subtitle = "${timeline.size} recorded state transitions",
                        trailing = { Icon(Icons.Default.Timeline, contentDescription = null, tint = cs.primary) }
                    ) {
                        timeline.forEachIndexed { idx, ev ->
                            if (idx > 0) HorizontalDivider(color = cs.outlineVariant)
                            Column(modifier = Modifier.padding(vertical = 8.dp)) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween
                                ) {
                                    Text(
                                        text = ev.title,
                                        style = MaterialTheme.typography.titleSmall,
                                        modifier = Modifier.weight(1f)
                                    )
                                    Text(
                                        text = formatDateTime(ev.timestampEpochMs),
                                        style = MaterialTheme.typography.labelSmall.copy(fontFamily = JetBrainsMonoFontFamily),
                                        color = cs.onSurfaceVariant
                                    )
                                }
                                Spacer(modifier = Modifier.height(2.dp))
                                Text(
                                    text = ev.detail,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = cs.onSurfaceVariant
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}
