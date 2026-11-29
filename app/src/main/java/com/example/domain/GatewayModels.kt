package com.example.domain

enum class MessageSource(val wireValue: String) {
    LOCAL("local"),
    REMOTE("remote");

    companion object {
        fun fromWire(value: String): MessageSource =
            entries.firstOrNull { it.wireValue.equals(value, ignoreCase = true) } ?: LOCAL
    }
}

enum class DispatchMode(val wireValue: String) {
    REAL("real");

    companion object {
        /**
         * Production V2 strictly permits real authorized SMS jobs only.
         * Returns null for any non-real mode (including legacy "simulate"/"simulation").
         */
        fun fromProductionWireStrict(value: String): DispatchMode? = when (value.trim().lowercase()) {
            "real" -> REAL
            else -> null
        }
    }
}

enum class MessageStatus(val wireValue: String) {
    QUEUED("queued"),
    CLAIMED("claimed"),
    SUBMITTING("submitting"),
    SENT("sent"),
    DELIVERED("delivered"),
    SIMULATED("simulated"), // Preserved strictly for rendering legacy v1.x Room history rows
    FAILED("failed"),
    UNKNOWN("unknown"),
    EXPIRED("expired"),
    CANCELLED("cancelled"),
    RELEASED("released");

    val isTerminal: Boolean
        get() = this in setOf(DELIVERED, SIMULATED, FAILED, UNKNOWN, EXPIRED, CANCELLED, RELEASED)

    val isReportableRemoteEvent: Boolean
        get() = this in setOf(SENT, DELIVERED, FAILED, UNKNOWN)

    companion object {
        fun fromWire(value: String): MessageStatus =
            entries.firstOrNull { it.wireValue.equals(value, ignoreCase = true) } ?: UNKNOWN
    }
}

enum class DeliveryConfirmationStatus(val label: String) {
    PENDING("Awaiting delivery report"),
    CONFIRMED("Delivery confirmed"),
    UNAVAILABLE("Delivery confirmation unavailable"),
    NOT_APPLICABLE("Not applicable");

    companion object {
        fun fromName(value: String): DeliveryConfirmationStatus =
            entries.firstOrNull { it.name == value } ?: NOT_APPLICABLE
    }
}

enum class ThemePreference(val label: String) {
    SYSTEM("System Default"),
    LIGHT("Light"),
    DARK("Dark");

    companion object {
        fun fromName(value: String): ThemePreference =
            entries.firstOrNull { it.name == value } ?: SYSTEM
    }
}

enum class SyncReason(val wireValue: String, val label: String) {
    PUSH("push", "FCM Wake-up"),
    RECOVERY("recovery", "Periodic Recovery"),
    NETWORK("network", "Network Reconnect"),
    OPERATOR("operator", "Operator Sync"),
    DRAIN("drain", "Queue Drain");

    companion object {
        fun fromWire(value: String?): SyncReason =
            entries.firstOrNull { it.wireValue.equals(value, ignoreCase = true) } ?: RECOVERY
    }
}

/**
 * Push target registration mode coordinated with the Cloudflare backend.
 * Production V2.0.1 defaults to modern FCM-registered Firebase Installation IDs (`fid`)
 * via `firebase_messaging_installation_id_enabled=true`.
 */
enum class PushTargetType(val wireValue: String, val label: String) {
    FID("fid", "Firebase Installation ID (FID)"),
    TOKEN("token", "Legacy FCM Token");

    companion object {
        fun fromWire(value: String?): PushTargetType =
            entries.firstOrNull { it.wireValue.equals(value, ignoreCase = true) } ?: FID
    }
}

enum class PushRegistrationState(val label: String) {
    UNCONFIGURED("Firebase Config Missing / Invalid"),
    NOT_REGISTERED("Awaiting FCM Registration"),
    REGISTERING("Registering with FCM / Backend…"),
    FCM_REGISTERED_UNPAIRED("FCM Registered (Awaiting Pairing)"),
    FCM_REGISTERED_BACKEND_PENDING("FCM Registered (Backend Upload Pending)"),
    REGISTERED("Registered & Backend Acknowledged"),
    FAILED("Registration Failed"),
    REVOKED("Device Token Revoked — Re-pair Required")
}

