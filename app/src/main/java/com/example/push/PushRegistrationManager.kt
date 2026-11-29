package com.example.push

import android.content.Context
import com.example.BuildConfig
import com.example.data.network.ApiResult
import com.example.data.network.GatewayApi
import com.example.data.network.PushRegistrationRequest
import com.example.data.prefs.AppPreferencesRepository
import com.example.diagnostics.DiagnosticLogStore
import com.example.diagnostics.DiagnosticSeverity
import com.example.domain.GatewayErrorCode
import com.example.domain.PushRegistrationHealth
import com.example.domain.PushRegistrationState
import com.example.domain.PushTargetType
import com.example.domain.SafetyLimits
import com.example.security.CredentialStorage
import com.google.android.gms.tasks.Task
import com.google.firebase.FirebaseApp
import com.google.firebase.messaging.FirebaseMessaging
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import java.security.MessageDigest
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

data class FirebaseRuntimeStatus(
    val configLoaded: Boolean,
    val initialized: Boolean,
    val projectId: String? = null,
    val projectNumber: String? = null,
    val applicationId: String? = null,
    val mismatchReason: String? = null
) {
    val isReady: Boolean get() = configLoaded && initialized && mismatchReason == null
}

sealed interface FcmRegistrationTriggerResult {
    data object Triggered : FcmRegistrationTriggerResult
    data class Unconfigured(val reason: String) : FcmRegistrationTriggerResult
    data class Failed(val reason: String) : FcmRegistrationTriggerResult
}

interface PushTargetProvider {
    fun inspectFirebaseStatus(): FirebaseRuntimeStatus
    fun isFirebaseConfigured(): Boolean = inspectFirebaseStatus().isReady
    suspend fun requestFcmRegistration(): FcmRegistrationTriggerResult
    suspend fun requestFcmUnregistration(): FcmRegistrationTriggerResult
}

/**
 * Modern Firebase Cloud Messaging FID registration provider (`firebase-messaging` v25.1.0+).
 *
 * Strict V2.0.1 invariants:
 * - Reads actual compiled `google-services.json` resources (`project_id`, `gcm_defaultSenderId`, `google_app_id`).
 * - Verifies project ID (`tukri-sms-gateway`) and project number (`785150209403`) match approved project.
 * - Uses `FirebaseMessaging.getInstance().register()` and `unregister()` (NEVER legacy `getToken()` / `deleteToken()`).
 * - NEVER treats raw `FirebaseInstallations.getInstance().id` as proof of FCM registration;
 *   only `TukriFirebaseMessagingService.onRegistered(installationId)` is authoritative.
 */
