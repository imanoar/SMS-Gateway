package com.example.telephony

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.telephony.SmsManager
import com.example.diagnostics.DiagnosticLogStore
import com.example.diagnostics.DiagnosticSeverity
import com.example.domain.GatewayErrorCode
import com.example.domain.PhoneNormalizer
import com.example.domain.SafetyLimits
import com.example.domain.SmsSegmentCalculator

sealed interface SmsDispatchResult {
    data class Submitted(val actualSegmentCount: Int) : SmsDispatchResult
    data class FailedBeforeSubmit(val errorCode: GatewayErrorCode, val message: String) : SmsDispatchResult
}

interface SmsDispatcher {
    fun divideAndCountSegments(message: String, subscriptionId: Int?): Int
    fun dispatchRealSms(
        messageId: String,
        recipientE164: String,
        message: String,
        subscriptionId: Int
    ): SmsDispatchResult
}

/**
 * Native Android SmsManager dispatcher supporting:
 * - Subscription-specific SIM selection (createForSubscriptionId on API 31+, getSmsManagerForSubscriptionId on API 26-30)
 * - Single-part, multipart, and Bengali Unicode SMS via native divideMessage()
 * - Per-segment sent & delivery PendingIntents routed to persistent SmsCallbackReceiver
 * - Strict no-silent-SIM-fallback policy
 */
class AndroidSmsDispatcher(
    private val context: Context,
    private val diagnosticLogStore: DiagnosticLogStore? = null
) : SmsDispatcher {

    override fun divideAndCountSegments(message: String, subscriptionId: Int?): Int {
        if (message.isEmpty()) return 0
        return try {
            val manager = resolveSmsManager(subscriptionId)
            manager.divideMessage(message).size.coerceAtLeast(1)
        } catch (_: Exception) {
            SmsSegmentCalculator.estimate(message).segmentCount.coerceAtLeast(1)
        }
    }

    override fun dispatchRealSms(
        messageId: String,
        recipientE164: String,
        message: String,
        subscriptionId: Int
    ): SmsDispatchResult {
        val smsManager = try {
            resolveSmsManager(subscriptionId)
        } catch (e: Exception) {
            diagnosticLogStore?.logTelephony(
                title = "SmsManager Resolution Failed",
                summary = "Subscription $subscriptionId unavailable: ${e.message}",
                severity = DiagnosticSeverity.ERROR
            )
            return SmsDispatchResult.FailedBeforeSubmit(
                GatewayErrorCode.SIM_UNAVAILABLE,
                "Unable to bind SmsManager for selected SIM subscription ($subscriptionId): ${e.message}"
            )
        }

        val parts = try {
            smsManager.divideMessage(message)
        } catch (e: Exception) {
            return SmsDispatchResult.FailedBeforeSubmit(
                GatewayErrorCode.SMS_SEND_FAILED,
                "Native SMS segmentation failed: ${e.message}"
            )
        }

        if (parts.isNullOrEmpty()) {
            return SmsDispatchResult.FailedBeforeSubmit(
                GatewayErrorCode.EMPTY_MESSAGE,
                GatewayErrorCode.EMPTY_MESSAGE.defaultMessage
            )
        }

        if (parts.size > SafetyLimits.MAX_SMS_SEGMENTS) {
            return SmsDispatchResult.FailedBeforeSubmit(
                GatewayErrorCode.SEGMENT_LIMIT_EXCEEDED,
                "Native SmsManager split message into ${parts.size} segments (limit: ${SafetyLimits.MAX_SMS_SEGMENTS})."
            )
        }

        val sentIntents = ArrayList<PendingIntent>(parts.size)
        val deliveryIntents = ArrayList<PendingIntent>(parts.size)

        for (index in parts.indices) {
            sentIntents.add(createCallbackPendingIntent(SmsCallbackReceiver.ACTION_SMS_SENT, messageId, index))
            deliveryIntents.add(createCallbackPendingIntent(SmsCallbackReceiver.ACTION_SMS_DELIVERED, messageId, index))
        }

        return try {
            diagnosticLogStore?.logTelephony(
                title = "SmsManager Submitting Real SMS",
                summary = "ID=${messageId.take(8)} • To=${PhoneNormalizer.maskRecipient(recipientE164)} • subId=$subscriptionId • ${parts.size} segment(s)"
            )
            if (parts.size == 1) {
                smsManager.sendTextMessage(
                    recipientE164,
                    null,
                    parts[0],
                    sentIntents[0],
                    deliveryIntents[0]
                )
            } else {
                smsManager.sendMultipartTextMessage(
                    recipientE164,
                    null,
                    parts,
                    sentIntents,
                    deliveryIntents
                )
            }
            SmsDispatchResult.Submitted(actualSegmentCount = parts.size)
        } catch (se: SecurityException) {
            diagnosticLogStore?.logTelephony(
                title = "SmsManager SecurityException",
                summary = "SEND_SMS permission denied/revoked: ${se.message}",
                severity = DiagnosticSeverity.ERROR
            )
            SmsDispatchResult.FailedBeforeSubmit(
                GatewayErrorCode.SMS_PERMISSION_DENIED,
                "Android denied SMS submission: ${se.message ?: "SEND_SMS permission revoked."}"
            )
        } catch (e: Exception) {
            diagnosticLogStore?.logTelephony(
                title = "SmsManager Dispatch Error",
                summary = "Submission threw ${e.javaClass.simpleName}: ${e.message}",
                severity = DiagnosticSeverity.ERROR
            )
            SmsDispatchResult.FailedBeforeSubmit(
                GatewayErrorCode.SMS_SEND_FAILED,
                "SmsManager failed to submit SMS: ${e.message ?: "unknown modem error"}"
            )
        }
    }

    @Suppress("DEPRECATION")
    private fun resolveSmsManager(subscriptionId: Int?): SmsManager {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val base = context.getSystemService(SmsManager::class.java)
                ?: throw IllegalStateException("SmsManager system service unavailable")
            if (subscriptionId != null && subscriptionId >= 0) {
                base.createForSubscriptionId(subscriptionId)
            } else {
                base
            }
        } else {
            if (subscriptionId != null && subscriptionId >= 0) {
                SmsManager.getSmsManagerForSubscriptionId(subscriptionId)
            } else {
                SmsManager.getDefault()
            }
        }
    }

    private fun createCallbackPendingIntent(
        action: String,
        messageId: String,
        partIndex: Int
    ): PendingIntent {
        val kind = if (action == SmsCallbackReceiver.ACTION_SMS_SENT) "sent" else "delivered"
        // Explicit Intent with unique data URI targeting our non-exported BroadcastReceiver so
        // PendingIntents never collide across concurrent messages or segments (and never FLAG_ONE_SHOT).
        val intent = Intent(context, SmsCallbackReceiver::class.java).apply {
            this.action = action
            data = Uri.parse("tukri-sms://$messageId/$partIndex/$kind")
            putExtra(SmsCallbackReceiver.EXTRA_MESSAGE_ID, messageId)
            putExtra(SmsCallbackReceiver.EXTRA_PART_INDEX, partIndex)
        }
        val requestCode = (messageId.hashCode() * 31 + partIndex * 7 + action.hashCode()) and 0x7FFFFFFF
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0
        return PendingIntent.getBroadcast(context, requestCode, intent, flags)
    }
}
