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
import com.example.data.prefs.AppSettings
import com.example.diagnostics.DiagnosticLogStore
import com.example.diagnostics.DiagnosticSeverity
import com.example.domain.BackendConnectionState
import com.example.domain.BackendRuntimeConfig
import com.example.domain.BackgroundWorkerHealth
import com.example.domain.ConnectionEvaluationInput
import com.example.domain.ConnectionStatusEvaluator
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
import java.util.concurrent.atomic.AtomicLong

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
 * Production V2.0.2 event-driven SMS Gateway orchestrator.
 *
 * Key V2.0.2 architectural guarantees:
 * - Zero continuous 10s idle polling, zero 30s heartbeats, and zero indefinite dataSync foreground services.
 * - Truthful event-driven connection state derived via [ConnectionStatusEvaluator] from V2 recovery cadence,
 *   live internet connectivity, persisted last successful sync, and persisted last actual failure —
 *   NEVER falsely displaying OFFLINE after process recreation or idle intervals.
 * - Idempotent, Mutex-guarded [ensureStartupRestored] prevents cold-start races between Application.onCreate(),
 *   TukriFirebaseMessagingService, and GatewaySyncWorker.
 * - Race-free durable wake-up persistence: `pendingWakeUpSync` is NEVER cleared before `POST /api/v1/devices/sync`
 *   succeeds, and is cleared conditionally (`clearPendingWakeUpIfNotNewerThan`) so concurrent wake-ups
 *   and mid-flight HTTP failures or OS process kills can never drop pending work.
 * - Audited HTTP 409 handling: only known obsolete/duplicate conflict codes close outbox rows;
 *   unexpected 409 conflicts are retained and surfaced for diagnosis.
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
    private val startupRestoreMutex = Mutex()
    private val syncCycleMutex = Mutex()
    private val eventUploadMutex = Mutex()
    private val startupRestored = AtomicBoolean(false)
    private val pendingWakeUpRequested = AtomicBoolean(false)
    private val lastForegroundRefreshEpochMs = AtomicLong(0L)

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
        val initialState = if (creds == null) {
            BackendConnectionState.UNPAIRED
        } else {
            BackendConnectionState.DISABLED
        }
        return GatewaySessionStatus(
            gatewayEnabled = false,
            isSyncing = false,
            isConnected = false,
            connectionState = initialState,
            connectionStateDetail = if (creds == null) {
                "Device is not paired with a Tukri backend."
            } else {
                "Restoring persisted gateway state…"
            },
            isPaired = creds != null,
            deviceId = creds?.deviceId,
            tokenRevoked = false,
            pushHealth = pushRegistrationManager.health.value
        )
    }

    /**
     * Idempotent startup restoration safe to call concurrently from Application.onCreate(),
     * cold-start TukriFirebaseMessagingService, GatewaySyncWorker, and GatewayBootReceiver.
     */
    suspend fun ensureStartupRestored() {
        if (startupRestored.get()) return
        startupRestoreMutex.withLock {
            if (startupRestored.get()) return
            restorePersistentStateInternal()
            startupRestored.set(true)
        }
    }

    /**
     * Restores persistent gateway state on startup or explicit recovery.
     * Kept public for boot recovery and test compatibility.
     */
    suspend fun restorePersistentStateOnStartup() {
        startupRestoreMutex.withLock {
            restorePersistentStateInternal()
            startupRestored.set(true)
        }
    }

    private suspend fun restorePersistentStateInternal() {
        runCrashAndTimeoutRecovery()
        val settings = preferencesRepository.getSnapshot()
        messageRepository.pruneLocalHistory(settings.localHistoryRetentionDays)
        telemetryProvider.setSelectedSubscriptionId(settings.selectedSimSubscriptionId)

        val creds = credentialStorage.loadCredentials()
        val effectiveEnabled = settings.gatewayEnabled && creds != null && !settings.lastTokenRevoked
        if (settings.gatewayEnabled && (creds == null || settings.lastTokenRevoked)) {
            preferencesRepository.setGatewayEnabled(false)
        }

        pushRegistrationManager.refreshHealthSnapshot()
        val telemetry = telemetryProvider.refresh()
        val workSnapshot = workScheduler.inspectWorkStatus()
        val now = clock()
        val evaluated = evaluateConnectionState(
            isPaired = creds != null,
            tokenRevoked = settings.lastTokenRevoked,
            gatewayEnabled = effectiveEnabled,
            isSyncing = _sessionStatus.value.isSyncing,
            internetConnected = telemetry.internetConnected,
            lastSuccessfulSyncEpochMs = settings.lastSuccessfulSyncEpochMs,
            lastSyncReason = settings.lastSyncReason?.let { SyncReason.fromWire(it) },
            lastSyncReady = settings.lastSyncReady,
            lastConnectionFailureEpochMs = settings.lastConnectionFailureEpochMs,
            lastConnectionFailureCode = settings.lastConnectionFailureCode,
            lastConnectionFailureMessage = settings.lastConnectionFailureMessage,
            recoveryIntervalSeconds = settings.recoveryIntervalSeconds,
            nowEpochMs = now
        )

        _sessionStatus.update { current ->
            current.copy(
                gatewayEnabled = effectiveEnabled,
                isPaired = creds != null,
                deviceId = creds?.deviceId,
                tokenRevoked = settings.lastTokenRevoked,
                isConnected = evaluated.isHealthyForIdle,
                connectionState = evaluated.state,
                connectionStateDetail = evaluated.detail,
                lastSyncEpochMs = settings.lastSuccessfulSyncEpochMs,
                lastConnectionFailureEpochMs = settings.lastConnectionFailureEpochMs,
                lastErrorCode = settings.lastConnectionFailureCode,
                lastErrorMessage = settings.lastConnectionFailureMessage,
                backendConfig = current.backendConfig.copy(
                    recoveryIntervalSeconds = settings.recoveryIntervalSeconds
                ),
                workerHealth = current.workerHealth.copy(
                    periodicRecoveryScheduled = effectiveEnabled,
                    recoveryIntervalSeconds = settings.recoveryIntervalSeconds,
                    lastSyncReason = settings.lastSyncReason?.let { SyncReason.fromWire(it) },
                    lastSyncReady = settings.lastSyncReady,
                    lastSyncEpochMs = settings.lastSuccessfulSyncEpochMs,
                    lastPushSyncEpochMs = settings.lastPushSyncEpochMs,
                    lastRecoverySyncEpochMs = settings.lastRecoverySyncEpochMs,
                    lastJobClaimEpochMs = settings.lastJobClaimEpochMs,
                    lastSmsSubmittedEpochMs = settings.lastSmsSubmittedEpochMs,
                    lastDeliveryCallbackEpochMs = settings.lastDeliveryCallbackEpochMs,
                    lastWakePersistedEpochMs = settings.lastWakePersistedEpochMs,
                    lastWorkEnqueuedEpochMs = settings.lastWorkEnqueuedEpochMs,
                    lastWorkStartedEpochMs = settings.lastWorkStartedEpochMs,
                    lastWorkBlockedOrDelayedEpochMs = settings.lastWorkBlockedOrDelayedEpochMs,
                    lastBackendSyncStartedEpochMs = settings.lastBackendSyncStartedEpochMs,
                    lastBackendSyncFailedEpochMs = settings.lastBackendSyncFailedEpochMs,
                    lastEventUploadSucceededEpochMs = settings.lastEventUploadSucceededEpochMs,
                    lastWorkId = workSnapshot.uniqueSyncWorkId ?: settings.lastWorkId,
                    lastWorkState = workSnapshot.uniqueSyncState ?: settings.lastWorkState,
                    lastWorkRunAttempt = workSnapshot.uniqueSyncRunAttempt ?: settings.lastWorkRunAttempt,
                    liveUniqueSyncWorkState = workSnapshot.uniqueSyncState,
                    livePeriodicRecoveryWorkState = workSnapshot.periodicRecoveryState,
                    lastFcmOriginalPriority = settings.lastFcmOriginalPriority,
                    lastFcmDeliveredPriority = settings.lastFcmDeliveredPriority,
                    lastFcmDeprioritized = settings.lastFcmDeprioritized,
                    lastWorkExpeditedRequested = settings.lastWorkExpeditedRequested,
                    lastDeletedMessagesEpochMs = settings.lastDeletedMessagesEpochMs,
                    lastWorkSummary = if (current.isSyncing) {
                        current.workerHealth.lastWorkSummary
                    } else if (effectiveEnabled) {
                        evaluated.state.label
                    } else {
                        "Gateway disabled"
                    }
                )
            )
        }

        if (effectiveEnabled) {
            // Use KEEP policy during startup restoration so cold-start FCM wake-ups never reset periodic timer
            workScheduler.schedulePeriodicRecovery(settings.recoveryIntervalSeconds, forceUpdate = false)
            diagnosticLogStore.logService(
                title = "Persistent Gateway Restored",
                summary = "Gateway active (${evaluated.state.shortBadge}). Periodic recovery (${settings.recoveryIntervalSeconds / 60}m) verified."
            )
            // Recover any durable wake-up or drain continuation persisted before process death / crash
            if (settings.pendingWakeUpSync) {
                val pendingReason = SyncReason.fromWire(settings.pendingWakeUpReason)
                diagnosticLogStore.logService(
                    title = "Pending Wake-Up Recovered",
                    summary = "Resuming persisted background wake-up (reason=${pendingReason.wireValue}) after process restart."
                )
                val enqueueRes = workScheduler.enqueueImmediateSync(pendingReason, replaceExisting = false)
                recordWorkEnqueueOutcome(enqueueRes)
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
        if (settings.gatewayEnabled && creds != null && !settings.lastTokenRevoked) {
            diagnosticLogStore.logService(
                title = "Boot / Update Recovery Active",
                summary = "Received $action with gatewayEnabled=true. Scheduling recovery sync."
            )
            workScheduler.schedulePeriodicRecovery(settings.recoveryIntervalSeconds, forceUpdate = true)
            val enqueueRes = workScheduler.enqueueImmediateSync(SyncReason.RECOVERY, replaceExisting = false)
            recordWorkEnqueueOutcome(enqueueRes)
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

    /**
     * Called once when Dashboard opens or resumes.
     * - Re-evaluates truthful event-driven [BackendConnectionState] immediately using fresh clock,
     *   live network state, persisted sync/error timestamps, and live WorkManager inspection.
     * - Performs at most ONE deduplicated readiness sync (min 60s cooldown) ONLY when justified
     *   (pending persisted wake-up, overdue sync, prior backend error, or never synced while enabled).
     * - Never starts a continuous UI polling loop.
     */
    suspend fun refreshDashboardReadinessIfJustified() {
        ensureStartupRestored()
        recomputeConnectionStateFromPersistence()

        val current = _sessionStatus.value
        val settings = preferencesRepository.getSnapshot()
        val telemetry = telemetryProvider.refresh()
        if (!current.isPaired || current.tokenRevoked || !telemetry.internetConnected || current.isSyncing) {
            return
        }

        val justified = settings.pendingWakeUpSync ||
            current.connectionState == BackendConnectionState.STALE_SYNC_OVERDUE ||
            current.connectionState == BackendConnectionState.BACKEND_UNREACHABLE ||
            (current.gatewayEnabled && current.lastSyncEpochMs == null)
        if (!justified) return

        val now = clock()
        val prev = lastForegroundRefreshEpochMs.get()
        if (now - prev < FOREGROUND_REFRESH_COOLDOWN_MS) return
        if (!lastForegroundRefreshEpochMs.compareAndSet(prev, now)) return

        if (current.gatewayEnabled) {
            runSyncCycle(SyncReason.OPERATOR)
        } else {
            val creds = credentialStorage.loadCredentials() ?: return
            sendStatusOnlySync(creds, SyncReason.OPERATOR)
        }
    }

    /**
     * Re-evaluates [BackendConnectionState] using current clock, live network state,
     * persisted sync/error timestamps, and live WorkManager work state.
     */
    suspend fun recomputeConnectionStateFromPersistence() {
        val settings = preferencesRepository.getSnapshot()
        val creds = credentialStorage.loadCredentials()
        val telemetry = telemetryProvider.refresh()
        val workSnapshot = workScheduler.inspectWorkStatus()
        val now = clock()
        val current = _sessionStatus.value
        val effectiveEnabled = settings.gatewayEnabled && creds != null && !settings.lastTokenRevoked
        val evaluated = evaluateConnectionState(
            isPaired = creds != null,
            tokenRevoked = settings.lastTokenRevoked || current.tokenRevoked,
            gatewayEnabled = effectiveEnabled,
            isSyncing = current.isSyncing,
            internetConnected = telemetry.internetConnected,
            lastSuccessfulSyncEpochMs = settings.lastSuccessfulSyncEpochMs ?: current.lastSyncEpochMs,
            lastSyncReason = settings.lastSyncReason?.let { SyncReason.fromWire(it) } ?: current.workerHealth.lastSyncReason,
            lastSyncReady = settings.lastSyncReady ?: current.workerHealth.lastSyncReady,
            lastConnectionFailureEpochMs = settings.lastConnectionFailureEpochMs ?: current.lastConnectionFailureEpochMs,
            lastConnectionFailureCode = settings.lastConnectionFailureCode ?: current.lastErrorCode,
            lastConnectionFailureMessage = settings.lastConnectionFailureMessage ?: current.lastErrorMessage,
            recoveryIntervalSeconds = settings.recoveryIntervalSeconds,
            nowEpochMs = now
        )
        _sessionStatus.update {
            it.copy(
                gatewayEnabled = effectiveEnabled,
                isPaired = creds != null,
                deviceId = creds?.deviceId,
                isConnected = evaluated.isHealthyForIdle,
                connectionState = evaluated.state,
                connectionStateDetail = evaluated.detail,
                lastSyncEpochMs = settings.lastSuccessfulSyncEpochMs ?: it.lastSyncEpochMs,
                lastConnectionFailureEpochMs = settings.lastConnectionFailureEpochMs,
                lastErrorCode = settings.lastConnectionFailureCode,
                lastErrorMessage = settings.lastConnectionFailureMessage,
                workerHealth = it.workerHealth.copy(
                    periodicRecoveryScheduled = effectiveEnabled || workSnapshot.periodicRecoveryScheduled,
                    liveUniqueSyncWorkState = workSnapshot.uniqueSyncState,
                    livePeriodicRecoveryWorkState = workSnapshot.periodicRecoveryState,
                    lastWorkId = workSnapshot.uniqueSyncWorkId ?: settings.lastWorkId ?: it.workerHealth.lastWorkId,
                    lastWorkState = workSnapshot.uniqueSyncState ?: settings.lastWorkState ?: it.workerHealth.lastWorkState,
                    lastWorkRunAttempt = workSnapshot.uniqueSyncRunAttempt ?: settings.lastWorkRunAttempt ?: it.workerHealth.lastWorkRunAttempt
                )
            )
        }
    }

    fun onConnectivityStateChanged(online: Boolean) {
        scope.launch {
            val current = _sessionStatus.value
            val settings = preferencesRepository.getSnapshot()
            val creds = credentialStorage.loadCredentials()
            val evaluated = evaluateConnectionState(
                isPaired = creds != null,
                tokenRevoked = current.tokenRevoked || settings.lastTokenRevoked,
                gatewayEnabled = settings.gatewayEnabled && creds != null,
                isSyncing = current.isSyncing,
                internetConnected = online,
                lastSuccessfulSyncEpochMs = settings.lastSuccessfulSyncEpochMs ?: current.lastSyncEpochMs,
                lastSyncReason = settings.lastSyncReason?.let { SyncReason.fromWire(it) } ?: current.workerHealth.lastSyncReason,
                lastSyncReady = settings.lastSyncReady ?: current.workerHealth.lastSyncReady,
                lastConnectionFailureEpochMs = settings.lastConnectionFailureEpochMs,
                lastConnectionFailureCode = settings.lastConnectionFailureCode,
                lastConnectionFailureMessage = settings.lastConnectionFailureMessage,
                recoveryIntervalSeconds = settings.recoveryIntervalSeconds,
                nowEpochMs = clock()
            )
            _sessionStatus.update {
                it.copy(
                    isConnected = evaluated.isHealthyForIdle,
                    connectionState = evaluated.state,
                    connectionStateDetail = evaluated.detail
                )
            }
        }
    }

    suspend fun onWorkerStarted(workId: String, reason: SyncReason, runAttempt: Int) {
        val now = clock()
        preferencesRepository.recordWorkStarted(now, workId, runAttempt)
        _sessionStatus.update {
            it.copy(
                workerHealth = it.workerHealth.copy(
                    lastWorkStartedEpochMs = now,
                    lastWorkId = workId,
                    lastWorkState = "RUNNING",
                    lastWorkRunAttempt = runAttempt,
                    liveUniqueSyncWorkState = "RUNNING",
                    lastSyncReason = reason
                )
            )
        }
    }

    suspend fun onWorkerFinished(workId: String, state: String) {
        preferencesRepository.recordWorkCompleted(workId, state)
        _sessionStatus.update {
            it.copy(
                workerHealth = it.workerHealth.copy(
                    lastWorkId = workId,
                    lastWorkState = state,
                    liveUniqueSyncWorkState = state
                )
            )
        }
    }

    suspend fun onWorkerBlockedOrDelayed(workId: String, state: String, runAttempt: Int) {
        val now = clock()
        preferencesRepository.recordWorkBlockedOrDelayed(now, workId, state, runAttempt)
        _sessionStatus.update {
            it.copy(
                workerHealth = it.workerHealth.copy(
                    lastWorkBlockedOrDelayedEpochMs = now,
                    lastWorkId = workId,
                    lastWorkState = state,
                    lastWorkRunAttempt = runAttempt,
                    liveUniqueSyncWorkState = state
                )
            )
        }
    }

    private suspend fun recordWorkEnqueueOutcome(result: WorkEnqueueResult) {
        val now = clock()
        if (result.succeeded) {
            preferencesRepository.recordWorkEnqueued(
                epochMs = now,
                workId = result.workId,
                state = "ENQUEUED",
                expeditedRequested = result.expeditedRequested
            )
            _sessionStatus.update {
                it.copy(
                    workerHealth = it.workerHealth.copy(
                        lastWorkEnqueuedEpochMs = now,
                        lastWorkId = result.workId ?: it.workerHealth.lastWorkId,
                        lastWorkState = "ENQUEUED",
                        liveUniqueSyncWorkState = "ENQUEUED",
                        lastWorkExpeditedRequested = result.expeditedRequested,
                        lastWorkBlockedOrDelayedEpochMs = if (result.blockedOrDelayed) now else it.workerHealth.lastWorkBlockedOrDelayedEpochMs
                    )
                )
            }
        } else {
            preferencesRepository.recordWorkBlockedOrDelayed(now, result.workId, "ENQUEUE_FAILED", null)
            _sessionStatus.update {
                it.copy(
                    workerHealth = it.workerHealth.copy(
                        lastWorkBlockedOrDelayedEpochMs = now,
                        lastWorkId = result.workId ?: it.workerHealth.lastWorkId,
                        lastWorkState = "ENQUEUE_FAILED",
                        liveUniqueSyncWorkState = "ENQUEUE_FAILED"
                    )
                )
            }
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
                val now = clock()
                val creds = PairedCredentials(
                    deviceId = response.data.deviceId,
                    deviceToken = response.data.deviceToken,
                    backendBaseUrl = validUrl,
                    deviceName = cleanName,
                    pairedAtEpochMs = now
                )
                credentialStorage.saveCredentials(creds)
                preferencesRepository.setBackendBaseUrl(validUrl)
                preferencesRepository.setDeviceName(cleanName)
                // New pairing ALWAYS starts disabled until administrator explicitly enables gateway
                preferencesRepository.setGatewayEnabled(false)
                preferencesRepository.clearPushRegistrationUploadState()
                preferencesRepository.clearConnectionStateOnDisconnectOrPair()
                workScheduler.cancelAllGatewayWork()

                val recoverySec = response.data.recoveryIntervalSeconds.coerceIn(
                    SafetyLimits.MIN_RECOVERY_INTERVAL_SECONDS,
                    SafetyLimits.MAX_RECOVERY_INTERVAL_SECONDS
                )

                _sessionStatus.update {
                    it.copy(
                        gatewayEnabled = false,
                        isPaired = true,
                        isConnected = false,
                        connectionState = BackendConnectionState.DISABLED,
                        connectionStateDetail = "Device paired securely. Enable gateway on Dashboard to begin background sync.",
                        deviceId = creds.deviceId,
                        tokenRevoked = false,
                        lastConnectionFailureEpochMs = null,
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
            val now = clock()
            preferencesRepository.recordConnectionFailure(now, health.code, health.message)
            _sessionStatus.update {
                it.copy(
                    isConnected = false,
                    connectionState = BackendConnectionState.BACKEND_UNREACHABLE,
                    connectionStateDetail = "[${health.code}] ${health.message}",
                    lastConnectionFailureEpochMs = now,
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
                connectionState = BackendConnectionState.SYNCING,
                connectionStateDetail = "Gateway enabled — running initial sync…",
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

        workScheduler.schedulePeriodicRecovery(settings.recoveryIntervalSeconds, forceUpdate = true)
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
                isConnected = false,
                connectionState = if (it.isPaired) BackendConnectionState.DISABLED else BackendConnectionState.UNPAIRED,
                connectionStateDetail = if (isEmergencyStop) "Emergency Stop activated by administrator." else "Background gateway disabled locally.",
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
        preferencesRepository.clearConnectionStateOnDisconnectOrPair()
        pushRegistrationManager.resetOnDisconnect()
        _sessionStatus.value = GatewaySessionStatus(
            gatewayEnabled = false,
            isSyncing = false,
            isConnected = false,
            connectionState = BackendConnectionState.UNPAIRED,
            connectionStateDetail = "Device is not paired with a Tukri backend.",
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
     * Operates completely independently of any open Activity or ViewModel.
     *
     * Race-free & crash-safe pipeline:
     * 1. Ensures startup state is restored without blocking or clobbering active syncs.
     * 2. Persists `pendingWakeUpSync = true` + `pendingWakeUpAtEpochMs` in DataStore FIRST (`WAKE_PERSISTED`).
     * 3. Enqueues unique WorkManager work (`enqueueContinuationSync` if mutex locked, else `enqueueImmediateSync`),
     *    breaking out of any blocked/failed/backoff-delayed chains automatically.
     * 4. Records enqueue outcome (`WORK_ENQUEUE_SUCCEEDED` or `WORK_BLOCKED_OR_DELAYED`).
     */
    suspend fun onPushWakeUpReceived(
        originalPriority: String? = null,
        deliveredPriority: String? = null,
        deprioritized: Boolean = false
    ) {
        val now = clock()
        pushRegistrationManager.recordWakeUpTimestamp(now)
        if (originalPriority != null && deliveredPriority != null) {
            preferencesRepository.recordFcmPriorityMetrics(
                originalPriority = originalPriority,
                deliveredPriority = deliveredPriority,
                deprioritized = deprioritized
            )
            _sessionStatus.update {
                it.copy(
                    workerHealth = it.workerHealth.copy(
                        lastFcmOriginalPriority = originalPriority,
                        lastFcmDeliveredPriority = deliveredPriority,
                        lastFcmDeprioritized = deprioritized
                    )
                )
            }
        }

        val settings = preferencesRepository.getSnapshot()
        val creds = credentialStorage.loadCredentials()
        if (!settings.gatewayEnabled || creds == null || settings.lastTokenRevoked) {
            diagnosticLogStore.logPush(
                title = "FCM Wake-up Ignored (Gateway Disabled)",
                summary = "Gateway is disabled, unpaired, or revoked; skipping background sync."
            )
            return
        }

        // 1. Durable persistence BEFORE mutex check or WorkManager enqueue
        preferencesRepository.markPendingWakeUp(SyncReason.PUSH, now)
        pendingWakeUpRequested.set(true)
        _sessionStatus.update {
            it.copy(workerHealth = it.workerHealth.copy(lastWakePersistedEpochMs = now))
        }
        diagnosticLogStore.logPush(
            title = "WAKE_PERSISTED",
            summary = "Durable pending wake-up persisted (reason=push, ts=$now" +
                (deliveredPriority?.let { ", priority=$it" } ?: "") + ")."
        )

        // 2. Schedule resilient unique WorkManager job
        val enqueueRes = if (syncCycleMutex.isLocked) {
            diagnosticLogStore.logPush(
                title = "FCM Wake-up Coalesced (Durable)",
                summary = "Sync cycle active; persisted durable wake-up and chaining continuation worker."
            )
            workScheduler.enqueueContinuationSync(SyncReason.PUSH)
        } else {
            workScheduler.enqueueImmediateSync(SyncReason.PUSH, replaceExisting = false)
        }
        recordWorkEnqueueOutcome(enqueueRes)
    }

    /**
     * Called by [TukriFirebaseMessagingService.onDeletedMessages] when FCM collapsed or dropped
     * pending messages during prolonged deep-idle or offline periods.
     * Persists a durable wake-up and triggers immediate WorkManager recovery sync if gateway is enabled.
     */
    suspend fun onFcmMessagesDeleted() {
        val now = clock()
        preferencesRepository.recordDeletedMessages(now)
        _sessionStatus.update {
            it.copy(workerHealth = it.workerHealth.copy(lastDeletedMessagesEpochMs = now))
        }

        val settings = preferencesRepository.getSnapshot()
        val creds = credentialStorage.loadCredentials()
        if (!settings.gatewayEnabled || creds == null || settings.lastTokenRevoked) {
            diagnosticLogStore.logPush(
                title = "FCM Deleted-Messages Recovery Skipped",
                summary = "Gateway is disabled, unpaired, or revoked; skipping recovery sync."
            )
            return
        }

        preferencesRepository.markPendingWakeUp(SyncReason.PUSH, now)
        pendingWakeUpRequested.set(true)
        _sessionStatus.update {
            it.copy(workerHealth = it.workerHealth.copy(lastWakePersistedEpochMs = now))
        }
        diagnosticLogStore.logPush(
            title = "WAKE_PERSISTED",
            summary = "Durable recovery wake-up persisted after FCM onDeletedMessages (ts=$now)."
        )

        val enqueueRes = if (syncCycleMutex.isLocked) {
            workScheduler.enqueueContinuationSync(SyncReason.PUSH)
        } else {
            workScheduler.enqueueImmediateSync(SyncReason.PUSH, replaceExisting = false)
        }
        recordWorkEnqueueOutcome(enqueueRes)
    }

    suspend fun setDedicatedDeviceMode(enabled: Boolean) {
        preferencesRepository.setDedicatedDeviceMode(enabled)
        val env = telemetryProvider.refresh().deepIdleSnapshot
        diagnosticLogStore.logService(
            title = if (enabled) "Dedicated Gateway Mode Enabled" else "Dedicated Gateway Mode Disabled",
            summary = if (enabled) {
                "Operator enabled Dedicated Gateway Device Mode (charging=${env.isCharging}/${env.chargingSourceLabel}, battOptIgnored=${env.isIgnoringBatteryOptimizations})."
            } else {
                "Operator disabled Dedicated Gateway Device Mode."
            },
            payload = env.toSanitizedDiagnosticSummary()
        )
    }

    suspend fun setUrgentWakeNotificationsEnabled(enabled: Boolean) {
        preferencesRepository.setUrgentWakeNotificationsEnabled(enabled)
        diagnosticLogStore.logPush(
            title = if (enabled) "Urgent Wake Notifications Enabled" else "Urgent Wake Notifications Disabled",
            summary = if (enabled) {
                "High-priority FCM wake-ups will display a masked operator alert to preserve FCM priority."
            } else {
                "High-priority FCM wake-ups will not post operator notifications (FCM may deprioritize future high-priority wake-ups)."
            },
            severity = if (enabled) DiagnosticSeverity.INFO else DiagnosticSeverity.WARN
        )
    }

    fun captureDeepIdleDiagnosticSnapshot(): com.example.domain.DeepIdleEnvironmentSnapshot {
        val env = telemetryProvider.refresh().deepIdleSnapshot
        diagnosticLogStore.logService(
            title = "DEEP_IDLE_ENV_SNAPSHOT",
            summary = "Captured observable Android power, standby, charging, network & notification readiness.",
            payload = env.toSanitizedDiagnosticSummary()
        )
        return env
    }

    /**
     * Called by [ConnectivitySyncMonitor] when internet connectivity returns after an outage.
     */
    fun onNetworkRestored() {
        scope.launch {
            ensureStartupRestored()
            val settings = preferencesRepository.getSnapshot()
            val creds = credentialStorage.loadCredentials()
            if (creds != null && messageRepository.getPendingRemoteEvents().isNotEmpty()) {
                workScheduler.enqueueEventSync()
            }
            if (settings.gatewayEnabled && creds != null && !settings.lastTokenRevoked) {
                val reason = if (settings.pendingWakeUpSync) {
                    SyncReason.fromWire(settings.pendingWakeUpReason)
                } else {
                    SyncReason.NETWORK
                }
                val enqueueRes = workScheduler.enqueueImmediateSync(reason, replaceExisting = false)
                recordWorkEnqueueOutcome(enqueueRes)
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
     * Executes a single Mutex-protected V2.0.2 sync + bounded drain cycle.
     * Safe to invoke from [GatewaySyncWorker] (with no Activity), manual Sync Now, or tests.
     *
     * Durability invariant:
     * - NEVER clears `pendingWakeUpSync` before `POST /api/v1/devices/sync` succeeds.
     * - Uses `clearPendingWakeUpIfNotNewerThan(capturedPendingAt)` AFTER sync succeeds so:
     *   a) transient HTTP failures or OS kills preserve the pending wake-up on disk, and
     *   b) a fresh FCM wake-up arriving mid-HTTP is never accidentally cleared.
     */
    suspend fun runSyncCycle(reason: SyncReason): SyncCycleOutcome {
        if (!syncCycleMutex.tryLock()) {
            // Another sync is active; persist durable wake-up so neither in-memory nor process-kill drops it
            val now = clock()
            preferencesRepository.markPendingWakeUp(reason, now)
            pendingWakeUpRequested.set(true)
            diagnosticLogStore.logService(
                title = "WAKE_PERSISTED",
                summary = "Sync cycle locked; persisted durable coalesced wake-up (reason=${reason.wireValue})."
            )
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
                val settings = preferencesRepository.getSnapshot()
                val capturedPendingWakeAt = settings.pendingWakeUpAtEpochMs
                val effectivePassReason = if (settings.pendingWakeUpSync && currentPassReason == SyncReason.RECOVERY) {
                    SyncReason.fromWire(settings.pendingWakeUpReason)
                } else {
                    currentPassReason
                }
                val creds = credentialStorage.loadCredentials()

                // Ensure telemetry provider monitors the persisted Primary SIM even on cold worker start
                telemetryProvider.setSelectedSubscriptionId(settings.selectedSimSubscriptionId)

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

                if (!settings.gatewayEnabled || creds == null || settings.lastTokenRevoked) {
                    val telemetry = telemetryProvider.refresh()
                    val evaluated = evaluateConnectionState(
                        isPaired = creds != null,
                        tokenRevoked = settings.lastTokenRevoked,
                        gatewayEnabled = false,
                        isSyncing = false,
                        internetConnected = telemetry.internetConnected,
                        lastSuccessfulSyncEpochMs = settings.lastSuccessfulSyncEpochMs,
                        lastSyncReason = settings.lastSyncReason?.let { SyncReason.fromWire(it) },
                        lastSyncReady = settings.lastSyncReady,
                        lastConnectionFailureEpochMs = settings.lastConnectionFailureEpochMs,
                        lastConnectionFailureCode = settings.lastConnectionFailureCode,
                        lastConnectionFailureMessage = settings.lastConnectionFailureMessage,
                        recoveryIntervalSeconds = settings.recoveryIntervalSeconds,
                        nowEpochMs = clock()
                    )
                    _sessionStatus.update {
                        it.copy(
                            gatewayEnabled = false,
                            isPaired = creds != null,
                            isSyncing = false,
                            isConnected = evaluated.isHealthyForIdle,
                            connectionState = evaluated.state,
                            connectionStateDetail = evaluated.detail,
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
                        isConnected = true,
                        connectionState = BackendConnectionState.SYNCING,
                        connectionStateDetail = "Synchronizing (${effectivePassReason.label})…",
                        workerHealth = it.workerHealth.copy(
                            isSyncRunning = true,
                            lastSyncReason = effectivePassReason,
                            lastWorkSummary = "Syncing (${effectivePassReason.label})…"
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
                var loopReason = effectivePassReason
                var passSyncedSuccessfully = false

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
                    preferencesRepository.recordBackendSyncStarted(reqStartMs)
                    _sessionStatus.update {
                        it.copy(workerHealth = it.workerHealth.copy(lastBackendSyncStartedEpochMs = reqStartMs))
                    }
                    diagnosticLogStore.logService(
                        title = "BACKEND_SYNC_STARTED",
                        summary = "POST /api/v1/devices/sync reason=${loopReason.wireValue} claim=${syncRequest.claim} " +
                            "ready=$readyForRealClaim net=${telemetry.networkType}(validated=${telemetry.deepIdleSnapshot.networkValidated}) " +
                            "simSlot=${syncRequest.simSlot ?: "none"}.",
                        payload = telemetry.deepIdleSnapshot.toSanitizedDiagnosticSummary()
                    )

                    val syncResult = gatewayApi.syncDevice(creds.backendBaseUrl, creds.deviceToken, syncRequest)
                    val reqEndMs = clock()

                    when (syncResult) {
                        is ApiResult.Failure -> {
                            diagnosticLogStore.logService(
                                title = "BACKEND_SYNC_FAILED",
                                summary = "Sync failed (reason=${loopReason.wireValue}, code=${syncResult.code}, " +
                                    "duration=${(reqEndMs - reqStartMs).coerceAtLeast(0L)}ms): ${syncResult.message}",
                                severity = DiagnosticSeverity.ERROR,
                                payload = telemetryProvider.refresh().deepIdleSnapshot.toSanitizedDiagnosticSummary()
                            )
                            handleApiFailure(syncResult)
                            return if (syncResult.isTokenRevoked) {
                                SyncCycleOutcome.FatalAuthFailure(syncResult.code, syncResult.message)
                            } else {
                                SyncCycleOutcome.TransientFailure(syncResult.code, syncResult.message)
                            }
                        }
                        is ApiResult.Success -> {
                            passSyncedSuccessfully = true
                            val d = syncResult.data
                            val serverTimeMs = parseIsoEpochMs(d.serverTime)
                            val roundTripMs = (reqEndMs - reqStartMs).coerceAtLeast(0L)
                            val clockOffsetMs = serverTimeMs?.let { it - (reqStartMs + roundTripMs / 2L) }
                            val uncertaintyMs = if (serverTimeMs != null) (roundTripMs / 2L) + 500L else 0L
                            val clampedRecoverySec = d.recoveryIntervalSeconds.coerceIn(
                                SafetyLimits.MIN_RECOVERY_INTERVAL_SECONDS,
                                SafetyLimits.MAX_RECOVERY_INTERVAL_SECONDS
                            )

                            diagnosticLogStore.logService(
                                title = "BACKEND_SYNC_SUCCEEDED",
                                summary = "Sync succeeded (reason=${loopReason.wireValue}, ${roundTripMs}ms, " +
                                    "job=${d.job?.jobId?.take(8) ?: "none"}, moreEligible=${d.moreEligible}, paused=${d.paused})."
                            )

                            val previousRecovery = _sessionStatus.value.backendConfig.recoveryIntervalSeconds
                            preferencesRepository.recordSuccessfulSync(
                                epochMs = reqEndMs,
                                recoveryIntervalSeconds = clampedRecoverySec,
                                reason = loopReason,
                                ready = readyForRealClaim
                            )
                            if (clampedRecoverySec != previousRecovery) {
                                workScheduler.schedulePeriodicRecovery(clampedRecoverySec, forceUpdate = true)
                            }

                            val evaluated = evaluateConnectionState(
                                isPaired = true,
                                tokenRevoked = false,
                                gatewayEnabled = true,
                                isSyncing = false,
                                internetConnected = telemetry.internetConnected,
                                lastSuccessfulSyncEpochMs = reqEndMs,
                                lastSyncReason = loopReason,
                                lastSyncReady = readyForRealClaim,
                                lastConnectionFailureEpochMs = null,
                                lastConnectionFailureCode = null,
                                lastConnectionFailureMessage = null,
                                recoveryIntervalSeconds = clampedRecoverySec,
                                nowEpochMs = reqEndMs
                            )

                            _sessionStatus.update {
                                it.copy(
                                    isConnected = evaluated.isHealthyForIdle,
                                    connectionState = evaluated.state,
                                    connectionStateDetail = evaluated.detail,
                                    tokenRevoked = false,
                                    lastSyncEpochMs = reqEndMs,
                                    lastConnectionFailureEpochMs = null,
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
                                        lastSyncReady = readyForRealClaim,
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
                                    val drainMarkMs = clock()
                                    preferencesRepository.markPendingWakeUp(SyncReason.DRAIN, drainMarkMs)
                                    diagnosticLogStore.logService(
                                        title = "Bounded Drain Cap Reached",
                                        summary = "Processed $drainIterations job(s) with moreEligible=true; persisted durable drain continuation."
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

                // Clear durable pending wake-up ONLY AFTER sync succeeded cleanly and ONLY if no newer wake-up arrived
                if (passSyncedSuccessfully && !needsContinuation) {
                    preferencesRepository.clearPendingWakeUpIfNotNewerThan(capturedPendingWakeAt)
                }

                // If a wake-up arrived while syncing (in-memory or newer durable timestamp), run one coalesced pass
                val hasPendingWakeUp = !needsContinuation &&
                    (pendingWakeUpRequested.getAndSet(false) || preferencesRepository.getSnapshot().pendingWakeUpSync)
                currentPassReason = SyncReason.PUSH
            } while (hasPendingWakeUp)

            val fresh = preferencesRepository.getSnapshot()
            val tel = telemetryProvider.refresh()
            val finalEval = evaluateConnectionState(
                isPaired = credentialStorage.loadCredentials() != null,
                tokenRevoked = fresh.lastTokenRevoked,
                gatewayEnabled = fresh.gatewayEnabled,
                isSyncing = false,
                internetConnected = tel.internetConnected,
                lastSuccessfulSyncEpochMs = fresh.lastSuccessfulSyncEpochMs,
                lastSyncReason = fresh.lastSyncReason?.let { SyncReason.fromWire(it) },
                lastSyncReady = fresh.lastSyncReady,
                lastConnectionFailureEpochMs = fresh.lastConnectionFailureEpochMs,
                lastConnectionFailureCode = fresh.lastConnectionFailureCode,
                lastConnectionFailureMessage = fresh.lastConnectionFailureMessage,
                recoveryIntervalSeconds = fresh.recoveryIntervalSeconds,
                nowEpochMs = clock()
            )
            _sessionStatus.update {
                it.copy(
                    isSyncing = false,
                    isConnected = finalEval.isHealthyForIdle,
                    connectionState = finalEval.state,
                    connectionStateDetail = finalEval.detail,
                    workerHealth = it.workerHealth.copy(
                        isSyncRunning = false,
                        lastWorkSummary = if (needsContinuation) {
                            "Drain continuation scheduled • $totalJobsProcessed job(s)"
                        } else {
                            "${finalEval.state.label} • $totalJobsProcessed job(s)"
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
            postUnlockContinuationReason?.let { r ->
                val res = workScheduler.enqueueContinuationSync(r)
                recordWorkEnqueueOutcome(res)
            }
        }
    }

    private suspend fun sendStatusOnlySync(
        creds: PairedCredentials,
        reason: SyncReason
    ): ApiResult<com.example.data.network.GatewaySyncResponseData> {
        val telemetry = telemetryProvider.refresh()
        val settings = preferencesRepository.getSnapshot()
        val selectedSim = telemetry.activeSims.firstOrNull { it.subscriptionId == settings.selectedSimSubscriptionId }
        val startMs = clock()
        preferencesRepository.recordBackendSyncStarted(startMs)
        diagnosticLogStore.logService(
            title = "BACKEND_SYNC_STARTED",
            summary = "POST /api/v1/devices/sync reason=${reason.wireValue} claim=false (status-only)."
        )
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
                diagnosticLogStore.logService(
                    title = "BACKEND_SYNC_SUCCEEDED",
                    summary = "Status-only sync succeeded (reason=${reason.wireValue}, ${(now - startMs).coerceAtLeast(0L)}ms)."
                )
                preferencesRepository.recordSuccessfulSync(now, recoverySec, reason, ready = false)
                val evaluated = evaluateConnectionState(
                    isPaired = true,
                    tokenRevoked = false,
                    gatewayEnabled = settings.gatewayEnabled,
                    isSyncing = false,
                    internetConnected = telemetry.internetConnected,
                    lastSuccessfulSyncEpochMs = now,
                    lastSyncReason = reason,
                    lastSyncReady = false,
                    lastConnectionFailureEpochMs = null,
                    lastConnectionFailureCode = null,
                    lastConnectionFailureMessage = null,
                    recoveryIntervalSeconds = recoverySec,
                    nowEpochMs = now
                )
                _sessionStatus.update {
                    it.copy(
                        isConnected = evaluated.isHealthyForIdle,
                        connectionState = evaluated.state,
                        connectionStateDetail = evaluated.detail,
                        lastSyncEpochMs = now,
                        lastConnectionFailureEpochMs = null,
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
            is ApiResult.Failure -> {
                diagnosticLogStore.logService(
                    title = "BACKEND_SYNC_FAILED",
                    summary = "Status-only sync failed (${res.code}): ${res.message}",
                    severity = DiagnosticSeverity.ERROR
                )
                handleApiFailure(res)
            }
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
     * - Any unexpected HTTP 409 conflict is NOT silently discarded: it records the decoded
     *   backend error code in Room, timeline, Diagnostics, and `sessionStatus` for operator review.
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
                    val now = clock()
                    messageRepository.markRemoteEventUploaded(event.eventId)
                    preferencesRepository.recordEventUploadSucceeded(now)
                    _sessionStatus.update {
                        it.copy(workerHealth = it.workerHealth.copy(lastEventUploadSucceededEpochMs = now))
                    }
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
        val now = clock()
        sessionToken++
        preferencesRepository.setGatewayEnabled(false)
        preferencesRepository.recordConnectionFailure(
            epochMs = now,
            code = GatewayErrorCode.REVOKED_DEVICE_TOKEN.wireCode,
            message = message,
            isAuthFailure = true
        )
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
                connectionState = BackendConnectionState.AUTHENTICATION_FAILED,
                connectionStateDetail = message,
                tokenRevoked = true,
                activeJobId = null,
                lastConnectionFailureEpochMs = now,
                lastErrorCode = GatewayErrorCode.REVOKED_DEVICE_TOKEN.wireCode,
                lastErrorMessage = message,
                workerHealth = it.workerHealth.copy(
                    periodicRecoveryScheduled = false,
                    isSyncRunning = false,
                    lastBackendSyncFailedEpochMs = now,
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
        val now = clock()
        if (failure.isRateLimited) {
            val waitSec = (failure.retryAfterSeconds ?: 15L).coerceIn(1L, 300L)
            rateLimitBackoffUntilEpochMs = now + (waitSec * 1000L)
            diagnosticLogStore.logService(
                title = "Rate Limit Backoff (429)",
                summary = "Respecting Retry-After=${waitSec}s before next sync (${failure.code}).",
                severity = DiagnosticSeverity.WARN
            )
        }

        // Persist actual connection/backend failure so state remains truthful across process restarts
        val recordAsConnectionFailure = failure.isNetworkError || (failure.httpStatus ?: 0) >= 500 || failure.isRateLimited
        if (recordAsConnectionFailure) {
            preferencesRepository.recordConnectionFailure(now, failure.code, failure.message, isAuthFailure = false)
        }

        val telemetry = telemetryProvider.refresh()
        val settings = preferencesRepository.getSnapshot()
        val evaluated = evaluateConnectionState(
            isPaired = credentialStorage.loadCredentials() != null,
            tokenRevoked = false,
            gatewayEnabled = settings.gatewayEnabled,
            isSyncing = false,
            internetConnected = telemetry.internetConnected,
            lastSuccessfulSyncEpochMs = settings.lastSuccessfulSyncEpochMs,
            lastSyncReason = settings.lastSyncReason?.let { SyncReason.fromWire(it) },
            lastSyncReady = settings.lastSyncReady,
            lastConnectionFailureEpochMs = if (recordAsConnectionFailure) now else settings.lastConnectionFailureEpochMs,
            lastConnectionFailureCode = if (recordAsConnectionFailure) failure.code else settings.lastConnectionFailureCode,
            lastConnectionFailureMessage = if (recordAsConnectionFailure) failure.message else settings.lastConnectionFailureMessage,
            recoveryIntervalSeconds = settings.recoveryIntervalSeconds,
            nowEpochMs = now
        )

        _sessionStatus.update {
            it.copy(
                isConnected = evaluated.isHealthyForIdle,
                connectionState = evaluated.state,
                connectionStateDetail = evaluated.detail,
                lastConnectionFailureEpochMs = if (recordAsConnectionFailure) now else it.lastConnectionFailureEpochMs,
                lastErrorCode = failure.code,
                lastErrorMessage = failure.message,
                workerHealth = it.workerHealth.copy(
                    lastBackendSyncFailedEpochMs = if (recordAsConnectionFailure) now else it.workerHealth.lastBackendSyncFailedEpochMs
                )
            )
        }
    }

    private fun evaluateConnectionState(
        isPaired: Boolean,
        tokenRevoked: Boolean,
        gatewayEnabled: Boolean,
        isSyncing: Boolean,
        internetConnected: Boolean,
        lastSuccessfulSyncEpochMs: Long?,
        lastSyncReason: SyncReason?,
        lastSyncReady: Boolean?,
        lastConnectionFailureEpochMs: Long?,
        lastConnectionFailureCode: String?,
        lastConnectionFailureMessage: String?,
        recoveryIntervalSeconds: Int,
        nowEpochMs: Long
    ) = ConnectionStatusEvaluator.evaluate(
        ConnectionEvaluationInput(
            isPaired = isPaired,
            tokenRevoked = tokenRevoked,
            gatewayEnabled = gatewayEnabled,
            isSyncing = isSyncing,
            internetConnected = internetConnected,
            lastSuccessfulSyncEpochMs = lastSuccessfulSyncEpochMs,
            lastSyncReason = lastSyncReason,
            lastSyncReady = lastSyncReady,
            lastConnectionFailureEpochMs = lastConnectionFailureEpochMs,
            lastConnectionFailureCode = lastConnectionFailureCode,
            lastConnectionFailureMessage = lastConnectionFailureMessage,
            recoveryIntervalSeconds = recoveryIntervalSeconds,
            nowEpochMs = nowEpochMs
        )
    )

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
        private const val FOREGROUND_REFRESH_COOLDOWN_MS = 60_000L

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