class FirebasePushTargetProvider(
    private val context: Context
) : PushTargetProvider {

    override fun inspectFirebaseStatus(): FirebaseRuntimeStatus {
        val resProjectId = readStringResource("project_id")
        val resSenderId = readStringResource("gcm_defaultSenderId")
        val resAppId = readStringResource("google_app_id")
        val configLoaded = !resProjectId.isNullOrBlank() && !resSenderId.isNullOrBlank() && !resAppId.isNullOrBlank()

        val app = try {
            FirebaseApp.getApps(context).firstOrNull() ?: FirebaseApp.initializeApp(context)
        } catch (t: Throwable) {
            return FirebaseRuntimeStatus(
                configLoaded = configLoaded,
                initialized = false,
                projectId = resProjectId,
                projectNumber = resSenderId,
                applicationId = resAppId,
                mismatchReason = "Firebase initialization failed: ${t.message ?: "unknown error"}"
            )
        }

        if (app == null) {
            return FirebaseRuntimeStatus(
                configLoaded = configLoaded,
                initialized = false,
                projectId = resProjectId,
                projectNumber = resSenderId,
                applicationId = resAppId,
                mismatchReason = "FirebaseApp could not initialize from google-services.json resources."
            )
        }

        val options = app.options
        val actualProjectId = options.projectId ?: resProjectId
        val actualSenderId = options.gcmSenderId ?: resSenderId
        val actualAppId = options.applicationId.takeIf { it.isNotBlank() } ?: resAppId

        val mismatch = validateExpectedFirebaseConfig(
            projectId = actualProjectId,
            projectNumber = actualSenderId,
            packageName = context.packageName
        )

        return FirebaseRuntimeStatus(
            configLoaded = configLoaded || (!actualProjectId.isNullOrBlank() && !actualSenderId.isNullOrBlank()),
            initialized = true,
            projectId = actualProjectId,
            projectNumber = actualSenderId,
            applicationId = actualAppId,
            mismatchReason = mismatch
        )
    }

    override suspend fun requestFcmRegistration(): FcmRegistrationTriggerResult {
        val status = inspectFirebaseStatus()
        if (!status.isReady) {
            return FcmRegistrationTriggerResult.Unconfigured(
                status.mismatchReason ?: GatewayErrorCode.PUSH_UNCONFIGURED.defaultMessage
            )
        }
        return try {
            withTimeout(10_000L) {
                FirebaseMessaging.getInstance().register().awaitResult()
            }
            FcmRegistrationTriggerResult.Triggered
        } catch (t: Throwable) {
            FcmRegistrationTriggerResult.Failed(
                t.message ?: "FirebaseMessaging.register() failed."
            )
        }
    }

    override suspend fun requestFcmUnregistration(): FcmRegistrationTriggerResult {
        val status = inspectFirebaseStatus()
        if (!status.isReady) {
            return FcmRegistrationTriggerResult.Unconfigured(
                status.mismatchReason ?: GatewayErrorCode.PUSH_UNCONFIGURED.defaultMessage
            )
        }
        return try {
            withTimeout(10_000L) {
                FirebaseMessaging.getInstance().unregister().awaitResult()
            }
            FcmRegistrationTriggerResult.Triggered
        } catch (t: Throwable) {
            FcmRegistrationTriggerResult.Failed(
                t.message ?: "FirebaseMessaging.unregister() failed."
            )
        }
    }

    private fun readStringResource(name: String): String? {
        return try {
            val resId = context.resources.getIdentifier(name, "string", context.packageName)
            if (resId != 0) context.getString(resId).trim().takeIf { it.isNotEmpty() } else null
        } catch (_: Throwable) {
            null
        }
    }

    private suspend fun <T> Task<T>.awaitResult(): T = suspendCancellableCoroutine { cont ->
        addOnCompleteListener { task ->
            if (!cont.isActive) return@addOnCompleteListener
            if (task.isSuccessful) {
                cont.resume(task.result)
            } else {
                cont.resumeWithException(task.exception ?: IllegalStateException("Firebase Task failed"))
            }
        }
    }

    companion object {
        fun validateExpectedFirebaseConfig(
            projectId: String?,
            projectNumber: String?,
            packageName: String
        ): String? {
            if (projectId != SafetyLimits.EXPECTED_FIREBASE_PROJECT_ID) {
                return "Firebase project_id mismatch: expected '${SafetyLimits.EXPECTED_FIREBASE_PROJECT_ID}', got '${projectId ?: "missing"}'."
            }
            if (projectNumber != SafetyLimits.EXPECTED_FIREBASE_PROJECT_NUMBER) {
                return "Firebase project_number mismatch: expected '${SafetyLimits.EXPECTED_FIREBASE_PROJECT_NUMBER}', got '${projectNumber ?: "missing"}'."
            }
            if (packageName != SafetyLimits.EXPECTED_ANDROID_PACKAGE) {
                return "Android package mismatch: expected '${SafetyLimits.EXPECTED_ANDROID_PACKAGE}', got '$packageName'."
            }
            return null
        }
    }
}

sealed interface PushSyncOutcome {
    data object Registered : PushSyncOutcome
    data object UnchangedSkipped : PushSyncOutcome
    data object AwaitingFcmCallback : PushSyncOutcome
    data object Unconfigured : PushSyncOutcome
    data object NotPaired : PushSyncOutcome
    data class Failed(val code: String, val message: String, val isTokenRevoked: Boolean = false) : PushSyncOutcome
}