data class PushRegistrationHealth(
    val state: PushRegistrationState = PushRegistrationState.NOT_REGISTERED,
    val targetType: PushTargetType = PushTargetType.FID,
    val firebaseConfigLoaded: Boolean = false,
    val firebaseInitialized: Boolean = false,
    val firebaseProjectId: String? = null,
    val firebaseProjectNumber: String? = null,
    val fcmRegistered: Boolean = false,
    val backendRegistered: Boolean = false,
    val lastFcmRegisteredEpochMs: Long? = null,
    val lastRegisteredEpochMs: Long? = null,
    val lastWakeUpEpochMs: Long? = null,
    val lastError: String? = null
) {
    val isFirebaseConfigured: Boolean
        get() = firebaseConfigLoaded && firebaseInitialized
}

enum class BackendConnectionState(
    val shortBadge: String,
    val label: String
) {
    CONNECTED_RECENTLY_SYNCED("CONNECTED", "Connected • Recently Synced"),
    READY_AWAITING_WAKEUP("READY", "Ready • Awaiting Wake-up"),
    SYNCING("SYNCING", "Syncing…"),
    STALE_SYNC_OVERDUE("SYNC OVERDUE", "Stale • Sync Overdue"),
    NO_NETWORK("NO NETWORK", "No Network"),
    BACKEND_UNREACHABLE("UNREACHABLE", "Backend Unreachable"),
    AUTHENTICATION_FAILED("AUTH FAILED", "Authentication Failed"),
    DISABLED("DISABLED", "Disabled"),
    UNPAIRED("UNPAIRED", "Unpaired")
}

data class BackgroundWorkerHealth(
    val periodicRecoveryScheduled: Boolean = false,
    val recoveryIntervalSeconds: Int = SafetyLimits.DEFAULT_RECOVERY_INTERVAL_SECONDS,
    val isSyncRunning: Boolean = false,
    val lastSyncReason: SyncReason? = null,
    val lastSyncReady: Boolean? = null,
    val lastSyncEpochMs: Long? = null,
    val lastPushSyncEpochMs: Long? = null,
    val lastRecoverySyncEpochMs: Long? = null,
    val lastJobClaimEpochMs: Long? = null,
    val lastSmsSubmittedEpochMs: Long? = null,
    val lastDeliveryCallbackEpochMs: Long? = null,
    val lastWakePersistedEpochMs: Long? = null,
    val lastWorkEnqueuedEpochMs: Long? = null,
    val lastWorkStartedEpochMs: Long? = null,
    val lastWorkBlockedOrDelayedEpochMs: Long? = null,
    val lastBackendSyncStartedEpochMs: Long? = null,
    val lastBackendSyncFailedEpochMs: Long? = null,
    val lastEventUploadSucceededEpochMs: Long? = null,
    val lastWorkId: String? = null,
    val lastWorkState: String? = null,
    val lastWorkRunAttempt: Int? = null,
    val liveUniqueSyncWorkState: String? = null,
    val livePeriodicRecoveryWorkState: String? = null,
    val lastWorkSummary: String = "Idle",
    val lastFcmOriginalPriority: String? = null,
    val lastFcmDeliveredPriority: String? = null,
    val lastFcmDeprioritized: Boolean = false,
    val deprioritizedCount: Int = 0,
    val lastDeprioritizedAtEpochMs: Long? = null,
    val lastWorkExpeditedRequested: Boolean? = null,
    val lastDeletedMessagesEpochMs: Long? = null
)

