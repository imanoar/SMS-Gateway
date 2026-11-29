package com.example.telephony

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.telephony.SmsManager
import android.telephony.SmsMessage
import com.example.TukriGatewayApp
import com.example.diagnostics.DiagnosticSeverity
import com.example.domain.GatewayErrorCode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * Outcome of parsing a carrier SMS-STATUS-REPORT delivery PDU.
 */
sealed interface DeliveryReportOutcome {
    data class Delivered(val tpStatus: Int, val format: String?) : DeliveryReportOutcome
    data class Pending(val tpStatus: Int, val format: String?) : DeliveryReportOutcome
    data class PermanentFailure(val tpStatus: Int, val format: String?) : DeliveryReportOutcome
    data class Unconfirmed(val reason: String) : DeliveryReportOutcome
}

object DeliveryReportParser {

    /**
     * Parses a carrier delivery status report PDU (3GPP GSM/UMTS/LTE or 3GPP2 CDMA).
     *
     * 3GPP TS 23.040 §9.2.3.15 TP-Status:
     * - 0x00..0x1F: Short message transaction completed (delivered)
     * - 0x20..0x3F: Temporary error, SC still trying to transfer SM (pending)
     * - 0x40..0x7F: Permanent error or SC no longer making attempts (permanent failure)
     */
    fun parse(pdu: ByteArray?, format: String?): DeliveryReportOutcome {
        if (pdu == null || pdu.isEmpty()) {
            return DeliveryReportOutcome.Unconfirmed("Delivery report PDU missing or empty.")
        }
        val smsMessage = decodePdu(pdu, format)
            ?: return DeliveryReportOutcome.Unconfirmed("Unable to decode delivery report PDU (format=${format ?: "unknown"}).")

        val rawStatus = smsMessage.status
        val is3gpp2 = format.equals("3gpp2", ignoreCase = true)
        return classifyStatus(rawStatus = rawStatus, is3gpp2 = is3gpp2, format = format)
    }

    internal fun classifyStatus(
        rawStatus: Int,
        is3gpp2: Boolean,
        format: String?
    ): DeliveryReportOutcome {
        if (is3gpp2) {
            // 3GPP2 status encodes errorClass in upper bits (0=no error, 2=temporary, 3=permanent)
            val errorClass = (rawStatus shr 16) and 0xFF
            val statusCode = rawStatus and 0xFF
            return when {
                rawStatus == 0 -> DeliveryReportOutcome.Delivered(tpStatus = 0, format = format)
                errorClass == 2 -> DeliveryReportOutcome.Pending(tpStatus = statusCode, format = format)
                else -> DeliveryReportOutcome.PermanentFailure(tpStatus = statusCode, format = format)
            }
        }
        val tpStatus = rawStatus and 0xFF
        return when {
            tpStatus < 0x20 -> DeliveryReportOutcome.Delivered(tpStatus = tpStatus, format = format)
            tpStatus in 0x20..0x3F -> DeliveryReportOutcome.Pending(tpStatus = tpStatus, format = format)
            else -> DeliveryReportOutcome.PermanentFailure(tpStatus = tpStatus, format = format)
        }
    }

    @Suppress("DEPRECATION")
    private fun decodePdu(pdu: ByteArray, format: String?): SmsMessage? {
        return try {
            if (!format.isNullOrBlank()) {
                SmsMessage.createFromPdu(pdu, format)
            } else {
                SmsMessage.createFromPdu(pdu, "3gpp")
                    ?: SmsMessage.createFromPdu(pdu, "3gpp2")
                    ?: SmsMessage.createFromPdu(pdu)
            }
        } catch (_: Throwable) {
            try {
                SmsMessage.createFromPdu(pdu)
            } catch (_: Throwable) {
                null
            }
        }
    }
}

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
        val pdu = intent.getByteArrayExtra("pdu")
        val format = intent.getStringExtra("format")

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
                        val outcome = if (resultCode != Activity.RESULT_OK) {
                            DeliveryReportOutcome.Unconfirmed("Non-OK delivery callback resultCode=$resultCode.")
                        } else {
                            DeliveryReportParser.parse(pdu = pdu, format = format)
                        }
                        when (outcome) {
                            is DeliveryReportOutcome.Delivered -> {
                                val tpHex = "0x%02X".format(outcome.tpStatus)
                                diagnostics.logTelephony(
                                    title = "SMS_DELIVERED",
                                    summary = "ID=${messageId.take(8)} part=${partIndex + 1} • DELIVERED (TP-Status=$tpHex)",
                                    severity = DiagnosticSeverity.INFO,
                                    payload = "resultCode=$resultCode, tpStatus=$tpHex, format=${outcome.format ?: "default"}"
                                )
                                repo.recordSegmentDeliveryCallback(
                                    messageId = messageId,
                                    partIndex = partIndex,
                                    resultCode = resultCode,
                                    delivered = true,
                                    detailOverride = "Carrier delivery report confirmed (TP-Status=$tpHex)."
                                )
                                app.container.gatewayCoordinator.onSmsCallbackRecorded(isDelivery = true)
                                app.container.gatewayCoordinator.triggerImmediateEventUpload()
                                com.example.gateway.EventSyncWorker.enqueueRecoverySync(app.applicationContext)
                            }
                            is DeliveryReportOutcome.Pending -> {
                                val tpHex = "0x%02X".format(outcome.tpStatus)
                                diagnostics.logTelephony(
                                    title = "SMS Delivery Pending",
                                    summary = "ID=${messageId.take(8)} part=${partIndex + 1} • Carrier still attempting delivery (TP-Status=$tpHex); awaiting final report.",
                                    severity = DiagnosticSeverity.INFO,
                                    payload = "resultCode=$resultCode, tpStatus=$tpHex, format=${outcome.format ?: "default"}"
                                )
                                repo.recordSegmentDeliveryPending(
                                    messageId = messageId,
                                    partIndex = partIndex,
                                    tpStatus = outcome.tpStatus
                                )
                            }
                            is DeliveryReportOutcome.PermanentFailure -> {
                                val tpHex = "0x%02X".format(outcome.tpStatus)
                                diagnostics.logTelephony(
                                    title = "SMS Delivery Report Failed",
                                    summary = "ID=${messageId.take(8)} part=${partIndex + 1} • Permanent delivery failure (TP-Status=$tpHex); keeping sent state.",
                                    severity = DiagnosticSeverity.WARN,
                                    payload = "resultCode=$resultCode, tpStatus=$tpHex, format=${outcome.format ?: "default"}"
                                )
                                repo.recordSegmentDeliveryCallback(
                                    messageId = messageId,
                                    partIndex = partIndex,
                                    resultCode = outcome.tpStatus,
                                    delivered = false,
                                    detailOverride = "Carrier reported permanent delivery failure (TP-Status=$tpHex); sent state preserved."
                                )
                            }
                            is DeliveryReportOutcome.Unconfirmed -> {
                                diagnostics.logTelephony(
                                    title = "SMS Delivery Unconfirmed",
                                    summary = "ID=${messageId.take(8)} part=${partIndex + 1} • ${outcome.reason} Keeping sent state.",
                                    severity = DiagnosticSeverity.WARN,
                                    payload = "resultCode=$resultCode, format=${format ?: "none"}"
                                )
                                repo.recordSegmentDeliveryCallback(
                                    messageId = messageId,
                                    partIndex = partIndex,
                                    resultCode = resultCode,
                                    delivered = false,
                                    detailOverride = "${outcome.reason} Sent state preserved."
                                )
                            }
                        }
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