/**
 * Authoritative V2.0.1 FID-based FCM registration lifecycle manager.
 *
 * Clearly tracks and distinguishes 4 independent operational stages:
 * 1. `firebaseConfigLoaded` (actual `google-services.json` resources compiled & matched)
 * 2. `firebaseInitialized` (`FirebaseApp` initialized cleanly for `tukri-sms-gateway`)
 * 3. `fcmRegistered` (confirmed ONLY by `FirebaseMessagingService.onRegistered(installationId)` and stored encrypted in Keystore)
 * 4. `backendRegistered` (confirmed ONLY when `PUT /api/v1/devices/push-registration` returns `ok=true, data.registered=true`)
 */
class PushRegistrationManager(
    private val pushTargetProvider: PushTargetProvider,
    private val gatewayApi: GatewayApi,
    private val preferencesRepository: AppPreferencesRepository,
    private val credentialStorage: CredentialStorage,
    private val diagnosticLogStore: DiagnosticLogStore,
    private val clock: () -> Long = { System.currentTimeMillis() }
) {
    private val registrationMutex = Mutex()
    private var loggedFirebaseInitialized = false

    private val _health = MutableStateFlow(buildInitialHealth())
    val health: StateFlow<PushRegistrationHealth> = _health.asStateFlow()

    private fun buildInitialHealth(): PushRegistrationHealth {
        val status = pushTargetProvider.inspectFirebaseStatus()
        val hasFid = !credentialStorage.loadFcmRegisteredFid().isNullOrBlank()
        return PushRegistrationHealth(
            state = when {
                !status.isReady -> PushRegistrationState.UNCONFIGURED
                hasFid -> PushRegistrationState.FCM_REGISTERED_UNPAIRED
                else -> PushRegistrationState.NOT_REGISTERED
            },
            targetType = PushTargetType.FID,
            firebaseConfigLoaded = status.configLoaded,
            firebaseInitialized = status.initialized,
            firebaseProjectId = status.projectId,
            firebaseProjectNumber = status.projectNumber,
            fcmRegistered = hasFid,
            backendRegistered = false,
            lastError = status.mismatchReason
        )
    }

    /**
     * Initializes Firebase runtime state on app startup and kicks off `FirebaseMessaging.register()`
     * if FCM has not yet delivered an authoritative `onRegistered(installationId)` callback.
     */
    suspend fun initializeFirebaseAndEnsureRegistration() {
        val status = pushTargetProvider.inspectFirebaseStatus()
        if (status.isReady && !loggedFirebaseInitialized) {
            loggedFirebaseInitialized = true
            diagnosticLogStore.logPush(
                title = "FIREBASE_INITIALIZED",
                summary = "Firebase project '${status.projectId}' (#${status.projectNumber}) initialized cleanly for FID messaging."
            )
        } else if (!status.isReady) {
            diagnosticLogStore.logPush(
                title = "FCM_REGISTRATION_FAILED",
                summary = status.mismatchReason ?: GatewayErrorCode.PUSH_UNCONFIGURED.defaultMessage,
                severity = DiagnosticSeverity.ERROR
            )
        }

        refreshHealthSnapshot()

        if (status.isReady) {
            val existingFid = credentialStorage.loadFcmRegisteredFid()
            if (existingFid.isNullOrBlank()) {
                requestFcmRegistrationInternal()
            } else if (credentialStorage.loadCredentials() != null) {
                syncRegistrationIfNeeded(force = false, forceRefreshFcm = false)
            }
        }
    }

    suspend fun refreshHealthSnapshot() {
        val settings = preferencesRepository.getSnapshot()
        val status = pushTargetProvider.inspectFirebaseStatus()
        val creds = credentialStorage.loadCredentials()
        val confirmedFid = credentialStorage.loadFcmRegisteredFid()
        val fcmRegistered = status.isReady && !confirmedFid.isNullOrBlank()
        val expectedHash = confirmedFid?.let { computeUploadFingerprint(it) }
        val backendAcknowledged = fcmRegistered &&
            creds != null &&
            expectedHash != null &&
            settings.lastUploadedPushTargetHash == expectedHash &&
            settings.lastUploadedPushTargetType == PushTargetType.FID.wireValue &&
            settings.lastUploadedPushAppVersion == BuildConfig.VERSION_NAME

        val computedState = when {
            !status.isReady -> PushRegistrationState.UNCONFIGURED
            _health.value.state == PushRegistrationState.REVOKED -> PushRegistrationState.REVOKED
            !fcmRegistered -> if (_health.value.state == PushRegistrationState.REGISTERING) {
                PushRegistrationState.REGISTERING
            } else {
                PushRegistrationState.NOT_REGISTERED
            }
            creds == null -> PushRegistrationState.FCM_REGISTERED_UNPAIRED
            backendAcknowledged -> PushRegistrationState.REGISTERED
            else -> PushRegistrationState.FCM_REGISTERED_BACKEND_PENDING
        }

        _health.update {
            it.copy(
                state = computedState,
                targetType = PushTargetType.FID,
                firebaseConfigLoaded = status.configLoaded,
                firebaseInitialized = status.initialized,
                firebaseProjectId = status.projectId,
                firebaseProjectNumber = status.projectNumber,
                fcmRegistered = fcmRegistered,
                backendRegistered = backendAcknowledged,
                lastFcmRegisteredEpochMs = settings.lastFcmRegisteredEpochMs,
                lastRegisteredEpochMs = settings.lastPushRegisteredEpochMs,
                lastWakeUpEpochMs = settings.lastWakeUpEpochMs,
                lastError = when (computedState) {
                    PushRegistrationState.UNCONFIGURED -> status.mismatchReason ?: GatewayErrorCode.PUSH_UNCONFIGURED.defaultMessage
                    PushRegistrationState.REGISTERED -> null
                    else -> it.lastError
                }
            )
        }
    }

    /**
     * Authoritative callback invoked by `TukriFirebaseMessagingService.onRegistered(installationId)`.
     * Persists the FCM-confirmed FID encrypted in Android Keystore and uploads to backend if paired.
     * If called before pairing, preserves the FID securely so it uploads immediately after pairing.
     */
    suspend fun onFcmInstallationRegistered(installationId: String): PushSyncOutcome {
        val cleanFid = installationId.trim()
        if (cleanFid.isEmpty()) {
            diagnosticLogStore.logPush(
                title = "FCM_REGISTRATION_FAILED",
                summary = "FirebaseMessagingService.onRegistered delivered an empty installationId.",
                severity = DiagnosticSeverity.ERROR
            )
            return PushSyncOutcome.Failed(
                GatewayErrorCode.PUSH_REGISTRATION_FAILED.wireCode,
                "Empty installation ID returned by FCM."
            )
        }

        val now = clock()
        val previousFid = credentialStorage.loadFcmRegisteredFid()
        val rotated = previousFid != null && previousFid != cleanFid

        credentialStorage.saveFcmRegisteredFid(cleanFid)
        preferencesRepository.recordFcmRegistered(now)
        if (rotated) {
            preferencesRepository.clearPushRegistrationUploadState()
        }

        val hashPrefix = sha256Hex(cleanFid).take(10)
        diagnosticLogStore.logPush(
            title = "FCM_REGISTRATION_SUCCEEDED",
            summary = if (rotated) {
                "FCM rotated FID (hash=$hashPrefix…). Persisted encrypted; uploading to backend."
            } else {
                "FCM confirmed FID registration (hash=$hashPrefix…). Persisted encrypted."
            }
        )

        val status = pushTargetProvider.inspectFirebaseStatus()
        _health.update {
            it.copy(
                state = if (credentialStorage.loadCredentials() == null) {
                    PushRegistrationState.FCM_REGISTERED_UNPAIRED
                } else {
                    PushRegistrationState.FCM_REGISTERED_BACKEND_PENDING
                },
                targetType = PushTargetType.FID,
                firebaseConfigLoaded = status.configLoaded,
                firebaseInitialized = status.initialized,
                firebaseProjectId = status.projectId,
                firebaseProjectNumber = status.projectNumber,
                fcmRegistered = true,
                backendRegistered = false,
                lastFcmRegisteredEpochMs = now,
                lastError = null
            )
        }

        return syncRegistrationIfNeeded(force = rotated, forceRefreshFcm = false)
    }

    /**
     * Authoritative callback invoked by `TukriFirebaseMessagingService.onUnregistered(installationId)`.
     * Clears persisted FCM FID and backend registration acknowledgement truthfully.
     */
    suspend fun onFcmInstallationUnregistered(installationId: String) {
        registrationMutex.withLock {
            credentialStorage.clearFcmRegisteredFid()
            preferencesRepository.clearFcmRegisteredState()
            val hashPrefix = sha256Hex(installationId.trim()).take(10)
            diagnosticLogStore.logPush(
                title = "FCM_UNREGISTERED",
                summary = "FCM confirmed unregistration for FID (hash=$hashPrefix…). Local push state cleared.",
                severity = DiagnosticSeverity.WARN
            )
            val status = pushTargetProvider.inspectFirebaseStatus()
            _health.update {
                it.copy(
                    state = if (status.isReady) PushRegistrationState.NOT_REGISTERED else PushRegistrationState.UNCONFIGURED,
                    firebaseConfigLoaded = status.configLoaded,
                    firebaseInitialized = status.initialized,
                    fcmRegistered = false,
                    backendRegistered = false,
                    lastFcmRegisteredEpochMs = null,
                    lastRegisteredEpochMs = null,
                    lastError = null
                )
            }
        }
    }

    suspend fun unregisterFromFcm(): FcmRegistrationTriggerResult {
        val result = pushTargetProvider.requestFcmUnregistration()
        if (result is FcmRegistrationTriggerResult.Triggered) {
            credentialStorage.clearFcmRegisteredFid()
            preferencesRepository.clearFcmRegisteredState()
            refreshHealthSnapshot()
        }
        return result
    }

    suspend fun markTokenRevoked(reason: String) {
        preferencesRepository.clearPushRegistrationUploadState()
        _health.update {
            it.copy(
                state = PushRegistrationState.REVOKED,
                backendRegistered = false,
                lastError = reason
            )
        }
    }

    suspend fun resetOnDisconnect() {
        preferencesRepository.clearPushRegistrationUploadState()
        refreshHealthSnapshot()
    }

    suspend fun recordWakeUpTimestamp(epochMs: Long = clock()) {
        preferencesRepository.recordWakeUpReceived(epochMs)
        _health.update { it.copy(lastWakeUpEpochMs = epochMs) }
    }

    /**
     * Synchronizes the FCM-confirmed FID with `PUT /api/v1/devices/push-registration`.
     * - Never fabricates or assumes registration from raw `FirebaseInstallations.id`.
     * - Triggers `FirebaseMessaging.register()` if no FCM-confirmed FID exists yet (or `forceRefreshFcm == true`).
     * - Deduplicates unchanged `(fcm, fid, installationId, appVersion)` uploads via SHA-256 hash.
     * - Marks `REGISTERED` ONLY after backend returns `ok=true, data.registered=true`.
     */
    suspend fun syncRegistrationIfNeeded(
        force: Boolean = false,
        forceRefreshFcm: Boolean = false
    ): PushSyncOutcome = registrationMutex.withLock {
        val status = pushTargetProvider.inspectFirebaseStatus()
        if (!status.isReady) {
            val errMsg = status.mismatchReason ?: GatewayErrorCode.PUSH_UNCONFIGURED.defaultMessage
            _health.update {
                it.copy(
                    state = PushRegistrationState.UNCONFIGURED,
                    targetType = PushTargetType.FID,
                    firebaseConfigLoaded = status.configLoaded,
                    firebaseInitialized = status.initialized,
                    firebaseProjectId = status.projectId,
                    firebaseProjectNumber = status.projectNumber,
                    fcmRegistered = false,
                    backendRegistered = false,
                    lastError = errMsg
                )
            }
            diagnosticLogStore.logPush(
                title = "FCM_REGISTRATION_FAILED",
                summary = errMsg,
                severity = DiagnosticSeverity.ERROR
            )
            return PushSyncOutcome.Unconfigured
        }

        if (!loggedFirebaseInitialized) {
            loggedFirebaseInitialized = true
            diagnosticLogStore.logPush(
                title = "FIREBASE_INITIALIZED",
                summary = "Firebase project '${status.projectId}' (#${status.projectNumber}) initialized cleanly."
            )
        }

        val confirmedFid = credentialStorage.loadFcmRegisteredFid()
        if (forceRefreshFcm || confirmedFid.isNullOrBlank()) {
            val triggerOutcome = requestFcmRegistrationInternal()
            if (triggerOutcome is FcmRegistrationTriggerResult.Failed) {
                return PushSyncOutcome.Failed(
                    GatewayErrorCode.PUSH_REGISTRATION_FAILED.wireCode,
                    triggerOutcome.reason
                )
            }
            if (confirmedFid.isNullOrBlank()) {
                return PushSyncOutcome.AwaitingFcmCallback
            }
        }

        val creds = credentialStorage.loadCredentials()
        if (creds == null) {
            _health.update {
                it.copy(
                    state = PushRegistrationState.FCM_REGISTERED_UNPAIRED,
                    targetType = PushTargetType.FID,
                    firebaseConfigLoaded = status.configLoaded,
                    firebaseInitialized = status.initialized,
                    firebaseProjectId = status.projectId,
                    firebaseProjectNumber = status.projectNumber,
                    fcmRegistered = true,
                    backendRegistered = false,
                    lastError = null
                )
            }
            return PushSyncOutcome.NotPaired
        }

        val settings = preferencesRepository.getSnapshot()
        val fingerprint = computeUploadFingerprint(confirmedFid)
        if (!force &&
            settings.lastUploadedPushTargetHash == fingerprint &&
            settings.lastUploadedPushTargetType == PushTargetType.FID.wireValue &&
            settings.lastUploadedPushAppVersion == BuildConfig.VERSION_NAME
        ) {
            _health.update {
                it.copy(
                    state = PushRegistrationState.REGISTERED,
                    targetType = PushTargetType.FID,
                    firebaseConfigLoaded = status.configLoaded,
                    firebaseInitialized = status.initialized,
                    firebaseProjectId = status.projectId,
                    firebaseProjectNumber = status.projectNumber,
                    fcmRegistered = true,
                    backendRegistered = true,
                    lastFcmRegisteredEpochMs = settings.lastFcmRegisteredEpochMs,
                    lastRegisteredEpochMs = settings.lastPushRegisteredEpochMs,
                    lastError = null
                )
            }
            return PushSyncOutcome.UnchangedSkipped
        }

        _health.update {
            it.copy(
                state = PushRegistrationState.REGISTERING,
                targetType = PushTargetType.FID,
                firebaseConfigLoaded = status.configLoaded,
                firebaseInitialized = status.initialized,
                firebaseProjectId = status.projectId,
                firebaseProjectNumber = status.projectNumber,
                fcmRegistered = true,
                backendRegistered = false,
                lastError = null
            )
        }

        val result = gatewayApi.registerPushTarget(
            baseUrl = creds.backendBaseUrl,
            deviceToken = creds.deviceToken,
            request = PushRegistrationRequest(
                provider = "fcm",
                targetType = PushTargetType.FID.wireValue,
                target = confirmedFid,
                appVersion = BuildConfig.VERSION_NAME
            )
        )

        return when (result) {
            is ApiResult.Success -> {
                if (!result.data.registered) {
                    val msg = "Backend did not acknowledge push registration (registered=false)."
                    _health.update {
                        it.copy(
                            state = PushRegistrationState.FAILED,
                            fcmRegistered = true,
                            backendRegistered = false,
                            lastError = msg
                        )
                    }
                    diagnosticLogStore.logPush(
                        title = "FCM_REGISTRATION_FAILED",
                        summary = msg,
                        severity = DiagnosticSeverity.ERROR
                    )
                    return PushSyncOutcome.Failed(GatewayErrorCode.PUSH_REGISTRATION_FAILED.wireCode, msg)
                }

                val now = clock()
                preferencesRepository.recordPushRegistrationUploaded(
                    targetHash = fingerprint,
                    targetType = PushTargetType.FID,
                    appVersion = BuildConfig.VERSION_NAME,
                    epochMs = now
                )
                _health.update {
                    it.copy(
                        state = PushRegistrationState.REGISTERED,
                        targetType = PushTargetType.FID,
                        firebaseConfigLoaded = status.configLoaded,
                        firebaseInitialized = status.initialized,
                        firebaseProjectId = status.projectId,
                        firebaseProjectNumber = status.projectNumber,
                        fcmRegistered = true,
                        backendRegistered = true,
                        lastFcmRegisteredEpochMs = settings.lastFcmRegisteredEpochMs ?: now,
                        lastRegisteredEpochMs = now,
                        lastError = null
                    )
                }
                diagnosticLogStore.logPush(
                    title = "BACKEND_PUSH_REGISTRATION_SUCCEEDED",
                    summary = "Backend acknowledged FID push target (hash=${sha256Hex(confirmedFid).take(10)}…, appVersion=${BuildConfig.VERSION_NAME})."
                )
                PushSyncOutcome.Registered
            }
            is ApiResult.Failure -> {
                val newState = if (result.isTokenRevoked) {
                    PushRegistrationState.REVOKED
                } else {
                    PushRegistrationState.FAILED
                }
                _health.update {
                    it.copy(
                        state = newState,
                        targetType = PushTargetType.FID,
                        firebaseConfigLoaded = status.configLoaded,
                        firebaseInitialized = status.initialized,
                        fcmRegistered = true,
                        backendRegistered = false,
                        lastError = result.message
                    )
                }
                diagnosticLogStore.logPush(
                    title = "FCM_REGISTRATION_FAILED",
                    summary = "Backend upload failed (${result.code}): ${result.message}",
                    severity = DiagnosticSeverity.ERROR
                )
                PushSyncOutcome.Failed(result.code, result.message, result.isTokenRevoked)
            }
        }
    }

    private suspend fun requestFcmRegistrationInternal(): FcmRegistrationTriggerResult {
        diagnosticLogStore.logPush(
            title = "FCM_REGISTRATION_STARTED",
            summary = "Invoking FirebaseMessaging.register() for FID registration."
        )
        _health.update {
            it.copy(
                state = PushRegistrationState.REGISTERING,
                lastError = null
            )
        }
        return when (val res = pushTargetProvider.requestFcmRegistration()) {
            is FcmRegistrationTriggerResult.Triggered -> res
            is FcmRegistrationTriggerResult.Unconfigured -> {
                _health.update {
                    it.copy(
                        state = PushRegistrationState.UNCONFIGURED,
                        firebaseConfigLoaded = false,
                        firebaseInitialized = false,
                        fcmRegistered = false,
                        backendRegistered = false,
                        lastError = res.reason
                    )
                }
                diagnosticLogStore.logPush(
                    title = "FCM_REGISTRATION_FAILED",
                    summary = res.reason,
                    severity = DiagnosticSeverity.ERROR
                )
                res
            }
            is FcmRegistrationTriggerResult.Failed -> {
                _health.update {
                    it.copy(
                        state = PushRegistrationState.FAILED,
                        lastError = res.reason
                    )
                }
                diagnosticLogStore.logPush(
                    title = "FCM_REGISTRATION_FAILED",
                    summary = res.reason,
                    severity = DiagnosticSeverity.ERROR
                )
                res
            }
        }
    }

    companion object {
        fun computeUploadFingerprint(installationId: String, appVersion: String = BuildConfig.VERSION_NAME): String =
            sha256Hex("fcm:fid:${installationId.trim()}:$appVersion")

        fun sha256Hex(input: String): String {
            val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
            return digest.joinToString("") { "%02x".format(it) }
        }
    }
}
