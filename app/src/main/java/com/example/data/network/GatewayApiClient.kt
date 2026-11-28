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
            requestBodyForLog = null,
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
            requestBodyForLog = payload,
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
            requestBodyForLog = payload,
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
        val payload = json.encodeToString(request)
        return executeRequest(
            request = Request.Builder()
                .url("$validUrl/api/v1/devices/sync")
                .post(payload.toRequestBody(JSON_MEDIA_TYPE))
                .header("Accept", "application/json")
                .header("Authorization", "Bearer $deviceToken")
                .build(),
            requestBodyForLog = payload,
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
        return executeRequest(
            request = Request.Builder()
                .url("$validUrl/api/v1/devices/jobs/$jobId/begin")
                .post(payload.toRequestBody(JSON_MEDIA_TYPE))
                .header("Accept", "application/json")
                .header("Authorization", "Bearer $deviceToken")
                .build(),
            requestBodyForLog = payload,
            dataSerializer = BeginJobResponseData.serializer()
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
            requestBodyForLog = payload,
            dataSerializer = JobEventResponseData.serializer()
        )
    }

    private suspend fun <T> executeRequest(
        request: Request,
        requestBodyForLog: String?,
        dataSerializer: KSerializer<T>
    ): ApiResult<T> = withContext(Dispatchers.IO) {
        val startMs = System.currentTimeMillis()
        val path = request.url.encodedPath
        try {
            client.newCall(request).execute().use { response ->
                val rawBody = response.body?.string().orEmpty()
                val httpCode = response.code
                val retryAfterSec = response.header("Retry-After")?.trim()?.toLongOrNull()
                val elapsed = System.currentTimeMillis() - startMs

                diagnosticLogStore?.logHttp(
                    method = request.method,
                    path = path,
                    httpStatus = httpCode,
                    durationMs = elapsed,
                    requestPayload = requestBodyForLog,
                    responsePayload = rawBody.ifBlank { "<empty>" }
                )

                if (rawBody.isBlank()) {
                    return@withContext mapHttpFailure(httpCode, null, retryAfterSec)
                }

                val envelopeSerializer = ApiEnvelope.serializer(dataSerializer)
                val envelope = try {
                    json.decodeFromString(envelopeSerializer, rawBody)
                } catch (_: Exception) {
                    return@withContext mapHttpFailure(
                        httpCode,
                        ApiErrorPayload("INVALID_RESPONSE", "Backend returned malformed JSON (HTTP $httpCode)."),
                        retryAfterSec
                    )
                }

                if (response.isSuccessful && envelope.ok && envelope.data != null) {
                    ApiResult.Success(envelope.data, httpCode)
                } else {
                    mapHttpFailure(httpCode, envelope.error, retryAfterSec)
                }
            }
        } catch (e: IOException) {
            val elapsed = System.currentTimeMillis() - startMs
            diagnosticLogStore?.logHttp(
                method = request.method,
                path = path,
                httpStatus = null,
                durationMs = elapsed,
                requestPayload = requestBodyForLog,
                responsePayload = null,
                error = e.message ?: "Network unreachable"
            )
            ApiResult.Failure(
                code = GatewayErrorCode.BACKEND_UNREACHABLE.wireCode,
                message = "Network error communicating with backend: ${e.message ?: "unreachable"}",
                isNetworkError = true
            )
        } catch (e: Exception) {
            val elapsed = System.currentTimeMillis() - startMs
            diagnosticLogStore?.logHttp(
                method = request.method,
                path = path,
                httpStatus = null,
                durationMs = elapsed,
                requestPayload = requestBodyForLog,
                responsePayload = null,
                error = e.message ?: "Unexpected API error"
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

    companion object {
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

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
