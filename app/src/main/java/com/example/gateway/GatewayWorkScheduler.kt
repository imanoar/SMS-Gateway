package com.example.gateway

import android.content.Context
import android.os.Build
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequest
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.workDataOf
import com.example.diagnostics.DiagnosticLogStore
import com.example.diagnostics.DiagnosticSeverity
import com.example.domain.SafetyLimits
import com.example.domain.SyncReason
import java.util.concurrent.TimeUnit

data class WorkEnqueueResult(
    val succeeded: Boolean,
    val workId: String? = null,
    val policy: String = "",
    val existingState: String? = null,
    val blockedOrDelayed: Boolean = false,
    val errorDetail: String? = null,
    val expeditedRequested: Boolean = false
)

data class WorkManagerStatusSnapshot(
    val uniqueSyncState: String? = null,
    val uniqueSyncWorkId: String? = null,
    val uniqueSyncRunAttempt: Int? = null,
    val periodicRecoveryState: String? = null,
    val periodicRecoveryScheduled: Boolean = false
)

interface BackgroundWorkScheduler {
    fun enqueueImmediateSync(
        reason: SyncReason,
        replaceExisting: Boolean = false,
        nonBlocking: Boolean = false
    ): WorkEnqueueResult
    fun enqueueContinuationSync(reason: SyncReason): WorkEnqueueResult
    fun schedulePeriodicRecovery(intervalSeconds: Int, forceUpdate: Boolean = false)
    fun cancelAllGatewayWork()
    fun enqueueEventSync()
    fun inspectWorkStatus(): WorkManagerStatusSnapshot = WorkManagerStatusSnapshot()
}

/**
 * WorkManager-backed scheduler for event-driven background sync, resilient unique work chain recovery,
 * race-free continuation chaining, and periodic 15-minute safety recovery.
 *
 * V2.0.2 Hardening:
 * - Inspects existing unique work before enqueueing so FAILED, CANCELLED, BLOCKED, or retry-backoff
 *   chains NEVER block fresh FCM `PUSH` wake-ups.
 * - Uses `APPEND_OR_REPLACE` when a worker is actively `RUNNING` (never cancels an in-flight sync/dispatch).
 * - Uses `REPLACE` to break out of blocked, failed, cancelled, or backoff-delayed historical work.
 * - Uses ONLY `NetworkType.CONNECTED` (no charging, idle, Wi-Fi-only, or unlocked-screen constraints).
 * - Uses native JobScheduler expedited priority (`OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST`)
 *   strictly on Android 12+ (API 31+) for immediate PUSH/OPERATOR/DRAIN syncs — ZERO foreground services.
 * - Uses `ExistingPeriodicWorkPolicy.KEEP` during cold-start restoration so FCM wake-ups never disturb
 *   or reset the 15-minute periodic recovery schedule.
 */
