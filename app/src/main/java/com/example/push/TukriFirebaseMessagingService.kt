package com.example.push

import com.example.TukriGatewayApp
import com.example.diagnostics.DiagnosticSeverity
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking

/**
 * Production V2.0.3 FID-based FCM receiver for Tukri SMS Gateway.
 *
 * Deep-Idle & Priority Hardening:
 * - Implements `onRegistered(installationId)` and `onUnregistered(installationId)` (FID mode).
 * - Does NOT implement deprecated `onNewToken` or call legacy `getToken()` while FID mode is active.
 * - Captures `RemoteMessage.originalPriority`, `RemoteMessage.priority`, `sentTime`, and live
 *   `DeepIdleEnvironmentSnapshot` to diagnose FCM deprioritization or Doze deferral directly on device.
 * - For high-priority wake-ups (`PRIORITY_HIGH` or `urgent=true`), immediately posts a strictly masked,
 *   rate-limited operator notification via [GatewayNotificationHelper] when enabled & permitted,
 *   satisfying Android/FCM high-priority visible-notification rules BEFORE enqueueing WorkManager sync.
 * - Implements `onDeletedMessages()` so messages dropped/collapsed by FCM during extended idle
 *   automatically trigger durable wake-up persistence and immediate WorkManager recovery.
 * - Completes durable pending-wakeup persistence (`WAKE_PERSISTED`) & WorkManager enqueue synchronously on
 *   an IO dispatcher before returning from `onMessageReceived` / `onDeletedMessages`.
 * - Never dispatches SMS directly from FCM payload data.
 */
class TukriFirebaseMessagingService : FirebaseMessagingService() {

    override fun onRegistered(installationId: String) {
        super.onRegistered(installationId)
        val app = applicationContext as? TukriGatewayApp ?: return
        runBlocking(Dispatchers.IO) {
            app.container.pushRegistrationManager.onFcmInstallationRegistered(installationId)
        }
    }

    override fun onUnregistered(installationId: String) {
        super.onUnregistered(installationId)
        val app = applicationContext as? TukriGatewayApp ?: return
        runBlocking(Dispatchers.IO) {
            app.container.pushRegistrationManager.onFcmInstallationUnregistered(installationId)
        }
    }

    override fun onDeletedMessages() {
        super.onDeletedMessages()
        val app = applicationContext as? TukriGatewayApp ?: return
        val diagnostics = app.container.diagnosticLogStore
        val env = app.container.telemetryProvider.refresh().deepIdleSnapshot
        diagnostics.logPush(
            title = "FCM_MESSAGES_DELETED",
            summary = "FCM dropped or collapsed pending messages during idle/offline period. Triggering durable recovery sync.",
            severity = DiagnosticSeverity.WARN,
            payload = env.toSanitizedDiagnosticSummary()
        )
        runBlocking(Dispatchers.IO) {
            app.container.gatewayCoordinator.onFcmMessagesDeleted()
        }
    }

    override fun onMessageReceived(message: RemoteMessage) {
        super.onMessageReceived(message)
        val app = applicationContext as? TukriGatewayApp ?: return
        val diagnostics = app.container.diagnosticLogStore
        val validation = FcmWakeUpParser.parse(message.data)
        val origPriorityLabel = priorityLabel(message.originalPriority)
        val deliveredPriorityLabel = priorityLabel(message.priority)
        val deprioritized = message.originalPriority == RemoteMessage.PRIORITY_HIGH &&
            message.priority != RemoteMessage.PRIORITY_HIGH
        val sentAtMs = message.sentTime
        val env = app.container.telemetryProvider.refresh().deepIdleSnapshot

        when (validation) {
            is FcmWakeUpValidation.Ignored -> {
                diagnostics.logPush(
                    title = "FCM Payload Ignored",
                    summary = "${validation.reason} (origPriority=$origPriorityLabel, deliveredPriority=$deliveredPriorityLabel)",
                    severity = DiagnosticSeverity.WARN,
                    payload = env.toSanitizedDiagnosticSummary()
                )
            }
            is FcmWakeUpValidation.ValidWakeUp -> {
                val isHighOrUrgent = message.originalPriority == RemoteMessage.PRIORITY_HIGH ||
                    message.priority == RemoteMessage.PRIORITY_HIGH ||
                    validation.isUrgentHint

                diagnostics.logPush(
                    title = "FCM_WAKE_RECEIVED",
                    summary = "Validated ${validation.type} v${validation.version}" +
                        (validation.jobHintCount?.let { " (hint=$it)" } ?: "") +
                        " origPriority=$origPriorityLabel deliveredPriority=$deliveredPriorityLabel" +
                        (if (deprioritized) " DEPRIORITIZED" else "") +
                        (if (sentAtMs > 0L) " sentAt=$sentAtMs" else ""),
                    severity = if (deprioritized) DiagnosticSeverity.WARN else DiagnosticSeverity.INFO,
                    payload = env.toSanitizedDiagnosticSummary()
                )

                if (deprioritized) {
                    diagnostics.logPush(
                        title = "FCM_PRIORITY_DEPRIORITIZED",
                        summary = "FCM downgraded a HIGH-priority wake-up to $deliveredPriorityLabel. Verify POST_NOTIFICATIONS permission, Urgent Wake channel importance, and Urgent Operational Notifications setting.",
                        severity = DiagnosticSeverity.WARN,
                        payload = env.toSanitizedDiagnosticSummary()
                    )
                }

                runBlocking(Dispatchers.IO) {
                    val settings = app.container.preferencesRepository.getSnapshot()
                    val isPaired = app.container.credentialStorage.loadCredentials() != null
                    if (isHighOrUrgent && settings.gatewayEnabled && isPaired && !settings.lastTokenRevoked && settings.urgentWakeNotificationsEnabled) {
                        // Post masked user-visible notification BEFORE scheduling network sync
                        // to satisfy Android/FCM high-priority delivery rules.
                        GatewayNotificationHelper.postUrgentWakeNotificationIfEligible(
                            context = applicationContext,
                            jobHintCount = validation.jobHintCount,
                            diagnosticLogStore = diagnostics
                        )
                    }
                    app.container.gatewayCoordinator.onPushWakeUpReceived(
                        originalPriority = origPriorityLabel,
                        deliveredPriority = deliveredPriorityLabel,
                        deprioritized = deprioritized
                    )
                }
            }
        }
    }

    companion object {
        fun priorityLabel(priority: Int): String = when (priority) {
            RemoteMessage.PRIORITY_HIGH -> "HIGH"
            RemoteMessage.PRIORITY_NORMAL -> "NORMAL"
            else -> "UNKNOWN"
        }
    }
}