enum class GatewayErrorCode(val wireCode: String, val defaultMessage: String) {
    MISSING_SMS_PERMISSION("MISSING_SMS_PERMISSION", "SEND_SMS permission has not been granted."),
    SMS_PERMISSION_DENIED("SMS_PERMISSION_DENIED", "SMS permission was denied or revoked by Android."),
    UNSUPPORTED_DEVICE("UNSUPPORTED_DEVICE", "This device does not support physical telephony SMS."),
    SIM_UNAVAILABLE("SIM_UNAVAILABLE", "Selected SIM card is unavailable or removed. Silent SIM switching is disabled."),
    NO_MOBILE_NETWORK("NO_MOBILE_NETWORK", "No mobile cellular network signal is available."),
    RADIO_DISABLED("RADIO_DISABLED", "Cellular radio is disabled or Airplane Mode is active."),
    INVALID_RECIPIENT("INVALID_RECIPIENT", "Recipient must be a valid Bangladeshi mobile number (+8801XXXXXXXXX)."),
    EMPTY_MESSAGE("EMPTY_MESSAGE", "SMS message body cannot be empty."),
    SEGMENT_LIMIT_EXCEEDED("SEGMENT_LIMIT_EXCEEDED", "Message exceeds the maximum allowed 3 SMS segments."),
    UNSUPPORTED_JOB_MODE("UNSUPPORTED_JOB_MODE", "Production gateway only processes authorized real SMS jobs."),
    SMS_SEND_FAILED("SMS_SEND_FAILED", "Carrier or modem rejected the SMS submission."),
    PARTIAL_MULTIPART_RESULT("PARTIAL_MULTIPART_RESULT", "Only some multipart SMS segments succeeded. Marked unknown to prevent duplicates."),
    NO_DELIVERY_REPORT("NO_DELIVERY_REPORT", "Carrier did not provide a delivery confirmation report."),
    CALLBACK_TIMEOUT("CALLBACK_TIMEOUT", "Native SmsManager callback did not arrive within timeout. Marked unknown to prevent duplicate resend."),
    BACKEND_UNREACHABLE("BACKEND_UNREACHABLE", "Unable to reach the configured Tukri SMS backend."),
    INVALID_BACKEND_URL("INVALID_BACKEND_URL", "Backend URL must be a valid HTTPS URL (e.g., https://sms.tukri.bd)."),
    INCOMPATIBLE_BACKEND("INCOMPATIBLE_BACKEND", "Backend service name, status, or API version is incompatible with v1."),
    INVALID_PAIRING_CODE("INVALID_PAIRING_CODE", "Pairing code is invalid or already used."),
    EXPIRED_PAIRING_CODE("EXPIRED_PAIRING_CODE", "Pairing code has expired. Generate a new code on the backend."),
    UNAUTHORIZED_DEVICE("UNAUTHORIZED_DEVICE", "Device is not paired or credentials are missing."),
    REVOKED_DEVICE_TOKEN("REVOKED_DEVICE_TOKEN", "Device token was rejected or revoked by the backend. Re-pair required."),
    EXPIRED_JOB("EXPIRED_JOB", "Job or claim lease expired before SMS submission could begin."),
    EXPIRED_AUTHORIZATION("EXPIRED_AUTHORIZATION", "Backend begin-submission authorization expired before dispatch."),
    AUTHORIZATION_MISMATCH("AUTHORIZATION_MISMATCH", "Backend begin response did not match claimed job, attempt, or submitting state."),
    RATE_LIMITED("RATE_LIMITED", "Backend API rate limit reached. Backing off automatically."),
    BACKEND_PAUSED("BACKEND_PAUSED", "Backend has enabled emergency pause. Remote dispatch halted."),
    REAL_SMS_DISABLED("REAL_SMS_DISABLED", "Real SMS is disabled on the backend or gateway is disabled locally."),
    RECIPIENT_NOT_ALLOWLISTED("RECIPIENT_NOT_ALLOWLISTED", "Backend rejected recipient authorization."),
    UNKNOWN_SUBMISSION_OUTCOME("UNKNOWN_SUBMISSION_OUTCOME", "SMS submission outcome could not be verified after interruption. Automatic resend blocked."),
    STALE_SESSION("STALE_SESSION", "Gateway was disabled or changed before job execution."),
    PUSH_UNCONFIGURED("PUSH_UNCONFIGURED", "Firebase Cloud Messaging configuration (google-services.json) is missing."),
    PUSH_REGISTRATION_FAILED("PUSH_REGISTRATION_FAILED", "Unable to register FCM push target with backend."),
    BEGIN_UNCONFIRMED("BEGIN_UNCONFIRMED", "Could not confirm begin authorization with backend before dispatch."),
    CLOCK_UNTRUSTED("CLOCK_UNTRUSTED", "Server time could not be parsed; job deadline cannot be trusted."),
    SEGMENT_COUNT_INVALID("SEGMENT_COUNT_INVALID", "Message segment count is invalid or exceeds safety limit."),
    AIRPLANE_MODE("AIRPLANE_MODE", "Airplane Mode is active on the device."),
    NO_SERVICE("NO_SERVICE", "No cellular mobile network service available."),
    SMS_PERMISSION_MISSING("SMS_PERMISSION_MISSING", "SEND_SMS permission is missing.")
}

