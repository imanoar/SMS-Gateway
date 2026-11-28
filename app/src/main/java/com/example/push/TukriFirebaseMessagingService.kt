package com.example.push

import com.example.TukriGatewayApp
import com.example.diagnostics.DiagnosticSeverity
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage
import kotlinx.coroutines.runBlocking

/**
 * Production V2.0.1 FID-based FCM receiver for Tukri SMS Gateway.
 *
 * Modern FID lifecycle (`firebase_messaging_installation_id_enabled=true`):
 * - Implements `onRegistered(installationId)` as the authoritative FCM registration & rotation callback.
 * - Implements `onUnregistered(installationId)` for clean FCM unregistration handling.
 * - Does NOT implement deprecated `onNewToken` or call legacy `getToken()` while FID mode is active.
 * - Processes `onMessageReceived` strictly as a lightweight wake-up hint (`type="sms_jobs_available", version="2"`).
 * - Completes durable pending-wakeup persistence & WorkManager enqueue synchronously on FCM's worker thread
 *   before returning from `onMessageReceived` so OS process freeze/death cannot drop a wake-up.
 * - Never dispatches SMS directly from FCM payload data.
 */
class TukriFirebaseMessagingService : FirebaseMessagingService() {

    override fun onRegistered(installationId: String) {
        super.onRegistered(installationId)
        val app = applicationContext as? TukriGatewayApp ?: return
        runBlocking {
            app.container.pushRegistrationManager.onFcmInstallationRegistered(installationId)
        }
    }

    override fun onUnregistered(installationId: String) {
        super.onUnregistered(installationId)
        val app = applicationContext as? TukriGatewayApp ?: return
        runBlocking {
            app.container.pushRegistrationManager.onFcmInstallationUnregistered(installationId)
        }
    }

    override fun onMessageReceived(message: RemoteMessage) {
        super.onMessageReceived(message)
        val app = applicationContext as? TukriGatewayApp ?: return
        val diagnostics = app.container.diagnosticLogStore
        val validation = FcmWakeUpParser.parse(message.data)

        when (validation) {
            is FcmWakeUpValidation.Ignored -> {
                diagnostics.logPush(
                    title = "FCM Payload Ignored",
                    summary = validation.reason,
                    severity = DiagnosticSeverity.WARN
                )
            }
            is FcmWakeUpValidation.ValidWakeUp -> {
                diagnostics.logPush(
                    title = "FCM_WAKE_RECEIVED",
                    summary = "Validated ${validation.type} v${validation.version}" +
                        (validation.jobHintCount?.let { " (hint=$it)" } ?: "") +
                        ". Persisting durable wake-up and scheduling WorkManager sync."
                )
                runBlocking {
                    app.container.gatewayCoordinator.onPushWakeUpReceived()
                }
            }
        }
    }
}
