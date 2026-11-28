package com.example.gateway

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.example.TukriGatewayApp
import com.example.diagnostics.DiagnosticSeverity
import com.example.domain.SyncReason

/**
 * Primary event-driven background worker for Tukri SMS Gateway V2.0.1.
 * Triggered by:
 * - FCM data-only wake-up (`SyncReason.PUSH`)
 * - Bounded drain continuation (`SyncReason.DRAIN`)
 * - Periodic 15m recovery (`SyncReason.RECOVERY`)
 * - Connectivity restore (`SyncReason.NETWORK`)
 * - Operator manual trigger (`SyncReason.OPERATOR`)
 *
 * Executes one coalesced sync + bounded drain cycle via [GatewayCoordinator].
 * Chains a durable continuation worker if `moreEligible` exceeded the per-cycle cap
 * or if a new FCM wake-up persisted right as the cycle finished.
 * Never retries SMS submission if a durable dispatch-intent marker was already committed.
 */
class GatewaySyncWorker(
    appContext: Context,
    workerParams: WorkerParameters
) : CoroutineWorker(appContext, workerParams) {

    override suspend fun doWork(): Result {
        val app = applicationContext as? TukriGatewayApp ?: return Result.failure()
        val coordinator = app.container.gatewayCoordinator
        val diagnostics = app.container.diagnosticLogStore
        val reason = SyncReason.fromWire(inputData.getString(KEY_SYNC_REASON))

        diagnostics.logService(
            title = "BACKGROUND_WORK_STARTED",
            summary = "GatewaySyncWorker started (reason=${reason.wireValue}, attempt=${runAttemptCount + 1})."
        )

        return when (val outcome = coordinator.runSyncCycle(reason)) {
            is SyncCycleOutcome.Completed -> {
                if (outcome.needsContinuation) {
                    app.container.workScheduler.enqueueContinuationSync(outcome.continuationReason)
                }
                Result.success()
            }
            is SyncCycleOutcome.SkippedDisabledOrUnpaired -> Result.success()
            is SyncCycleOutcome.TransientFailure -> {
                diagnostics.logService(
                    title = "GatewaySyncWorker Retry Scheduled",
                    summary = "Transient error (${outcome.code}): ${outcome.message}",
                    severity = DiagnosticSeverity.WARN
                )
                if (runAttemptCount < 4) Result.retry() else Result.success()
            }
            is SyncCycleOutcome.FatalAuthFailure -> Result.success()
        }
    }

    companion object {
        const val KEY_SYNC_REASON = "sync_reason"
    }
}