enum class LocalRecipientPolicy(val label: String, val shortLabel: String) {
    MANUAL_AUTHORIZED("Manual Authorized Recipient Mode", "Manual Authorized"),
    STRICT_ALLOWLIST("Strict Allowlist Mode", "Strict Allowlist");

    companion object {
        fun fromName(value: String): LocalRecipientPolicy =
            entries.firstOrNull { it.name == value } ?: MANUAL_AUTHORIZED
    }
}

data class SimSlotInfo(
    val subscriptionId: Int,
    val simSlotIndex: Int, // 0-based hardware & backend index; UI displays displaySlotNumber (simSlotIndex + 1)
    val carrierName: String,
    val displayName: String,
    val isActive: Boolean,
    val isSmsCapable: Boolean,
    val statusDescription: String
) {
    val displaySlotNumber: Int get() = simSlotIndex + 1
    val backendSimSlotIndex: Int get() = simSlotIndex
}

enum class MobileDataState(val label: String, val isUnstable: Boolean) {
    CONNECTED("Mobile Data Connected", false),
    CONNECTING("Connecting…", true),
    SUSPENDED("Data Suspended", true),
    DISCONNECTED("Mobile Data Disconnected", true),
    UNAVAILABLE("No Cellular Modem", true)
}

data class SignalStrengthInfo(
    val dbm: Int? = null,
    val asu: Int? = null,
    val level: Int = 0, // 0..4 bars
    val qualityLabel: String = "Unavailable",
    val isUnstable: Boolean = true,
    val unstableWarning: String? = "Signal telemetry unavailable",
    val forSubscriptionId: Int? = null,
    val forSimLabel: String? = null
)

data class PlatformRestrictionReport(
    val manufacturer: String = "Unknown",
    val brand: String = "Unknown",
    val model: String = "Unknown",
    val androidRelease: String = "Unknown",
    val sdkInt: Int = 0,
    val isXiaomiOrRedmi: Boolean = false,
    val isBackgroundRestricted: Boolean = false,
    val isDataSaverRestricting: Boolean = false,
    val playServicesAvailable: Boolean = true,
    val playServicesVersionCode: Long? = null,
    val playServicesSupportsFid: Boolean = true
) {
    val deviceSummary: String
        get() = "$manufacturer $model (Android $androidRelease, API $sdkInt)"
}

data class DeepIdleEnvironmentSnapshot(
    val isDeviceIdleMode: Boolean = false,
    val isPowerSaveMode: Boolean = false,
    val isIgnoringBatteryOptimizations: Boolean = false,
    val isBackgroundRestricted: Boolean = false,
    val isDataSaverRestricting: Boolean = false,
    val appStandbyBucket: Int? = null,
    val appStandbyBucketLabel: String = "UNKNOWN",
    val isCharging: Boolean = false,
    val chargingSourceLabel: String = "Unplugged",
    val chargingWireValue: String? = null,
    val internetConnected: Boolean = false,
    val networkValidated: Boolean = false,
    val networkType: String = "none",
    val playServicesAvailable: Boolean = true,
    val playServicesVersionCode: Long? = null,
    val playServicesSupportsFid: Boolean = true,
    val notificationsEnabled: Boolean = false,
    val urgentChannelEnabled: Boolean = false,
    val urgentChannelImportance: Int? = null,
    val lastExitReason: String? = null
) {
    /**
     * Produces a concise, strictly sanitized key=value operational line for local
     * persisted diagnostics. Contains zero customer data, phone numbers, SMS content, or tokens.
     */
    fun toSanitizedDiagnosticSummary(): String =
        "doze=$isDeviceIdleMode powerSave=$isPowerSaveMode battOptIgnored=$isIgnoringBatteryOptimizations " +
            "bgRestricted=$isBackgroundRestricted dataSaver=$isDataSaverRestricting " +
            "standby=$appStandbyBucketLabel(${appStandbyBucket ?: -1}) " +
            "charging=$isCharging($chargingSourceLabel) " +
            "net=$networkType(conn=$internetConnected,validated=$networkValidated) " +
            "playFid=$playServicesSupportsFid(${playServicesVersionCode ?: -1}) " +
            "notif=$notificationsEnabled(urgentCh=$urgentChannelEnabled,imp=${urgentChannelImportance ?: -1}) " +
            "lastExit=${lastExitReason ?: "NONE"}"
}