class WorkManagerGatewayScheduler(
    private val context: Context,
    private val diagnosticLogStore: DiagnosticLogStore? = null
) : BackgroundWorkScheduler {

    override fun enqueueImmediateSync(
        reason: SyncReason,
        replaceExisting: Boolean,
        nonBlocking: Boolean
    ): WorkEnqueueResult {
        val request = buildOneTimeSyncRequest(reason)
        val workId = request.id.toString()
        val shortId = workId.take(8)
        return try {
            val wm = WorkManager.getInstance(context)
            val expedited = shouldUseExpedited(reason)
            if (nonBlocking) {
                val policy = if (replaceExisting) {
                    ExistingWorkPolicy.REPLACE
                } else {
                    ExistingWorkPolicy.APPEND_OR_REPLACE
                }
                diagnosticLogStore?.logService(
                    title = "WORK_ENQUEUE_REQUESTED",
                    summary = "Requesting non-blocking unique sync id=$shortId reason=${reason.wireValue} policy=${policy.name} expedited=$expedited."
                )
                wm.enqueueUniqueWork(UNIQUE_SYNC_WORK_NAME, policy, request)
                diagnosticLogStore?.logService(
                    title = "WORK_ENQUEUE_SUCCEEDED",
                    summary = "Enqueued non-blocking unique sync id=$shortId reason=${reason.wireValue} policy=${policy.name} expedited=$expedited."
                )
                return WorkEnqueueResult(
                    succeeded = true,
                    workId = workId,
                    policy = policy.name,
                    existingState = null,
                    blockedOrDelayed = false,
                    expeditedRequested = expedited
                )
            }
            val existingInfos = readWorkInfosSafe(wm, UNIQUE_SYNC_WORK_NAME)
            val activeRunning = existingInfos.firstOrNull { it.state == WorkInfo.State.RUNNING }
            val activeEnqueued = existingInfos.firstOrNull { it.state == WorkInfo.State.ENQUEUED }
            val activeBlocked = existingInfos.firstOrNull { it.state == WorkInfo.State.BLOCKED }
            val priorFailedOrCancelled = existingInfos.any {
                it.state == WorkInfo.State.FAILED || it.state == WorkInfo.State.CANCELLED
            }
            val latestExistingState = activeRunning?.state?.name
                ?: activeBlocked?.state?.name
                ?: activeEnqueued?.state?.name
                ?: existingInfos.lastOrNull()?.state?.name

            val blockedOrDelayed = activeBlocked != null ||
                (activeEnqueued != null && activeEnqueued.runAttemptCount > 0)

            if (blockedOrDelayed) {
                val stalled = activeBlocked ?: activeEnqueued
                diagnosticLogStore?.logService(
                    title = "WORK_BLOCKED_OR_DELAYED",
                    summary = "Detected stalled unique sync work id=${stalled?.id?.toString()?.take(8)} " +
                        "(state=${stalled?.state?.name}, attempt=${(stalled?.runAttemptCount ?: 0) + 1}). " +
                        "Recovering chain for reason=${reason.wireValue}.",
                    severity = DiagnosticSeverity.WARN
                )
            }

            val policy = when {
                // Never cancel a worker currently in flight; append a clean follow-up instead
                activeRunning != null -> ExistingWorkPolicy.APPEND_OR_REPLACE
                // Break immediately out of blocked, failed, cancelled, or backoff-delayed chains
                replaceExisting || blockedOrDelayed || priorFailedOrCancelled -> ExistingWorkPolicy.REPLACE
                // Push, Network, or Operator wake-up replaces a stale enqueued non-urgent work to execute immediately
                activeEnqueued != null && (reason == SyncReason.PUSH || reason == SyncReason.NETWORK || reason == SyncReason.OPERATOR) ->
                    ExistingWorkPolicy.REPLACE
                activeEnqueued != null -> ExistingWorkPolicy.KEEP
                else -> ExistingWorkPolicy.REPLACE
            }

            diagnosticLogStore?.logService(
                title = "WORK_ENQUEUE_REQUESTED",
                summary = "Requesting GatewaySyncWorker id=$shortId reason=${reason.wireValue} " +
                    "policy=${policy.name} prevState=${latestExistingState ?: "NONE"}."
            )

            val operation = wm.enqueueUniqueWork(UNIQUE_SYNC_WORK_NAME, policy, request)
            operation.result.get(3, TimeUnit.SECONDS)

            diagnosticLogStore?.logService(
                title = "WORK_ENQUEUE_SUCCEEDED",
                summary = "Enqueued GatewaySyncWorker id=$shortId reason=${reason.wireValue} " +
                    "policy=${policy.name} expeditedRequested=$expedited."
            )
            WorkEnqueueResult(
                succeeded = true,
                workId = workId,
                policy = policy.name,
                existingState = latestExistingState,
                blockedOrDelayed = blockedOrDelayed,
                expeditedRequested = expedited
            )
        } catch (e: Exception) {
            val detail = e.message ?: e.javaClass.simpleName
            diagnosticLogStore?.logService(
                title = "WORK_BLOCKED_OR_DELAYED",
                summary = "WorkManager enqueue failed for id=$shortId reason=${reason.wireValue}: $detail",
                severity = DiagnosticSeverity.ERROR
            )
            WorkEnqueueResult(
                succeeded = false,
                workId = workId,
                policy = "FAILED",
                blockedOrDelayed = true,
                errorDetail = detail
            )
        }
    }

    /**
     * Appends a follow-up unique work continuation (`APPEND_OR_REPLACE`) when:
     * - An FCM wake-up arrives right as an active worker runs/finishes, OR
     * - Bounded queue draining reaches MAX_DRAIN_ITERATIONS_PER_CYCLE with `moreEligible == true`.
     * `APPEND_OR_REPLACE` automatically discards any FAILED or CANCELLED predecessor chain.
     */
    override fun enqueueContinuationSync(reason: SyncReason): WorkEnqueueResult {
        val request = buildOneTimeSyncRequest(reason)
        val workId = request.id.toString()
        val shortId = workId.take(8)
        return try {
            val wm = WorkManager.getInstance(context)
            val existingInfos = readWorkInfosSafe(wm, UNIQUE_SYNC_WORK_NAME)
            val hasRunning = existingInfos.any { it.state == WorkInfo.State.RUNNING }
            val hasBlocked = existingInfos.any { it.state == WorkInfo.State.BLOCKED }
            val latestState = existingInfos.lastOrNull()?.state?.name

            val policy = if (hasRunning) {
                ExistingWorkPolicy.APPEND_OR_REPLACE
            } else if (hasBlocked) {
                ExistingWorkPolicy.REPLACE
            } else {
                ExistingWorkPolicy.APPEND_OR_REPLACE
            }

            diagnosticLogStore?.logService(
                title = "WORK_ENQUEUE_REQUESTED",
                summary = "Requesting continuation GatewaySyncWorker id=$shortId reason=${reason.wireValue} " +
                    "policy=${policy.name} prevState=${latestState ?: "NONE"}."
            )

            val operation = wm.enqueueUniqueWork(UNIQUE_SYNC_WORK_NAME, policy, request)
            operation.result.get(3, TimeUnit.SECONDS)

            val expedited = shouldUseExpedited(reason)
            diagnosticLogStore?.logService(
                title = "WORK_ENQUEUE_SUCCEEDED",
                summary = "Chained continuation GatewaySyncWorker id=$shortId reason=${reason.wireValue} policy=${policy.name} expeditedRequested=$expedited."
            )
            WorkEnqueueResult(
                succeeded = true,
                workId = workId,
                policy = policy.name,
                existingState = latestState,
                blockedOrDelayed = hasBlocked,
                expeditedRequested = expedited
            )
        } catch (e: Exception) {
            val detail = e.message ?: e.javaClass.simpleName
            diagnosticLogStore?.logService(
                title = "WORK_BLOCKED_OR_DELAYED",
                summary = "Continuation enqueue failed for id=$shortId reason=${reason.wireValue}: $detail",
                severity = DiagnosticSeverity.ERROR
            )
            WorkEnqueueResult(
                succeeded = false,
                workId = workId,
                policy = "FAILED",
                blockedOrDelayed = true,
                errorDetail = detail
            )
        }
    }

    override fun schedulePeriodicRecovery(intervalSeconds: Int, forceUpdate: Boolean) {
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
            val wm = WorkManager.getInstance(context)
            val existing = readWorkInfosSafe(wm, UNIQUE_PERIODIC_RECOVERY_NAME)
            val alreadyHealthy = existing.any {
                it.state == WorkInfo.State.ENQUEUED || it.state == WorkInfo.State.RUNNING
            }
            val policy = if (forceUpdate || !alreadyHealthy) {
                ExistingPeriodicWorkPolicy.UPDATE
            } else {
                ExistingPeriodicWorkPolicy.KEEP
            }
            val operation = wm.enqueueUniquePeriodicWork(
                UNIQUE_PERIODIC_RECOVERY_NAME,
                policy,
                request
            )
            operation.result.get(3, TimeUnit.SECONDS)
            if (forceUpdate || !alreadyHealthy) {
                diagnosticLogStore?.logService(
                    title = "WORK_ENQUEUE_SUCCEEDED",
                    summary = "Periodic recovery WorkManager scheduled id=${request.id.toString().take(8)} " +
                        "every ${intervalMinutes}m (policy=${policy.name}, network=CONNECTED)."
                )
            }
        } catch (e: Exception) {
            diagnosticLogStore?.logService(
                title = "WORK_BLOCKED_OR_DELAYED",
                summary = "Periodic recovery WorkManager schedule failed: ${e.message}",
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

    override fun inspectWorkStatus(): WorkManagerStatusSnapshot {
        return try {
            val wm = WorkManager.getInstance(context)
            val syncInfos = readWorkInfosSafe(wm, UNIQUE_SYNC_WORK_NAME)
            val activeSync = syncInfos.firstOrNull {
                it.state == WorkInfo.State.RUNNING ||
                    it.state == WorkInfo.State.ENQUEUED ||
                    it.state == WorkInfo.State.BLOCKED
            } ?: syncInfos.lastOrNull()

            val periodicInfos = readWorkInfosSafe(wm, UNIQUE_PERIODIC_RECOVERY_NAME)
            val activePeriodic = periodicInfos.firstOrNull {
                it.state == WorkInfo.State.RUNNING || it.state == WorkInfo.State.ENQUEUED
            } ?: periodicInfos.lastOrNull()

            WorkManagerStatusSnapshot(
                uniqueSyncState = activeSync?.state?.name,
                uniqueSyncWorkId = activeSync?.id?.toString(),
                uniqueSyncRunAttempt = activeSync?.runAttemptCount,
                periodicRecoveryState = activePeriodic?.state?.name,
                periodicRecoveryScheduled = activePeriodic != null &&
                    (activePeriodic.state == WorkInfo.State.ENQUEUED || activePeriodic.state == WorkInfo.State.RUNNING)
            )
        } catch (_: Exception) {
            WorkManagerStatusSnapshot()
        }
    }

    private fun readWorkInfosSafe(wm: WorkManager, uniqueName: String): List<WorkInfo> {
        return try {
            wm.getWorkInfosForUniqueWork(uniqueName).get(2, TimeUnit.SECONDS).orEmpty()
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun shouldUseExpedited(reason: SyncReason): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            (reason == SyncReason.PUSH || reason == SyncReason.OPERATOR || reason == SyncReason.DRAIN)

    private fun buildOneTimeSyncRequest(reason: SyncReason): OneTimeWorkRequest {
        val expedited = shouldUseExpedited(reason)
        val enqueuedAtMs = System.currentTimeMillis()
        val builder = OneTimeWorkRequestBuilder<GatewaySyncWorker>()
            .setConstraints(
                Constraints.Builder()
                    .setRequiredNetworkType(NetworkType.CONNECTED)
                    .build()
            )
            .setInputData(
                workDataOf(
                    GatewaySyncWorker.KEY_SYNC_REASON to reason.wireValue,
                    GatewaySyncWorker.KEY_EXPEDITED_REQUESTED to expedited,
                    GatewaySyncWorker.KEY_ENQUEUED_AT_MS to enqueuedAtMs
                )
            )
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 15, TimeUnit.SECONDS)
            .addTag(TAG_GATEWAY_SYNC)
            .addTag("reason_${reason.wireValue}")

        if (expedited) {
            builder.setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
        }
        return builder.build()
    }

    companion object {
        const val UNIQUE_SYNC_WORK_NAME = "tukri_gateway_sync_once"
        const val UNIQUE_PERIODIC_RECOVERY_NAME = "tukri_gateway_periodic_recovery"
        const val TAG_GATEWAY_SYNC = "tukri_gateway_sync"
        const val TAG_GATEWAY_RECOVERY = "tukri_gateway_recovery"
    }
}
