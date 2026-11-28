package com.example.telephony

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.telephony.SmsManager
import com.example.TukriGatewayApp
import com.example.diagnostics.DiagnosticSeverity
import com.example.domain.GatewayErrorCode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * Persistent BroadcastReceiver capturing per-segment SmsManager sent and delivery PendingIntents.
 * Updates Room state truthfully and enqueues backend event uploads without ever triggering a duplicate resend.
 */
class SmsCallbackReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        val messageId = intent.getStringExtra(EXTRA_MESSAGE_ID) ?: return
        val partIndex = intent.getIntExtra(EXTRA_PART_INDEX, 0)
        val resultCode = resultCode
        val radioErrorCode = intent.getIntExtra("errorCode", -1)

        val app = context.applicationContext as? TukriGatewayApp ?: return
        val pendingResult = goAsync()

        scope.launch {
            try {
                val repo = app.container.messageRepository
                val diagnostics = app.container.diagnosticLogStore
                when (action) {
                    ACTION_SMS_SENT -> {
                        val (success, mappedCode, mappedMsg) = mapSentResult(resultCode, radioErrorCode)
                        val title = when {
                            success -> "SMS_SENT"
                            resultCode == SmsManager.RESULT_ERROR_NO_SERVICE -> "No Mobile Service"
                            else -> "Carrier Rejection ($mappedCode)"
                        }
                        diagnostics.logTelephony(
                            title = title,
                            summary = "ID=${messageId.take(8)} part=${partIndex + 1} • ${if (success) "RESULT_OK" else mappedMsg}",
                            severity = if (success) DiagnosticSeverity.INFO else DiagnosticSeverity.ERROR,
                            payload = "resultCode=$resultCode, radioErrorCode=$radioErrorCode, code=$mappedCode"
                        )
                        val updated = repo.recordSegmentSentCallback(
                            messageId = messageId,
                            partIndex = partIndex,
                            resultCode = resultCode,
                            success = success,
                            errorCode = if (success) null else mappedCode,
                            errorMessage = if (success) null else mappedMsg
                        )
                        if (success) {
                            app.container.gatewayCoordinator.onSmsCallbackRecorded(isDelivery = false)
                        }
                        if (updated != null && updated.status == com.example.domain.MessageStatus.UNKNOWN.wireValue) {
                            diagnostics.logTelephony(
                                title = "Unknown Submission Outcome",
                                summary = "ID=${messageId.take(8)} partial multipart result (${updated.sentParts} sent, ${updated.failedParts} failed). Automatic retry disabled.",
                                severity = DiagnosticSeverity.WARN
                            )
                        }
                        app.container.gatewayCoordinator.triggerImmediateEventUpload()
                        com.example.gateway.EventSyncWorker.enqueueRecoverySync(app.applicationContext)
                    }
                    ACTION_SMS_DELIVERED -> {
                        val delivered = resultCode == Activity.RESULT_OK
                        diagnostics.logTelephony(
                            title = if (delivered) "SMS_DELIVERED" else "Native SMS Delivery Callback",
                            summary = "ID=${messageId.take(8)} part=${partIndex + 1} • ${if (delivered) "DELIVERED (RESULT_OK)" else "DELIVERY UNAVAILABLE (code=$resultCode)"}",
                            severity = if (delivered) DiagnosticSeverity.INFO else DiagnosticSeverity.WARN
                        )
                        repo.recordSegmentDeliveryCallback(
                            messageId = messageId,
                            partIndex = partIndex,
                            resultCode = resultCode,
                            delivered = delivered
                        )
                        if (delivered) {
                            app.container.gatewayCoordinator.onSmsCallbackRecorded(isDelivery = true)
                        }
                        app.container.gatewayCoordinator.triggerImmediateEventUpload()
                        com.example.gateway.EventSyncWorker.enqueueRecoverySync(app.applicationContext)
                    }
                }
            } finally {
                pendingResult.finish()
            }
        }
    }

    companion object {
        const val ACTION_SMS_SENT = "bd.tukri.smsgateway.prototype.ACTION_SMS_SENT"
        const val ACTION_SMS_DELIVERED = "bd.tukri.smsgateway.prototype.ACTION_SMS_DELIVERED"
        const val EXTRA_MESSAGE_ID = "extra_message_id"
        const val EXTRA_PART_INDEX = "extra_part_index"

        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        fun mapSentResult(resultCode: Int, radioErrorCode: Int): Triple<Boolean, String, String> {
            return when (resultCode) {
                Activity.RESULT_OK -> Triple(true, "OK", "Carrier accepted SMS segment.")
                SmsManager.RESULT_ERROR_RADIO_OFF -> Triple(
                    false,
                    GatewayErrorCode.RADIO_DISABLED.wireCode,
                    "Cellular radio is turned off or Airplane Mode is active."
                )
                SmsManager.RESULT_ERROR_NO_SERVICE -> Triple(
                    false,
                    GatewayErrorCode.NO_MOBILE_NETWORK.wireCode,
                    "No cellular mobile network service available."
                )
                SmsManager.RESULT_ERROR_NULL_PDU -> Triple(
                    false,
                    GatewayErrorCode.SMS_SEND_FAILED.wireCode,
                    "Null PDU provided to modem."
                )
                SmsManager.RESULT_ERROR_GENERIC_FAILURE -> Triple(
                    false,
                    GatewayErrorCode.SMS_SEND_FAILED.wireCode,
                    if (radioErrorCode >= 0) {
                        "Carrier/modem generic failure (radioErrorCode=$radioErrorCode)."
                    } else {
                        "Carrier/modem generic failure (check SIM balance/SMS pack and network registration)."
                    }
                )
                SmsManager.RESULT_ERROR_LIMIT_EXCEEDED -> Triple(
                    false,
                    GatewayErrorCode.SMS_SEND_FAILED.wireCode,
                    "Android SMS outgoing rate limit exceeded."
                )
                SmsManager.RESULT_ERROR_SHORT_CODE_NOT_ALLOWED,
                SmsManager.RESULT_ERROR_SHORT_CODE_NEVER_ALLOWED -> Triple(
                    false,
                    GatewayErrorCode.SMS_SEND_FAILED.wireCode,
                    "Premium/short-code SMS blocked by device settings."
                )
                else -> Triple(
                    false,
                    GatewayErrorCode.SMS_SEND_FAILED.wireCode,
                    "SMS submission failed with Android result code $resultCode."
                )
            }
        }
    }
}