data class DeviceTelemetry(
    val hasTelephonyHardware: Boolean,
    val isLikelyEmulator: Boolean,
    val smsPermissionGranted: Boolean,
    val phoneStatePermissionGranted: Boolean,
    val notificationPermissionGranted: Boolean,
    val activeSims: List<SimSlotInfo>,
    val simDetectionLimitation: String?,
    val mobileNetworkAvailable: Boolean,
    val airplaneModeOn: Boolean,
    val internetConnected: Boolean,
    val networkType: String, // "wifi", "cellular", "ethernet", "none"
    val batteryLevel: Int,
    val isBatteryOptimizationIgnored: Boolean,
    val isRestrictedPermissionHintApplicable: Boolean,
    val signalStrength: SignalStrengthInfo = SignalStrengthInfo(),
    val mobileDataState: MobileDataState = MobileDataState.UNAVAILABLE,
    val networkUnstableWarning: String? = null,
    val platformRestrictions: PlatformRestrictionReport = PlatformRestrictionReport(),
    val deepIdleSnapshot: DeepIdleEnvironmentSnapshot = DeepIdleEnvironmentSnapshot()
)

data class BackendRuntimeConfig(
    val serverTime: String? = null,
    val paused: Boolean = false,
    val realSmsEnabled: Boolean = false,
    val recoveryIntervalSeconds: Int = SafetyLimits.DEFAULT_RECOVERY_INTERVAL_SECONDS,
    val moreEligible: Boolean = false,
    val lastSyncedEpochMs: Long? = null,
    val serverClockOffsetMs: Long? = null,
    val clockUncertaintyMs: Long = 0L
)

data class GatewaySessionStatus(
    val gatewayEnabled: Boolean = false,
    val isSyncing: Boolean = false,
    val isConnected: Boolean = false,
    val connectionState: BackendConnectionState = BackendConnectionState.UNPAIRED,
    val connectionStateDetail: String = "Device is not paired with a Tukri backend.",
    val isPaired: Boolean = false,
    val deviceId: String? = null,
    val tokenRevoked: Boolean = false,
    val activeJobId: String? = null,
    val lastSyncEpochMs: Long? = null,
    val lastConnectionFailureEpochMs: Long? = null,
    val lastErrorCode: String? = null,
    val lastErrorMessage: String? = null,
    val backendConfig: BackendRuntimeConfig = BackendRuntimeConfig(),
    val pushHealth: PushRegistrationHealth = PushRegistrationHealth(),
    val workerHealth: BackgroundWorkerHealth = BackgroundWorkerHealth()
)

object SafetyLimits {
    const val MAX_SMS_SEGMENTS = 3
    const val DEFAULT_RECOVERY_INTERVAL_SECONDS = 900 // 15 minutes
    const val MIN_RECOVERY_INTERVAL_SECONDS = 900 // WorkManager minimum periodic interval (15m)
    const val MAX_RECOVERY_INTERVAL_SECONDS = 86_400
    const val MAX_DRAIN_ITERATIONS_PER_CYCLE = 10
    const val MAX_BACKEND_CONFIG_STALENESS_MS = 180_000L // 3 minutes for immediate sync -> begin window
    const val SUBMISSION_CALLBACK_TIMEOUT_MS = 90_000L // Bounded native sent-callback timeout -> UNKNOWN
    const val DELIVERY_REPORT_TIMEOUT_MS = 60_000L
    const val MIN_PLAY_SERVICES_VERSION_FOR_FID = 261_200_000L
    const val EXPECTED_SERVICE_NAME = "tukri-sms-engine"
    const val EXPECTED_API_VERSION = "1"
    const val EXPECTED_FIREBASE_PROJECT_ID = "tukri-sms-gateway"
    const val EXPECTED_FIREBASE_PROJECT_NUMBER = "785150209403"
    const val EXPECTED_ANDROID_PACKAGE = "bd.tukri.smsgateway.prototype"
    const val SUPPORTED_FCM_WAKEUP_TYPE = "sms_jobs_available"
    const val SUPPORTED_FCM_WAKEUP_VERSION = "2"
    const val REMOTE_HISTORY_RETENTION_DAYS = 7
}
