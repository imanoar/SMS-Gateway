package com.example.data.network

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Shared Backend API Contract — V2 Production Gateway over /api/v1
 * HTTPS + JSON, camelCase fields, UTC ISO 8601 timestamps.
 */

@Serializable
data class ApiErrorPayload(
    val code: String,
    val message: String
)

@Serializable
data class ApiEnvelope<T>(
    val ok: Boolean,
    val data: T? = null,
    val error: ApiErrorPayload? = null
)

// GET /health
@Serializable
data class HealthData(
    val service: String,
    val environment: String,
    val apiVersion: String,
    val status: String
)

// POST /api/v1/devices/pair
@Serializable
data class PairDeviceRequest(
    val pairingCode: String,
    val deviceName: String,
    val appVersion: String
)

@Serializable
data class PairDeviceResponseData(
    val deviceId: String,
    val deviceToken: String,
    val recoveryIntervalSeconds: Int = 900,
    val pollIntervalSeconds: Int = 10,
    val heartbeatIntervalSeconds: Int = 30
)

// A. PUT /api/v1/devices/push-registration
@Serializable
data class PushRegistrationRequest(
    val provider: String = "fcm",
    val targetType: String, // "token" | "fid"
    val target: String,
    val appVersion: String
)

@Serializable
data class PushRegistrationResponseData(
    val registered: Boolean,
    val updatedAt: String
)

// B. POST /api/v1/devices/sync (Combined Gateway Sync & Claim)
@Serializable
data class SyncDiagnosticsDto(
    @SerialName("sdkInt") val androidSdk: Int,
    @SerialName("deviceIdle") val doze: Boolean,
    val powerSave: Boolean,
    @SerialName("batteryOptimizationIgnored") val batteryOptExempt: Boolean,
    val backgroundRestricted: Boolean,
    @SerialName("dataSaverRestricted") val dataSaver: Boolean,
    val standbyBucket: Int?,
    val charging: String?,
    @SerialName("notificationsPermitted") val notificationsEnabled: Boolean,
    val urgentAlertsEnabled: Boolean,
    val urgentAlertsReady: Boolean,
    val urgentChannelImportance: Int?,
    val playServicesVersion: Long?,
    val deprioritizedCount: Int,
    val lastDeprioritizedAt: Long?,
    val lastWakeReceivedAt: Long?,
    val lastWakeOriginalPriority: String?,
    val lastWakeDeliveredPriority: String?,
    val lastExitReason: String?,
    val networkValidated: Boolean
)

@Serializable
data class SyncWakeEchoDto(
    val messageId: String,
    val receivedAt: Long,
    val originalPriority: String,
    val deliveredPriority: String
)

@Serializable
data class GatewaySyncRequest(
    val appVersion: String,
    val batteryLevel: Int?,
    val smsPermission: Boolean,
    val ready: Boolean,
    val realArmed: Boolean,
    val simSlot: Int?,
    val network: String,
    val reason: String, // push | recovery | network | operator | drain
    val claim: Boolean,
    val diagnostics: SyncDiagnosticsDto? = null,
    val wake: SyncWakeEchoDto? = null
)

@Serializable
data class RemoteJobDto(
    val jobId: String,
    val attemptId: String,
    val to: String,
    val message: String,
    val mode: String, // Production mode is always "real"
    val expiresAt: String,
    val leaseExpiresAt: String
)

@Serializable
data class GatewaySyncResponseData(
    val serverTime: String,
    val paused: Boolean = false,
    val realSmsEnabled: Boolean = false,
    val recoveryIntervalSeconds: Int = 900,
    val moreEligible: Boolean = false,
    val job: RemoteJobDto? = null,
    val pushRegistration: String? = null // "registered" | "invalid" | "missing"
)

// C. POST /api/v1/devices/jobs/{jobId}/begin
@Serializable
data class BeginJobRequest(
    val attemptId: String,
    val segmentCount: Int,
    val simSlot: Int?
)

@Serializable
data class BeginJobResponseData(
    val jobId: String,
    val attemptId: String,
    val status: String,
    val authorizedUntil: String
)

// C2. POST /api/v1/devices/jobs/{jobId}/release (V2.0.4 optional extension; before begin / on unconfirmed begin)
@Serializable
data class ReleaseJobRequest(
    val attemptId: String,
    val errorCode: String
)

@Serializable
data class ReleaseJobResponseData(
    val jobId: String,
    val attemptId: String,
    val status: String
)

// D. POST /api/v1/devices/jobs/{jobId}/events
@Serializable
data class JobEventRequest(
    val attemptId: String,
    val eventId: String,
    val status: String, // sent | delivered | failed | unknown
    val sentParts: Int,
    val deliveredParts: Int,
    val failedParts: Int,
    val errorCode: String? = null
)

@Serializable
data class JobEventResponseData(
    val jobId: String,
    val status: String,
    val updatedAt: String
)
