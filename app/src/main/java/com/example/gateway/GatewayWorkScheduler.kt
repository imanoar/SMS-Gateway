package com.example.gateway

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.workDataOf
import com.example.diagnostics.DiagnosticLogStore
import com.example.diagnostics.DiagnosticSeverity
import com.example.domain.SafetyLimits
import com.example.domain.SyncReason
import java.util.concurrent.TimeUnit

interface BackgroundWorkScheduler {
    fun enqueueImmediateSync(reason: SyncReason, replaceExisting: Boolean = false)
    fun enqueueContinuationSync(reason: SyncReason)
    fun schedulePeriodicRecovery(intervalSeconds: Int)
    fun cancelAllGatewayWork()
    fun enqueueEventSync()
}

/**
 * WorkManager-backed scheduler for event-driven background sync, race-free continuation chaining,
 * and periodic 15-minute safety recovery.
 * Replaces continuous 10s idle polling and indefinite dataSync foreground services.
 */
class WorkManagerGatewayScheduler(
    private val context: Context,
    private val diagnosticLogStore: DiagnosticLogStore? = null
) : BackgroundWorkScheduler {

    override fun enqueueImmediateSync(reason: SyncReason, replaceExisting: Boolean) {
        val request = buildOneTimeSyncRequest(reason)
        try {
            val policy = if (replaceExisting) ExistingWorkPolicy.REPLACE else ExistingWorkPolicy.KEEP
            WorkManager.getInstance(context).enqueueUniqueWork(
                UNIQUE_SYNC_WORK_NAME,
                policy,
                request
            )
            diagnosticLogStore?.logService(
                title = "BACKGROUND_WORK_ENQUEUED",
                summary = "Enqueued unique GatewaySyncWorker (reason=${reason.wireValue}, policy=${policy.name})."
            )
        } catch (e: Exception) {
            diagnosticLogStore?.logService(
                title = "WorkManager Enqueue Deferred",
                summary = "Unable to enqueue GatewaySyncWorker: ${e.message}",
                severity = DiagnosticSeverity.WARN
            )
        }
    }

    /**
     * Appends a follow-up unique work continuation (APPEND_OR_REPLACE) when:
     * - An FCM wake-up arrives right as an active worker finishes, OR
     * - Bounded queue draining reaches MAX_DRAIN_ITERATIONS_PER_CYCLE with `moreEligible == true`.
     */
    override fun enqueueContinuationSync(reason: SyncReason) {
        val request = buildOneTimeSyncRequest(reason)
        try {
            WorkManager.getInstance(context).enqueueUniqueWork(
                UNIQUE_SYNC_WORK_NAME,
                ExistingWorkPolicy.APPEND_OR_REPLACE,
                request
            )
            diagnosticLogStore?.logService(
                title = "BACKGROUND_WORK_ENQUEUED",
                summary = "Chained continuation GatewaySyncWorker (reason=${reason.wireValue}, policy=APPEND_OR_REPLACE)."
            )
        } catch (e: Exception) {
            diagnosticLogStore?.logService(
                title = "Continuation Work Enqueue Deferred",
                summary = "Unable to chain continuation GatewaySyncWorker: ${e.message}",
                severity = DiagnosticSeverity.WARN
            )
        }
    }

    override fun schedulePeriodicRecovery(intervalSeconds: Int) {
        val clampedSeconds = intervalSeconds.coerceIn(
            SafetyLimits.MIN_RECOVERY_INTERVAL_SECONDS,
            SafetyLimits.MAX_RECOVERY_INTERVAL_SECONDS
        )
        val intervalMinutes = (clampedSeconds / 60L).coerceAtLeast(15L)
        val constraints = Constraints.Builder()
            .setRequiredNetworkType(NetworkType.CONNECTED)
            .build()
        val request = PeriodicWorkRequestBuilder<GatewaySyncWorker>(intervalMinutes, TimeUnit.MINUTES)
            .setConstraints(constraints)
            .setInputData(workDataOf(GatewaySyncWorker.KEY_SYNC_REASON to SyncReason.RECOVERY.wireValue))
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
            .addTag(TAG_GATEWAY_RECOVERY)
            .build()
        try {
            WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                UNIQUE_PERIODIC_RECOVERY_NAME,
                ExistingPeriodicWorkPolicy.UPDATE,
                request
            )
            diagnosticLogStore?.logService(
                title = "BACKGROUND_WORK_ENQUEUED",
                summary = "Periodic recovery WorkManager scheduled every ${intervalMinutes}m (network connected)."
            )
        } catch (e: Exception) {
            diagnosticLogStore?.logService(
                title = "Periodic Recovery Schedule Failed",
                summary = "WorkManager periodic recovery error: ${e.message}",
                severity = DiagnosticSeverity.WARN
            )
        }
    }

    override fun cancelAllGatewayWork() {
        try {
            val wm = WorkManager.getInstance(context)
            wm.cancelUniqueWork(UNIQUE_SYNC_WORK_NAME)
            wm.cancelUniqueWork(UNIQUE_PERIODIC_RECOVERY_NAME)
            diagnosticLogStore?.logService(
                title = "Background Workers Cancelled",
                summary = "Cancelled unique GatewaySyncWorker and periodic recovery jobs."
            )
        } catch (_: Exception) {
            // Safe no-op in unit tests where WorkManager may not be initialized
        }
    }

    override fun enqueueEventSync() {
        EventSyncWorker.enqueueRecoverySync(context)
    }

    private fun buildOneTimeSyncRequest(reason: SyncReason) =
        OneTimeWorkRequestBuilder<GatewaySyncWorker>()
            .setConstraints(
                Constraints.Builder()
                    .setRequiredNetworkType(NetworkType.CONNECTED)
                    .build()
            )
            .setInputData(workDataOf(GatewaySyncWorker.KEY_SYNC_REASON to reason.wireValue))
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 15, TimeUnit.SECONDS)
            .addTag(TAG_GATEWAY_SYNC)
            .build()

    companion object {
        const val UNIQUE_SYNC_WORK_NAME = "tukri_gateway_sync_once"
        const val UNIQUE_PERIODIC_RECOVERY_NAME = "tukri_gateway_periodic_recovery"
        const val TAG_GATEWAY_SYNC = "tukri_gateway_sync"
        const val TAG_GATEWAY_RECOVERY = "tukri_gateway_recovery"
    }
}
