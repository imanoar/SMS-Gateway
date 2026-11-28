package com.example.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.example.data.local.MessageRecordEntity
import com.example.data.local.MessageStatusCounts
import com.example.data.local.MessageTimelineEventEntity
import com.example.data.local.PendingRemoteEventEntity
import com.example.data.local.SegmentOutcomeEntity
import com.example.data.local.SimSegmentUsage
import com.example.data.local.TodayStatusCounts
import com.example.data.network.ApiResult
import com.example.data.prefs.AppSettings
import com.example.di.AppContainer
import com.example.diagnostics.DiagnosticLogEntry
import com.example.domain.DeviceTelemetry
import com.example.domain.GatewayErrorCode
import com.example.domain.GatewaySessionStatus
import com.example.domain.LocalRecipientPolicy
import com.example.domain.PhoneNormalizer
import com.example.domain.PhoneValidationResult
import com.example.domain.PushTargetType
import com.example.domain.ThemePreference
import com.example.gateway.AdminManualDispatchOutcome
import com.example.gateway.AdminManualValidationException
import com.example.push.PushSyncOutcome
import com.example.security.PairedCredentials
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class AdminManualSmsUiState(
    val isSending: Boolean = false,
    val awaitingConfirmation: Boolean = false,
    val lastDispatchedMessageId: String? = null,
    val lastFeedbackError: String? = null,
    val lastFeedbackSuccess: String? = null
)

data class GatewayActionFeedback(
    val isBusy: Boolean = false,
    val successMessage: String? = null,
    val errorMessage: String? = null
)

class GatewayViewModel(private val container: AppContainer) : ViewModel() {

