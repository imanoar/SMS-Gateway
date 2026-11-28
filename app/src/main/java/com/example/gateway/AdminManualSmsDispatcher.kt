package com.example.gateway

import com.example.data.local.MessageRecordEntity
import com.example.data.local.MessageRepository
import com.example.data.prefs.AppSettings
import com.example.diagnostics.DiagnosticLogStore
import com.example.diagnostics.DiagnosticSeverity
import com.example.domain.DeliveryConfirmationStatus
import com.example.domain.DispatchMode
import com.example.domain.GatewayErrorCode
import com.example.domain.LocalRecipientPolicy
import com.example.domain.MessageSource
import com.example.domain.MessageStatus
import com.example.domain.PhoneNormalizer
import com.example.domain.PhoneValidationResult
import com.example.domain.SafetyLimits
import com.example.domain.SmsSegmentCalculator
import com.example.telephony.SmsDispatchResult
import com.example.telephony.SmsDispatcher
import com.example.telephony.TelemetryProvider
import kotlinx.coroutines.sync.Mutex
import java.util.UUID

sealed interface AdminManualDispatchOutcome {
    data class Dispatched(val messageId: String, val segmentCount: Int) : AdminManualDispatchOutcome
    data class Blocked(val errorCode: GatewayErrorCode, val reason: String) : AdminManualDispatchOutcome
    data object AlreadyInProgress : AdminManualDispatchOutcome
}

/**
 * Administrator-only manual real-SMS verification utility.
 * - Strictly separate from remote job processing (stored under MessageSource.LOCAL, never auto-uploaded).
 * - Production V2: real carrier SMS only — no simulation mode and no prototype 5/day cap.
 * - Requires explicit per-message confirmation and recipient authorization before SmsManager invocation.
 * - Enforces active selected SIM (zero silent fallback), physical telephony hardware, SEND_SMS permission,
 *   Bangladeshi mobile number validation (+8801XXXXXXXXX), and max 3 segments.
 */
