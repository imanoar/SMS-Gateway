package com.example.gateway

import com.example.data.local.MessageRecordEntity
import com.example.data.local.MessageRepository
import com.example.data.network.ApiResult
import com.example.data.network.BeginJobRequest
import com.example.data.network.BeginJobResponseData
import com.example.data.network.GatewayApi
import com.example.data.network.ReleaseJobRequest
import com.example.data.network.RemoteJobDto
import com.example.data.prefs.AppPreferencesRepository
import com.example.data.prefs.AppSettings
import com.example.diagnostics.DiagnosticLogStore
import com.example.diagnostics.DiagnosticSeverity
import com.example.domain.DeliveryConfirmationStatus
import com.example.domain.DeviceTelemetry
import com.example.domain.DispatchMode
import com.example.domain.GatewayErrorCode
import com.example.domain.GatewaySessionStatus
import com.example.domain.MessageSource
import com.example.domain.MessageStatus
import com.example.domain.PhoneNormalizer
import com.example.domain.PhoneValidationResult
import com.example.domain.SafetyLimits
import com.example.domain.SimSlotInfo
import com.example.domain.SmsSegmentCalculator
import com.example.security.PairedCredentials
import com.example.telephony.SmsDispatchResult
import com.example.telephony.SmsDispatcher
import com.example.telephony.TelemetryProvider
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.time.Instant

/**
 * Result of validating a `POST /api/v1/devices/jobs/{jobId}/begin` response.
 * `/begin` is the SOLE authority for remote recipient authorization (covering both
 * backend Strict Allowlist and backend One-time Manual Test Approval).
 */
sealed interface BeginAuthorizationVerification {
    data class Authorized(
        val data: BeginJobResponseData,
        val authorizedUntilEpochMs: Long
    ) : BeginAuthorizationVerification

    data class Rejected(
        val terminalStatus: MessageStatus,
        val errorCode: GatewayErrorCode,
        val detail: String
    ) : BeginAuthorizationVerification
}

/**
 * Result of pre-begin SIM selection supporting Primary SIM plus an optional
 * separately-authorized Backup SIM. Never switches SIM after `/begin` or for retries.
 */
data class ResolvedDispatchSim(
    val sim: SimSlotInfo,
    val isBackupFallback: Boolean
)

/**
 * Sequential single-job authoritative `/begin` authorization and real SMS dispatch service
 * for Tukri SMS Gateway V2.
 *
 * Security & production invariants:
 * - Processes authorized `real` SMS jobs ONLY; rejects non-real modes (`simulate`, etc.) with UNSUPPORTED_JOB_MODE.
 * - Never rejects a claimed remote job solely because its recipient is absent from client-side allowlists.
 * - Prioritizes `POST /api/v1/devices/jobs/{jobId}/begin` as the sole authority for remote recipient authorization.
 * - Selects Primary SIM (or separately-authorized Backup SIM if Primary is unavailable) strictly BEFORE `/begin`
 *   and passes that exact zero-based `simSlot` to `/begin`. Never silently switches SIMs or switches after `/begin`.
 * - Verifies matching `jobId`, `attemptId`, `status == "submitting"`, and unexpired `authorizedUntil`
 *   using server clock offset + uncertainty margin.
 * - Rechecks all local safety conditions immediately after `/begin` and commits Room's durable
 *   `dispatchIntentCommitted` marker BEFORE calling `SmsDispatcher.dispatchRealSms` at most once per attempt.
 */
