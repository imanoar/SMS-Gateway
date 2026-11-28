package com.example.gateway

import com.example.data.local.MessageRepository
import com.example.data.network.ApiResult
import com.example.data.network.BackendUrlValidator
import com.example.data.network.GatewayApi
import com.example.data.network.GatewaySyncRequest
import com.example.data.network.HealthData
import com.example.data.network.JobEventRequest
import com.example.data.network.PairDeviceRequest
import com.example.data.prefs.AppPreferencesRepository
import com.example.diagnostics.DiagnosticLogStore
import com.example.diagnostics.DiagnosticSeverity
import com.example.domain.BackendRuntimeConfig
import com.example.domain.BackgroundWorkerHealth
import com.example.domain.GatewayErrorCode
import com.example.domain.GatewaySessionStatus
import com.example.domain.MessageStatus
import com.example.domain.PushTargetType
import com.example.domain.SafetyLimits
import com.example.domain.SyncReason
import com.example.push.PushRegistrationManager
import com.example.push.PushSyncOutcome
import com.example.security.CredentialStorage
import com.example.security.PairedCredentials
import com.example.telephony.SmsDispatcher
import com.example.telephony.TelemetryProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.time.Instant
import java.util.concurrent.atomic.AtomicBoolean

sealed interface SyncCycleOutcome {
    data class Completed(
        val processedJobs: Int,
        val uploadedEvents: Int,
        val needsContinuation: Boolean = false,
        val continuationReason: SyncReason = SyncReason.DRAIN
    ) : SyncCycleOutcome

    data object SkippedDisabledOrUnpaired : SyncCycleOutcome
    data class TransientFailure(val code: String, val message: String) : SyncCycleOutcome
    data class FatalAuthFailure(val code: String, val message: String) : SyncCycleOutcome
}

/**
 * Production V2.0.1 event-driven SMS Gateway orchestrator.
 *
 * Key architectural guarantees:
 * - Zero continuous 10s idle polling and zero indefinite dataSync foreground services.
 * - Persistent administrator-approved `gatewayEnabled` stored in DataStore (defaults to false;
 *   NEVER auto-enabled on fresh install or new pairing).
 * - Durable wake-up persistence (`pendingWakeUpSync` in DataStore) + `APPEND_OR_REPLACE` WorkManager
 *   continuation so push wake-ups arriving mid-run, right before worker finish, or before process death
 *   are never lost.
 * - Bounded queue draining (`moreEligible`) with clean continuation scheduling when per-cycle cap is reached.
 * - Careful HTTP 409 handling: only known obsolete/duplicate conflict codes close outbox rows;
 *   unexpected 409 conflicts are surfaced in Diagnostics, History timeline, and operator status instead
 *   of being silently discarded.
 */