class AdminManualSmsDispatcher(
    private val messageRepository: MessageRepository,
    private val telemetryProvider: TelemetryProvider,
    private val smsDispatcher: SmsDispatcher,
    private val diagnosticLogStore: DiagnosticLogStore? = null,
    private val clock: () -> Long = { System.currentTimeMillis() }
) {
    private val dispatchMutex = Mutex()

    suspend fun validatePreconditions(
        rawRecipient: String,
        messageBody: String,
        selectedSubscriptionId: Int?,
        settings: AppSettings
    ): Result<ValidatedAdminManualRequest> {
        val phoneResult = PhoneNormalizer.normalizeBangladeshiMobile(rawRecipient)
        if (phoneResult is PhoneValidationResult.Invalid) {
            diagnosticLogStore?.logTelephony(
                title = "Recipient Validation Failure",
                summary = phoneResult.reason,
                severity = DiagnosticSeverity.WARN
            )
            return Result.failure(AdminManualValidationException(GatewayErrorCode.INVALID_RECIPIENT, phoneResult.reason))
        }
        val validPhone = phoneResult as PhoneValidationResult.Valid

        if (messageBody.isBlank()) {
            return Result.failure(
                AdminManualValidationException(GatewayErrorCode.EMPTY_MESSAGE, GatewayErrorCode.EMPTY_MESSAGE.defaultMessage)
            )
        }

        val estimate = SmsSegmentCalculator.estimate(messageBody)
        if (estimate.exceedsSafetyLimit) {
            return Result.failure(
                AdminManualValidationException(
                    GatewayErrorCode.SEGMENT_LIMIT_EXCEEDED,
                    "Message requires ${estimate.segmentCount} segments (${estimate.encoding.label}). Maximum allowed is ${SafetyLimits.MAX_SMS_SEGMENTS} segments."
                )
            )
        }

        val telemetry = telemetryProvider.refresh()
        val selectedSim = telemetry.activeSims.firstOrNull { it.subscriptionId == selectedSubscriptionId }

        if (!telemetry.hasTelephonyHardware || telemetry.isLikelyEmulator) {
            return Result.failure(
                AdminManualValidationException(
                    GatewayErrorCode.UNSUPPORTED_DEVICE,
                    "Real carrier SMS requires a physical Android phone with telephony hardware."
                )
            )
        }
        if (!telemetry.smsPermissionGranted) {
            return Result.failure(
                AdminManualValidationException(
                    GatewayErrorCode.MISSING_SMS_PERMISSION,
                    "SEND_SMS permission is required before sending manual test SMS."
                )
            )
        }
        if (telemetry.airplaneModeOn) {
            return Result.failure(
                AdminManualValidationException(
                    GatewayErrorCode.RADIO_DISABLED,
                    GatewayErrorCode.RADIO_DISABLED.defaultMessage
                )
            )
        }
        if (!telemetry.mobileNetworkAvailable) {
            return Result.failure(
                AdminManualValidationException(
                    GatewayErrorCode.NO_MOBILE_NETWORK,
                    GatewayErrorCode.NO_MOBILE_NETWORK.defaultMessage
                )
            )
        }
        if (selectedSubscriptionId == null || selectedSim == null || !selectedSim.isActive) {
            return Result.failure(
                AdminManualValidationException(
                    GatewayErrorCode.SIM_UNAVAILABLE,
                    "Select an active SIM card before manual SMS dispatch. Silent SIM fallback is disabled."
                )
            )
        }

        if (settings.localRecipientPolicy == LocalRecipientPolicy.STRICT_ALLOWLIST &&
            validPhone.e164 !in settings.localAllowedTestNumbers
        ) {
            return Result.failure(
                AdminManualValidationException(
                    GatewayErrorCode.RECIPIENT_NOT_ALLOWLISTED,
                    "${validPhone.masked} is not in your local allowlist (Strict Allowlist Mode active)."
                )
            )
        }

        val nativeSegments = smsDispatcher.divideAndCountSegments(messageBody, selectedSim.subscriptionId)
        if (nativeSegments > SafetyLimits.MAX_SMS_SEGMENTS) {
            return Result.failure(
                AdminManualValidationException(
                    GatewayErrorCode.SEGMENT_LIMIT_EXCEEDED,
                    "Android SmsManager segmented this message into $nativeSegments parts (max ${SafetyLimits.MAX_SMS_SEGMENTS})."
                )
            )
        }

        return Result.success(
            ValidatedAdminManualRequest(
                e164 = validPhone.e164,
                masked = validPhone.masked,
                messageBody = messageBody,
                encoding = estimate.encoding.label,
                segmentCount = nativeSegments.coerceAtLeast(1),
                simSubscriptionId = selectedSim.subscriptionId,
                simSlotIndex = selectedSim.simSlotIndex,
                simDisplayName = "SIM ${selectedSim.displaySlotNumber} • ${selectedSim.carrierName}"
            )
        )
    }

    suspend fun dispatch(
        rawRecipient: String,
        messageBody: String,
        selectedSubscriptionId: Int?,
        settings: AppSettings,
        explicitUserConfirmedReal: Boolean,
        explicitRecipientAuthorized: Boolean
    ): AdminManualDispatchOutcome {
        if (!dispatchMutex.tryLock()) {
            return AdminManualDispatchOutcome.AlreadyInProgress
        }

        try {
            if (!explicitUserConfirmedReal || !explicitRecipientAuthorized) {
                return AdminManualDispatchOutcome.Blocked(
                    GatewayErrorCode.REAL_SMS_DISABLED,
                    "Explicit administrator confirmation and recipient authorization are required."
                )
            }

            val validated = validatePreconditions(
                rawRecipient = rawRecipient,
                messageBody = messageBody,
                selectedSubscriptionId = selectedSubscriptionId,
                settings = settings
            ).getOrElse { ex ->
                val ave = ex as? AdminManualValidationException
                return AdminManualDispatchOutcome.Blocked(
                    ave?.code ?: GatewayErrorCode.SMS_SEND_FAILED,
                    ex.message ?: "Validation failed."
                )
            }

            val messageId = UUID.randomUUID().toString()
            val now = clock()
            val subId = validated.simSubscriptionId
            val nativeSegmentCount = validated.segmentCount

            val initialRecord = MessageRecordEntity(
                id = messageId,
                source = MessageSource.LOCAL.wireValue,
                jobId = null,
                attemptId = null,
                recipientE164 = validated.e164,
                maskedRecipient = validated.masked,
                messageBody = validated.messageBody,
                encoding = validated.encoding,
                segmentCount = nativeSegmentCount,
                mode = DispatchMode.REAL.wireValue,
                simSubscriptionId = subId,
                simSlotIndex = validated.simSlotIndex,
                simDisplayName = validated.simDisplayName,
                status = MessageStatus.QUEUED.wireValue,
                dispatchIntentCommitted = false,
                authorizedUntilEpochMs = null,
                expiresAtEpochMs = null,
                leaseExpiresAtEpochMs = null,
                sentParts = 0,
                deliveredParts = 0,
                failedParts = 0,
                deliveryConfirmationStatus = DeliveryConfirmationStatus.PENDING.name,
                errorCode = null,
                errorMessage = null,
                createdAtEpochMs = now,
                sentAtEpochMs = null,
                deliveredAtEpochMs = null,
                updatedAtEpochMs = now
            )
            messageRepository.upsertMessage(initialRecord)
            messageRepository.initializeSegments(messageId, nativeSegmentCount)
            messageRepository.addTimelineEvent(
                messageId = messageId,
                status = MessageStatus.QUEUED,
                title = "Admin manual SMS authorized (${settings.localRecipientPolicy.shortLabel})",
                detail = "Target ${validated.masked}; ${validated.simDisplayName} (subId=$subId, slot=${validated.simSlotIndex}); $nativeSegmentCount seg."
            )

            messageRepository.commitDispatchIntent(
                messageId = messageId,
                detail = "Committed durable marker before invoking SmsManager on subId=$subId."
            )

            diagnosticLogStore?.logTelephony(
                title = "Admin Manual SmsManager Invocation",
                summary = "ID=${messageId.take(8)} • To=${validated.masked} • ${validated.simDisplayName} • $nativeSegmentCount seg"
            )

            return when (val dispatchRes = smsDispatcher.dispatchRealSms(messageId, validated.e164, validated.messageBody, subId)) {
                is SmsDispatchResult.Submitted -> {
                    messageRepository.addTimelineEvent(
                        messageId = messageId,
                        status = MessageStatus.SUBMITTING,
                        title = "Submitted to Android SmsManager",
                        detail = "Awaiting native sent & delivery PendingIntent callbacks for ${dispatchRes.actualSegmentCount} part(s)."
                    )
                    AdminManualDispatchOutcome.Dispatched(messageId, dispatchRes.actualSegmentCount)
                }
                is SmsDispatchResult.FailedBeforeSubmit -> {
                    val failed = initialRecord.copy(
                        status = MessageStatus.FAILED.wireValue,
                        dispatchIntentCommitted = true,
                        failedParts = nativeSegmentCount,
                        deliveryConfirmationStatus = DeliveryConfirmationStatus.NOT_APPLICABLE.name,
                        errorCode = dispatchRes.errorCode.wireCode,
                        errorMessage = dispatchRes.message,
                        updatedAtEpochMs = clock()
                    )
                    messageRepository.updateMessage(failed)
                    messageRepository.addTimelineEvent(
                        messageId = messageId,
                        status = MessageStatus.FAILED,
                        title = "Submission failed (${dispatchRes.errorCode.wireCode})",
                        detail = dispatchRes.message
                    )
                    AdminManualDispatchOutcome.Blocked(dispatchRes.errorCode, dispatchRes.message)
                }
            }
        } finally {
            dispatchMutex.unlock()
        }
    }
}

data class ValidatedAdminManualRequest(
    val e164: String,
    val masked: String,
    val messageBody: String,
    val encoding: String,
    val segmentCount: Int,
    val simSubscriptionId: Int,
    val simSlotIndex: Int,
    val simDisplayName: String
)

class AdminManualValidationException(
    val code: GatewayErrorCode,
    override val message: String
) : IllegalStateException(message)