class JobClaimService(
    private val messageRepository: MessageRepository,
    private val preferencesRepository: AppPreferencesRepository,
    private val telemetryProvider: TelemetryProvider,
    private val smsDispatcher: SmsDispatcher,
    private val diagnosticLogStore: DiagnosticLogStore,
    private val sessionStatusProvider: () -> GatewaySessionStatus,
    private val currentSessionTokenProvider: () -> Long,
    private val onActiveJobChanged: (String?) -> Unit,
    private val onJobClaimed: (Long) -> Unit = {},
    private val onSmsSubmitted: (Long) -> Unit = {},
    private val onApiFailure: (ApiResult.Failure) -> Unit,
    private val onFlushPendingEvents: suspend () -> Int,
    private val onBeginUnconfirmedNeedsSync: () -> Unit = {},
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val beginRetryBudgetMs: Long = DEFAULT_BEGIN_RETRY_BUDGET_MS,
    private val beginRetryBaseDelayMs: Long = DEFAULT_BEGIN_RETRY_BASE_DELAY_MS
) {
    private val jobProcessingMutex = Mutex()
    private val dispatchedAttemptKeys = mutableSetOf<String>()

    /**
     * Processes a single claimed remote job returned by `POST /api/v1/devices/sync`.
     * Enforces sequential single-job execution and durable duplicate-dispatch prevention.
     */
    suspend fun processClaimedJob(
        creds: PairedCredentials,
        api: GatewayApi,
        job: RemoteJobDto,
        expectedSessionToken: Long
    ) {
        jobProcessingMutex.withLock {
            // Duplicate prevention: never re-dispatch a jobId/attempt already committed locally
            val existing = messageRepository.getByJobId(job.jobId)
            val attemptKey = "${job.jobId}:${job.attemptId}"
            if ((existing != null && existing.dispatchIntentCommitted) || attemptKey in dispatchedAttemptKeys) {
                diagnosticLogStore.logService(
                    title = "Duplicate Job Blocked",
                    summary = "Job ${job.jobId.take(8)} (attempt ${job.attemptId.take(8)}) already has a committed dispatch intent. Refusing re-execution.",
                    severity = DiagnosticSeverity.WARN
                )
                return
            }

            onActiveJobChanged(job.jobId)
            try {
                executeJobPipeline(creds, api, job, expectedSessionToken)
            } finally {
                onActiveJobChanged(null)
            }
        }
    }

    private suspend fun executeJobPipeline(
        creds: PairedCredentials,
        api: GatewayApi,
        job: RemoteJobDto,
        expectedSessionToken: Long
    ) {
        val now = clock()
        val parsedMode = DispatchMode.fromProductionWireStrict(job.mode)
        val estimate = SmsSegmentCalculator.estimate(job.message)
        val expiresAtMs = parseIsoEpochMs(job.expiresAt)
        val leaseExpiresAtMs = parseIsoEpochMs(job.leaseExpiresAt)
        val settings = preferencesRepository.getSnapshot()
        val telemetry = telemetryProvider.refresh()
        val resolvedSim = resolveDispatchSim(settings, telemetry)
        val selectedSim = resolvedSim?.sim
        val maskedRecipient = PhoneNormalizer.maskRecipient(job.to)
        val phoneResult = PhoneNormalizer.normalizeBangladeshiMobile(job.to)
        val normalizedRecipient = (phoneResult as? PhoneValidationResult.Valid)?.e164 ?: job.to

        // Persist claimed job in Room BEFORE validation or dispatch
        val claimedRecord = MessageRecordEntity(
            id = job.jobId,
            source = MessageSource.REMOTE.wireValue,
            jobId = job.jobId,
            attemptId = job.attemptId,
            recipientE164 = normalizedRecipient,
            maskedRecipient = maskedRecipient,
            messageBody = job.message,
            encoding = estimate.encoding.label,
            segmentCount = estimate.segmentCount.coerceAtLeast(1),
            mode = parsedMode?.wireValue ?: job.mode,
            simSubscriptionId = selectedSim?.subscriptionId,
            simSlotIndex = selectedSim?.simSlotIndex,
            simDisplayName = selectedSim?.let {
                val roleTag = if (resolvedSim.isBackupFallback) " [Backup]" else ""
                "SIM ${it.displaySlotNumber} • ${it.carrierName}$roleTag"
            },
            status = MessageStatus.CLAIMED.wireValue,
            dispatchIntentCommitted = false,
            authorizedUntilEpochMs = null,
            expiresAtEpochMs = expiresAtMs,
            leaseExpiresAtEpochMs = leaseExpiresAtMs,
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
        messageRepository.upsertMessage(claimedRecord)
        onJobClaimed(now)
        diagnosticLogStore.logService(
            title = "JOB_CLAIMED",
            summary = "Job ${job.jobId.take(8)} (attempt ${job.attemptId.take(8)}) • To=$maskedRecipient • ${estimate.segmentCount} seg (${estimate.encoding.label})."
        )
        messageRepository.addTimelineEvent(
            messageId = job.jobId,
            status = MessageStatus.CLAIMED,
            title = "Remote job claimed via /sync",
            detail = "Attempt ${job.attemptId.take(8)} • Mode=${job.mode} • To=$maskedRecipient • ${estimate.segmentCount} seg (${estimate.encoding.label})" +
                if (resolvedSim?.isBackupFallback == true) " • Using authorized Backup SIM ${resolvedSim.sim.displaySlotNumber}" else ""
        )

        // Pre-begin validation: checks mode == "real", deadlines, permissions, SIM, and persistent gatewayEnabled.
        // Intentionally performs ZERO client-side recipient allowlist checks; /begin is sole authority.
        val validationFailure = validateBeforeBegin(
            job = job,
            parsedMode = parsedMode,
            phoneResult = phoneResult,
            expiresAtMs = expiresAtMs,
            leaseExpiresAtMs = leaseExpiresAtMs,
            segmentCount = estimate.segmentCount,
            expectedSessionToken = expectedSessionToken,
            resolvedSim = resolvedSim,
            telemetry = telemetry
        )

        if (validationFailure != null) {
            val (terminalStatus, errorCode, detail) = validationFailure
            val diagTitle = when (errorCode) {
                GatewayErrorCode.UNSUPPORTED_JOB_MODE -> "Unsupported Non-Real Job Rejected"
                GatewayErrorCode.INVALID_RECIPIENT -> "Recipient Validation Failure"
                GatewayErrorCode.MISSING_SMS_PERMISSION,
                GatewayErrorCode.SMS_PERMISSION_DENIED,
                GatewayErrorCode.SMS_PERMISSION_MISSING -> "Missing SMS Permission"
                GatewayErrorCode.NO_MOBILE_NETWORK,
                GatewayErrorCode.NO_SERVICE,
                GatewayErrorCode.RADIO_DISABLED,
                GatewayErrorCode.AIRPLANE_MODE -> "No Mobile Service"
                GatewayErrorCode.SIM_UNAVAILABLE -> "Selected SIM Unavailable"
                GatewayErrorCode.CLOCK_UNTRUSTED -> "Server Clock Untrusted"
                else -> "Pre-Begin Safety Gate Blocked"
            }
            diagnosticLogStore.logTelephony(
                title = diagTitle,
                summary = "Remote job ${job.jobId.take(8)}: $detail",
                severity = DiagnosticSeverity.WARN
            )
            releaseClaimBeforeBegin(
                creds = creds,
                api = api,
                record = claimedRecord,
                releaseErrorCode = mapReleaseErrorCode(errorCode),
                fallbackStatus = terminalStatus,
                fallbackErrorCode = errorCode,
                detail = detail
            )
            return
        }

        val dispatchSim = resolvedSim!!.sim
        val simSlotForApi = dispatchSim.backendSimSlotIndex
        val segmentCountForBegin = smsDispatcher.divideAndCountSegments(job.message, dispatchSim.subscriptionId)

        if (segmentCountForBegin < 1 || segmentCountForBegin > SafetyLimits.MAX_SMS_SEGMENTS) {
            val detail = "Native segmentation produced $segmentCountForBegin parts (allowed 1..${SafetyLimits.MAX_SMS_SEGMENTS})."
            releaseClaimBeforeBegin(
                creds = creds,
                api = api,
                record = claimedRecord,
                releaseErrorCode = GatewayErrorCode.SEGMENT_COUNT_INVALID.wireCode,
                fallbackStatus = MessageStatus.FAILED,
                fallbackErrorCode = GatewayErrorCode.SEGMENT_COUNT_INVALID,
                detail = detail
            )
            return
        }

        if (resolvedSim.isBackupFallback) {
            diagnosticLogStore.logTelephony(
                title = "Authorized Backup SIM Selected Pre-Begin",
                summary = "Primary SIM unavailable; selected operator-authorized Backup SIM ${dispatchSim.displaySlotNumber} (slot=$simSlotForApi, subId=${dispatchSim.subscriptionId}) before /begin.",
                severity = DiagnosticSeverity.WARN
            )
        }

        // Request authoritative server-side recipient & dispatch authorization via POST /api/v1/devices/jobs/{jobId}/begin
        // Retry with the exact same BeginJobRequest up to 2 more times within ~8s budget on network/timeout/5xx errors.
        diagnosticLogStore.logTelephony(
            title = "Requesting Server-Side /begin Authorization",
            summary = "Job ${job.jobId.take(8)} • To=$maskedRecipient • slot=$simSlotForApi • $segmentCountForBegin seg • /begin is sole recipient authority."
        )

        val beginRequest = BeginJobRequest(
            attemptId = job.attemptId,
            segmentCount = segmentCountForBegin,
            simSlot = simSlotForApi
        )
        val beginResult = executeBeginWithRetry(
            creds = creds,
            api = api,
            jobId = job.jobId,
            request = beginRequest
        )

        val beginData = when (beginResult) {
            is ApiResult.Failure -> {
                onApiFailure(beginResult)
                if (isRetryableBeginFailure(beginResult)) {
                    // Begin was never confirmed and NO dispatch intent was committed:
                    // never send SMS, release the claim with BEGIN_UNCONFIRMED, and schedule an expedited sync.
                    releaseClaimBeforeBegin(
                        creds = creds,
                        api = api,
                        record = claimedRecord,
                        releaseErrorCode = GatewayErrorCode.BEGIN_UNCONFIRMED.wireCode,
                        fallbackStatus = MessageStatus.CANCELLED,
                        fallbackErrorCode = GatewayErrorCode.BEGIN_UNCONFIRMED,
                        detail = "Begin authorization could not be confirmed after retries (${beginResult.code}). SMS was NOT submitted."
                    )
                    onBeginUnconfirmedNeedsSync()
                } else {
                    diagnosticLogStore.logTelephony(
                        title = "Backend /begin Rejected",
                        summary = "Backend rejected /begin for job ${job.jobId.take(8)}: ${beginResult.code} — ${beginResult.message}",
                        severity = DiagnosticSeverity.WARN
                    )
                    failRemoteJobBeforeSms(
                        claimedRecord,
                        MessageStatus.FAILED,
                        GatewayErrorCode.entries.firstOrNull { it.wireCode == beginResult.code }
                            ?: GatewayErrorCode.SMS_SEND_FAILED,
                        beginResult.message,
                        reportToBackend = false
                    )
                }
                return
            }
            is ApiResult.Success -> beginResult.data
        }

        // Verify /begin response integrity and server-clock deadline (sole recipient authority)
        val verifiedBegin = verifyBeginAuthorization(job, beginData)
        val authorizedUntilMs = when (verifiedBegin) {
            is BeginAuthorizationVerification.Rejected -> {
                diagnosticLogStore.logTelephony(
                    title = "Begin Authorization Verification Failed",
                    summary = verifiedBegin.detail,
                    severity = if (verifiedBegin.errorCode == GatewayErrorCode.AUTHORIZATION_MISMATCH) {
                        DiagnosticSeverity.ERROR
                    } else {
                        DiagnosticSeverity.WARN
                    }
                )
                failRemoteJobBeforeSms(
                    claimedRecord,
                    verifiedBegin.terminalStatus,
                    verifiedBegin.errorCode,
                    verifiedBegin.detail,
                    reportToBackend = false
                )
                return
            }
            is BeginAuthorizationVerification.Authorized -> verifiedBegin.authorizedUntilEpochMs
        }

        val authorizedRecord = claimedRecord.copy(
            segmentCount = segmentCountForBegin,
            authorizedUntilEpochMs = authorizedUntilMs,
            status = MessageStatus.SUBMITTING.wireValue,
            updatedAtEpochMs = clock()
        )
        messageRepository.updateMessage(authorizedRecord)
        diagnosticLogStore.logTelephony(
            title = "DISPATCH_AUTHORIZED",
            summary = "Backend /begin authorized job ${job.jobId.take(8)} until ${beginData.authorizedUntil} ($segmentCountForBegin seg, slot=$simSlotForApi)."
        )
        messageRepository.addTimelineEvent(
            messageId = job.jobId,
            status = MessageStatus.SUBMITTING,
            title = "Backend /begin authorization granted",
            detail = "Authorized by /begin until ${beginData.authorizedUntil} for $segmentCountForBegin segment(s) on SIM ${dispatchSim.displaySlotNumber} (slot=$simSlotForApi)."
        )

        // Recheck ALL local safety conditions, deadlines, and exact authorized SIM before durable commit
        val postBeginFailure = recheckLocalSafetyAfterBegin(
            job = job,
            expectedSessionToken = expectedSessionToken,
            expectedSimSubscriptionId = dispatchSim.subscriptionId,
            expectedSimSlotIndex = simSlotForApi,
            wasBackupSim = resolvedSim.isBackupFallback,
            expiresAtMs = expiresAtMs,
            authorizedUntilMs = authorizedUntilMs
        )
        if (postBeginFailure != null) {
            val (terminalStatus, errorCode, detail) = postBeginFailure
            diagnosticLogStore.logTelephony(
                title = "Post-Begin Safety Recheck Blocked",
                summary = "Remote job ${job.jobId.take(8)}: $detail",
                severity = DiagnosticSeverity.WARN
            )
            failRemoteJobBeforeSms(authorizedRecord, terminalStatus, errorCode, detail, reportToBackend = true)
            return
        }

        // Duplicate /begin / duplicate dispatch guard immediately before committing durable marker
        val latestStored = messageRepository.getByJobId(job.jobId)
        val attemptKey = "${job.jobId}:${job.attemptId}"
        if ((latestStored != null && latestStored.dispatchIntentCommitted) || attemptKey in dispatchedAttemptKeys) {
            diagnosticLogStore.logService(
                title = "Duplicate Begin Dispatch Blocked",
                summary = "Job ${job.jobId.take(8)} attempt ${job.attemptId.take(8)} already committed. Zero additional SmsManager calls.",
                severity = DiagnosticSeverity.WARN
            )
            return
        }

        messageRepository.initializeSegments(job.jobId, segmentCountForBegin)
        // Commit durable dispatch intent marker BEFORE invoking SmsManager
        dispatchedAttemptKeys.add(attemptKey)
        messageRepository.commitDispatchIntent(
            messageId = job.jobId,
            detail = "Committed durable dispatch-intent marker before SmsManager (attempt ${job.attemptId.take(8)}, subId=${dispatchSim.subscriptionId}, slot=$simSlotForApi)."
        )

        diagnosticLogStore.logTelephony(
            title = "SmsManager Invocation",
            summary = "Remote real SMS job=${job.jobId.take(8)} • To=$maskedRecipient • SIM ${dispatchSim.displaySlotNumber} (subId=${dispatchSim.subscriptionId}, slot=$simSlotForApi) • $segmentCountForBegin seg"
        )

        // Invoke SmsManager at most once for this attempt
        when (val result = smsDispatcher.dispatchRealSms(job.jobId, normalizedRecipient, job.message, dispatchSim.subscriptionId)) {
            is SmsDispatchResult.Submitted -> {
                onSmsSubmitted(clock())
                messageRepository.addTimelineEvent(
                    messageId = job.jobId,
                    status = MessageStatus.SUBMITTING,
                    title = "Submitted to SmsManager",
                    detail = "Awaiting native sent & delivery PendingIntent callbacks for ${result.actualSegmentCount} part(s)."
                )
            }
            is SmsDispatchResult.FailedBeforeSubmit -> {
                val failed = authorizedRecord.copy(
                    status = MessageStatus.FAILED.wireValue,
                    dispatchIntentCommitted = true,
                    failedParts = segmentCountForBegin,
                    deliveryConfirmationStatus = DeliveryConfirmationStatus.NOT_APPLICABLE.name,
                    errorCode = result.errorCode.wireCode,
                    errorMessage = result.message,
                    updatedAtEpochMs = clock()
                )
                messageRepository.updateMessage(failed)
                messageRepository.addTimelineEvent(
                    messageId = job.jobId,
                    status = MessageStatus.FAILED,
                    title = "SmsManager failed (${result.errorCode.wireCode})",
                    detail = result.message
                )
                messageRepository.enqueueRemoteEvent(
                    messageId = job.jobId,
                    jobId = job.jobId,
                    attemptId = job.attemptId,
                    status = MessageStatus.FAILED,
                    sentParts = 0,
                    deliveredParts = 0,
                    failedParts = segmentCountForBegin,
                    errorCode = result.errorCode.wireCode
                )
                onFlushPendingEvents()
            }
        }
    }

    /**
     * Resolves the SIM to use strictly BEFORE `/begin`:
     * 1. Primary SIM if configured, active, and slot in 0..8.
     * 2. Otherwise, Backup SIM ONLY if explicitly authorized (`backupSimAuthorized == true`),
     *    configured to a distinct active SIM, and slot in 0..8.
     * Never silently falls back to an unauthorized SIM.
     */
    internal fun resolveDispatchSim(
        settings: AppSettings,
        telemetry: DeviceTelemetry
    ): ResolvedDispatchSim? {
        val primary = settings.selectedSimSubscriptionId?.let { primarySubId ->
            telemetry.activeSims.firstOrNull {
                it.subscriptionId == primarySubId && it.isActive && it.backendSimSlotIndex in 0..8
            }
        }
        if (primary != null) {
            return ResolvedDispatchSim(sim = primary, isBackupFallback = false)
        }
        if (settings.backupSimAuthorized && settings.backupSimSubscriptionId != null) {
            val backup = telemetry.activeSims.firstOrNull {
                it.subscriptionId == settings.backupSimSubscriptionId && it.isActive && it.backendSimSlotIndex in 0..8
            }
            if (backup != null) {
                return ResolvedDispatchSim(sim = backup, isBackupFallback = true)
            }
        }
        return null
    }

    internal fun verifyBeginAuthorization(
        job: RemoteJobDto,
        beginData: BeginJobResponseData
    ): BeginAuthorizationVerification {
        if (beginData.jobId != job.jobId ||
            beginData.attemptId != job.attemptId ||
            !beginData.status.equals("submitting", ignoreCase = true)
        ) {
            return BeginAuthorizationVerification.Rejected(
                terminalStatus = MessageStatus.FAILED,
                errorCode = GatewayErrorCode.AUTHORIZATION_MISMATCH,
                detail = "Begin authorization mismatch (expected job=${job.jobId}, attempt=${job.attemptId}, status=submitting; got job=${beginData.jobId}, attempt=${beginData.attemptId}, status=${beginData.status})."
            )
        }
        val authorizedUntilMs = parseIsoEpochMs(beginData.authorizedUntil)
        if (!isDeadlineValidWithMargin(authorizedUntilMs)) {
            return BeginAuthorizationVerification.Rejected(
                terminalStatus = MessageStatus.EXPIRED,
                errorCode = GatewayErrorCode.EXPIRED_AUTHORIZATION,
                detail = "Backend authorization window (${beginData.authorizedUntil}) expired or untrusted before SMS dispatch."
            )
        }
        return BeginAuthorizationVerification.Authorized(beginData, authorizedUntilMs!!)
    }

    private fun validateBeforeBegin(
        job: RemoteJobDto,
        parsedMode: DispatchMode?,
        phoneResult: PhoneValidationResult,
        expiresAtMs: Long?,
        leaseExpiresAtMs: Long?,
        segmentCount: Int,
        expectedSessionToken: Long,
        resolvedSim: ResolvedDispatchSim?,
        telemetry: DeviceTelemetry
    ): Triple<MessageStatus, GatewayErrorCode, String>? {
        val now = clock()
        val session = sessionStatusProvider()
        val backendConfig = session.backendConfig

        if (expectedSessionToken != currentSessionTokenProvider()) {
            return Triple(MessageStatus.CANCELLED, GatewayErrorCode.STALE_SESSION, GatewayErrorCode.STALE_SESSION.defaultMessage)
        }
        if (job.jobId.isBlank() || job.attemptId.isBlank()) {
            return Triple(MessageStatus.FAILED, GatewayErrorCode.AUTHORIZATION_MISMATCH, "Claimed job is missing required jobId or attemptId.")
        }
        if (parsedMode == null) {
            return Triple(
                MessageStatus.FAILED,
                GatewayErrorCode.UNSUPPORTED_JOB_MODE,
                "Production V2 gateway rejects non-real job mode '${job.mode}'."
            )
        }
        if (backendConfig.serverClockOffsetMs == null) {
            return Triple(
                MessageStatus.RELEASED,
                GatewayErrorCode.CLOCK_UNTRUSTED,
                GatewayErrorCode.CLOCK_UNTRUSTED.defaultMessage
            )
        }
        if (!isDeadlineValidWithMargin(expiresAtMs)) {
            return Triple(MessageStatus.EXPIRED, GatewayErrorCode.EXPIRED_JOB, "Job expired at ${job.expiresAt}.")
        }
        if (!isDeadlineValidWithMargin(leaseExpiresAtMs)) {
            return Triple(MessageStatus.EXPIRED, GatewayErrorCode.EXPIRED_JOB, "Claim lease expired at ${job.leaseExpiresAt}.")
        }
        if (job.message.isBlank()) {
            return Triple(MessageStatus.FAILED, GatewayErrorCode.EMPTY_MESSAGE, GatewayErrorCode.EMPTY_MESSAGE.defaultMessage)
        }
        if (segmentCount > SafetyLimits.MAX_SMS_SEGMENTS) {
            return Triple(
                MessageStatus.FAILED,
                GatewayErrorCode.SEGMENT_LIMIT_EXCEEDED,
                "Message requires $segmentCount segments (max ${SafetyLimits.MAX_SMS_SEGMENTS})."
            )
        }
        if (phoneResult is PhoneValidationResult.Invalid) {
            return Triple(MessageStatus.FAILED, GatewayErrorCode.INVALID_RECIPIENT, phoneResult.reason)
        }
        val lastConfigSync = backendConfig.lastSyncedEpochMs
        if (lastConfigSync == null || (now - lastConfigSync) > SafetyLimits.MAX_BACKEND_CONFIG_STALENESS_MS) {
            return Triple(
                MessageStatus.CANCELLED,
                GatewayErrorCode.BACKEND_UNREACHABLE,
                "Backend runtime configuration is stale or missing. Waiting for fresh /sync."
            )
        }
        if (backendConfig.paused) {
            return Triple(MessageStatus.CANCELLED, GatewayErrorCode.BACKEND_PAUSED, GatewayErrorCode.BACKEND_PAUSED.defaultMessage)
        }
        if (!backendConfig.realSmsEnabled) {
            return Triple(
                MessageStatus.FAILED,
                GatewayErrorCode.REAL_SMS_DISABLED,
                "Backend reports realSmsEnabled=false. Real dispatch refused."
            )
        }
        if (!session.gatewayEnabled) {
            return Triple(
                MessageStatus.CANCELLED,
                GatewayErrorCode.REAL_SMS_DISABLED,
                "Gateway is disabled locally by administrator."
            )
        }
        if (!telemetry.hasTelephonyHardware || telemetry.isLikelyEmulator) {
            return Triple(MessageStatus.FAILED, GatewayErrorCode.UNSUPPORTED_DEVICE, GatewayErrorCode.UNSUPPORTED_DEVICE.defaultMessage)
        }
        if (!telemetry.smsPermissionGranted) {
            return Triple(MessageStatus.FAILED, GatewayErrorCode.MISSING_SMS_PERMISSION, GatewayErrorCode.MISSING_SMS_PERMISSION.defaultMessage)
        }
        if (telemetry.airplaneModeOn) {
            return Triple(MessageStatus.FAILED, GatewayErrorCode.RADIO_DISABLED, GatewayErrorCode.RADIO_DISABLED.defaultMessage)
        }
        if (!telemetry.mobileNetworkAvailable) {
            return Triple(MessageStatus.FAILED, GatewayErrorCode.NO_MOBILE_NETWORK, GatewayErrorCode.NO_MOBILE_NETWORK.defaultMessage)
        }
        if (resolvedSim == null) {
            return Triple(MessageStatus.FAILED, GatewayErrorCode.SIM_UNAVAILABLE, GatewayErrorCode.SIM_UNAVAILABLE.defaultMessage)
        }
        return null
    }

    private suspend fun recheckLocalSafetyAfterBegin(
        job: RemoteJobDto,
        expectedSessionToken: Long,
        expectedSimSubscriptionId: Int,
        expectedSimSlotIndex: Int,
        wasBackupSim: Boolean,
        expiresAtMs: Long?,
        authorizedUntilMs: Long?
    ): Triple<MessageStatus, GatewayErrorCode, String>? {
        val session = sessionStatusProvider()
        val backendConfig = session.backendConfig

        if (expectedSessionToken != currentSessionTokenProvider()) {
            return Triple(MessageStatus.CANCELLED, GatewayErrorCode.STALE_SESSION, GatewayErrorCode.STALE_SESSION.defaultMessage)
        }
        if (backendConfig.paused) {
            return Triple(MessageStatus.CANCELLED, GatewayErrorCode.BACKEND_PAUSED, GatewayErrorCode.BACKEND_PAUSED.defaultMessage)
        }
        if (!backendConfig.realSmsEnabled || !session.gatewayEnabled) {
            return Triple(MessageStatus.FAILED, GatewayErrorCode.REAL_SMS_DISABLED, GatewayErrorCode.REAL_SMS_DISABLED.defaultMessage)
        }
        if (!isDeadlineValidWithMargin(expiresAtMs)) {
            return Triple(MessageStatus.EXPIRED, GatewayErrorCode.EXPIRED_JOB, "Job expired at ${job.expiresAt} before SmsManager invocation.")
        }
        if (!isDeadlineValidWithMargin(authorizedUntilMs)) {
            return Triple(MessageStatus.EXPIRED, GatewayErrorCode.EXPIRED_AUTHORIZATION, GatewayErrorCode.EXPIRED_AUTHORIZATION.defaultMessage)
        }

        val freshTelemetry = telemetryProvider.refresh()
        val freshSettings = preferencesRepository.getSnapshot()
        if (!freshTelemetry.hasTelephonyHardware || freshTelemetry.isLikelyEmulator) {
            return Triple(MessageStatus.FAILED, GatewayErrorCode.UNSUPPORTED_DEVICE, GatewayErrorCode.UNSUPPORTED_DEVICE.defaultMessage)
        }
        if (!freshTelemetry.smsPermissionGranted) {
            return Triple(MessageStatus.FAILED, GatewayErrorCode.MISSING_SMS_PERMISSION, GatewayErrorCode.MISSING_SMS_PERMISSION.defaultMessage)
        }
        if (freshTelemetry.airplaneModeOn) {
            return Triple(MessageStatus.FAILED, GatewayErrorCode.RADIO_DISABLED, GatewayErrorCode.RADIO_DISABLED.defaultMessage)
        }
        if (!freshTelemetry.mobileNetworkAvailable) {
            return Triple(MessageStatus.FAILED, GatewayErrorCode.NO_MOBILE_NETWORK, GatewayErrorCode.NO_MOBILE_NETWORK.defaultMessage)
        }
        // Strict no-post-begin-switch invariant: the exact SIM authorized by /begin MUST still be configured & active
        val stillAuthorized = if (wasBackupSim) {
            freshSettings.backupSimAuthorized && freshSettings.backupSimSubscriptionId == expectedSimSubscriptionId
        } else {
            freshSettings.selectedSimSubscriptionId == expectedSimSubscriptionId
        }
        val activeSim = freshTelemetry.activeSims.firstOrNull { it.subscriptionId == expectedSimSubscriptionId }
        if (!stillAuthorized ||
            activeSim == null ||
            !activeSim.isActive ||
            activeSim.backendSimSlotIndex != expectedSimSlotIndex
        ) {
            return Triple(
                MessageStatus.FAILED,
                GatewayErrorCode.SIM_UNAVAILABLE,
                "Authorized SIM (slot=$expectedSimSlotIndex) changed or became unavailable after /begin. Post-begin SIM switching is forbidden."
            )
        }
        return null
    }

    private fun estimatedServerNowMs(): Long? {
        val offset = sessionStatusProvider().backendConfig.serverClockOffsetMs ?: return null
        return clock() + offset
    }

    private fun isDeadlineValidWithMargin(deadlineEpochMs: Long?): Boolean {
        if (deadlineEpochMs == null) return false
        val serverNow = estimatedServerNowMs() ?: return false
        val marginMs = sessionStatusProvider().backendConfig.clockUncertaintyMs.coerceAtLeast(0L)
        return (serverNow + marginMs) < deadlineEpochMs
    }

    private suspend fun executeBeginWithRetry(
        creds: PairedCredentials,
        api: GatewayApi,
        jobId: String,
        request: BeginJobRequest
    ): ApiResult<BeginJobResponseData> {
        val startMs = clock()
        var lastResult: ApiResult<BeginJobResponseData>? = null
        for (attempt in 1..MAX_BEGIN_ATTEMPTS) {
            val result = api.beginJob(
                baseUrl = creds.backendBaseUrl,
                deviceToken = creds.deviceToken,
                jobId = jobId,
                request = request
            )
            lastResult = result
            if (result is ApiResult.Success) {
                return result
            }
            val failure = result as ApiResult.Failure
            if (!isRetryableBeginFailure(failure)) {
                return failure
            }
            val elapsed = clock() - startMs
            if (attempt >= MAX_BEGIN_ATTEMPTS || elapsed >= beginRetryBudgetMs) {
                break
            }
            diagnosticLogStore.logTelephony(
                title = "Retrying /begin Authorization",
                summary = "Job ${jobId.take(8)} /begin attempt $attempt/$MAX_BEGIN_ATTEMPTS failed (${failure.code}); retrying with identical request.",
                severity = DiagnosticSeverity.WARN
            )
            val delayMs = (beginRetryBaseDelayMs * attempt).coerceAtMost((beginRetryBudgetMs - elapsed).coerceAtLeast(0L))
            if (delayMs > 0L) {
                delay(delayMs)
            }
        }
        return lastResult ?: ApiResult.Failure(
            code = GatewayErrorCode.BEGIN_UNCONFIRMED.wireCode,
            message = GatewayErrorCode.BEGIN_UNCONFIRMED.defaultMessage,
            isNetworkError = true
        )
    }

    private fun isRetryableBeginFailure(failure: ApiResult.Failure): Boolean {
        if (failure.isNetworkError || failure.httpStatus == null) return true
        return failure.httpStatus == 408 || failure.httpStatus == 429 || failure.httpStatus >= 500
    }

    private fun mapReleaseErrorCode(errorCode: GatewayErrorCode): String = when (errorCode) {
        GatewayErrorCode.MISSING_SMS_PERMISSION,
        GatewayErrorCode.SMS_PERMISSION_DENIED,
        GatewayErrorCode.SMS_PERMISSION_MISSING -> GatewayErrorCode.SMS_PERMISSION_MISSING.wireCode
        GatewayErrorCode.NO_MOBILE_NETWORK,
        GatewayErrorCode.NO_SERVICE -> GatewayErrorCode.NO_SERVICE.wireCode
        GatewayErrorCode.RADIO_DISABLED,
        GatewayErrorCode.AIRPLANE_MODE -> GatewayErrorCode.AIRPLANE_MODE.wireCode
        GatewayErrorCode.SEGMENT_LIMIT_EXCEEDED,
        GatewayErrorCode.EMPTY_MESSAGE,
        GatewayErrorCode.SEGMENT_COUNT_INVALID -> GatewayErrorCode.SEGMENT_COUNT_INVALID.wireCode
        else -> errorCode.wireCode
    }

    /**
     * Releases a claimed job strictly BEFORE `/begin` succeeded (never after dispatch intent).
     * Handles 200 (released), 409 CLAIM_MISMATCH (no-op), 404 (older backend fallback),
     * 422 INVALID_INPUT (bug log), and 429 RATE_LIMITED gracefully.
     */
    private suspend fun releaseClaimBeforeBegin(
        creds: PairedCredentials,
        api: GatewayApi,
        record: MessageRecordEntity,
        releaseErrorCode: String,
        fallbackStatus: MessageStatus,
        fallbackErrorCode: GatewayErrorCode,
        detail: String
    ) {
        val jobId = record.jobId
        val attemptId = record.attemptId
        if (jobId.isNullOrBlank() || attemptId.isNullOrBlank() || record.dispatchIntentCommitted) {
            failRemoteJobBeforeSms(record, fallbackStatus, fallbackErrorCode, detail, reportToBackend = false)
            return
        }

        val releaseResult = api.releaseJob(
            baseUrl = creds.backendBaseUrl,
            deviceToken = creds.deviceToken,
            jobId = jobId,
            request = ReleaseJobRequest(
                attemptId = attemptId,
                errorCode = releaseErrorCode
            )
        )

        when (releaseResult) {
            is ApiResult.Success -> {
                diagnosticLogStore.logService(
                    title = "JOB_RELEASED",
                    summary = "Released job ${jobId.take(8)} before dispatch (errorCode=$releaseErrorCode, status=${releaseResult.data.status})."
                )
                failRemoteJobBeforeSms(
                    record = record,
                    status = MessageStatus.RELEASED,
                    errorCode = fallbackErrorCode,
                    detail = "$detail Claim released to backend ($releaseErrorCode).",
                    reportToBackend = false
                )
            }
            is ApiResult.Failure -> {
                when {
                    releaseResult.httpStatus == 409 || releaseResult.code == "CLAIM_MISMATCH" -> {
                        diagnosticLogStore.logService(
                            title = "Release Claim Mismatch",
                            summary = "Backend reported 409 CLAIM_MISMATCH on release for job ${jobId.take(8)}; taking no further action.",
                            severity = DiagnosticSeverity.WARN
                        )
                        failRemoteJobBeforeSms(record, MessageStatus.RELEASED, fallbackErrorCode, detail, reportToBackend = false)
                    }
                    releaseResult.httpStatus == 404 -> {
                        diagnosticLogStore.logService(
                            title = "Release Endpoint Unavailable (404)",
                            summary = "Backend does not support /release yet; letting claim lapse for job ${jobId.take(8)} ($releaseErrorCode)."
                        )
                        failRemoteJobBeforeSms(record, fallbackStatus, fallbackErrorCode, detail, reportToBackend = false)
                    }
                    releaseResult.httpStatus == 422 || releaseResult.code == "INVALID_INPUT" -> {
                        diagnosticLogStore.logService(
                            title = "Release Request Rejected (422 INVALID_INPUT)",
                            summary = "Client bug releasing job ${jobId.take(8)} ($releaseErrorCode): ${releaseResult.message}. Letting claim lapse.",
                            severity = DiagnosticSeverity.ERROR
                        )
                        failRemoteJobBeforeSms(record, fallbackStatus, fallbackErrorCode, detail, reportToBackend = false)
                    }
                    releaseResult.httpStatus == 429 || releaseResult.isRateLimited -> {
                        onApiFailure(releaseResult)
                        diagnosticLogStore.logService(
                            title = "Release Rate-Limited (429)",
                            summary = "Rate-limited releasing job ${jobId.take(8)}; letting claim lapse.",
                            severity = DiagnosticSeverity.WARN
                        )
                        failRemoteJobBeforeSms(record, fallbackStatus, fallbackErrorCode, detail, reportToBackend = false)
                    }
                    else -> {
                        diagnosticLogStore.logService(
                            title = "Release Request Failed",
                            summary = "Release for job ${jobId.take(8)} failed (${releaseResult.code}); letting claim lapse.",
                            severity = DiagnosticSeverity.WARN
                        )
                        failRemoteJobBeforeSms(record, fallbackStatus, fallbackErrorCode, detail, reportToBackend = false)
                    }
                }
            }
        }
    }

    private suspend fun failRemoteJobBeforeSms(
        record: MessageRecordEntity,
        status: MessageStatus,
        errorCode: GatewayErrorCode,
        detail: String,
        reportToBackend: Boolean
    ) {
        val updated = record.copy(
            status = status.wireValue,
            deliveryConfirmationStatus = DeliveryConfirmationStatus.NOT_APPLICABLE.name,
            errorCode = errorCode.wireCode,
            errorMessage = detail,
            updatedAtEpochMs = clock()
        )
        messageRepository.updateMessage(updated)
        messageRepository.addTimelineEvent(
            messageId = record.id,
            status = status,
            title = "Job ${status.wireValue} (${errorCode.wireCode})",
            detail = detail
        )
        if (reportToBackend && record.jobId != null && record.attemptId != null) {
            val reportStatus = if (status == MessageStatus.UNKNOWN) MessageStatus.UNKNOWN else MessageStatus.FAILED
            messageRepository.enqueueRemoteEvent(
                messageId = record.id,
                jobId = record.jobId,
                attemptId = record.attemptId,
                status = reportStatus,
                sentParts = 0,
                deliveredParts = 0,
                failedParts = record.segmentCount,
                errorCode = errorCode.wireCode
            )
            onFlushPendingEvents()
        }
    }

    private fun parseIsoEpochMs(iso: String?): Long? {
        if (iso.isNullOrBlank()) return null
        return try {
            Instant.parse(iso).toEpochMilli()
        } catch (_: Exception) {
            null
        }
    }

    companion object {
        const val MAX_BEGIN_ATTEMPTS = 3
        const val DEFAULT_BEGIN_RETRY_BUDGET_MS = 8_000L
        const val DEFAULT_BEGIN_RETRY_BASE_DELAY_MS = 250L
    }
}
