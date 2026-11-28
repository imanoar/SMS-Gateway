package com.example.ui.components

import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.SignalCellular4Bar
import androidx.compose.material.icons.filled.SignalCellularConnectedNoInternet0Bar
import androidx.compose.material.icons.filled.SimCard
import androidx.compose.material.icons.filled.WarningAmber
import androidx.compose.material.icons.filled.Wifi
import androidx.compose.material.icons.filled.WifiOff
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.domain.DeviceTelemetry
import com.example.domain.MobileDataState
import com.example.domain.SimSlotInfo
import com.example.ui.theme.JetBrainsMonoFontFamily
import com.example.ui.theme.LocalGatewayColors

enum class ConnectivityBadgeState {
    OFFLINE,
    UNSTABLE,
    STABLE
}

/**
 * Classifies live device telemetry into a clear visual badge state so unstable data connections
 * and offline conditions are surfaced immediately on the Dashboard.
 */
fun resolveConnectivityBadgeState(telemetry: DeviceTelemetry): ConnectivityBadgeState {
    return when {
        telemetry.airplaneModeOn || !telemetry.internetConnected -> ConnectivityBadgeState.OFFLINE
        telemetry.networkUnstableWarning != null -> ConnectivityBadgeState.UNSTABLE
        telemetry.networkType == "cellular" && telemetry.mobileDataState.isUnstable -> ConnectivityBadgeState.UNSTABLE
        else -> ConnectivityBadgeState.STABLE
    }
}

/**
 * Visual network connectivity status badge that explicitly flags offline or unstable data
 * connections using semantic M3 colors and icons.
 */
@Composable
fun NetworkConnectivityStatusBadge(
    telemetry: DeviceTelemetry,
    modifier: Modifier = Modifier
) {
    val cs = MaterialTheme.colorScheme
    val semantic = LocalGatewayColors.current
    val badgeState = resolveConnectivityBadgeState(telemetry)

    val targetContainer = when (badgeState) {
        ConnectivityBadgeState.OFFLINE -> cs.errorContainer
        ConnectivityBadgeState.UNSTABLE -> cs.tertiaryContainer
        ConnectivityBadgeState.STABLE -> cs.primaryContainer
    }
    val targetContent = when (badgeState) {
        ConnectivityBadgeState.OFFLINE -> cs.onErrorContainer
        ConnectivityBadgeState.UNSTABLE -> cs.onTertiaryContainer
        ConnectivityBadgeState.STABLE -> cs.onPrimaryContainer
    }
    val containerColor by animateColorAsState(targetValue = targetContainer, label = "net_badge_bg")
    val contentColor by animateColorAsState(targetValue = targetContent, label = "net_badge_fg")

    val icon = when (badgeState) {
        ConnectivityBadgeState.OFFLINE ->
            if (telemetry.airplaneModeOn) Icons.Default.SignalCellularConnectedNoInternet0Bar else Icons.Default.WifiOff
        ConnectivityBadgeState.UNSTABLE -> Icons.Default.WarningAmber
        ConnectivityBadgeState.STABLE ->
            if (telemetry.networkType == "wifi") Icons.Default.Wifi else Icons.Default.SignalCellular4Bar
    }

    val label = when (badgeState) {
        ConnectivityBadgeState.OFFLINE ->
            if (telemetry.airplaneModeOn) "RADIO OFF" else "OFFLINE"
        ConnectivityBadgeState.UNSTABLE -> "UNSTABLE DATA"
        ConnectivityBadgeState.STABLE ->
            "STABLE • ${telemetry.networkType.uppercase()}"
    }

    val a11yDescription = when (badgeState) {
        ConnectivityBadgeState.OFFLINE -> "Network connectivity offline"
        ConnectivityBadgeState.UNSTABLE -> "Network connectivity unstable: ${telemetry.networkUnstableWarning ?: telemetry.mobileDataState.label}"
        ConnectivityBadgeState.STABLE -> "Network connectivity stable via ${telemetry.networkType}"
    }

    Surface(
        modifier = modifier.semantics { contentDescription = a11yDescription },
        shape = RoundedCornerShape(999.dp),
        color = containerColor,
        contentColor = contentColor,
        border = BorderStroke(
            width = 1.dp,
            color = when (badgeState) {
                ConnectivityBadgeState.OFFLINE -> cs.error.copy(alpha = 0.35f)
                ConnectivityBadgeState.UNSTABLE -> semantic.warning.copy(alpha = 0.45f)
                ConnectivityBadgeState.STABLE -> cs.primary.copy(alpha = 0.25f)
            }
        )
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp)
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                modifier = Modifier.size(14.dp)
            )
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

