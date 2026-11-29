package com.example.gateway

import android.content.Context
import android.os.Build
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.example.TukriGatewayApp
import com.example.diagnostics.DiagnosticSeverity
import com.example.domain.SyncReason
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/**
 * Primary event-driven background worker for Tukri SMS Gateway V2.0.2.
 *
 * Triggered by:
 * - FCM data-only wake-up (`SyncReason.PUSH`)
 * - Bounded drain continuation (`SyncReason.DRAIN`)
 * - Periodic 15m recovery (`SyncReason.RECOVERY`)
 * - Connectivity restore (`SyncReason.NETWORK`)
 * - Operator manual trigger (`SyncReason.OPERATOR`)
 *
 * Operates completely independently of any open Activity or ViewModel.
 * Ensures cold-start process state is restored before running a coalesced sync + bounded drain cycle.
 * Never returns `Result.failure()` on transient backend errors so historical unique work chains
 * can NEVER enter a FAILED state that blocks future FCM wake-ups.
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
        val expeditedRequested = inputData.getBoolean(KEY_EXPEDITED_REQUESTED, false)
        val enqueuedAtMs = inputData.getLong(KEY_ENQUEUED_AT_MS, -1L)
        val startedAtMs = System.currentTimeMillis()
        val enqueueDelayMs = if (enqueuedAtMs > 0L) (startedAtMs - enqueuedAtMs).coerceAtLeast(0L) else null
        val workId = id.toString()
        val shortId = workId.take(8)
        val attempt = runAttemptCount + 1

        // Guarantee cold-start restoration (selected SIM, persisted state) completes before syncing
        coordinator.ensureStartupRestored()
        coordinator.onWorkerStarted(workId = workId, reason = reason, runAttempt = attempt)
        val startEnv = app.container.telemetryProvider.refresh().deepIdleSnapshot

        diagnostics.logService(
            title = "WORK_STARTED",
            summary = "GatewaySyncWorker started (id=$shortId, state=RUNNING, reason=${reason.wireValue}, " +
                "attempt=$attempt, expeditedRequested=$expeditedRequested" +
                (enqueueDelayMs?.let { ", delayMs=$it" } ?: "") + ").",
            payload = startEnv.toSanitizedDiagnosticSummary()
        )

        return try {
            when (val outcome = coordinator.runSyncCycle(reason)) {
                is SyncCycleOutcome.Completed -> {
                    coordinator.onWorkerFinished(workId = workId, state = "SUCCEEDED")
                    if (outcome.needsContinuation) {
                        app.container.workScheduler.enqueueContinuationSync(outcome.continuationReason)
                    }
                    Result.success()
                }
                is SyncCycleOutcome.SkippedDisabledOrUnpaired -> {
                    coordinator.onWorkerFinished(workId = workId, state = "SUCCEEDED")
                    Result.success()
                }
                is SyncCycleOutcome.TransientFailure -> {
                    val willRetry = runAttemptCount < MAX_RETRY_ATTEMPTS
                    val nextState = if (willRetry) "ENQUEUED_RETRY" else "RETRY_EXHAUSTED"
                    coordinator.onWorkerBlockedOrDelayed(
                        workId = workId,
                        state = nextState,
                        runAttempt = attempt
                    )
                    diagnostics.logService(
                        title = "WORK_BLOCKED_OR_DELAYED",
                        summary = "GatewaySyncWorker id=$shortId reason=${reason.wireValue} attempt=$attempt " +
                            "transient failure (${outcome.code}): ${outcome.message}. " +
                            if (willRetry) "Scheduling WorkManager retry." else "Max attempts reached; durable wake-up preserved for recovery/next push.",
                        severity = DiagnosticSeverity.WARN,
                        payload = app.container.telemetryProvider.refresh().deepIdleSnapshot.toSanitizedDiagnosticSummary()
                    )
                    if (willRetry) Result.retry() else Result.success()
                }
                is SyncCycleOutcome.FatalAuthFailure -> {
                    coordinator.onWorkerFinished(workId = workId, state = "AUTH_REVOKED")
                    Result.success()
                }
            }
        } catch (cancel: CancellationException) {
            val stopReasonInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                "stopReason=$stopReason"
            } else {
                "cancelled"
            }
            diagnostics.logService(
                title = "WORK_BLOCKED_OR_DELAYED",
                summary = "GatewaySyncWorker id=$shortId reason=${reason.wireValue} attempt=$attempt interrupted by OS ($stopReasonInfo).",
                severity = DiagnosticSeverity.WARN,
                payload = app.container.telemetryProvider.refresh().deepIdleSnapshot.toSanitizedDiagnosticSummary()
            )
            throw cancel
        } finally {
            coordinator.onWorkerExited()
            withContext(NonCancellable + Dispatchers.IO) {
                diagnostics.flushToDisk()
            }
        }
    }

    companion object {
        const val KEY_SYNC_REASON = "sync_reason"
        const val KEY_EXPEDITED_REQUESTED = "expedited_requested"
        const val KEY_ENQUEUED_AT_MS = "enqueued_at_ms"
        private const val MAX_RETRY_ATTEMPTS = 4
    }
}
