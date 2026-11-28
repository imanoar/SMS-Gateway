package com.example.domain

/**
 * Pure, deterministic evaluator for Tukri SMS Gateway V2.0.2 event-driven backend connection state.
 *
 * Separates internet connectivity, backend authentication, gateway enablement, active syncing,
 * last actual backend failure, last successful sync freshness (derived from V2 recovery cadence,
 * NOT legacy 90-second heartbeat timeouts), and Firebase config status.
 *
 * Never marks the gateway connected merely because Firebase configuration exists.
 */
data class ConnectionEvaluationInput(
    val isPaired: Boolean,
    val tokenRevoked: Boolean,
    val gatewayEnabled: Boolean,
    val isSyncing: Boolean,
    val internetConnected: Boolean,
    val lastSuccessfulSyncEpochMs: Long?,
    val lastSyncReason: SyncReason?,
    val lastSyncReady: Boolean?,
    val lastConnectionFailureEpochMs: Long?,
    val lastConnectionFailureCode: String?,
    val lastConnectionFailureMessage: String?,
    val recoveryIntervalSeconds: Int,
    val nowEpochMs: Long
)

data class EvaluatedConnectionStatus(
    val state: BackendConnectionState,
    val detail: String,
    val isHealthyForIdle: Boolean
)

object ConnectionStatusEvaluator {

    private const val MIN_RECENT_WINDOW_MS = 5 * 60_000L // 5 minutes
    private const val RECOVERY_GRACE_MS = 2 * 60_000L    // 2 minutes WorkManager flex grace

    fun evaluate(input: ConnectionEvaluationInput): EvaluatedConnectionStatus {
        if (!input.isPaired) {
            return EvaluatedConnectionStatus(
                state = BackendConnectionState.UNPAIRED,
                detail = "Device is not paired with a Tukri backend.",
                isHealthyForIdle = false
            )
        }

        if (input.tokenRevoked) {
            return EvaluatedConnectionStatus(
                state = BackendConnectionState.AUTHENTICATION_FAILED,
                detail = input.lastConnectionFailureMessage
                    ?: "Backend rejected device token (401). Re-pair required.",
                isHealthyForIdle = false
            )
        }

        if (input.isSyncing) {
            return EvaluatedConnectionStatus(
                state = BackendConnectionState.SYNCING,
                detail = "Synchronizing with backend…",
                isHealthyForIdle = true
            )
        }

        if (!input.internetConnected) {
            return EvaluatedConnectionStatus(
                state = BackendConnectionState.NO_NETWORK,
                detail = "No active internet connectivity. Background sync will resume automatically once reconnected.",
                isHealthyForIdle = false
            )
        }

        if (!input.gatewayEnabled) {
            val detail = if (input.lastSuccessfulSyncEpochMs != null) {
                "Background gateway disabled locally. Last sync ${formatAgeMinutes(input.nowEpochMs, input.lastSuccessfulSyncEpochMs)}."
            } else {
                "Background gateway disabled locally. Enable gateway on Dashboard to receive remote jobs."
            }
            return EvaluatedConnectionStatus(
                state = BackendConnectionState.DISABLED,
                detail = detail,
                isHealthyForIdle = false
            )
        }

        // Actual backend failure occurred more recently than any successful sync
        val failureMs = input.lastConnectionFailureEpochMs
        val successMs = input.lastSuccessfulSyncEpochMs
        if (failureMs != null && (successMs == null || failureMs >= successMs)) {
            val codePrefix = input.lastConnectionFailureCode?.let { "[$it] " } ?: ""
            val msg = input.lastConnectionFailureMessage ?: "Last backend sync failed."
            return EvaluatedConnectionStatus(
                state = BackendConnectionState.BACKEND_UNREACHABLE,
                detail = "$codePrefix$msg",
                isHealthyForIdle = false
            )
        }

        // Enabled and paired with internet, no failure recorded, but never synced yet
        // (explicitly does NOT assume connected just because Firebase config exists)
        if (successMs == null) {
            return EvaluatedConnectionStatus(
                state = BackendConnectionState.STALE_SYNC_OVERDUE,
                detail = "No successful backend sync recorded yet. Waiting for initial sync.",
                isHealthyForIdle = false
            )
        }

        val recoveryMs = input.recoveryIntervalSeconds
            .coerceIn(SafetyLimits.MIN_RECOVERY_INTERVAL_SECONDS, SafetyLimits.MAX_RECOVERY_INTERVAL_SECONDS) * 1000L
        val recentWindowMs = (recoveryMs / 3L).coerceAtLeast(MIN_RECENT_WINDOW_MS)
        val overdueThresholdMs = (recoveryMs * 2L) + RECOVERY_GRACE_MS
        val ageMs = (input.nowEpochMs - successMs).coerceAtLeast(0L)
        val ageLabel = formatAgeMinutes(input.nowEpochMs, successMs)
        val readinessSuffix = when (input.lastSyncReady) {
            true -> " • SIM ready"
            false -> " • Not ready at last sync"
            null -> ""
        }

        return when {
            ageMs <= recentWindowMs -> EvaluatedConnectionStatus(
                state = BackendConnectionState.CONNECTED_RECENTLY_SYNCED,
                detail = "Synced $ageLabel (${input.lastSyncReason?.label ?: "sync"})$readinessSuffix.",
                isHealthyForIdle = true
            )
            ageMs <= overdueThresholdMs -> EvaluatedConnectionStatus(
                state = BackendConnectionState.READY_AWAITING_WAKEUP,
                detail = "Synced $ageLabel • Idle & awaiting next FCM wake-up or ${input.recoveryIntervalSeconds / 60}m recovery$readinessSuffix.",
                isHealthyForIdle = true
            )
            else -> EvaluatedConnectionStatus(
                state = BackendConnectionState.STALE_SYNC_OVERDUE,
                detail = "Last sync $ageLabel (exceeds ${(overdueThresholdMs / 60_000L)}m recovery window). Check OEM battery restrictions or tap Sync Now.",
                isHealthyForIdle = false
            )
        }
    }

    private fun formatAgeMinutes(nowMs: Long, thenMs: Long): String {
        val diffSec = ((nowMs - thenMs).coerceAtLeast(0L)) / 1000L
        return when {
            diffSec < 60L -> "${diffSec}s ago"
            diffSec < 3600L -> "${diffSec / 60L}m ago"
            else -> "${diffSec / 3600L}h ${(diffSec % 3600L) / 60L}m ago"
        }
    }
}