/**
 * Dashboard signal strength indicator card that displays live dBm/ASU readings queried from
 * Android [android.telephony.TelephonyManager] for the selected SIM subscription alongside the
 * visual [NetworkConnectivityStatusBadge].
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SignalStrengthIndicator(
    telemetry: DeviceTelemetry,
    selectedSim: SimSlotInfo?,
    onSelectSim: (subscriptionId: Int, slotIndex: Int) -> Unit,
    modifier: Modifier = Modifier
) {
    val cs = MaterialTheme.colorScheme
    val semantic = LocalGatewayColors.current
    val sig = telemetry.signalStrength
    val dataState = telemetry.mobileDataState
    val badgeState = resolveConnectivityBadgeState(telemetry)

    val subtitle = buildString {
        val label = sig.forSimLabel ?: selectedSim?.let { "SIM ${it.displaySlotNumber} • ${it.carrierName}" }
        val subId = sig.forSubscriptionId ?: selectedSim?.subscriptionId
        append(
            if (label != null && subId != null) {
                "$label (subId=$subId)"
            } else {
                "Default Telephony Subscription"
            }
        )
        append(" • Advisory RF telemetry")
    }

    GatewaySectionCard(
        modifier = modifier.testTag("signal_strength_indicator_card"),
        title = "Signal & Connectivity",
        subtitle = subtitle,
        trailing = {
            NetworkConnectivityStatusBadge(
                telemetry = telemetry,
                modifier = Modifier.testTag("network_stability_badge")
            )
        }
    ) {
        // Optional dual-SIM quick selector so admin can inspect per-SIM TelephonyManager dBm/ASU directly
        if (telemetry.activeSims.size > 1) {
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                telemetry.activeSims.forEach { sim ->
                    FilterChip(
                        selected = selectedSim?.subscriptionId == sim.subscriptionId,
                        onClick = { onSelectSim(sim.subscriptionId, sim.simSlotIndex) },
                        label = {
                            Text(
                                text = "SIM ${sim.displaySlotNumber} • ${sim.carrierName}",
                                style = MaterialTheme.typography.labelMedium
                            )
                        },
                        leadingIcon = {
                            Icon(
                                imageVector = Icons.Default.SimCard,
                                contentDescription = null,
                                modifier = Modifier.size(15.dp)
                            )
                        },
                        modifier = Modifier.testTag("dashboard_sim_chip_${sim.simSlotIndex}")
                    )
                }
            }
            Spacer(modifier = Modifier.height(10.dp))
        }

        // Graphical 4-bar RF icon + dBm & ASU metric tiles
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .testTag("signal_strength_card_content"),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Surface(
                shape = MaterialTheme.shapes.medium,
                color = when {
                    sig.level >= 3 -> cs.primaryContainer.copy(alpha = 0.5f)
                    sig.level == 2 -> cs.tertiaryContainer.copy(alpha = 0.55f)
                    else -> cs.surfaceVariant.copy(alpha = 0.7f)
                },
                border = BorderStroke(1.dp, cs.outlineVariant)
            ) {
                Box(
                    modifier = Modifier.padding(14.dp),
                    contentAlignment = Alignment.Center
                ) {
                    SignalStrengthGraphicIcon(
                        signal = sig,
                        iconSize = 38.dp,
                        modifier = Modifier.testTag("signal_strength_graphic_icon")
                    )
                }
            }

            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        text = sig.qualityLabel,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = cs.onSurface
                    )
                    Text(
                        text = "${sig.level}/4 bars",
                        style = MaterialTheme.typography.labelMedium,
                        color = cs.onSurfaceVariant
                    )
                }

                // High-contrast dBm & ASU readout pills
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("signal_dbm_asu_text"),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    SignalReadingChip(
                        label = "dBm",
                        value = sig.dbm?.let { "$it dBm" } ?: "N/A",
                        modifier = Modifier
                            .weight(1f)
                            .testTag("signal_dbm_value")
                    )
                    SignalReadingChip(
                        label = "ASU",
                        value = sig.asu?.let { "$it ASU" } ?: "N/A",
                        modifier = Modifier
                            .weight(1f)
                            .testTag("signal_asu_value")
                    )
                }
            }
        }

        Spacer(modifier = Modifier.height(10.dp))

        // Mobile data & active transport status strip
        Surface(
            shape = MaterialTheme.shapes.small,
            color = cs.surfaceVariant.copy(alpha = 0.45f),
            modifier = Modifier.fillMaxWidth()
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 10.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.weight(1f)
                ) {
                    val dotColor = when (dataState) {
                        MobileDataState.CONNECTED -> semantic.positive
                        MobileDataState.CONNECTING, MobileDataState.SUSPENDED -> semantic.warning
                        MobileDataState.DISCONNECTED, MobileDataState.UNAVAILABLE -> cs.error
                    }
                    Box(
                        modifier = Modifier
                            .size(8.dp)
                            .clip(CircleShape)
                            .background(dotColor)
                    )
                    Text(
                        text = dataState.label,
                        style = MaterialTheme.typography.bodySmall,
                        fontWeight = FontWeight.Medium,
                        color = cs.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.testTag("mobile_data_state_text")
                    )
                }
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = if (telemetry.internetConnected) {
                        "Transport: ${telemetry.networkType.uppercase()}"
                    } else {
                        "Transport: OFFLINE"
                    },
                    style = MaterialTheme.typography.labelSmall.copy(fontFamily = JetBrainsMonoFontFamily),
                    color = if (badgeState == ConnectivityBadgeState.STABLE) cs.primary else semantic.warning
                )
            }
        }

        Spacer(modifier = Modifier.height(8.dp))
        Text(
            text = "Signal reading is advisory only and is never treated as proof that SMS sending will succeed or fail.",
            style = MaterialTheme.typography.bodySmall,
            color = cs.onSurfaceVariant
        )

        if (telemetry.networkUnstableWarning != null) {
            Spacer(modifier = Modifier.height(10.dp))
            WarningBanner(
                title = if (badgeState == ConnectivityBadgeState.OFFLINE) {
                    "Connection Offline"
                } else {
                    "Unstable Connection Flagged"
                },
                message = telemetry.networkUnstableWarning,
                isError = badgeState == ConnectivityBadgeState.OFFLINE,
                modifier = Modifier.testTag("network_unstable_warning_banner")
            )
        }
    }
}

@Composable
private fun SignalReadingChip(
    label: String,
    value: String,
    modifier: Modifier = Modifier
) {
    val cs = MaterialTheme.colorScheme
    Surface(
        modifier = modifier,
        shape = MaterialTheme.shapes.small,
        color = cs.surfaceVariant.copy(alpha = 0.6f),
        border = BorderStroke(1.dp, cs.outlineVariant)
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 5.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall,
                color = cs.onSurfaceVariant
            )
            Text(
                text = value,
                style = MaterialTheme.typography.labelMedium.copy(fontFamily = JetBrainsMonoFontFamily),
                fontWeight = FontWeight.SemiBold,
                color = cs.primary,
                maxLines = 1
            )
        }
    }
}
