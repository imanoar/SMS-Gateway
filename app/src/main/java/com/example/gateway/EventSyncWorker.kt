package com.example.gateway

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.example.TukriGatewayApp
import com.example.diagnostics.DiagnosticSeverity
import java.util.concurrent.TimeUnit

/**
 * WorkManager worker strictly for deferrable pending event upload synchronization
 * and bounded callback-timeout recovery. Never triggers telecom SMS resends.
 */
class EventSyncWorker(
    appContext: Context,
    workerParams: WorkerParameters
) : CoroutineWorker(appContext, workerParams) {

    override suspend fun doWork(): Result {
        val app = applicationContext as? TukriGatewayApp ?: return Result.failure()
        val coordinator = app.container.gatewayCoordinator
        val diagnostics = app.container.diagnosticLogStore

        diagnostics.logService(
            title = "BACKGROUND_WORK_STARTED",
            summary = "EventSyncWorker uploading pending remote SMS events (attempt ${runAttemptCount + 1})."
        )

        coordinator.runCrashAndTimeoutRecovery()
        val uploaded = coordinator.flushPendingRemoteEvents()
        val remaining = app.container.messageRepository.getPendingRemoteEvents()
        val retryableRemaining = remaining.count { ev ->
            ev.lastError?.startsWith(GatewayCoordinator.UNEXPECTED_CONFLICT_PREFIX) != true
        }

        return if (retryableRemaining == 0) {
            diagnostics.logService(
                title = "EventSyncWorker Complete",
                summary = if (remaining.isEmpty()) {
                    "Uploaded $uploaded pending event(s); event queue is empty."
                } else {
                    "Uploaded $uploaded event(s); ${remaining.size} unexpected HTTP 409 conflict(s) retained for operator review."
                },
                severity = if (remaining.isEmpty()) DiagnosticSeverity.INFO else DiagnosticSeverity.WARN
            )
            Result.success()
        } else {
            diagnostics.logService(
                title = "EventSyncWorker Deferred",
                summary = "Uploaded $uploaded; $retryableRemaining retryable event(s) still pending. Retrying with backoff.",
                severity = DiagnosticSeverity.WARN
            )
            Result.retry()
        }
    }

    companion object {
        private const val UNIQUE_WORK_NAME = "tukri_deferrable_event_sync"

        fun enqueueRecoverySync(context: Context) {
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .build()
            val request = OneTimeWorkRequestBuilder<EventSyncWorker>()
                .setConstraints(constraints)
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 15, TimeUnit.SECONDS)
                .build()
            try {
                WorkManager.getInstance(context).enqueueUniqueWork(
                    UNIQUE_WORK_NAME,
                    ExistingWorkPolicy.KEEP,
                    request
                )
            } catch (_: Exception) {
                // Safe no-op in unit test environments where WorkManager isn't initialized
            }
        }
    }
}
