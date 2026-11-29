package com.example.data.network

import com.example.diagnostics.DiagnosticLogStore
import com.example.domain.GatewayErrorCode
import com.example.domain.SafetyLimits
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.KSerializer
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.util.concurrent.TimeUnit

sealed interface ApiResult<out T> {
    data class Success<T>(val data: T, val httpStatus: Int = 200) : ApiResult<T>
    data class Failure(
        val code: String,
        val message: String,
        val httpStatus: Int? = null,
        val isTokenRevoked: Boolean = false,
        val isRateLimited: Boolean = false,
        val isConflict: Boolean = false,
        val retryAfterSeconds: Long? = null,
        val isNetworkError: Boolean = false
    ) : ApiResult<Nothing>
}

interface GatewayApi {
    suspend fun checkHealth(baseUrl: String): ApiResult<HealthData>
    suspend fun pairDevice(baseUrl: String, request: PairDeviceRequest): ApiResult<PairDeviceResponseData>
    suspend fun registerPushTarget(baseUrl: String, deviceToken: String, request: PushRegistrationRequest): ApiResult<PushRegistrationResponseData>
    suspend fun syncDevice(baseUrl: String, deviceToken: String, request: GatewaySyncRequest): ApiResult<GatewaySyncResponseData>
    suspend fun beginJob(baseUrl: String, deviceToken: String, jobId: String, request: BeginJobRequest): ApiResult<BeginJobResponseData>
    suspend fun releaseJob(baseUrl: String, deviceToken: String, jobId: String, request: ReleaseJobRequest): ApiResult<ReleaseJobResponseData>
    suspend fun reportJobEvent(baseUrl: String, deviceToken: String, jobId: String, request: JobEventRequest): ApiResult<JobEventResponseData>
}

object BackendUrlValidator {
    /**
     * Validates strict HTTPS URL and normalizes either a backend origin (https://sms.tukri.bd)
     * or an API base URL (https://sms.tukri.bd/api/v1) to a clean origin so /api/v1 is never appended twice.
     */
    fun validateHttpsBaseUrl(rawUrl: String): Result<String> {
        val trimmed = rawUrl.trim().trimEnd('/')
        if (trimmed.isEmpty()) {
            return Result.failure(IllegalArgumentException(GatewayErrorCode.INVALID_BACKEND_URL.defaultMessage))
        }
        val parsed = trimmed.toHttpUrlOrNull()
            ?: return Result.failure(IllegalArgumentException(GatewayErrorCode.INVALID_BACKEND_URL.defaultMessage))
        if (!parsed.isHttps) {
            return Result.failure(
                IllegalArgumentException("Backend URL must use HTTPS (TLS). Plaintext HTTP is rejected.")
            )
        }
        if (parsed.host.isBlank() || !parsed.host.contains(".")) {
            return Result.failure(
                IllegalArgumentException("Backend URL must contain a valid domain host (e.g. https://sms.tukri.bd).")
            )
        }
        if (parsed.username.isNotEmpty() || parsed.password.isNotEmpty()) {
            return Result.failure(
                IllegalArgumentException("Backend URL must not embed credentials.")
            )
        }
        val normalizedOrigin = if (trimmed.endsWith("/api/v1", ignoreCase = true)) {
            trimmed.dropLast("/api/v1".length).trimEnd('/')
        } else {
            trimmed
        }
        return Result.success(normalizedOrigin)
    }

    fun apiBaseUrl(originUrl: String): String =
        validateHttpsBaseUrl(originUrl).map { "$it/api/v1" }.getOrDefault(originUrl)

    fun validateHealthCompatibility(health: HealthData): Result<HealthData> {
        if (health.service != SafetyLimits.EXPECTED_SERVICE_NAME) {
            return Result.failure(
                IllegalArgumentException(
                    "Unexpected backend service '${health.service}'. Expected '${SafetyLimits.EXPECTED_SERVICE_NAME}'."
                )
            )
        }
        if (health.apiVersion != SafetyLimits.EXPECTED_API_VERSION) {
            return Result.failure(
                IllegalArgumentException(
                    "Incompatible API version '${health.apiVersion}'. This app requires v${SafetyLimits.EXPECTED_API_VERSION}."
                )
            )
        }
        if (!health.status.equals("healthy", ignoreCase = true)) {
            return Result.failure(
                IllegalArgumentException("Backend health status is '${health.status}' (not healthy).")
            )
        }
        return Result.success(health)
    }
}