    val settings: StateFlow<AppSettings> = container.preferencesRepository.settingsFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), AppSettings())

    val telemetry: StateFlow<DeviceTelemetry> = container.telemetryProvider.telemetryFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), container.telemetryProvider.refresh())

    val sessionStatus: StateFlow<GatewaySessionStatus> = container.gatewayCoordinator.sessionStatus

    val pairedCredentials: StateFlow<PairedCredentials?> = container.credentialStorage.credentialsFlow

    val statusCounts: StateFlow<MessageStatusCounts> = container.messageRepository.observeStatusCounts()
        .stateIn(
            viewModelScope,
            SharingStarted.WhileSubscribed(5000),
            MessageStatusCounts(0, 0, 0, 0, 0, 0)
        )

    val todayStatusCounts: StateFlow<TodayStatusCounts> = container.messageRepository.observeTodayStatusCounts()
        .stateIn(
            viewModelScope,
            SharingStarted.WhileSubscribed(5000),
            TodayStatusCounts(0, 0, 0, 0)
        )

    val simSegmentUsage: StateFlow<List<SimSegmentUsage>> = container.messageRepository.observeSimSegmentUsageThisMonth()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val localMessages: StateFlow<List<MessageRecordEntity>> = container.messageRepository.observeLocalMessages()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val remoteMessages: StateFlow<List<MessageRecordEntity>> = container.messageRepository.observeRemoteMessages()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val pendingUploadCount: StateFlow<Int> = container.messageRepository.observePendingUploadCount()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), 0)

    val diagnosticLogs: StateFlow<List<DiagnosticLogEntry>> = container.diagnosticLogStore.logs

    private val _manualSmsState = MutableStateFlow(AdminManualSmsUiState())
    val manualSmsState: StateFlow<AdminManualSmsUiState> = _manualSmsState.asStateFlow()

    private val _gatewayFeedback = MutableStateFlow(GatewayActionFeedback())
    val gatewayFeedback: StateFlow<GatewayActionFeedback> = _gatewayFeedback.asStateFlow()

    fun onDashboardOpened() {
        viewModelScope.launch(Dispatchers.IO) {
            container.gatewayCoordinator.refreshDashboardReadinessIfJustified()
        }
    }

    fun refreshTelemetry() {
        container.telemetryProvider.refresh()
        container.telemetryProvider.startMonitoring()
        viewModelScope.launch(Dispatchers.IO) {
            container.gatewayCoordinator.recomputeConnectionStateFromPersistence()
        }
    }

    fun syncMonitoredSubscription(subscriptionId: Int?) {
        container.telemetryProvider.setSelectedSubscriptionId(subscriptionId)
        container.telemetryProvider.startMonitoring()
    }

    fun observeMessage(messageId: String): Flow<MessageRecordEntity?> =
        container.messageRepository.observeMessage(messageId)

    fun observeSegments(messageId: String): Flow<List<SegmentOutcomeEntity>> =
        container.messageRepository.observeSegments(messageId)

    fun observeTimeline(messageId: String): Flow<List<MessageTimelineEventEntity>> =
        container.messageRepository.observeTimeline(messageId)

    fun observeRemoteEvents(messageId: String): Flow<List<PendingRemoteEventEntity>> =
        container.messageRepository.observeRemoteEventsForMessage(messageId)

    // --- Admin Manual Real SMS Utility (Strictly outside remote processing) ---
    fun clearManualSmsFeedback() {
        _manualSmsState.update { it.copy(lastFeedbackError = null, lastFeedbackSuccess = null) }
    }

    fun onManualSmsConfirmationCancelled() {
        _manualSmsState.update {
            it.copy(
                awaitingConfirmation = false,
                lastFeedbackError = null,
                lastFeedbackSuccess = "Manual SMS cancelled. SmsManager was not invoked."
            )
        }
        container.diagnosticLogStore.logTelephony(
            title = "Admin Manual SMS Cancelled",
            summary = "Administrator cancelled manual SMS confirmation dialog."
        )
    }

    fun requestManualSmsConfirmation(
        recipient: String,
        message: String,
        selectedSubscriptionId: Int?,
        onReadyForConfirmation: () -> Unit
    ) {
        if (_manualSmsState.value.isSending || _manualSmsState.value.awaitingConfirmation) return
        viewModelScope.launch {
            _manualSmsState.update { it.copy(lastFeedbackError = null, lastFeedbackSuccess = null) }
            val currentSettings = container.preferencesRepository.getSnapshot()
            val check = container.adminManualSmsDispatcher.validatePreconditions(
                rawRecipient = recipient,
                messageBody = message,
                selectedSubscriptionId = selectedSubscriptionId,
                settings = currentSettings
            )
            check.fold(
                onSuccess = {
                    _manualSmsState.update { it.copy(awaitingConfirmation = true) }
                    onReadyForConfirmation()
                },
                onFailure = { ex ->
                    val ave = ex as? AdminManualValidationException
                    val code = ave?.code?.wireCode ?: GatewayErrorCode.SMS_SEND_FAILED.wireCode
                    _manualSmsState.update {
                        it.copy(
                            awaitingConfirmation = false,
                            lastFeedbackError = "$code: ${ex.message ?: "Validation failed."}"
                        )
                    }
                }
            )
        }
    }

    fun sendAdminManualSms(
        recipient: String,
        message: String,
        selectedSubscriptionId: Int?,
        explicitUserConfirmedReal: Boolean,
        explicitRecipientAuthorized: Boolean
    ) {
        if (_manualSmsState.value.isSending) return
        viewModelScope.launch {
            _manualSmsState.update {
                it.copy(
                    isSending = true,
                    awaitingConfirmation = false,
                    lastFeedbackError = null,
                    lastFeedbackSuccess = null
                )
            }
            val currentSettings = container.preferencesRepository.getSnapshot()
            val outcome = container.adminManualSmsDispatcher.dispatch(
                rawRecipient = recipient,
                messageBody = message,
                selectedSubscriptionId = selectedSubscriptionId,
                settings = currentSettings,
                explicitUserConfirmedReal = explicitUserConfirmedReal,
                explicitRecipientAuthorized = explicitRecipientAuthorized
            )
            when (outcome) {
                is AdminManualDispatchOutcome.Dispatched -> {
                    _manualSmsState.update {
                        it.copy(
                            isSending = false,
                            lastDispatchedMessageId = outcome.messageId,
                            lastFeedbackSuccess = "Submitted to selected SIM (${outcome.segmentCount} segment(s)). Awaiting carrier callbacks."
                        )
                    }
                }
                is AdminManualDispatchOutcome.Blocked -> {
                    _manualSmsState.update {
                        it.copy(
                            isSending = false,
                            lastFeedbackError = "${outcome.errorCode.wireCode}: ${outcome.reason}"
                        )
                    }
                }
                is AdminManualDispatchOutcome.AlreadyInProgress -> {
                    _manualSmsState.update { it.copy(isSending = false) }
                }
            }
        }
    }

    // --- Production Gateway Operational Actions ---
    fun clearGatewayFeedback() {
        _gatewayFeedback.value = GatewayActionFeedback()
    }

    fun testBackendConnection(baseUrl: String) {
        viewModelScope.launch {
            _gatewayFeedback.value = GatewayActionFeedback(isBusy = true)
            when (val res = container.gatewayCoordinator.testConnection(baseUrl)) {
                is ApiResult.Success -> {
                    val h = res.data
                    _gatewayFeedback.value = GatewayActionFeedback(
                        successMessage = "Healthy: ${h.service} (${h.environment}, API v${h.apiVersion})"
                    )
                }
                is ApiResult.Failure -> {
                    _gatewayFeedback.value = GatewayActionFeedback(
                        errorMessage = "${res.code}: ${res.message}"
                    )
                }
            }
        }
    }

    fun pairDevice(baseUrl: String, deviceName: String, pairingCode: String, onPaired: () -> Unit = {}) {
        viewModelScope.launch(Dispatchers.IO) {
            _gatewayFeedback.value = GatewayActionFeedback(isBusy = true)
            when (val res = container.gatewayCoordinator.pairDevice(baseUrl, deviceName, pairingCode)) {
                is ApiResult.Success -> {
                    _gatewayFeedback.value = GatewayActionFeedback(
                        successMessage = "Paired device ${res.data.deviceId.take(8)}… securely. Enable gateway when ready."
                    )
                    launch(Dispatchers.Main) { onPaired() }
                }
                is ApiResult.Failure -> {
                    _gatewayFeedback.value = GatewayActionFeedback(
                        errorMessage = "${res.code}: ${res.message}"
                    )
                }
            }
        }
    }

    fun enableGateway() {
        viewModelScope.launch(Dispatchers.IO) {
            _gatewayFeedback.value = GatewayActionFeedback(isBusy = true)
            container.gatewayCoordinator.enableGateway().fold(
                onSuccess = {
                    _gatewayFeedback.value = GatewayActionFeedback(
                        successMessage = "Gateway enabled persistently. Event-driven background sync active."
                    )
                },
                onFailure = { err ->
                    _gatewayFeedback.value = GatewayActionFeedback(
                        errorMessage = err.message ?: "Unable to enable gateway."
                    )
                }
            )
        }
    }

    fun disableGateway() {
        viewModelScope.launch(Dispatchers.IO) {
            _gatewayFeedback.value = GatewayActionFeedback(isBusy = true)
            container.gatewayCoordinator.disableGateway(
                reason = "Disabled by administrator",
                isEmergencyStop = false
            )
            _gatewayFeedback.value = GatewayActionFeedback(
                successMessage = "Gateway disabled persistently and background workers cancelled."
            )
        }
    }

    fun emergencyStopGateway() {
        viewModelScope.launch(Dispatchers.IO) {
            _gatewayFeedback.value = GatewayActionFeedback(isBusy = true)
            container.gatewayCoordinator.disableGateway(
                reason = "Emergency stop triggered by administrator",
                isEmergencyStop = true
            )
            _gatewayFeedback.value = GatewayActionFeedback(
                successMessage = "Emergency Stop complete. Background sync halted immediately."
            )
        }
    }

    fun manualSyncNow() {
        viewModelScope.launch(Dispatchers.IO) {
            _gatewayFeedback.value = GatewayActionFeedback(isBusy = true)
            container.gatewayCoordinator.manualSyncNow().fold(
                onSuccess = { msg -> _gatewayFeedback.value = GatewayActionFeedback(successMessage = msg) },
                onFailure = { err -> _gatewayFeedback.value = GatewayActionFeedback(errorMessage = err.message) }
            )
        }
    }

    fun retryPendingEventUploads() {
        viewModelScope.launch(Dispatchers.IO) {
            val count = container.gatewayCoordinator.flushPendingRemoteEvents()
            _gatewayFeedback.value = GatewayActionFeedback(
                successMessage = "Retried pending event uploads ($count succeeded)."
            )
        }
    }

    fun setPushTargetType(targetType: PushTargetType) {
        viewModelScope.launch(Dispatchers.IO) {
            _gatewayFeedback.value = GatewayActionFeedback(isBusy = true)
            val outcome = container.gatewayCoordinator.setPushTargetType(targetType)
            _gatewayFeedback.value = mapPushOutcome(outcome, "Switched push target mode to ${targetType.label}.")
        }
    }

    fun retryPushRegistration() {
        viewModelScope.launch(Dispatchers.IO) {
            _gatewayFeedback.value = GatewayActionFeedback(isBusy = true)
            val outcome = container.gatewayCoordinator.retryPushRegistration(forceRefreshFcm = true)
            _gatewayFeedback.value = mapPushOutcome(outcome, "FCM FID registration acknowledged by backend.")
        }
    }

    private fun mapPushOutcome(outcome: PushSyncOutcome, successText: String): GatewayActionFeedback {
        return when (outcome) {
            PushSyncOutcome.Registered -> GatewayActionFeedback(successMessage = successText)
            PushSyncOutcome.UnchangedSkipped -> GatewayActionFeedback(successMessage = "FCM FID registration already up to date with backend.")
            PushSyncOutcome.AwaitingFcmCallback -> GatewayActionFeedback(
                successMessage = "Requested FCM FID registration via FirebaseMessaging.register(). Waiting for onRegistered callback."
            )
            PushSyncOutcome.Unconfigured -> GatewayActionFeedback(
                errorMessage = "Firebase configuration missing or mismatched. Verify app/google-services.json matches tukri-sms-gateway."
            )
            PushSyncOutcome.NotPaired -> GatewayActionFeedback(
                errorMessage = "FCM FID confirmed locally. Pair this device with the backend to upload push registration."
            )
            is PushSyncOutcome.Failed -> GatewayActionFeedback(errorMessage = "${outcome.code}: ${outcome.message}")
        }
    }

    fun disconnectDevice() {
        viewModelScope.launch(Dispatchers.IO) {
            _gatewayFeedback.value = GatewayActionFeedback(isBusy = true)
            container.gatewayCoordinator.disconnectAndClearCredentials()
            _gatewayFeedback.value = GatewayActionFeedback(
                successMessage = "Disconnected, cleared encrypted device token, and stopped background workers."
            )
        }
    }

    // --- SIM & Settings Actions ---
    fun updateBackendBaseUrl(url: String) {
        viewModelScope.launch { container.preferencesRepository.setBackendBaseUrl(url) }
    }

    fun updateDeviceName(name: String) {
        viewModelScope.launch { container.preferencesRepository.setDeviceName(name) }
    }

    fun selectSim(subscriptionId: Int?, slotIndex: Int?) {
        container.telemetryProvider.setSelectedSubscriptionId(subscriptionId)
        viewModelScope.launch {
            container.preferencesRepository.setSelectedSim(subscriptionId, slotIndex)
            // If backup SIM equals newly chosen primary SIM, clear backup to avoid ambiguity
            val current = container.preferencesRepository.getSnapshot()
            if (subscriptionId != null && current.backupSimSubscriptionId == subscriptionId) {
                container.preferencesRepository.setBackupSim(null, null, false)
            }
        }
    }

    fun setBackupSim(subscriptionId: Int?, slotIndex: Int?, authorized: Boolean) {
        viewModelScope.launch {
            container.preferencesRepository.setBackupSim(subscriptionId, slotIndex, authorized)
        }
    }

    fun setLocalRecipientPolicy(policy: LocalRecipientPolicy) {
        viewModelScope.launch { container.preferencesRepository.setLocalRecipientPolicy(policy) }
    }

    fun setEstimatedSegmentCostBdt(amount: String) {
        viewModelScope.launch { container.preferencesRepository.setEstimatedSegmentCostBdt(amount) }
    }

    fun addLocalAllowedNumber(raw: String): String? {
        return when (val res = PhoneNormalizer.normalizeBangladeshiMobile(raw)) {
            is PhoneValidationResult.Invalid -> res.reason
            is PhoneValidationResult.Valid -> {
                viewModelScope.launch { container.preferencesRepository.addLocalAllowedTestNumber(res.e164) }
                null
            }
        }
    }

    fun removeLocalAllowedNumber(e164: String) {
        viewModelScope.launch { container.preferencesRepository.removeLocalAllowedTestNumber(e164) }
    }

    fun setLocalHistoryRetentionDays(days: Int) {
        viewModelScope.launch {
            container.preferencesRepository.setLocalHistoryRetentionDays(days)
            container.messageRepository.pruneLocalHistory(days)
        }
    }

    fun clearLocalHistory() {
        viewModelScope.launch { container.messageRepository.clearLocalHistory() }
    }

    fun setThemePreference(pref: ThemePreference) {
        viewModelScope.launch { container.preferencesRepository.setThemePreference(pref) }
    }

    fun setDedicatedDeviceMode(enabled: Boolean) {
        viewModelScope.launch(Dispatchers.IO) {
            container.gatewayCoordinator.setDedicatedDeviceMode(enabled)
        }
    }

    fun setUrgentWakeNotificationsEnabled(enabled: Boolean) {
        viewModelScope.launch(Dispatchers.IO) {
            container.gatewayCoordinator.setUrgentWakeNotificationsEnabled(enabled)
        }
    }

    fun captureDeepIdleDiagnosticSnapshot() {
        viewModelScope.launch(Dispatchers.IO) {
            val snap = container.gatewayCoordinator.captureDeepIdleDiagnosticSnapshot()
            _gatewayFeedback.value = GatewayActionFeedback(
                successMessage = "Captured deep-idle snapshot (charging=${snap.chargingSourceLabel}, standby=${snap.appStandbyBucketLabel}, battOpt=${if (snap.isIgnoringBatteryOptimizations) "Unrestricted" else "Optimized"})."
            )
        }
    }

    fun clearDiagnosticLogs() {
        container.diagnosticLogStore.clear()
    }

    class Factory(private val container: AppContainer) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            return GatewayViewModel(container) as T
        }
    }
}
