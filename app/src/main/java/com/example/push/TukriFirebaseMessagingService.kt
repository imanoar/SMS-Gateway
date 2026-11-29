package com.example.push

import com.example.TukriGatewayApp
import com.example.diagnostics.DiagnosticSeverity
import com.example.security.CredentialLoadResult
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking

/**
 * Production V2.0.4 FID-based FCM receiver for Tukri SMS Gateway.
 *
 * Strict onMessageReceived execution order (A8):
 * 1. Parse payload.
 * 2. Persist pending wake (including messageId, receivedAt, originalPriority, deliveredPriority,
 *    and deprioritized counters) even on Keystore decrypt errors.
 * 3. Post masked user-visible notification for HIGH wakes (active alert if enabled, minimal
 *    "Tukri gateway is disabled. Open the app." alert if disabled/unpaired/toggle off).
 * 4. Enqueue WorkManager sync non-blocking (never blocking on `.get()` inside FCM handler).
 * 5. Only then refresh telemetry and record diagnostics.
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
            app.container.pushRegistrationManager.syncRegistrationIfNeeded(force = true, forceRefreshFcm = true)
            app.container.gatewayCoordinator.onFcmUnregisteredRecovery()
            app.container.diagnosticLogStore.flushToDisk()
        }
    }

    override fun onDeletedMessages() {
        super.onDeletedMessages()
        val app = applicationContext as? TukriGatewayApp ?: return
        runBlocking(Dispatchers.IO) {
            app.container.gatewayCoordinator.onFcmMessagesDeleted()
            app.container.pushRegistrationManager.syncRegistrationIfNeeded(force = true, forceRefreshFcm = true)
        }
        val env = app.container.telemetryProvider.refresh().deepIdleSnapshot
        app.container.diagnosticLogStore.logPush(
            title = "FCM_MESSAGES_DELETED",
            summary = "FCM dropped or collapsed pending messages during idle/offline period. Triggered push re-registration and expedited recovery sync.",
            severity = DiagnosticSeverity.WARN,
            payload = env.toSanitizedDiagnosticSummary()
        )
        runBlocking(Dispatchers.IO) {
            app.container.diagnosticLogStore.flushToDisk()
        }
    }

    override fun onMessageReceived(message: RemoteMessage) {
        super.onMessageReceived(message)
        val app = applicationContext as? TukriGatewayApp ?: return
        val diagnostics = app.container.diagnosticLogStore

        // Step 1: Parse payload immediately before any telemetry refresh or disk I/O
        val validation = FcmWakeUpParser.parse(message.data)
        val origPriorityLabel = priorityLabel(message.originalPriority)
        val deliveredPriorityLabel = priorityLabel(message.priority)
        val deprioritized = message.originalPriority == RemoteMessage.PRIORITY_HIGH &&
            message.priority != RemoteMessage.PRIORITY_HIGH
        val sentAtMs = message.sentTime
        val receivedAtMs = System.currentTimeMillis()
        val wakeMessageId = message.messageId

        when (validation) {
            is FcmWakeUpValidation.Ignored -> {
                val env = app.container.telemetryProvider.refresh().deepIdleSnapshot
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

                runBlocking(Dispatchers.IO) {
                    val settings = app.container.preferencesRepository.getSnapshot()
                    val credResult = app.container.credentialStorage.loadCredentialsDetailed()
                    val isPairedOrTransientDecryptFailure = credResult !is CredentialLoadResult.Absent

                    // Step 2: Persist pending wake + priority metadata first (survives kills & Keystore errors)
                    app.container.gatewayCoordinator.recordPendingWakeOnly(
                        wakeMessageId = wakeMessageId,
                        receivedAtEpochMs = receivedAtMs,
                        originalPriority = origPriorityLabel,
                        deliveredPriority = deliveredPriorityLabel,
                        deprioritized = deprioritized
                    )

                    // Step 3: Post masked user-visible notification for HIGH wakes BEFORE enqueueing work
                    if (isHighOrUrgent) {
                        val activeForUrgentAlert = settings.gatewayEnabled &&
                            isPairedOrTransientDecryptFailure &&
                            !settings.lastTokenRevoked &&
                            settings.urgentWakeNotificationsEnabled
                        if (activeForUrgentAlert) {
                            GatewayNotificationHelper.postUrgentWakeNotificationIfEligible(
                                context = applicationContext,
                                jobHintCount = validation.jobHintCount,
                                diagnosticLogStore = diagnostics
                            )
                        } else {
                            GatewayNotificationHelper.postDisabledGatewayHighWakeNotification(
                                context = applicationContext,
                                diagnosticLogStore = diagnostics
                            )
                        }
                    }

                    // Step 4: Enqueue sync work non-blocking
                    app.container.gatewayCoordinator.onPushWakeUpReceived(
                        originalPriority = origPriorityLabel,
                        deliveredPriority = deliveredPriorityLabel,
                        deprioritized = deprioritized,
                        wakeMessageId = wakeMessageId,
                        receivedAtEpochMs = receivedAtMs,
                        alreadyPersisted = true,
                        nonBlockingEnqueue = true
                    )
                }

                // Step 5: Only AFTER persist + notify + enqueue, refresh telemetry and write diagnostics
                val env = app.container.telemetryProvider.refresh().deepIdleSnapshot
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
                        summary = "FCM downgraded a HIGH-priority wake-up to $deliveredPriorityLabel. Verify POST_NOTIFICATIONS permission, Urgent Wake channel importance (>= HIGH), and Urgent Operational Notifications setting.",
                        severity = DiagnosticSeverity.WARN,
                        payload = env.toSanitizedDiagnosticSummary()
                    )
                }
            }
        }
        runBlocking(Dispatchers.IO) {
            diagnostics.flushToDisk()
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