/**
 * Production HTTPS OkHttp API client implementing the Tukri SMS Engine V2 shared API contract.
 * - Strict HTTPS enforcement (never disables TLS certificate validation).
 * - Never logs raw Bearer tokens, pairing codes, FCM targets, or SMS bodies.
 */
class HttpGatewayApiClient(
    private val client: OkHttpClient = defaultOkHttpClient(),
    private val json: Json = defaultJson(),
    private val diagnosticLogStore: DiagnosticLogStore? = null
) : GatewayApi {

    override suspend fun checkHealth(baseUrl: String): ApiResult<HealthData> {
        val validUrl = BackendUrlValidator.validateHttpsBaseUrl(baseUrl).getOrElse {
            return ApiResult.Failure(
                code = GatewayErrorCode.INVALID_BACKEND_URL.wireCode,
                message = it.message ?: GatewayErrorCode.INVALID_BACKEND_URL.defaultMessage
            )
        }
        val result = executeRequest(
            request = Request.Builder()
                .url("$validUrl/health")
                .get()
                .header("Accept", "application/json")
                .build(),
            dataSerializer = HealthData.serializer()
        )
        return when (result) {
            is ApiResult.Failure -> result
            is ApiResult.Success -> {
                BackendUrlValidator.validateHealthCompatibility(result.data).fold(
                    onSuccess = { ApiResult.Success(it, result.httpStatus) },
                    onFailure = { err ->
                        ApiResult.Failure(
                            code = GatewayErrorCode.INCOMPATIBLE_BACKEND.wireCode,
                            message = err.message ?: GatewayErrorCode.INCOMPATIBLE_BACKEND.defaultMessage,
                            httpStatus = result.httpStatus
                        )
                    }
                )
            }
        }
    }

    override suspend fun pairDevice(
        baseUrl: String,
        request: PairDeviceRequest
    ): ApiResult<PairDeviceResponseData> {
        val validUrl = BackendUrlValidator.validateHttpsBaseUrl(baseUrl).getOrElse {
            return ApiResult.Failure(
                code = GatewayErrorCode.INVALID_BACKEND_URL.wireCode,
                message = it.message ?: GatewayErrorCode.INVALID_BACKEND_URL.defaultMessage
            )
        }
        val payload = json.encodeToString(request)
        return executeRequest(
            request = Request.Builder()
                .url("$validUrl/api/v1/devices/pair")
                .post(payload.toRequestBody(JSON_MEDIA_TYPE))
                .header("Accept", "application/json")
                .build(),
            dataSerializer = PairDeviceResponseData.serializer()
        )
    }

    override suspend fun registerPushTarget(
        baseUrl: String,
        deviceToken: String,
        request: PushRegistrationRequest
    ): ApiResult<PushRegistrationResponseData> {
        val validUrl = BackendUrlValidator.validateHttpsBaseUrl(baseUrl).getOrElse {
            return ApiResult.Failure(
                code = GatewayErrorCode.INVALID_BACKEND_URL.wireCode,
                message = it.message ?: GatewayErrorCode.INVALID_BACKEND_URL.defaultMessage
            )
        }
        val payload = json.encodeToString(request)
        return executeRequest(
            request = Request.Builder()
                .url("$validUrl/api/v1/devices/push-registration")
                .put(payload.toRequestBody(JSON_MEDIA_TYPE))
                .header("Accept", "application/json")
                .header("Authorization", "Bearer $deviceToken")
                .build(),
            dataSerializer = PushRegistrationResponseData.serializer()
        )
    }

    override suspend fun syncDevice(
        baseUrl: String,
        deviceToken: String,
        request: GatewaySyncRequest
    ): ApiResult<GatewaySyncResponseData> {
        val validUrl = BackendUrlValidator.validateHttpsBaseUrl(baseUrl).getOrElse {
            return ApiResult.Failure(
                code = GatewayErrorCode.INVALID_BACKEND_URL.wireCode,
                message = it.message ?: GatewayErrorCode.INVALID_BACKEND_URL.defaultMessage
            )
        }
        val payload = encodeSyncRequestStrict(json, request)
        return executeRequest(
            request = Request.Builder()
                .url("$validUrl/api/v1/devices/sync")
                .post(payload.toRequestBody(JSON_MEDIA_TYPE))
                .header("Accept", "application/json")
                .header("Authorization", "Bearer $deviceToken")
                .build(),
            dataSerializer = GatewaySyncResponseData.serializer()
        )
    }

    override suspend fun beginJob(
        baseUrl: String,
        deviceToken: String,
        jobId: String,
        request: BeginJobRequest
    ): ApiResult<BeginJobResponseData> {
        val validUrl = BackendUrlValidator.validateHttpsBaseUrl(baseUrl).getOrElse {
            return ApiResult.Failure(
                code = GatewayErrorCode.INVALID_BACKEND_URL.wireCode,
                message = it.message ?: GatewayErrorCode.INVALID_BACKEND_URL.defaultMessage
            )
        }
        val payload = json.encodeToString(request)
        val beginClient = client.newBuilder()
            .callTimeout(BEGIN_CALL_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .build()
        return executeRequest(
            request = Request.Builder()
                .url("$validUrl/api/v1/devices/jobs/$jobId/begin")
                .post(payload.toRequestBody(JSON_MEDIA_TYPE))
                .header("Accept", "application/json")
                .header("Authorization", "Bearer $deviceToken")
                .build(),
            dataSerializer = BeginJobResponseData.serializer(),
            httpClient = beginClient
        )
    }

    override suspend fun releaseJob(
        baseUrl: String,
        deviceToken: String,
        jobId: String,
        request: ReleaseJobRequest
    ): ApiResult<ReleaseJobResponseData> {
        val validUrl = BackendUrlValidator.validateHttpsBaseUrl(baseUrl).getOrElse {
            return ApiResult.Failure(
                code = GatewayErrorCode.INVALID_BACKEND_URL.wireCode,
                message = it.message ?: GatewayErrorCode.INVALID_BACKEND_URL.defaultMessage
            )
        }
        val payload = json.encodeToString(request)
        return executeRequest(
            request = Request.Builder()
                .url("$validUrl/api/v1/devices/jobs/$jobId/release")
                .post(payload.toRequestBody(JSON_MEDIA_TYPE))
                .header("Accept", "application/json")
                .header("Authorization", "Bearer $deviceToken")
                .build(),
            dataSerializer = ReleaseJobResponseData.serializer()
        )
    }

    override suspend fun reportJobEvent(
        baseUrl: String,
        deviceToken: String,
        jobId: String,
        request: JobEventRequest
    ): ApiResult<JobEventResponseData> {
        val validUrl = BackendUrlValidator.validateHttpsBaseUrl(baseUrl).getOrElse {
            return ApiResult.Failure(
                code = GatewayErrorCode.INVALID_BACKEND_URL.wireCode,
                message = it.message ?: GatewayErrorCode.INVALID_BACKEND_URL.defaultMessage
            )
        }
        val payload = json.encodeToString(request)
        return executeRequest(
            request = Request.Builder()
                .url("$validUrl/api/v1/devices/jobs/$jobId/events")
                .post(payload.toRequestBody(JSON_MEDIA_TYPE))
                .header("Accept", "application/json")
                .header("Authorization", "Bearer $deviceToken")
                .build(),
            dataSerializer = JobEventResponseData.serializer()
        )
    }

    private suspend fun <T> executeRequest(
        request: Request,
        dataSerializer: KSerializer<T>,
        httpClient: OkHttpClient = client
    ): ApiResult<T> = withContext(Dispatchers.IO) {
        val startMs = System.currentTimeMillis()
        val path = request.url.encodedPath
        try {
            httpClient.newCall(request).execute().use { response ->
                val rawBody = response.body?.string().orEmpty()
                val httpCode = response.code
                val retryAfterSec = response.header("Retry-After")?.trim()?.toLongOrNull()
                val elapsed = System.currentTimeMillis() - startMs

                if (rawBody.isBlank()) {
                    val failure = mapHttpFailure(httpCode, null, retryAfterSec)
                    diagnosticLogStore?.logHttpMetadata(
                        method = request.method,
                        path = path,
                        httpStatus = httpCode,
                        errorCode = failure.code,
                        durationMs = elapsed
                    )
                    return@withContext failure
                }

                val envelopeSerializer = ApiEnvelope.serializer(dataSerializer)
                val envelope = try {
                    json.decodeFromString(envelopeSerializer, rawBody)
                } catch (_: Exception) {
                    val failure = mapHttpFailure(
                        httpCode,
                        ApiErrorPayload("INVALID_RESPONSE", "Backend returned malformed JSON (HTTP $httpCode)."),
                        retryAfterSec
                    )
                    diagnosticLogStore?.logHttpMetadata(
                        method = request.method,
                        path = path,
                        httpStatus = httpCode,
                        errorCode = failure.code,
                        durationMs = elapsed
                    )
                    return@withContext failure
                }

                if (response.isSuccessful && envelope.ok && envelope.data != null) {
                    diagnosticLogStore?.logHttpMetadata(
                        method = request.method,
                        path = path,
                        httpStatus = httpCode,
                        errorCode = null,
                        durationMs = elapsed
                    )
                    ApiResult.Success(envelope.data, httpCode)
                } else {
                    val failure = mapHttpFailure(httpCode, envelope.error, retryAfterSec)
                    diagnosticLogStore?.logHttpMetadata(
                        method = request.method,
                        path = path,
                        httpStatus = httpCode,
                        errorCode = failure.code,
                        durationMs = elapsed
                    )
                    failure
                }
            }
        } catch (e: IOException) {
            val elapsed = System.currentTimeMillis() - startMs
            diagnosticLogStore?.logHttpMetadata(
                method = request.method,
                path = path,
                httpStatus = null,
                errorCode = "NETWORK_IO_ERROR",
                durationMs = elapsed
            )
            ApiResult.Failure(
                code = GatewayErrorCode.BACKEND_UNREACHABLE.wireCode,
                message = "Network error communicating with backend: ${e.message ?: "unreachable"}",
                isNetworkError = true
            )
        } catch (e: Exception) {
            val elapsed = System.currentTimeMillis() - startMs
            diagnosticLogStore?.logHttpMetadata(
                method = request.method,
                path = path,
                httpStatus = null,
                errorCode = "UNEXPECTED_API_ERROR",
                durationMs = elapsed
            )
            ApiResult.Failure(
                code = GatewayErrorCode.BACKEND_UNREACHABLE.wireCode,
                message = "Unexpected API error: ${e.message ?: "unknown"}",
                isNetworkError = false
            )
        }
    }

    private fun mapHttpFailure(
        httpCode: Int,
        error: ApiErrorPayload?,
        retryAfterSeconds: Long? = null
    ): ApiResult.Failure {
        val wireCode = error?.code?.uppercase()
        val isRevoked = httpCode == 401 || wireCode in setOf("TOKEN_REVOKED", "REVOKED_DEVICE_TOKEN", "UNAUTHORIZED", "INVALID_TOKEN")
        val isRateLimit = httpCode == 429 || wireCode == "RATE_LIMITED"
        val isConflict = httpCode == 409
        val resolvedCode = when {
            wireCode != null -> wireCode
            httpCode == 401 -> GatewayErrorCode.REVOKED_DEVICE_TOKEN.wireCode
            httpCode == 429 -> GatewayErrorCode.RATE_LIMITED.wireCode
            else -> "HTTP_$httpCode"
        }
        val resolvedMessage = error?.message ?: when (httpCode) {
            401 -> GatewayErrorCode.REVOKED_DEVICE_TOKEN.defaultMessage
            429 -> GatewayErrorCode.RATE_LIMITED.defaultMessage
            else -> "Backend rejected request with HTTP $httpCode."
        }
        return ApiResult.Failure(
            code = resolvedCode,
            message = resolvedMessage,
            httpStatus = httpCode,
            isTokenRevoked = isRevoked,
            isRateLimited = isRateLimit,
            isConflict = isConflict,
            retryAfterSeconds = retryAfterSeconds,
            isNetworkError = false
        )
    }

    @kotlinx.serialization.Serializable
    private data class PlainGatewaySyncRequest(
        val appVersion: String,
        val batteryLevel: Int?,
        val smsPermission: Boolean,
        val ready: Boolean,
        val realArmed: Boolean,
        val simSlot: Int?,
        val network: String,
        val reason: String,
        val claim: Boolean
    )

    @kotlinx.serialization.Serializable
    private data class DiagnosticsOnlyGatewaySyncRequest(
        val appVersion: String,
        val batteryLevel: Int?,
        val smsPermission: Boolean,
        val ready: Boolean,
        val realArmed: Boolean,
        val simSlot: Int?,
        val network: String,
        val reason: String,
        val claim: Boolean,
        val diagnostics: SyncDiagnosticsDto
    )

    @kotlinx.serialization.Serializable
    private data class WakeOnlyGatewaySyncRequest(
        val appVersion: String,
        val batteryLevel: Int?,
        val smsPermission: Boolean,
        val ready: Boolean,
        val realArmed: Boolean,
        val simSlot: Int?,
        val network: String,
        val reason: String,
        val claim: Boolean,
        val wake: SyncWakeEchoDto
    )

    companion object {
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        const val BEGIN_CALL_TIMEOUT_SECONDS = 8L

        /**
         * Encodes [GatewaySyncRequest] while keeping `explicitNulls = true` for V2.0.3 fields
         * (`batteryLevel`, `simSlot`) and strictly omitting optional top-level extension keys
         * (`diagnostics`, `wake`) when they are null, so older strict-schema backends never see
         * unknown top-level keys on plain syncs or 422 fallback retries.
         */
        fun encodeSyncRequestStrict(json: Json, request: GatewaySyncRequest): String {
            val diag = request.diagnostics
            val wake = request.wake
            return when {
                diag == null && wake == null -> json.encodeToString(
                    PlainGatewaySyncRequest(
                        appVersion = request.appVersion,
                        batteryLevel = request.batteryLevel,
                        smsPermission = request.smsPermission,
                        ready = request.ready,
                        realArmed = request.realArmed,
                        simSlot = request.simSlot,
                        network = request.network,
                        reason = request.reason,
                        claim = request.claim
                    )
                )
                diag != null && wake == null -> json.encodeToString(
                    DiagnosticsOnlyGatewaySyncRequest(
                        appVersion = request.appVersion,
                        batteryLevel = request.batteryLevel,
                        smsPermission = request.smsPermission,
                        ready = request.ready,
                        realArmed = request.realArmed,
                        simSlot = request.simSlot,
                        network = request.network,
                        reason = request.reason,
                        claim = request.claim,
                        diagnostics = diag
                    )
                )
                diag == null && wake != null -> json.encodeToString(
                    WakeOnlyGatewaySyncRequest(
                        appVersion = request.appVersion,
                        batteryLevel = request.batteryLevel,
                        smsPermission = request.smsPermission,
                        ready = request.ready,
                        realArmed = request.realArmed,
                        simSlot = request.simSlot,
                        network = request.network,
                        reason = request.reason,
                        claim = request.claim,
                        wake = wake
                    )
                )
                else -> json.encodeToString(request)
            }
        }

        fun defaultJson(): Json = Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
            explicitNulls = true
        }

        fun defaultOkHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .writeTimeout(20, TimeUnit.SECONDS)
            .retryOnConnectionFailure(false) // Never blindly retry POST/PUT mutations at transport layer
            .build()
    }
}
