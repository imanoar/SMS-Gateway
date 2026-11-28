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
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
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
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.R
import com.example.data.local.MessageRecordEntity
import com.example.domain.DeliveryConfirmationStatus
import com.example.domain.MessageSource
import com.example.domain.MessageStatus
import com.example.ui.GatewayViewModel
import com.example.ui.components.MessageStatusBadge
import com.example.ui.components.StatusPill
import com.example.ui.components.formatDateTime
import com.example.ui.theme.JetBrainsMonoFontFamily

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HistoryScreen(
    viewModel: GatewayViewModel,
    onOpenMessageDetail: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    val remoteMessages by viewModel.remoteMessages.collectAsStateWithLifecycle()
    val localMessages by viewModel.localMessages.collectAsStateWithLifecycle()

    // Production V2 defaults to Remote Gateway Jobs; Admin Manual SMS utility stays cleanly separated
    var selectedTab by rememberSaveable { mutableStateOf(MessageSource.REMOTE) }
    var searchQuery by rememberSaveable { mutableStateOf("") }
    var selectedFilter by rememberSaveable { mutableStateOf("ALL") }

    val activeList = if (selectedTab == MessageSource.REMOTE) remoteMessages else localMessages
    val filteredList = remember(activeList, searchQuery, selectedFilter) {
        activeList.filter { record ->
            val matchesFilter = when (selectedFilter) {
                "ALL" -> true
                "PENDING" -> record.status in setOf("queued", "claimed", "submitting")
                "FAILED" -> record.status in setOf("failed", "expired", "cancelled")
                else -> record.status.equals(selectedFilter, ignoreCase = true)
            }
            val q = searchQuery.trim().lowercase()
            val matchesSearch = q.isEmpty() ||
                record.id.lowercase().contains(q) ||
                record.maskedRecipient.lowercase().contains(q) ||
                (record.errorCode?.lowercase()?.contains(q) == true) ||
                record.status.lowercase().contains(q)
            matchesFilter && matchesSearch
        }
    }

    val cs = MaterialTheme.colorScheme
    val filters = listOf("ALL", "PENDING", "SENT", "DELIVERED", "FAILED", "UNKNOWN")

    Column(
        modifier = modifier
            .fillMaxSize()
            .padding(horizontal = 16.dp)
            .testTag("history_screen")
    ) {
        Spacer(modifier = Modifier.height(16.dp))
        Text(
            text = stringResource(R.string.history_title),
            style = MaterialTheme.typography.headlineSmall
        )
        Text(
            text = "Production remote gateway jobs separated from admin manual SMS • Recipients masked",
            style = MaterialTheme.typography.bodySmall,
            color = cs.onSurfaceVariant
        )
        Spacer(modifier = Modifier.height(12.dp))

        SingleChoiceSegmentedButtonRow(
            modifier = Modifier
                .fillMaxWidth()
                .testTag("history_source_tabs")
        ) {
            SegmentedButton(
                selected = selectedTab == MessageSource.REMOTE,
                onClick = { selectedTab = MessageSource.REMOTE },
                shape = SegmentedButtonDefaults.itemShape(0, 2),
                modifier = Modifier.testTag("history_tab_remote")
            ) {
                Text("${stringResource(R.string.history_tab_remote)} (${remoteMessages.size})")
            }
            SegmentedButton(
                selected = selectedTab == MessageSource.LOCAL,
                onClick = { selectedTab = MessageSource.LOCAL },
                shape = SegmentedButtonDefaults.itemShape(1, 2),
                modifier = Modifier.testTag("history_tab_local")
            ) {
                Text("${stringResource(R.string.history_tab_local)} (${localMessages.size})")
            }
        }

        Spacer(modifier = Modifier.height(10.dp))

        OutlinedTextField(
            value = searchQuery,
            onValueChange = { searchQuery = it },
            placeholder = { Text(stringResource(R.string.history_search_hint)) },
            leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) },
            singleLine = true,
            modifier = Modifier
                .fillMaxWidth()
                .testTag("history_search_input")
        )

        Spacer(modifier = Modifier.height(8.dp))

        LazyRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            items(filters) { filter ->
                FilterChip(
                    selected = selectedFilter == filter,
                    onClick = { selectedFilter = filter },
                    label = { Text(filter) },
                    modifier = Modifier.testTag("history_filter_$filter")
                )
            }
        }

        Spacer(modifier = Modifier.height(8.dp))

        if (filteredList.isEmpty()) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
                verticalArrangement = Arrangement.Center,
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Icon(
                    imageVector = Icons.Default.History,
                    contentDescription = null,
                    tint = cs.outline,
                    modifier = Modifier.size(48.dp)
                )
                Spacer(modifier = Modifier.height(10.dp))
                Text(
                    text = if (selectedTab == MessageSource.REMOTE) {
                        stringResource(R.string.history_empty_remote)
                    } else {
                        stringResource(R.string.history_empty_local)
                    },
                    style = MaterialTheme.typography.bodyMedium,
                    color = cs.onSurfaceVariant
                )
            }
        } else {
            LazyColumn(
                modifier = Modifier.weight(1f),
                contentPadding = PaddingValues(bottom = 16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                items(filteredList, key = { it.id }) { record ->
                    MessageHistoryCard(
                        record = record,
                        onClick = { onOpenMessageDetail(record.id) }
                    )
                }
            }
        }
    }
}

@Composable
private fun MessageHistoryCard(
    record: MessageRecordEntity,
    onClick: () -> Unit
) {
    val cs = MaterialTheme.colorScheme
    val status = MessageStatus.fromWire(record.status)
    val delivery = DeliveryConfirmationStatus.fromName(record.deliveryConfirmationStatus)

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .testTag("history_item_${record.id}"),
        shape = MaterialTheme.shapes.medium,
        colors = CardDefaults.cardColors(containerColor = cs.surface),
        border = BorderStroke(1.dp, cs.outlineVariant)
    ) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = record.maskedRecipient,
                    style = MaterialTheme.typography.titleMedium.copy(fontFamily = JetBrainsMonoFontFamily),
                    color = cs.onSurface
                )
                MessageStatusBadge(status)
            }

            Row(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                StatusPill(
                    text = "${record.segmentCount} SEG",
                    containerColor = cs.surfaceVariant,
                    contentColor = cs.onSurfaceVariant
                )
                if (record.simDisplayName != null) {
                    Text(
                        text = record.simDisplayName,
                        style = MaterialTheme.typography.bodySmall,
                        color = cs.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = "ID ${record.id.take(10)}…",
                    style = MaterialTheme.typography.labelSmall.copy(fontFamily = JetBrainsMonoFontFamily),
                    color = cs.onSurfaceVariant
                )
                Text(
                    text = formatDateTime(record.createdAtEpochMs),
                    style = MaterialTheme.typography.labelSmall.copy(fontFamily = JetBrainsMonoFontFamily),
                    color = cs.onSurfaceVariant
                )
            }

            if (record.errorCode != null) {
                Text(
                    text = "Error: ${record.errorCode}",
                    style = MaterialTheme.typography.labelMedium,
                    color = cs.error
                )
            } else if (status == MessageStatus.SENT || status == MessageStatus.DELIVERED) {
                Text(
                    text = delivery.label,
                    style = MaterialTheme.typography.bodySmall,
                    color = cs.onSurfaceVariant
                )
            }
        }
    }
}