class GatewayCoordinator(
    private val messageRepository: MessageRepository,
    private val preferencesRepository: AppPreferencesRepository,
    private val credentialStorage: CredentialStorage,
    private val telemetryProvider: TelemetryProvider,
    private val gatewayApi: GatewayApi,
    private val smsDispatcher: SmsDispatcher,
    private val pushRegistrationManager: PushRegistrationManager,
    private val workScheduler: BackgroundWorkScheduler,
    private val diagnosticLogStore: DiagnosticLogStore,
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
) {
    private val syncCycleMutex = Mutex()
    private val eventUploadMutex = Mutex()
    private val pendingWakeUpRequested = AtomicBoolean(false)

    @Volatile
    private var sessionToken: Long = 0L

    @Volatile
    private var rateLimitBackoffUntilEpochMs: Long = 0L

    private val _sessionStatus = MutableStateFlow(buildInitialStatus())
    val sessionStatus: StateFlow<GatewaySessionStatus> = _sessionStatus.asStateFlow()

    val jobClaimService: JobClaimService = JobClaimService(
        messageRepository = messageRepository,
        preferencesRepository = preferencesRepository,
        telemetryProvider = telemetryProvider,
        smsDispatcher = smsDispatcher,
        diagnosticLogStore = diagnosticLogStore,
        sessionStatusProvider = { _sessionStatus.value },
        currentSessionTokenProvider = { sessionToken },
        onActiveJobChanged = { activeId ->
            _sessionStatus.update { it.copy(activeJobId = activeId) }
        },
        onJobClaimed = { epochMs ->
            scope.launch { preferencesRepository.recordJobClaimed(epochMs) }
            _sessionStatus.update {
                it.copy(workerHealth = it.workerHealth.copy(lastJobClaimEpochMs = epochMs))
            }
        },
        onSmsSubmitted = { epochMs ->
            scope.launch { preferencesRepository.recordSmsSubmitted(epochMs) }
            _sessionStatus.update {
                it.copy(workerHealth = it.workerHealth.copy(lastSmsSubmittedEpochMs = epochMs))
            }
        },
        onApiFailure = { failure ->
            scope.launch { handleApiFailure(failure) }
        },
        onFlushPendingEvents = ::flushPendingRemoteEvents,
        clock = clock
    )

    init {
        scope.launch {
            pushRegistrationManager.health.collect { health ->
                _sessionStatus.update { it.copy(pushHealth = health) }
            }
        }
    }

    private fun buildInitialStatus(): GatewaySessionStatus {
        val creds = credentialStorage.loadCredentials()
        return GatewaySessionStatus(
            gatewayEnabled = false,
            isSyncing = false,
            isConnected = false,
            isPaired = creds != null,
            deviceId = creds?.deviceId,
            tokenRevoked = false,
            pushHealth = pushRegistrationManager.health.value
        )
    }

    /**
     * Called on Application.onCreate() and after process recreation.
     * - Recovers interrupted committed dispatches -> UNKNOWN (never resends).
     * - Resolves timed-out native sent callbacks & delivery reports.
     * - Restores persistent `gatewayEnabled`, durable pending wake-ups, and operational timestamps.
     * - Reschedules periodic WorkManager recovery ONLY if persistently enabled and paired.
     */
    suspend fun restorePersistentStateOnStartup() {
        runCrashAndTimeoutRecovery()
        val settings = preferencesRepository.getSnapshot()
        messageRepository.pruneLocalHistory(settings.localHistoryRetentionDays)
        telemetryProvider.setSelectedSubscriptionId(settings.selectedSimSubscriptionId)

        val creds = credentialStorage.loadCredentials()
        val effectiveEnabled = settings.gatewayEnabled && creds != null
        if (settings.gatewayEnabled && creds == null) {
            preferencesRepository.setGatewayEnabled(false)
        }

        pushRegistrationManager.refreshHealthSnapshot()

        _sessionStatus.update {
            it.copy(
                gatewayEnabled = effectiveEnabled,
                isPaired = creds != null,
                deviceId = creds?.deviceId,
                lastSyncEpochMs = settings.lastSuccessfulSyncEpochMs,
                backendConfig = it.backendConfig.copy(
                    recoveryIntervalSeconds = settings.recoveryIntervalSeconds
                ),
                workerHealth = it.workerHealth.copy(
                    periodicRecoveryScheduled = effectiveEnabled,
                    recoveryIntervalSeconds = settings.recoveryIntervalSeconds,
                    lastSyncEpochMs = settings.lastSuccessfulSyncEpochMs,
                    lastPushSyncEpochMs = settings.lastPushSyncEpochMs,
                    lastRecoverySyncEpochMs = settings.lastRecoverySyncEpochMs,
                    lastJobClaimEpochMs = settings.lastJobClaimEpochMs,
                    lastSmsSubmittedEpochMs = settings.lastSmsSubmittedEpochMs,
                    lastDeliveryCallbackEpochMs = settings.lastDeliveryCallbackEpochMs,
                    lastWorkSummary = if (effectiveEnabled) {
                        "Restored active background gateway"
                    } else {
                        "Gateway disabled"
                    }
                )
            )
        }

        if (effectiveEnabled) {
            workScheduler.schedulePeriodicRecovery(settings.recoveryIntervalSeconds)
            diagnosticLogStore.logService(
                title = "Persistent Gateway Restored",
                summary = "Gateway remained enabled across process start. Periodic recovery (${settings.recoveryIntervalSeconds / 60}m) ensured."
            )
            // Resume any durable wake-up or drain continuation persisted before process death
            if (settings.pendingWakeUpSync) {
                val pendingReason = SyncReason.fromWire(settings.pendingWakeUpReason)
                diagnosticLogStore.logService(
                    title = "Pending Wake-Up Recovered",
                    summary = "Resuming persisted background wake-up (reason=${pendingReason.wireValue}) after process restart."
                )
                workScheduler.enqueueImmediateSync(pendingReason, replaceExisting = false)
            }
            if (messageRepository.getPendingRemoteEvents().isNotEmpty()) {
                workScheduler.enqueueEventSync()
            }
        } else {
            workScheduler.cancelAllGatewayWork()
            diagnosticLogStore.logService(
                title = "Gateway Standby (Disabled)",
                summary = if (creds == null) "Device not paired." else "Device paired; gateway remains disabled until administrator enables it."
            )
        }
    }

    /**
     * Invoked by [GatewayBootReceiver] on `BOOT_COMPLETED`, `MY_PACKAGE_REPLACED`, or `USER_UNLOCKED`.
     * Restores WorkManager scheduling and triggers a recovery sync ONLY if persistently enabled & paired.
     */
    suspend fun handleBootOrUpdateRecovery(action: String) {
        restorePersistentStateOnStartup()
        val settings = preferencesRepository.getSnapshot()
        val creds = credentialStorage.loadCredentials()
        if (settings.gatewayEnabled && creds != null) {
            diagnosticLogStore.logService(
                title = "Boot / Update Recovery Active",
                summary = "Received $action with gatewayEnabled=true. Scheduling recovery sync."
            )
            workScheduler.enqueueImmediateSync(SyncReason.RECOVERY)
            if (messageRepository.getPendingRemoteEvents().isNotEmpty()) {
                workScheduler.enqueueEventSync()
            }
        } else {
            diagnosticLogStore.logService(
                title = "Boot Recovery Skipped (Disabled)",
                summary = "Received $action while gatewayEnabled=false or unpaired. Background workers remain off."
            )
        }
    }

    suspend fun runCrashAndTimeoutRecovery() {
        val recovered = messageRepository.recoverInterruptedDispatches()
        if (recovered.isNotEmpty()) {
            diagnosticLogStore.logService(
                title = "Crash Recovery Completed",
                summary = "Transitioned ${recovered.size} interrupted dispatch(es) to UNKNOWN without resending.",
                severity = DiagnosticSeverity.WARN
            )
            workScheduler.enqueueEventSync()
        }
        val timedOutSubmissions = messageRepository.resolveTimedOutSubmissions(SafetyLimits.SUBMISSION_CALLBACK_TIMEOUT_MS)
        if (timedOutSubmissions.isNotEmpty()) {
            diagnosticLogStore.logTelephony(
                title = "Submission Callback Timeout",
                summary = "Marked ${timedOutSubmissions.size} stuck SUBMITTING record(s) as UNKNOWN after ${SafetyLimits.SUBMISSION_CALLBACK_TIMEOUT_MS / 1000}s.",
                severity = DiagnosticSeverity.WARN
            )
            workScheduler.enqueueEventSync()
        }
        messageRepository.resolveTimedOutDeliveryReports(SafetyLimits.DELIVERY_REPORT_TIMEOUT_MS)
    }

    fun onSmsCallbackRecorded(isDelivery: Boolean, epochMs: Long = clock()) {
        scope.launch {
            if (isDelivery) {
                preferencesRepository.recordDeliveryCallback(epochMs)
            } else {
                preferencesRepository.recordSmsSubmitted(epochMs)
            }
        }
        _sessionStatus.update {
            val wh = it.workerHealth
            it.copy(
                workerHealth = if (isDelivery) {
                    wh.copy(lastDeliveryCallbackEpochMs = epochMs)
                } else {
                    wh.copy(lastSmsSubmittedEpochMs = epochMs)
                }
            )
        }
    }

    suspend fun testConnection(baseUrl: String): ApiResult<HealthData> {
        val result = gatewayApi.checkHealth(baseUrl)
        when (result) {
            is ApiResult.Success -> {
                _sessionStatus.update { it.copy(lastErrorCode = null, lastErrorMessage = null) }
            }
            is ApiResult.Failure -> {
                _sessionStatus.update {
                    it.copy(lastErrorCode = result.code, lastErrorMessage = result.message)
                }
            }
        }
        return result
    }

    /**
     * Pairs the device securely using a one-time backend pairing code.
     * Security invariant: NEVER auto-enables `gatewayEnabled` after pairing.
     * Automatically uploads any pre-registered FCM FID to `PUT /api/v1/devices/push-registration`.
     */
    suspend fun pairDevice(
        baseUrl: String,
        deviceName: String,
        pairingCode: String
    ): ApiResult<PairedCredentials> {
        if (pairingCode.isBlank()) {
            return ApiResult.Failure(
                code = GatewayErrorCode.INVALID_PAIRING_CODE.wireCode,
                message = "Enter a valid pairing code generated by your backend."
            )
        }
        val validUrl = BackendUrlValidator.validateHttpsBaseUrl(baseUrl).getOrElse { err ->
            return ApiResult.Failure(
                code = GatewayErrorCode.INVALID_BACKEND_URL.wireCode,
                message = err.message ?: GatewayErrorCode.INVALID_BACKEND_URL.defaultMessage
            )
        }

        val health = gatewayApi.checkHealth(validUrl)
        if (health is ApiResult.Failure) {
            _sessionStatus.update { it.copy(lastErrorCode = health.code, lastErrorMessage = health.message) }
            return health
        }

        val cleanName = deviceName.trim().ifEmpty { "Gateway 01" }
        val response = gatewayApi.pairDevice(
            baseUrl = validUrl,
            request = PairDeviceRequest(
                pairingCode = pairingCode.trim(),
                deviceName = cleanName,
                appVersion = SafetyLimits.APP_VERSION
            )
        )

        return when (response) {
            is ApiResult.Failure -> {
                _sessionStatus.update { it.copy(lastErrorCode = response.code, lastErrorMessage = response.message) }
                response
            }
            is ApiResult.Success -> {
                val creds = PairedCredentials(
                    deviceId = response.data.deviceId,
                    deviceToken = response.data.deviceToken,
                    backendBaseUrl = validUrl,
                    deviceName = cleanName,
                    pairedAtEpochMs = clock()
                )
                credentialStorage.saveCredentials(creds)
                preferencesRepository.setBackendBaseUrl(validUrl)
                preferencesRepository.setDeviceName(cleanName)
                // New pairing ALWAYS starts disabled until administrator explicitly enables gateway
                preferencesRepository.setGatewayEnabled(false)
                preferencesRepository.clearPushRegistrationUploadState()
                workScheduler.cancelAllGatewayWork()

                val recoverySec = response.data.recoveryIntervalSeconds.coerceIn(
                    SafetyLimits.MIN_RECOVERY_INTERVAL_SECONDS,
                    SafetyLimits.MAX_RECOVERY_INTERVAL_SECONDS
                )

                _sessionStatus.update {
                    it.copy(
                        gatewayEnabled = false,
                        isPaired = true,
                        isConnected = true,
                        deviceId = creds.deviceId,
                        tokenRevoked = false,
                        lastErrorCode = null,
                        lastErrorMessage = null,
                        backendConfig = it.backendConfig.copy(recoveryIntervalSeconds = recoverySec),
                        workerHealth = it.workerHealth.copy(
                            periodicRecoveryScheduled = false,
                            recoveryIntervalSeconds = recoverySec,
                            lastWorkSummary = "Paired — enable gateway to begin background sync"
                        )
                    )
                }

                diagnosticLogStore.logService(
                    title = "Device Paired Securely",
                    summary = "Device ${creds.deviceId.take(8)}… paired with $validUrl. Token encrypted in Android Keystore. Gateway remains disabled until enabled."
                )

                // Immediately upload already-confirmed FID (or trigger FirebaseMessaging.register() if pending)
                pushRegistrationManager.syncRegistrationIfNeeded(force = true, forceRefreshFcm = false)
                ApiResult.Success(creds)
            }
        }
    }

    /**
     * Persistently enables the background SMS gateway after administrator confirmation.
     */
    suspend fun enableGateway(): Result<Unit> {
        val creds = credentialStorage.loadCredentials()
            ?: return Result.failure(IllegalStateException(GatewayErrorCode.UNAUTHORIZED_DEVICE.defaultMessage))

        val health = gatewayApi.checkHealth(creds.backendBaseUrl)
        if (health is ApiResult.Failure) {
            _sessionStatus.update {
                it.copy(
                    isConnected = false,
                    lastErrorCode = health.code,
                    lastErrorMessage = health.message
                )
            }
            return Result.failure(IllegalStateException(health.message))
        }

        val settings = preferencesRepository.getSnapshot()
        sessionToken++
        rateLimitBackoffUntilEpochMs = 0L
        preferencesRepository.setGatewayEnabled(true)

        _sessionStatus.update {
            it.copy(
                gatewayEnabled = true,
                isPaired = true,
                isConnected = true,
                deviceId = creds.deviceId,
                tokenRevoked = false,
                lastErrorCode = null,
                lastErrorMessage = null,
                workerHealth = it.workerHealth.copy(
                    periodicRecoveryScheduled = true,
                    recoveryIntervalSeconds = settings.recoveryIntervalSeconds,
                    lastWorkSummary = "Enabled — starting initial sync"
                )
            )
        }

        workScheduler.schedulePeriodicRecovery(settings.recoveryIntervalSeconds)
        diagnosticLogStore.logService(
            title = "Gateway Enabled Persistently",
            summary = "Administrator enabled production background gateway. Periodic recovery (${settings.recoveryIntervalSeconds / 60}m) scheduled."
        )

        // Sync FCM FID registration and perform an immediate operator sync cycle
        pushRegistrationManager.syncRegistrationIfNeeded(force = false, forceRefreshFcm = false)
        runSyncCycle(SyncReason.OPERATOR)
        return Result.success(Unit)
    }

    /**
     * Persistently disables the gateway (used by Disable Gateway and Emergency Stop).
     * Cancels WorkManager background sync jobs and notifies backend with `claim = false, realArmed = false`.
     */
    suspend fun disableGateway(
        reason: String = "Disabled by administrator",
        isEmergencyStop: Boolean = false
    ) {
        sessionToken++
        pendingWakeUpRequested.set(false)
        preferencesRepository.setGatewayEnabled(false)
        workScheduler.cancelAllGatewayWork()

        _sessionStatus.update {
            it.copy(
                gatewayEnabled = false,
                isSyncing = false,
                activeJobId = null,
                workerHealth = it.workerHealth.copy(
                    periodicRecoveryScheduled = false,
                    isSyncRunning = false,
                    lastWorkSummary = if (isEmergencyStop) "Emergency stopped" else "Disabled by operator"
                )
            )
        }

        diagnosticLogStore.logService(
            title = if (isEmergencyStop) "EMERGENCY STOP ACTIVATED" else "Gateway Disabled",
            summary = reason,
            severity = if (isEmergencyStop) DiagnosticSeverity.WARN else DiagnosticSeverity.INFO
        )

        val creds = credentialStorage.loadCredentials()
        if (creds != null && !_sessionStatus.value.tokenRevoked) {
            try {
                val telemetry = telemetryProvider.refresh()
                val settings = preferencesRepository.getSnapshot()
                val selectedSim = telemetry.activeSims.firstOrNull { it.subscriptionId == settings.selectedSimSubscriptionId }
                gatewayApi.syncDevice(
                    baseUrl = creds.backendBaseUrl,
                    deviceToken = creds.deviceToken,
                    request = GatewaySyncRequest(
                        appVersion = SafetyLimits.APP_VERSION,
                        batteryLevel = telemetry.batteryLevel.takeIf { it in 0..100 },
                        smsPermission = telemetry.smsPermissionGranted,
                        ready = false,
                        realArmed = false,
                        simSlot = selectedSim?.backendSimSlotIndex?.takeIf { it in 0..8 },
                        network = telemetry.networkType,
                        reason = SyncReason.OPERATOR.wireValue,
                        claim = false
                    )
                )
            } catch (_: Exception) {
                // Best-effort notification; local disabled state is already persisted and enforced
            }
        }
    }

    suspend fun disconnectAndClearCredentials() {
        disableGateway(reason = "Administrator disconnected device", isEmergencyStop = false)
        credentialStorage.clearCredentials()
        pushRegistrationManager.resetOnDisconnect()
        _sessionStatus.value = GatewaySessionStatus(
            gatewayEnabled = false,
            isSyncing = false,
            isConnected = false,
            isPaired = false,
            deviceId = null,
            tokenRevoked = false,
            pushHealth = pushRegistrationManager.health.value,
            workerHealth = BackgroundWorkerHealth(
                periodicRecoveryScheduled = false,
                lastWorkSummary = "Disconnected"
            )
        )
        diagnosticLogStore.logService(
            title = "Device Disconnected",
            summary = "Cleared encrypted device token, reset backend push acknowledgement, and cancelled background workers."
        )
    }

    /**
     * Called by [TukriFirebaseMessagingService] when a valid `sms_jobs_available` v2 wake-up arrives.
     *
     * Race-free & process-death-safe coalescing:
     * 1. Always persists `pendingWakeUpSync = true` in DataStore FIRST before checking mutex or scheduling work.
     * 2. If a sync cycle is currently locked/running, sets in-memory flag AND chains an `APPEND_OR_REPLACE`
     *    continuation worker so a wake-up arriving right before the active worker finishes can NEVER be lost.
     * 3. Otherwise enqueues immediate unique WorkManager work (`SyncReason.PUSH`).
     */
    suspend fun onPushWakeUpReceived() {
        val now = clock()
        pushRegistrationManager.recordWakeUpTimestamp(now)

        val settings = preferencesRepository.getSnapshot()
        val creds = credentialStorage.loadCredentials()
        if (!settings.gatewayEnabled || creds == null) {
            diagnosticLogStore.logPush(
                title = "FCM Wake-up Ignored (Gateway Disabled)",
                summary = "Gateway is disabled or unpaired; skipping background sync."
            )
            return
        }

        // Durable persistence BEFORE mutex check or WorkManager enqueue
        preferencesRepository.markPendingWakeUp(SyncReason.PUSH, now)
        pendingWakeUpRequested.set(true)

        if (syncCycleMutex.isLocked) {
            diagnosticLogStore.logPush(
                title = "FCM Wake-up Coalesced (Durable)",
                summary = "Sync cycle active; persisted durable pending wake-up and chained continuation worker."
            )
            workScheduler.enqueueContinuationSync(SyncReason.PUSH)
        } else {
            workScheduler.enqueueImmediateSync(SyncReason.PUSH, replaceExisting = false)
        }
    }

    /**
     * Called by [ConnectivitySyncMonitor] when internet connectivity returns after an outage.
     */
    fun onNetworkRestored() {
        scope.launch {
            val settings = preferencesRepository.getSnapshot()
            val creds = credentialStorage.loadCredentials()
            if (creds != null && messageRepository.getPendingRemoteEvents().isNotEmpty()) {
                workScheduler.enqueueEventSync()
            }
            if (settings.gatewayEnabled && creds != null) {
                workScheduler.enqueueImmediateSync(SyncReason.NETWORK, replaceExisting = false)
            }
        }
    }

    suspend fun setPushTargetType(targetType: PushTargetType): PushSyncOutcome {
        preferencesRepository.setPushTargetType(PushTargetType.FID)
        return pushRegistrationManager.syncRegistrationIfNeeded(force = true, forceRefreshFcm = false)
    }

    suspend fun retryPushRegistration(forceRefreshFcm: Boolean = true): PushSyncOutcome =
        pushRegistrationManager.syncRegistrationIfNeeded(force = true, forceRefreshFcm = forceRefreshFcm)

    suspend fun manualSyncNow(): Result<String> {
        val creds = credentialStorage.loadCredentials()
            ?: return Result.failure(IllegalStateException(GatewayErrorCode.UNAUTHORIZED_DEVICE.defaultMessage))

        return when (val outcome = runSyncCycle(SyncReason.OPERATOR)) {
            is SyncCycleOutcome.Completed -> Result.success(
                "Synced with backend (${outcome.processedJobs} job(s) processed, ${outcome.uploadedEvents} event(s) uploaded)."
            )
            is SyncCycleOutcome.SkippedDisabledOrUnpaired -> {
                val uploaded = flushPendingRemoteEvents()
                val statusSync = sendStatusOnlySync(creds, SyncReason.OPERATOR)
                when (statusSync) {
                    is ApiResult.Success -> Result.success("Status synced (gateway disabled; 0 jobs claimed, $uploaded event(s) uploaded).")
                    is ApiResult.Failure -> Result.failure(IllegalStateException(statusSync.message))
                }
            }
            is SyncCycleOutcome.TransientFailure -> Result.failure(IllegalStateException(outcome.message))
            is SyncCycleOutcome.FatalAuthFailure -> Result.failure(IllegalStateException(outcome.message))
        }
    }

    /**
     * Executes a single Mutex-protected V2.0.1 sync + bounded drain cycle.
     * Safe to invoke from [GatewaySyncWorker], manual Sync Now, or unit/Robolectric tests.
     */
    suspend fun runSyncCycle(reason: SyncReason): SyncCycleOutcome {
        if (!syncCycleMutex.tryLock()) {
            // Another sync is active; persist durable wake-up so neither in-memory nor process-kill drops it
            preferencesRepository.markPendingWakeUp(reason, clock())
            pendingWakeUpRequested.set(true)
            return SyncCycleOutcome.Completed(processedJobs = 0, uploadedEvents = 0)
        }

        var postUnlockContinuationReason: SyncReason? = null
        try {
            var totalJobsProcessed = 0
            var totalEventsUploaded = 0
            var currentPassReason = reason
            var needsContinuation = false
            var continuationReason = SyncReason.DRAIN

            do {
                pendingWakeUpRequested.set(false)
                preferencesRepository.clearPendingWakeUp()

                val settings = preferencesRepository.getSnapshot()
                val creds = credentialStorage.loadCredentials()

                val timedOutSubs = messageRepository.resolveTimedOutSubmissions(SafetyLimits.SUBMISSION_CALLBACK_TIMEOUT_MS)
                if (timedOutSubs.isNotEmpty()) {
                    diagnosticLogStore.logTelephony(
                        title = "Submission Callback Timeout",
                        summary = "Marked ${timedOutSubs.size} stuck SUBMITTING record(s) as UNKNOWN.",
                        severity = DiagnosticSeverity.WARN
                    )
                }
                messageRepository.resolveTimedOutDeliveryReports(SafetyLimits.DELIVERY_REPORT_TIMEOUT_MS)
                totalEventsUploaded += flushPendingRemoteEvents()

                if (!settings.gatewayEnabled || creds == null) {
                    _sessionStatus.update {
                        it.copy(
                            gatewayEnabled = false,
                            isPaired = creds != null,
                            isSyncing = false,
                            workerHealth = it.workerHealth.copy(isSyncRunning = false)
                        )
                    }
                    return SyncCycleOutcome.SkippedDisabledOrUnpaired
                }

                // Respect HTTP 429 Retry-After backoff
                val nowMs = clock()
                if (nowMs < rateLimitBackoffUntilEpochMs) {
                    val remainingSec = ((rateLimitBackoffUntilEpochMs - nowMs) / 1000L).coerceAtLeast(1L)
                    return SyncCycleOutcome.TransientFailure(
                        code = GatewayErrorCode.RATE_LIMITED.wireCode,
                        message = "Rate-limit backoff active (${remainingSec}s remaining)."
                    )
                }

                val expectedSession = sessionToken
                _sessionStatus.update {
                    it.copy(
                        gatewayEnabled = true,
                        isPaired = true,
                        deviceId = creds.deviceId,
                        isSyncing = true,
                        workerHealth = it.workerHealth.copy(
                            isSyncRunning = true,
                            lastSyncReason = currentPassReason,
                            lastWorkSummary = "Syncing (${currentPassReason.label})…"
                        )
                    )
                }

                // Ensure FCM-confirmed FID is registered with backend (deduplicated via SHA-256 fingerprint)
                val pushOutcome = pushRegistrationManager.syncRegistrationIfNeeded(force = false, forceRefreshFcm = false)
                if (pushOutcome is PushSyncOutcome.Failed && pushOutcome.isTokenRevoked) {
                    handleTokenRevoked(pushOutcome.message)
                    return SyncCycleOutcome.FatalAuthFailure(pushOutcome.code, pushOutcome.message)
                }

                // Bounded drain loop: claim & process sequential jobs while backend indicates moreEligible == true
                var drainIterations = 0
                var loopReason = currentPassReason

                while (drainIterations < SafetyLimits.MAX_DRAIN_ITERATIONS_PER_CYCLE) {
                    val freshSettings = preferencesRepository.getSnapshot()
                    if (!freshSettings.gatewayEnabled || expectedSession != sessionToken) {
                        break
                    }
                    if (clock() < rateLimitBackoffUntilEpochMs) {
                        return SyncCycleOutcome.TransientFailure(
                            code = GatewayErrorCode.RATE_LIMITED.wireCode,
                            message = "Rate-limit backoff triggered during drain."
                        )
                    }

                    val telemetry = telemetryProvider.refresh()
                    val resolvedSim = jobClaimService.resolveDispatchSim(freshSettings, telemetry)
                    val readyForRealClaim = telemetry.internetConnected &&
                        telemetry.hasTelephonyHardware &&
                        !telemetry.isLikelyEmulator &&
                        telemetry.smsPermissionGranted &&
                        !telemetry.airplaneModeOn &&
                        telemetry.mobileNetworkAvailable &&
                        resolvedSim != null

                    val syncRequest = GatewaySyncRequest(
                        appVersion = SafetyLimits.APP_VERSION,
                        batteryLevel = telemetry.batteryLevel.takeIf { it in 0..100 },
                        smsPermission = telemetry.smsPermissionGranted,
                        ready = readyForRealClaim,
                        realArmed = freshSettings.gatewayEnabled,
                        simSlot = resolvedSim?.sim?.backendSimSlotIndex?.takeIf { it in 0..8 },
                        network = telemetry.networkType,
                        reason = loopReason.wireValue,
                        claim = readyForRealClaim && freshSettings.gatewayEnabled
                    )

                    val reqStartMs = clock()
                    val syncResult = gatewayApi.syncDevice(creds.backendBaseUrl, creds.deviceToken, syncRequest)
                    val reqEndMs = clock()

                    when (syncResult) {
                        is ApiResult.Failure -> {
                            handleApiFailure(syncResult)
                            return if (syncResult.isTokenRevoked) {
                                SyncCycleOutcome.FatalAuthFailure(syncResult.code, syncResult.message)
                            } else {
                                SyncCycleOutcome.TransientFailure(syncResult.code, syncResult.message)
                            }
                        }
                        is ApiResult.Success -> {
                            val d = syncResult.data
                            val serverTimeMs = parseIsoEpochMs(d.serverTime)
                            val roundTripMs = (reqEndMs - reqStartMs).coerceAtLeast(0L)
                            val clockOffsetMs = serverTimeMs?.let { it - (reqStartMs + roundTripMs / 2L) }
                            val uncertaintyMs = if (serverTimeMs != null) (roundTripMs / 2L) + 500L else 0L
                            val clampedRecoverySec = d.recoveryIntervalSeconds.coerceIn(
                                SafetyLimits.MIN_RECOVERY_INTERVAL_SECONDS,
                                SafetyLimits.MAX_RECOVERY_INTERVAL_SECONDS
                            )

                            val previousRecovery = _sessionStatus.value.backendConfig.recoveryIntervalSeconds
                            preferencesRepository.recordSuccessfulSync(reqEndMs, clampedRecoverySec, loopReason)
                            if (clampedRecoverySec != previousRecovery) {
                                workScheduler.schedulePeriodicRecovery(clampedRecoverySec)
                            }

                            _sessionStatus.update {
                                it.copy(
                                    isConnected = true,
                                    tokenRevoked = false,
                                    lastSyncEpochMs = reqEndMs,
                                    lastErrorCode = null,
                                    lastErrorMessage = null,
                                    backendConfig = BackendRuntimeConfig(
                                        serverTime = d.serverTime,
                                        paused = d.paused,
                                        realSmsEnabled = d.realSmsEnabled,
                                        recoveryIntervalSeconds = clampedRecoverySec,
                                        moreEligible = d.moreEligible,
                                        lastSyncedEpochMs = reqEndMs,
                                        serverClockOffsetMs = clockOffsetMs,
                                        clockUncertaintyMs = uncertaintyMs
                                    ),
                                    workerHealth = it.workerHealth.copy(
                                        periodicRecoveryScheduled = true,
                                        recoveryIntervalSeconds = clampedRecoverySec,
                                        lastSyncReason = loopReason,
                                        lastSyncEpochMs = reqEndMs,
                                        lastPushSyncEpochMs = if (loopReason == SyncReason.PUSH) reqEndMs else it.workerHealth.lastPushSyncEpochMs,
                                        lastRecoverySyncEpochMs = if (loopReason == SyncReason.RECOVERY) reqEndMs else it.workerHealth.lastRecoverySyncEpochMs,
                                        lastWorkSummary = if (d.job != null) {
                                            "Claimed job ${d.job.jobId.take(8)} (${loopReason.wireValue})"
                                        } else {
                                            "Synced (${loopReason.wireValue}) — no eligible jobs"
                                        }
                                    )
                                )
                            }

                            if (d.job != null) {
                                jobClaimService.processClaimedJob(
                                    creds = creds,
                                    api = gatewayApi,
                                    job = d.job,
                                    expectedSessionToken = expectedSession
                                )
                                totalJobsProcessed++
                                totalEventsUploaded += flushPendingRemoteEvents()
                            }

                            // Bounded drain check with durable continuation when per-cycle cap is reached
                            if (d.moreEligible && !d.paused && d.realSmsEnabled && d.job != null) {
                                drainIterations++
                                if (drainIterations >= SafetyLimits.MAX_DRAIN_ITERATIONS_PER_CYCLE) {
                                    needsContinuation = true
                                    continuationReason = SyncReason.DRAIN
                                    preferencesRepository.markPendingWakeUp(SyncReason.DRAIN, clock())
                                    diagnosticLogStore.logService(
                                        title = "Bounded Drain Cap Reached",
                                        summary = "Processed $drainIterations job(s) with moreEligible=true; scheduling durable drain continuation."
                                    )
                                    break
                                }
                                loopReason = SyncReason.DRAIN
                            } else {
                                break
                            }
                        }
                    }
                }

                // If a wake-up arrived while syncing (in-memory or durable DataStore), run one coalesced pass
                // unless we already capped out and scheduled a fresh continuation worker.
                val hasPendingWakeUp = !needsContinuation &&
                    (pendingWakeUpRequested.getAndSet(false) || preferencesRepository.getSnapshot().pendingWakeUpSync)
                currentPassReason = SyncReason.PUSH
            } while (hasPendingWakeUp)

            _sessionStatus.update {
                it.copy(
                    isSyncing = false,
                    workerHealth = it.workerHealth.copy(
                        isSyncRunning = false,
                        lastWorkSummary = if (needsContinuation) {
                            "Drain continuation scheduled • $totalJobsProcessed job(s)"
                        } else {
                            "Idle • Processed $totalJobsProcessed job(s)"
                        }
                    )
                )
            }
            return SyncCycleOutcome.Completed(
                processedJobs = totalJobsProcessed,
                uploadedEvents = totalEventsUploaded,
                needsContinuation = needsContinuation,
                continuationReason = continuationReason
            )
        } finally {
            // Check if a wake-up snuck in right before mutex release
            if (pendingWakeUpRequested.getAndSet(false)) {
                postUnlockContinuationReason = SyncReason.PUSH
            }
            _sessionStatus.update {
                it.copy(
                    isSyncing = false,
                    workerHealth = it.workerHealth.copy(isSyncRunning = false)
                )
            }
            syncCycleMutex.unlock()
            postUnlockContinuationReason?.let { workScheduler.enqueueContinuationSync(it) }
        }
    }

    private suspend fun sendStatusOnlySync(
        creds: PairedCredentials,
        reason: SyncReason
    ): ApiResult<com.example.data.network.GatewaySyncResponseData> {
        val telemetry = telemetryProvider.refresh()
        val settings = preferencesRepository.getSnapshot()
        val selectedSim = telemetry.activeSims.firstOrNull { it.subscriptionId == settings.selectedSimSubscriptionId }
        val res = gatewayApi.syncDevice(
            baseUrl = creds.backendBaseUrl,
            deviceToken = creds.deviceToken,
            request = GatewaySyncRequest(
                appVersion = SafetyLimits.APP_VERSION,
                batteryLevel = telemetry.batteryLevel.takeIf { it in 0..100 },
                smsPermission = telemetry.smsPermissionGranted,
                ready = false,
                realArmed = false,
                simSlot = selectedSim?.backendSimSlotIndex?.takeIf { it in 0..8 },
                network = telemetry.networkType,
                reason = reason.wireValue,
                claim = false
            )
        )
        val now = clock()
        when (res) {
            is ApiResult.Success -> {
                val d = res.data
                val recoverySec = d.recoveryIntervalSeconds.coerceIn(
                    SafetyLimits.MIN_RECOVERY_INTERVAL_SECONDS,
                    SafetyLimits.MAX_RECOVERY_INTERVAL_SECONDS
                )
                preferencesRepository.recordSuccessfulSync(now, recoverySec, reason)
                _sessionStatus.update {
                    it.copy(
                        isConnected = true,
                        lastSyncEpochMs = now,
                        lastErrorCode = null,
                        lastErrorMessage = null,
                        backendConfig = it.backendConfig.copy(
                            serverTime = d.serverTime,
                            paused = d.paused,
                            realSmsEnabled = d.realSmsEnabled,
                            recoveryIntervalSeconds = recoverySec,
                            moreEligible = d.moreEligible,
                            lastSyncedEpochMs = now
                        )
                    )
                }
            }
            is ApiResult.Failure -> handleApiFailure(res)
        }
        return res
    }

    fun triggerImmediateEventUpload() {
        scope.launch {
            flushPendingRemoteEvents()
        }
    }

    /**
     * Uploads all persisted pending remote events using their exact original `eventId`.
     * Never triggers a telecom SMS resend.
     *
     * Audited HTTP 409 handling:
     * - Only known obsolete/duplicate/closed conflict error codes mark the event uploaded/closed.
     * - Any unexpected HTTP 409 conflict (ownership conflict, state transition conflict, etc.)
     *   is NOT silently discarded: it records the decoded backend error code in Room, timeline,
     *   Diagnostics, and `sessionStatus` so operators can inspect and diagnose it.
     */
    suspend fun flushPendingRemoteEvents(): Int = eventUploadMutex.withLock {
        val creds = credentialStorage.loadCredentials() ?: return 0
        val pending = messageRepository.getPendingRemoteEvents()
        if (pending.isEmpty()) return 0

        var uploadedCount = 0
        var hadRetryableFailure = false
        val conflictedAttemptIds = mutableSetOf<String>()

        for (event in pending) {
            if (event.attemptId in conflictedAttemptIds) {
                continue
            }
            val result = gatewayApi.reportJobEvent(
                baseUrl = creds.backendBaseUrl,
                deviceToken = creds.deviceToken,
                jobId = event.jobId,
                request = JobEventRequest(
                    attemptId = event.attemptId,
                    eventId = event.eventId,
                    status = event.status,
                    sentParts = event.sentParts,
                    deliveredParts = event.deliveredParts,
                    failedParts = event.failedParts,
                    errorCode = event.errorCode
                )
            )
            when (result) {
                is ApiResult.Success -> {
                    messageRepository.markRemoteEventUploaded(event.eventId)
                    messageRepository.addTimelineEvent(
                        messageId = event.messageId,
                        status = MessageStatus.fromWire(event.status),
                        title = "Event uploaded to backend",
                        detail = "Event ${event.eventId.take(8)} (${event.status}) confirmed at ${result.data.updatedAt}."
                    )
                    diagnosticLogStore.logService(
                        title = "EVENT_UPLOAD_SUCCEEDED",
                        summary = "Uploaded ${event.status} event ${event.eventId.take(8)} for job ${event.jobId.take(8)}."
                    )
                    uploadedCount++
                }
                is ApiResult.Failure -> {
                    if (result.isConflict) {
                        val decodedCode = result.code.trim().uppercase()
                        if (decodedCode in KNOWN_OBSOLETE_409_CODES) {
                            messageRepository.markRemoteEventUploaded(event.eventId)
                            messageRepository.addTimelineEvent(
                                messageId = event.messageId,
                                status = MessageStatus.fromWire(event.status),
                                title = "Event closed as obsolete (409 $decodedCode)",
                                detail = "Backend reported obsolete/duplicate event ${event.eventId.take(8)}: ${result.message}"
                            )
                            diagnosticLogStore.logService(
                                title = "Event Upload Obsolete (409 $decodedCode)",
                                summary = "Stopped retrying obsolete event ${event.eventId.take(8)}: ${result.message}",
                                severity = DiagnosticSeverity.WARN
                            )
                        } else {
                            // Unexpected 409 conflict: do NOT silently discard! Preserve error diagnosis & stop attempt.
                            conflictedAttemptIds.add(event.attemptId)
                            val recordedError = "$UNEXPECTED_CONFLICT_PREFIX$decodedCode): ${result.message}"
                            messageRepository.recordRemoteEventUploadFailure(event.eventId, recordedError)
                            messageRepository.addTimelineEvent(
                                messageId = event.messageId,
                                status = MessageStatus.fromWire(event.status),
                                title = "Unexpected event conflict (409 $decodedCode)",
                                detail = "Retained for diagnosis (not discarded): ${result.message}"
                            )
                            diagnosticLogStore.logService(
                                title = "Event Upload Conflict (409 $decodedCode)",
                                summary = "Unexpected HTTP 409 for event ${event.eventId.take(8)} (job ${event.jobId.take(8)}): ${result.message}",
                                severity = DiagnosticSeverity.ERROR
                            )
                            handleApiFailure(result)
                        }
                    } else {
                        hadRetryableFailure = true
                        messageRepository.recordRemoteEventUploadFailure(event.eventId, result.message)
                        handleApiFailure(result)
                        if (result.isTokenRevoked || result.isRateLimited || result.isNetworkError) {
                            break
                        }
                    }
                }
            }
        }

        if (hadRetryableFailure) {
            workScheduler.enqueueEventSync()
        }
        uploadedCount
    }

    private suspend fun handleTokenRevoked(message: String) {
        sessionToken++
        preferencesRepository.setGatewayEnabled(false)
        workScheduler.cancelAllGatewayWork()
        pushRegistrationManager.markTokenRevoked(message)
        diagnosticLogStore.logService(
            title = "Device Token Revoked (401)",
            summary = "Disabled background gateway and cancelled workers. Administrator must re-pair device.",
            severity = DiagnosticSeverity.ERROR
        )
        _sessionStatus.update {
            it.copy(
                gatewayEnabled = false,
                isSyncing = false,
                isConnected = false,
                tokenRevoked = true,
                activeJobId = null,
                lastErrorCode = GatewayErrorCode.REVOKED_DEVICE_TOKEN.wireCode,
                lastErrorMessage = message,
                workerHealth = it.workerHealth.copy(
                    periodicRecoveryScheduled = false,
                    isSyncRunning = false,
                    lastWorkSummary = "Stopped — token revoked"
                )
            )
        }
    }

    private suspend fun handleApiFailure(failure: ApiResult.Failure) {
        if (failure.isTokenRevoked) {
            handleTokenRevoked(failure.message)
            return
        }
        if (failure.isRateLimited) {
            val waitSec = (failure.retryAfterSeconds ?: 15L).coerceIn(1L, 300L)
            rateLimitBackoffUntilEpochMs = clock() + (waitSec * 1000L)
            diagnosticLogStore.logService(
                title = "Rate Limit Backoff (429)",
                summary = "Respecting Retry-After=${waitSec}s before next sync (${failure.code}).",
                severity = DiagnosticSeverity.WARN
            )
        }
        _sessionStatus.update {
            it.copy(
                isConnected = if (failure.isNetworkError) false else it.isConnected,
                lastErrorCode = failure.code,
                lastErrorMessage = failure.message
            )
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
        const val UNEXPECTED_CONFLICT_PREFIX = "HTTP 409 ("

        val KNOWN_OBSOLETE_409_CODES = setOf(
            "DUPLICATE_EVENT",
            "EVENT_ALREADY_RECORDED",
            "OBSOLETE_EVENT",
            "JOB_ALREADY_FINALIZED",
            "JOB_ALREADY_CLOSED",
            "ATTEMPT_CLOSED",
            "ATTEMPT_EXPIRED",
            "JOB_EXPIRED",
            "STALE_ATTEMPT"
        )
    }
}
