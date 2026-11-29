package com.example

import com.example.data.network.ApiResult
import com.example.data.network.BeginJobRequest
import com.example.data.network.BeginJobResponseData
import com.example.data.network.GatewayApi
import com.example.data.network.GatewaySyncRequest
import com.example.data.network.GatewaySyncResponseData
import com.example.data.network.HealthData
import com.example.data.network.JobEventRequest
import com.example.data.network.JobEventResponseData
import com.example.data.network.PairDeviceRequest
import com.example.data.network.PairDeviceResponseData
import com.example.data.network.PushRegistrationRequest
import com.example.data.network.PushRegistrationResponseData
import com.example.data.network.ReleaseJobRequest
import com.example.data.network.ReleaseJobResponseData
import com.example.data.network.RemoteJobDto
import com.example.domain.GatewayErrorCode
import com.example.domain.SafetyLimits
import java.time.Instant
import java.util.UUID

/**
 * Isolated test-only V2 GatewayApi fake. Lives strictly in `app/src/test` and is never shipped in production APK.
 */
class FakeGatewayApiClient(
    private val clock: () -> Long = { System.currentTimeMillis() }
) : GatewayApi {

    var activePairingCode: String = DEFAULT_PAIRING_CODE
    val usedPairingCodes = mutableSetOf<String>()
    var issuedDeviceId: String? = null
    var issuedToken: String? = null
    var tokenRevoked: Boolean = false

    var paused: Boolean = false
    var realSmsEnabled: Boolean = true
    var recoveryIntervalSeconds: Int = SafetyLimits.DEFAULT_RECOVERY_INTERVAL_SECONDS
    var allowedTestNumbers: MutableSet<String> = mutableSetOf("+8801711000001")
    val oneTimeApprovedJobIds = mutableSetOf<String>()

    var simulateNetworkFailure: Boolean = false
    var simulateRateLimitRetryAfterSec: Long? = null
    var simulateEventConflict409: Boolean = false
    var simulateEventConflictCode: String = "INVALID_TRANSITION"
    var simulatePushFailureOnce: Boolean = false
    var simulatePushNotAcknowledgedOnce: Boolean = false
    var pushRegistrationStatus: String? = null

    val queuedJobs = ArrayDeque<RemoteJobDto>()
    val syncRequests = mutableListOf<GatewaySyncRequest>()
    val pushRegistrations = mutableListOf<PushRegistrationRequest>()
    val beginRequests = mutableListOf<Pair<String, BeginJobRequest>>()
    val releaseRequests = mutableListOf<Pair<String, ReleaseJobRequest>>()
    val receivedEvents = mutableListOf<JobEventRequest>()
    val seenEventIds = mutableSetOf<String>()

    var syncResponseInterceptor: ((GatewaySyncRequest) -> ApiResult<GatewaySyncResponseData>?)? = null
    var beginResponseInterceptor: ((jobId: String, request: BeginJobRequest) -> ApiResult<BeginJobResponseData>)? = null
    var releaseResponseInterceptor: ((jobId: String, request: ReleaseJobRequest) -> ApiResult<ReleaseJobResponseData>)? = null
    var eventResponseInterceptor: ((jobId: String, request: JobEventRequest) -> ApiResult<JobEventResponseData>?)? = null
    var onSyncCalled: ((GatewaySyncRequest) -> Unit)? = null

    fun enqueueJob(
        toE164: String,
        message: String,
        mode: String = "real",
        expiresInSeconds: Long = 300L,
        leaseSeconds: Long = 120L,
        oneTimeManualApproved: Boolean = false,
        jobId: String = "job_${UUID.randomUUID().toString().take(8)}",
        attemptId: String = "att_${UUID.randomUUID().toString().take(8)}"
    ): RemoteJobDto {
        val now = clock()
        val job = RemoteJobDto(
            jobId = jobId,
            attemptId = attemptId,
            to = toE164,
            message = message,
            mode = mode,
            expiresAt = Instant.ofEpochMilli(now + expiresInSeconds * 1000L).toString(),
            leaseExpiresAt = Instant.ofEpochMilli(now + leaseSeconds * 1000L).toString()
        )
        if (oneTimeManualApproved) {
            oneTimeApprovedJobIds.add(job.jobId)
        }
        queuedJobs.addLast(job)
        return job
    }

    fun reEnqueueExistingJob(job: RemoteJobDto) {
        queuedJobs.addLast(job)
    }

    override suspend fun checkHealth(baseUrl: String): ApiResult<HealthData> {
        if (simulateNetworkFailure) return networkFailure()
        return ApiResult.Success(
            HealthData(
                service = SafetyLimits.EXPECTED_SERVICE_NAME,
                environment = "production",
                apiVersion = SafetyLimits.EXPECTED_API_VERSION,
                status = "healthy"
            )
        )
    }

    override suspend fun pairDevice(
        baseUrl: String,
        request: PairDeviceRequest
    ): ApiResult<PairDeviceResponseData> {
        if (simulateNetworkFailure) return networkFailure()
        val code = request.pairingCode.trim()
        if (code == "EXPIRED-0000") {
            return ApiResult.Failure(
                code = GatewayErrorCode.EXPIRED_PAIRING_CODE.wireCode,
                message = GatewayErrorCode.EXPIRED_PAIRING_CODE.defaultMessage,
                httpStatus = 410
            )
        }
        if (code in usedPairingCodes || code != activePairingCode) {
            return ApiResult.Failure(
                code = GatewayErrorCode.INVALID_PAIRING_CODE.wireCode,
                message = GatewayErrorCode.INVALID_PAIRING_CODE.defaultMessage,
                httpStatus = 400
            )
        }
        usedPairingCodes.add(code)
        val devId = "dev_${UUID.randomUUID().toString().take(8)}"
        val tok = "tok_${UUID.randomUUID().toString().replace("-", "")}"
        issuedDeviceId = devId
        issuedToken = tok
        tokenRevoked = false
        return ApiResult.Success(
            PairDeviceResponseData(
                deviceId = devId,
                deviceToken = tok,
                recoveryIntervalSeconds = recoveryIntervalSeconds
            )
        )
    }

    override suspend fun registerPushTarget(
        baseUrl: String,
        deviceToken: String,
        request: PushRegistrationRequest
    ): ApiResult<PushRegistrationResponseData> {
        if (simulateNetworkFailure) return networkFailure()
        checkAuth(deviceToken)?.let { return it }
        if (simulatePushFailureOnce) {
            simulatePushFailureOnce = false
            return ApiResult.Failure(
                code = "PUSH_BACKEND_ERROR",
                message = "Temporary push registration error",
                httpStatus = 503
            )
        }
        pushRegistrations.add(request)
        val acked = if (simulatePushNotAcknowledgedOnce) {
            simulatePushNotAcknowledgedOnce = false
            false
        } else {
            true
        }
        return ApiResult.Success(
            PushRegistrationResponseData(
                registered = acked,
                updatedAt = Instant.ofEpochMilli(clock()).toString()
            )
        )
    }

    override suspend fun syncDevice(
        baseUrl: String,
        deviceToken: String,
        request: GatewaySyncRequest
    ): ApiResult<GatewaySyncResponseData> {
        if (simulateNetworkFailure) return networkFailure()
        checkAuth(deviceToken)?.let { return it }
        simulateRateLimitRetryAfterSec?.let { retrySec ->
            simulateRateLimitRetryAfterSec = null
            return ApiResult.Failure(
                code = GatewayErrorCode.RATE_LIMITED.wireCode,
                message = "Rate limit exceeded",
                httpStatus = 429,
                isRateLimited = true,
                retryAfterSeconds = retrySec
            )
        }
        syncRequests.add(request)
        onSyncCalled?.invoke(request)
        syncResponseInterceptor?.invoke(request)?.let { return it }

        val claimedJob = if (request.claim && !paused && queuedJobs.isNotEmpty()) {
            queuedJobs.removeFirst()
        } else {
            null
        }
        val moreEligible = !paused && queuedJobs.isNotEmpty()
        return ApiResult.Success(
            GatewaySyncResponseData(
                serverTime = Instant.ofEpochMilli(clock()).toString(),
                paused = paused,
                realSmsEnabled = realSmsEnabled,
                recoveryIntervalSeconds = recoveryIntervalSeconds,
                job = claimedJob,
                moreEligible = moreEligible,
                pushRegistration = pushRegistrationStatus
            )
        )
    }

    override suspend fun beginJob(
        baseUrl: String,
        deviceToken: String,
        jobId: String,
        request: BeginJobRequest
    ): ApiResult<BeginJobResponseData> {
        if (simulateNetworkFailure) return networkFailure()
        checkAuth(deviceToken)?.let { return it }
        beginRequests.add(jobId to request)
        beginResponseInterceptor?.let { return it(jobId, request) }

        if (paused) {
            return ApiResult.Failure(
                code = GatewayErrorCode.BACKEND_PAUSED.wireCode,
                message = GatewayErrorCode.BACKEND_PAUSED.defaultMessage,
                httpStatus = 403
            )
        }
        if (!realSmsEnabled) {
            return ApiResult.Failure(
                code = GatewayErrorCode.REAL_SMS_DISABLED.wireCode,
                message = GatewayErrorCode.REAL_SMS_DISABLED.defaultMessage,
                httpStatus = 403
            )
        }

        // Enforce server-side recipient policy (Strict Allowlist OR One-time Manual Approval)
        val recipientAllowed = jobId in oneTimeApprovedJobIds ||
            allowedTestNumbers.any { it.isNotBlank() } && jobId !in rejectedRecipientJobIds
        if (!recipientAllowed) {
            return ApiResult.Failure(
                code = GatewayErrorCode.RECIPIENT_NOT_ALLOWLISTED.wireCode,
                message = "Backend rejected recipient authorization.",
                httpStatus = 403
            )
        }

        return ApiResult.Success(
            BeginJobResponseData(
                jobId = jobId,
                attemptId = request.attemptId,
                status = "submitting",
                authorizedUntil = Instant.ofEpochMilli(clock() + 45_000L).toString()
            )
        )
    }

    val rejectedRecipientJobIds = mutableSetOf<String>()

    override suspend fun releaseJob(
        baseUrl: String,
        deviceToken: String,
        jobId: String,
        request: ReleaseJobRequest
    ): ApiResult<ReleaseJobResponseData> {
        if (simulateNetworkFailure) return networkFailure()
        checkAuth(deviceToken)?.let { return it }
        releaseRequests.add(jobId to request)
        releaseResponseInterceptor?.let { return it(jobId, request) }
        return ApiResult.Success(
            ReleaseJobResponseData(
                jobId = jobId,
                attemptId = request.attemptId,
                status = "queued"
            )
        )
    }

    override suspend fun reportJobEvent(
        baseUrl: String,
        deviceToken: String,
        jobId: String,
        request: JobEventRequest
    ): ApiResult<JobEventResponseData> {
        if (simulateNetworkFailure) return networkFailure()
        checkAuth(deviceToken)?.let { return it }
        eventResponseInterceptor?.invoke(jobId, request)?.let { return it }
        if (simulateEventConflict409) {
            return ApiResult.Failure(
                code = simulateEventConflictCode,
                message = "Server returned HTTP 409 ($simulateEventConflictCode)",
                httpStatus = 409,
                isConflict = true
            )
        }
        if (seenEventIds.add(request.eventId)) {
            receivedEvents.add(request)
        }
        return ApiResult.Success(
            JobEventResponseData(
                jobId = jobId,
                status = request.status,
                updatedAt = Instant.ofEpochMilli(clock()).toString()
            )
        )
    }

    private fun checkAuth(token: String): ApiResult.Failure? {
        if (tokenRevoked || issuedToken == null || token != issuedToken) {
            return ApiResult.Failure(
                code = GatewayErrorCode.REVOKED_DEVICE_TOKEN.wireCode,
                message = GatewayErrorCode.REVOKED_DEVICE_TOKEN.defaultMessage,
                httpStatus = 401,
                isTokenRevoked = true
            )
        }
        return null
    }

    private fun networkFailure(): ApiResult.Failure = ApiResult.Failure(
        code = GatewayErrorCode.BACKEND_UNREACHABLE.wireCode,
        message = "Simulated network outage",
        isNetworkError = true
    )

    companion object {
        const val DEFAULT_PAIRING_CODE = "TUKRI-V2-PAIR-9001"
        const val TEST_BASE_URL = "https://sms.tukri.bd"
    }
}
