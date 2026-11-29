package com.example.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.DeleteSweep
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material.icons.filled.Terminal
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.diagnostics.DiagnosticCategory
import com.example.diagnostics.DiagnosticLogEntry
import com.example.diagnostics.DiagnosticSeverity
import com.example.ui.GatewayViewModel
import com.example.ui.components.StatusPill
import com.example.ui.components.WarningBanner
import com.example.ui.components.formatTimeOnly
import com.example.ui.theme.JetBrainsMonoFontFamily
import com.example.ui.theme.LocalGatewayColors

/**
 * Top-level real-time Diagnostics console capturing masked HTTP request/response payloads,
 * FCM wake-up & registration events, telephony callbacks, and background WorkManager lifecycle changes.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DiagnosticsScreen(
    viewModel: GatewayViewModel,
    modifier: Modifier = Modifier
) {
    val liveLogs by viewModel.diagnosticLogs.collectAsStateWithLifecycle()
    val session by viewModel.sessionStatus.collectAsStateWithLifecycle()
    val workerHealth = session.workerHealth
    val lastDeprioritizedAt = workerHealth.lastDeprioritizedAtEpochMs
    val deprioritizedRecently = lastDeprioritizedAt != null &&
        (System.currentTimeMillis() - lastDeprioritizedAt) <= 24L * 60L * 60L * 1000L

    var isPaused by rememberSaveable { mutableStateOf(false) }
    var frozenLogs by remember { mutableStateOf<List<DiagnosticLogEntry>>(emptyList()) }
    var selectedCategory by rememberSaveable { mutableStateOf("ALL") }
    var searchQuery by rememberSaveable { mutableStateOf("") }

    val sourceLogs = if (isPaused) frozenLogs else liveLogs
    val filteredLogs = remember(sourceLogs, selectedCategory, searchQuery) {
        sourceLogs.filter { entry ->
            val catMatch = selectedCategory == "ALL" || entry.category.name == selectedCategory
            val q = searchQuery.trim().lowercase()
            val textMatch = q.isEmpty() ||
                entry.title.lowercase().contains(q) ||
                entry.summary.lowercase().contains(q) ||
                (entry.payload?.lowercase()?.contains(q) == true)
            catMatch && textMatch
        }
    }

    val cs = MaterialTheme.colorScheme
    val semantic = LocalGatewayColors.current

    Column(
        modifier = modifier
            .fillMaxSize()
            .padding(horizontal = 16.dp)
            .testTag("diagnostics_screen")
    ) {
        Spacer(modifier = Modifier.height(14.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text("Real-Time Diagnostics", style = MaterialTheme.typography.headlineSmall)
                Text(
                    text = if (isPaused) "Stream Paused (${sourceLogs.size} captured)" else "Live Stream • ${liveLogs.size} events",
                    style = MaterialTheme.typography.labelSmall,
                    color = if (isPaused) semantic.warning else semantic.positive
                )
            }
            Row {
                IconButton(
                    onClick = {
                        if (!isPaused) {
                            frozenLogs = liveLogs
                            isPaused = true
                        } else {
                            isPaused = false
                        }
                    },
                    modifier = Modifier.testTag("diagnostics_pause_resume_button")
                ) {
                    Icon(
                        imageVector = if (isPaused) Icons.Default.PlayArrow else Icons.Default.Pause,
                        contentDescription = if (isPaused) "Resume live stream" else "Pause live stream"
                    )
                }
                IconButton(
                    onClick = {
                        viewModel.clearDiagnosticLogs()
                        frozenLogs = emptyList()
                    },
                    modifier = Modifier.testTag("diagnostics_clear_button")
                ) {
                    Icon(Icons.Default.DeleteSweep, contentDescription = "Clear diagnostic logs")
                }
            }
        }

        Spacer(modifier = Modifier.height(8.dp))

        // Privacy Redaction Guarantee Strip
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = MaterialTheme.shapes.small,
            color = cs.primaryContainer.copy(alpha = 0.55f)
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Icon(
                    imageVector = Icons.Default.Shield,
                    contentDescription = null,
                    tint = cs.primary,
                    modifier = Modifier.size(16.dp)
                )
                Text(
                    text = "Bearer tokens, pairing codes, FCM targets, SMS bodies & phone numbers are automatically masked.",
                    style = MaterialTheme.typography.bodySmall,
                    color = cs.onPrimaryContainer
                )
            }
        }

        if (deprioritizedRecently || workerHealth.deprioritizedCount > 0) {
            Spacer(modifier = Modifier.height(8.dp))
            WarningBanner(
                title = if (deprioritizedRecently) {
                    "FCM Deprioritized in Last 24h (${workerHealth.deprioritizedCount} total)"
                } else {
                    "Historical FCM Deprioritization (${workerHealth.deprioritizedCount} total)"
                },
                message = buildString {
                    append("Last downgraded at ${lastDeprioritizedAt?.let { formatTimeOnly(it) } ?: "unknown"} ")
                    append("(${workerHealth.lastFcmOriginalPriority ?: "HIGH"} → ${workerHealth.lastFcmDeliveredPriority ?: "NORMAL"}). ")
                    append("Ensure Notifications, Urgent Alerts, and Urgent Channel >= HIGH are enabled in Settings.")
                },
                isError = deprioritizedRecently,
                modifier = Modifier.testTag("diagnostics_fcm_deprioritized_banner")
            )
        }

        Spacer(modifier = Modifier.height(10.dp))

        OutlinedTextField(
            value = searchQuery,
            onValueChange = { searchQuery = it },
            placeholder = { Text("Filter HTTP, FCM push, telephony, workers…") },
            leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) },
            singleLine = true,
            modifier = Modifier
                .fillMaxWidth()
                .testTag("diagnostics_search_input")
        )

        Spacer(modifier = Modifier.height(8.dp))

        val categoryOptions = listOf(
            "ALL" to "All (${sourceLogs.size})",
            DiagnosticCategory.HTTP.name to "HTTP",
            DiagnosticCategory.PUSH.name to "Push / FCM",
            DiagnosticCategory.TELEPHONY.name to "Telephony",
            DiagnosticCategory.SERVICE.name to "Workers"
        )
        LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            items(categoryOptions) { (key, label) ->
                FilterChip(
                    selected = selectedCategory == key,
                    onClick = { selectedCategory = key },
                    label = { Text(label) },
                    modifier = Modifier.testTag("diagnostics_filter_$key")
                )
            }
        }

        Spacer(modifier = Modifier.height(8.dp))

        if (filteredLogs.isEmpty()) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
                verticalArrangement = Arrangement.Center,
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Icon(
                    imageVector = Icons.Default.Terminal,
                    contentDescription = null,
                    tint = cs.outline,
                    modifier = Modifier.size(48.dp)
                )
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    text = "No matching diagnostic events captured yet.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = cs.onSurfaceVariant
                )
            }
        } else {
            LazyColumn(
                modifier = Modifier.weight(1f),
                contentPadding = PaddingValues(bottom = 16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                items(filteredLogs, key = { it.id }) { entry ->
                    DiagnosticLogCard(entry = entry)
                }
            }
        }
    }
}

@Composable
private fun DiagnosticLogCard(entry: DiagnosticLogEntry) {
    val cs = MaterialTheme.colorScheme
    val semantic = LocalGatewayColors.current
    var expanded by remember(entry.id) {
        mutableStateOf(entry.payload != null && entry.category == DiagnosticCategory.HTTP)
    }

    val (catBg, catFg) = when (entry.category) {
        DiagnosticCategory.HTTP -> semantic.info.copy(alpha = 0.14f) to semantic.info
        DiagnosticCategory.PUSH -> cs.tertiaryContainer to cs.onTertiaryContainer
        DiagnosticCategory.TELEPHONY -> cs.primaryContainer to cs.onPrimaryContainer
        DiagnosticCategory.SERVICE -> cs.secondaryContainer to cs.onSecondaryContainer
    }
    val (sevBg, sevFg) = when (entry.severity) {
        DiagnosticSeverity.INFO -> cs.surfaceVariant to cs.onSurfaceVariant
        DiagnosticSeverity.WARN -> cs.tertiaryContainer to cs.onTertiaryContainer
        DiagnosticSeverity.ERROR -> cs.errorContainer to cs.onErrorContainer
    }

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(enabled = entry.payload != null) { expanded = !expanded }
            .testTag("diagnostic_log_item_${entry.category.name}"),
        shape = MaterialTheme.shapes.medium,
        colors = CardDefaults.cardColors(containerColor = cs.surface),
        border = BorderStroke(1.dp, cs.outlineVariant)
    ) {
        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    StatusPill(entry.category.label.uppercase(), catBg, catFg)
                    if (entry.severity != DiagnosticSeverity.INFO) {
                        StatusPill(entry.severity.label, sevBg, sevFg)
                    }
                }
                Text(
                    text = formatTimeOnly(entry.timestampEpochMs),
                    style = MaterialTheme.typography.labelSmall.copy(fontFamily = JetBrainsMonoFontFamily),
                    color = cs.onSurfaceVariant
                )
            }

            Text(
                text = entry.title,
                style = MaterialTheme.typography.titleSmall.copy(fontFamily = JetBrainsMonoFontFamily),
                fontWeight = FontWeight.SemiBold,
                color = cs.onSurface
            )

            Text(
                text = entry.summary,
                style = MaterialTheme.typography.bodySmall,
                color = cs.onSurfaceVariant
            )

            if (entry.payload != null && expanded) {
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = MaterialTheme.shapes.small,
                    color = cs.surfaceVariant.copy(alpha = 0.7f)
                ) {
                    Text(
                        text = entry.payload,
                        style = MaterialTheme.typography.labelSmall.copy(fontFamily = JetBrainsMonoFontFamily),
                        color = cs.onSurface,
                        modifier = Modifier.padding(10.dp)
                    )
                }
            }
        }
    }
}
