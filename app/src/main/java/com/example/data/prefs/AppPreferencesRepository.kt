package com.example.data.prefs

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.example.domain.LocalRecipientPolicy
import com.example.domain.PushTargetType
import com.example.domain.SafetyLimits
import com.example.domain.SyncReason
import com.example.domain.ThemePreference
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

private val Context.gatewayDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "tukri_gateway_settings"
)

data class AppSettings(
    val backendBaseUrl: String = "https://sms.tukri.bd",
    val deviceName: String = "Gateway 01",
    /**
     * Persistent administrator-approved gateway enablement state.
     * Defaults strictly to false — NEVER auto-enabled on fresh install or new pairing.
     */
    val gatewayEnabled: Boolean = false,
    val selectedSimSubscriptionId: Int? = null,
    val selectedSimSlotIndex: Int? = null,
    val backupSimSubscriptionId: Int? = null,
    val backupSimSlotIndex: Int? = null,
    val backupSimAuthorized: Boolean = false,
    /** Modern FCM-registered Firebase Installation ID (`fid`) is the default production mode. */
    val pushTargetType: PushTargetType = PushTargetType.FID,
    val lastUploadedPushTargetHash: String? = null,
    val lastUploadedPushTargetType: String? = null,
    val lastUploadedPushAppVersion: String? = null,
    val lastFcmRegisteredEpochMs: Long? = null,
    val lastPushRegisteredEpochMs: Long? = null,
    val lastWakeUpEpochMs: Long? = null,
    /** Durable pending-wakeup flag surviving process death, HTTP failures, and active-worker completion races. */
    val pendingWakeUpSync: Boolean = false,
    val pendingWakeUpReason: String? = null,
    val pendingWakeUpAtEpochMs: Long? = null,
    val lastSuccessfulSyncEpochMs: Long? = null,
    val lastSyncReason: String? = null,
    val lastSyncReady: Boolean? = null,
    val lastConnectionFailureEpochMs: Long? = null,
    val lastConnectionFailureCode: String? = null,
    val lastConnectionFailureMessage: String? = null,
    val lastTokenRevoked: Boolean = false,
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
    val recoveryIntervalSeconds: Int = SafetyLimits.DEFAULT_RECOVERY_INTERVAL_SECONDS,
    val localRecipientPolicy: LocalRecipientPolicy = LocalRecipientPolicy.MANUAL_AUTHORIZED,
    val localAllowedTestNumbers: List<String> = emptyList(),
    val estimatedSegmentCostBdt: String = "",
    val localHistoryRetentionDays: Int = 30,
    val themePreference: ThemePreference = ThemePreference.SYSTEM,
    /** Explicit operator-enabled dedicated gateway device checklist & deep-idle mode. */
    val dedicatedDeviceMode: Boolean = false,
    /** Posts a masked operator alert when high-priority FCM wake-ups arrive (prevents FCM 7-day deprioritization). */
    val urgentWakeNotificationsEnabled: Boolean = true,
    val lastFcmOriginalPriority: String? = null,
    val lastFcmDeliveredPriority: String? = null,
    val lastFcmDeprioritized: Boolean = false,
    val deprioritizedCount: Int = 0,
    val lastDeprioritizedAtEpochMs: Long? = null,
    val pendingWakeMessageId: String? = null,
    val pendingWakeReceivedAtEpochMs: Long? = null,
    val pendingWakeOriginalPriority: String? = null,
    val pendingWakeDeliveredPriority: String? = null,
    val lastWorkExpeditedRequested: Boolean? = null,
    val lastDeletedMessagesEpochMs: Long? = null
)

/**
 * Persists non-sensitive administrator preferences, durable wake-up coalescing flags,
 * connection outcomes, operational stage timestamps, and persistent V2 gateway enablement
 * via Jetpack DataStore.
 *
 * Security & Migration Notes:
 * - Sensitive device tokens and FCM-registered FIDs are NEVER stored here
 *   (they live encrypted in AndroidKeystoreCredentialStore).
 * - Only a SHA-256 deduplication hash of the uploaded FID is persisted here.
 * - Preserves all v1.x, v2.0.0, and v2.0.1 DataStore keys for seamless in-place upgrade.
 */
class AppPreferencesRepository(private val dataStore: DataStore<Preferences>) {

    constructor(context: Context) : this(context.gatewayDataStore)

    val settingsFlow: Flow<AppSettings> = dataStore.data.map { prefs ->
        val subId = prefs[KEY_SELECTED_SIM_SUB_ID]
        val slotIdx = prefs[KEY_SELECTED_SIM_SLOT_INDEX]
        val backupSubId = prefs[KEY_BACKUP_SIM_SUB_ID]
        val backupSlotIdx = prefs[KEY_BACKUP_SIM_SLOT_INDEX]
        val storedUrl = prefs[KEY_BACKEND_BASE_URL]
        AppSettings(
            backendBaseUrl = if (storedUrl.isNullOrBlank()) "https://sms.tukri.bd" else storedUrl,
            deviceName = prefs[KEY_DEVICE_NAME] ?: "Gateway 01",
            gatewayEnabled = prefs[KEY_GATEWAY_ENABLED] ?: false,
            selectedSimSubscriptionId = if (subId != null && subId >= 0) subId else null,
            selectedSimSlotIndex = if (slotIdx != null && slotIdx >= 0) slotIdx else null,
            backupSimSubscriptionId = if (backupSubId != null && backupSubId >= 0) backupSubId else null,
            backupSimSlotIndex = if (backupSlotIdx != null && backupSlotIdx >= 0) backupSlotIdx else null,
            backupSimAuthorized = prefs[KEY_BACKUP_SIM_AUTHORIZED] ?: false,
            // Modern FID registration mode is enforced app-wide by firebase_messaging_installation_id_enabled=true
            pushTargetType = PushTargetType.FID,
            lastUploadedPushTargetHash = prefs[KEY_LAST_PUSH_TARGET_HASH],
            lastUploadedPushTargetType = prefs[KEY_LAST_PUSH_TARGET_TYPE],
            lastUploadedPushAppVersion = prefs[KEY_LAST_PUSH_APP_VERSION],
            lastFcmRegisteredEpochMs = prefs[KEY_LAST_FCM_REGISTERED_AT],
            lastPushRegisteredEpochMs = prefs[KEY_LAST_PUSH_REGISTERED_AT],
            lastWakeUpEpochMs = prefs[KEY_LAST_WAKEUP_AT],
            pendingWakeUpSync = prefs[KEY_PENDING_WAKEUP_SYNC] ?: false,
            pendingWakeUpReason = prefs[KEY_PENDING_WAKEUP_REASON],
            pendingWakeUpAtEpochMs = prefs[KEY_PENDING_WAKEUP_AT],
            lastSuccessfulSyncEpochMs = prefs[KEY_LAST_SUCCESSFUL_SYNC_AT],
            lastSyncReason = prefs[KEY_LAST_SYNC_REASON],
            lastSyncReady = prefs[KEY_LAST_SYNC_READY],
            lastConnectionFailureEpochMs = prefs[KEY_LAST_CONN_FAILURE_AT],
            lastConnectionFailureCode = prefs[KEY_LAST_CONN_FAILURE_CODE],
            lastConnectionFailureMessage = prefs[KEY_LAST_CONN_FAILURE_MSG],
            lastTokenRevoked = prefs[KEY_LAST_TOKEN_REVOKED] ?: false,
            lastPushSyncEpochMs = prefs[KEY_LAST_PUSH_SYNC_AT],
            lastRecoverySyncEpochMs = prefs[KEY_LAST_RECOVERY_SYNC_AT],
            lastJobClaimEpochMs = prefs[KEY_LAST_JOB_CLAIM_AT],
            lastSmsSubmittedEpochMs = prefs[KEY_LAST_SMS_SUBMITTED_AT],
            lastDeliveryCallbackEpochMs = prefs[KEY_LAST_DELIVERY_CALLBACK_AT],
            lastWakePersistedEpochMs = prefs[KEY_LAST_WAKE_PERSISTED_AT],
            lastWorkEnqueuedEpochMs = prefs[KEY_LAST_WORK_ENQUEUED_AT],
            lastWorkStartedEpochMs = prefs[KEY_LAST_WORK_STARTED_AT],
            lastWorkBlockedOrDelayedEpochMs = prefs[KEY_LAST_WORK_BLOCKED_AT],
            lastBackendSyncStartedEpochMs = prefs[KEY_LAST_BACKEND_SYNC_STARTED_AT],
            lastBackendSyncFailedEpochMs = prefs[KEY_LAST_BACKEND_SYNC_FAILED_AT],
            lastEventUploadSucceededEpochMs = prefs[KEY_LAST_EVENT_UPLOAD_SUCCEEDED_AT],
            lastWorkId = prefs[KEY_LAST_WORK_ID],
            lastWorkState = prefs[KEY_LAST_WORK_STATE],
            lastWorkRunAttempt = prefs[KEY_LAST_WORK_RUN_ATTEMPT],
            recoveryIntervalSeconds = (prefs[KEY_RECOVERY_INTERVAL_SECONDS]
                ?: SafetyLimits.DEFAULT_RECOVERY_INTERVAL_SECONDS)
                .coerceIn(SafetyLimits.MIN_RECOVERY_INTERVAL_SECONDS, SafetyLimits.MAX_RECOVERY_INTERVAL_SECONDS),
            localRecipientPolicy = LocalRecipientPolicy.fromName(
                prefs[KEY_LOCAL_RECIPIENT_POLICY] ?: LocalRecipientPolicy.MANUAL_AUTHORIZED.name
            ),
            localAllowedTestNumbers = (prefs[KEY_LOCAL_ALLOWED_NUMBERS] ?: emptySet()).sorted(),
            estimatedSegmentCostBdt = prefs[KEY_ESTIMATED_SEGMENT_COST_BDT] ?: "",
            localHistoryRetentionDays = prefs[KEY_HISTORY_RETENTION_DAYS] ?: 30,
            themePreference = ThemePreference.fromName(
                prefs[KEY_THEME_PREFERENCE] ?: ThemePreference.SYSTEM.name
            ),
            dedicatedDeviceMode = prefs[KEY_DEDICATED_DEVICE_MODE] ?: false,
            urgentWakeNotificationsEnabled = prefs[KEY_URGENT_WAKE_NOTIFICATIONS_ENABLED] ?: true,
            lastFcmOriginalPriority = prefs[KEY_LAST_FCM_ORIGINAL_PRIORITY],
            lastFcmDeliveredPriority = prefs[KEY_LAST_FCM_DELIVERED_PRIORITY],
            lastFcmDeprioritized = prefs[KEY_LAST_FCM_DEPRIORITIZED] ?: false,
            deprioritizedCount = prefs[KEY_DEPRIORITIZED_COUNT] ?: 0,
            lastDeprioritizedAtEpochMs = prefs[KEY_LAST_DEPRIORITIZED_AT],
            pendingWakeMessageId = prefs[KEY_PENDING_WAKE_MESSAGE_ID],
            pendingWakeReceivedAtEpochMs = prefs[KEY_PENDING_WAKE_RECEIVED_AT],
            pendingWakeOriginalPriority = prefs[KEY_PENDING_WAKE_ORIGINAL_PRIORITY],
            pendingWakeDeliveredPriority = prefs[KEY_PENDING_WAKE_DELIVERED_PRIORITY],
            lastWorkExpeditedRequested = prefs[KEY_LAST_WORK_EXPEDITED_REQUESTED],
            lastDeletedMessagesEpochMs = prefs[KEY_LAST_DELETED_MESSAGES_AT]
        )
    }

    suspend fun getSnapshot(): AppSettings = settingsFlow.first()

    suspend fun setBackendBaseUrl(url: String) {
        dataStore.edit { it[KEY_BACKEND_BASE_URL] = url.trim().trimEnd('/') }
    }

    suspend fun setDeviceName(name: String) {
        dataStore.edit { it[KEY_DEVICE_NAME] = name.trim().ifEmpty { "Gateway 01" } }
    }

    suspend fun setGatewayEnabled(enabled: Boolean) {
        dataStore.edit {
            it[KEY_GATEWAY_ENABLED] = enabled
            if (!enabled) {
                it[KEY_PENDING_WAKEUP_SYNC] = false
                it.remove(KEY_PENDING_WAKEUP_REASON)
                it.remove(KEY_PENDING_WAKEUP_AT)
                it.remove(KEY_PENDING_WAKE_MESSAGE_ID)
                it.remove(KEY_PENDING_WAKE_RECEIVED_AT)
                it.remove(KEY_PENDING_WAKE_ORIGINAL_PRIORITY)
                it.remove(KEY_PENDING_WAKE_DELIVERED_PRIORITY)
            }
        }
    }

    suspend fun setSelectedSim(subscriptionId: Int?, slotIndex: Int?) {
        dataStore.edit {
            if (subscriptionId == null || slotIndex == null) {
                it.remove(KEY_SELECTED_SIM_SUB_ID)
                it.remove(KEY_SELECTED_SIM_SLOT_INDEX)
            } else {
                it[KEY_SELECTED_SIM_SUB_ID] = subscriptionId
                it[KEY_SELECTED_SIM_SLOT_INDEX] = slotIndex
            }
        }
    }

    suspend fun setBackupSim(subscriptionId: Int?, slotIndex: Int?, authorized: Boolean) {
        dataStore.edit {
            if (subscriptionId == null || slotIndex == null) {
                it.remove(KEY_BACKUP_SIM_SUB_ID)
                it.remove(KEY_BACKUP_SIM_SLOT_INDEX)
                it[KEY_BACKUP_SIM_AUTHORIZED] = false
            } else {
                it[KEY_BACKUP_SIM_SUB_ID] = subscriptionId
                it[KEY_BACKUP_SIM_SLOT_INDEX] = slotIndex
                it[KEY_BACKUP_SIM_AUTHORIZED] = authorized
            }
        }
    }

    suspend fun setPushTargetType(type: PushTargetType) {
        dataStore.edit {
            it[KEY_PUSH_TARGET_TYPE] = type.wireValue
            it.remove(KEY_LAST_PUSH_TARGET_HASH)
            it.remove(KEY_LAST_PUSH_TARGET_TYPE)
            it.remove(KEY_LAST_PUSH_APP_VERSION)
        }
    }

    suspend fun recordFcmRegistered(epochMs: Long) {
        dataStore.edit { it[KEY_LAST_FCM_REGISTERED_AT] = epochMs }
    }

    suspend fun clearFcmRegisteredState() {
        dataStore.edit {
            it.remove(KEY_LAST_FCM_REGISTERED_AT)
            it.remove(KEY_LAST_PUSH_TARGET_HASH)
            it.remove(KEY_LAST_PUSH_TARGET_TYPE)
            it.remove(KEY_LAST_PUSH_APP_VERSION)
            it.remove(KEY_LAST_PUSH_REGISTERED_AT)
        }
    }

    suspend fun recordPushRegistrationUploaded(
        targetHash: String,
        targetType: PushTargetType,
        appVersion: String,
        epochMs: Long
    ) {
        dataStore.edit {
            it[KEY_LAST_PUSH_TARGET_HASH] = targetHash
            it[KEY_LAST_PUSH_TARGET_TYPE] = targetType.wireValue
            it[KEY_LAST_PUSH_APP_VERSION] = appVersion
            it[KEY_LAST_PUSH_REGISTERED_AT] = epochMs
        }
    }

    suspend fun clearPushRegistrationUploadState() {
        dataStore.edit {
            it.remove(KEY_LAST_PUSH_TARGET_HASH)
            it.remove(KEY_LAST_PUSH_TARGET_TYPE)
            it.remove(KEY_LAST_PUSH_APP_VERSION)
            it.remove(KEY_LAST_PUSH_REGISTERED_AT)
        }
    }

    suspend fun recordWakeUpReceived(epochMs: Long) {
        dataStore.edit { it[KEY_LAST_WAKEUP_AT] = epochMs }
    }

    suspend fun markPendingWakeUp(
        reason: SyncReason,
        epochMs: Long,
        wakeMessageId: String? = null,
        originalPriority: String? = null,
        deliveredPriority: String? = null
    ) {
        dataStore.edit {
            it[KEY_PENDING_WAKEUP_SYNC] = true
            it[KEY_PENDING_WAKEUP_REASON] = reason.wireValue
            it[KEY_PENDING_WAKEUP_AT] = epochMs
            it[KEY_LAST_WAKE_PERSISTED_AT] = epochMs
            if (reason == SyncReason.PUSH) {
                it[KEY_LAST_WAKEUP_AT] = epochMs
                if (!wakeMessageId.isNullOrBlank()) {
                    it[KEY_PENDING_WAKE_MESSAGE_ID] = wakeMessageId
                    it[KEY_PENDING_WAKE_RECEIVED_AT] = epochMs
                    if (originalPriority != null) {
                        it[KEY_PENDING_WAKE_ORIGINAL_PRIORITY] = originalPriority
                    }
                    if (deliveredPriority != null) {
                        it[KEY_PENDING_WAKE_DELIVERED_PRIORITY] = deliveredPriority
                    }
                }
            }
        }
    }

    suspend fun clearPendingWakeUp() {
        dataStore.edit {
            it[KEY_PENDING_WAKEUP_SYNC] = false
            it.remove(KEY_PENDING_WAKEUP_REASON)
            it.remove(KEY_PENDING_WAKEUP_AT)
            it.remove(KEY_PENDING_WAKE_MESSAGE_ID)
            it.remove(KEY_PENDING_WAKE_RECEIVED_AT)
            it.remove(KEY_PENDING_WAKE_ORIGINAL_PRIORITY)
            it.remove(KEY_PENDING_WAKE_DELIVERED_PRIORITY)
        }
    }

    /**
     * Race-free durable clear: only clears `pendingWakeUpSync` if no newer wake-up
     * arrived after [capturedPendingAtEpochMs] while the sync HTTP call was in flight.
     */
    suspend fun clearPendingWakeUpIfNotNewerThan(capturedPendingAtEpochMs: Long?) {
        dataStore.edit { prefs ->
            val currentAt = prefs[KEY_PENDING_WAKEUP_AT]
            if (currentAt == null || (capturedPendingAtEpochMs != null && currentAt <= capturedPendingAtEpochMs)) {
                prefs[KEY_PENDING_WAKEUP_SYNC] = false
                prefs.remove(KEY_PENDING_WAKEUP_REASON)
                prefs.remove(KEY_PENDING_WAKEUP_AT)
                prefs.remove(KEY_PENDING_WAKE_MESSAGE_ID)
                prefs.remove(KEY_PENDING_WAKE_RECEIVED_AT)
                prefs.remove(KEY_PENDING_WAKE_ORIGINAL_PRIORITY)
                prefs.remove(KEY_PENDING_WAKE_DELIVERED_PRIORITY)
            }
        }
    }

    suspend fun recordSuccessfulSync(
        epochMs: Long,
        recoveryIntervalSeconds: Int,
        reason: SyncReason? = null,
        ready: Boolean? = null
    ) {
        dataStore.edit {
            it[KEY_LAST_SUCCESSFUL_SYNC_AT] = epochMs
            if (reason != null) {
                it[KEY_LAST_SYNC_REASON] = reason.wireValue
            }
            if (ready != null) {
                it[KEY_LAST_SYNC_READY] = ready
            }
            it[KEY_LAST_TOKEN_REVOKED] = false
            it.remove(KEY_LAST_CONN_FAILURE_AT)
            it.remove(KEY_LAST_CONN_FAILURE_CODE)
            it.remove(KEY_LAST_CONN_FAILURE_MSG)
            it[KEY_RECOVERY_INTERVAL_SECONDS] = recoveryIntervalSeconds.coerceIn(
                SafetyLimits.MIN_RECOVERY_INTERVAL_SECONDS,
                SafetyLimits.MAX_RECOVERY_INTERVAL_SECONDS
            )
            when (reason) {
                SyncReason.PUSH -> it[KEY_LAST_PUSH_SYNC_AT] = epochMs
                SyncReason.RECOVERY -> it[KEY_LAST_RECOVERY_SYNC_AT] = epochMs
                else -> Unit
            }
        }
    }

    suspend fun recordConnectionFailure(
        epochMs: Long,
        code: String,
        message: String,
        isAuthFailure: Boolean = false
    ) {
        dataStore.edit {
            it[KEY_LAST_CONN_FAILURE_AT] = epochMs
            it[KEY_LAST_CONN_FAILURE_CODE] = code
            it[KEY_LAST_CONN_FAILURE_MSG] = message.take(300)
            it[KEY_LAST_BACKEND_SYNC_FAILED_AT] = epochMs
            if (isAuthFailure) {
                it[KEY_LAST_TOKEN_REVOKED] = true
            }
        }
    }

    suspend fun clearConnectionStateOnDisconnectOrPair() {
        dataStore.edit {
            it[KEY_LAST_TOKEN_REVOKED] = false
            it.remove(KEY_LAST_CONN_FAILURE_AT)
            it.remove(KEY_LAST_CONN_FAILURE_CODE)
            it.remove(KEY_LAST_CONN_FAILURE_MSG)
        }
    }

    suspend fun recordWorkEnqueued(
        epochMs: Long,
        workId: String?,
        state: String?,
        expeditedRequested: Boolean? = null
    ) {
        dataStore.edit {
            it[KEY_LAST_WORK_ENQUEUED_AT] = epochMs
            if (!workId.isNullOrBlank()) it[KEY_LAST_WORK_ID] = workId
            if (!state.isNullOrBlank()) it[KEY_LAST_WORK_STATE] = state
            if (expeditedRequested != null) it[KEY_LAST_WORK_EXPEDITED_REQUESTED] = expeditedRequested
        }
    }

    suspend fun recordFcmPriorityMetrics(
        originalPriority: String,
        deliveredPriority: String,
        deprioritized: Boolean,
        epochMs: Long = System.currentTimeMillis()
    ) {
        dataStore.edit {
            it[KEY_LAST_FCM_ORIGINAL_PRIORITY] = originalPriority
            it[KEY_LAST_FCM_DELIVERED_PRIORITY] = deliveredPriority
            it[KEY_LAST_FCM_DEPRIORITIZED] = deprioritized
            if (deprioritized) {
                it[KEY_DEPRIORITIZED_COUNT] = (it[KEY_DEPRIORITIZED_COUNT] ?: 0) + 1
                it[KEY_LAST_DEPRIORITIZED_AT] = epochMs
            }
        }
    }

    suspend fun recordDeletedMessages(epochMs: Long) {
        dataStore.edit {
            it[KEY_LAST_DELETED_MESSAGES_AT] = epochMs
        }
    }

    suspend fun setDedicatedDeviceMode(enabled: Boolean) {
        dataStore.edit { it[KEY_DEDICATED_DEVICE_MODE] = enabled }
    }

    suspend fun setUrgentWakeNotificationsEnabled(enabled: Boolean) {
        dataStore.edit { it[KEY_URGENT_WAKE_NOTIFICATIONS_ENABLED] = enabled }
    }

    suspend fun recordWorkStarted(epochMs: Long, workId: String?, runAttempt: Int) {
        dataStore.edit {
            it[KEY_LAST_WORK_STARTED_AT] = epochMs
            if (!workId.isNullOrBlank()) it[KEY_LAST_WORK_ID] = workId
            it[KEY_LAST_WORK_STATE] = "RUNNING"
            it[KEY_LAST_WORK_RUN_ATTEMPT] = runAttempt
        }
    }

    suspend fun recordWorkBlockedOrDelayed(epochMs: Long, workId: String?, state: String?, runAttempt: Int?) {
        dataStore.edit {
            it[KEY_LAST_WORK_BLOCKED_AT] = epochMs
            if (!workId.isNullOrBlank()) it[KEY_LAST_WORK_ID] = workId
            if (!state.isNullOrBlank()) it[KEY_LAST_WORK_STATE] = state
            if (runAttempt != null) it[KEY_LAST_WORK_RUN_ATTEMPT] = runAttempt
        }
    }

    suspend fun recordWorkCompleted(workId: String?, state: String) {
        dataStore.edit {
            if (!workId.isNullOrBlank()) it[KEY_LAST_WORK_ID] = workId
            it[KEY_LAST_WORK_STATE] = state
        }
    }

    suspend fun recordBackendSyncStarted(epochMs: Long) {
        dataStore.edit { it[KEY_LAST_BACKEND_SYNC_STARTED_AT] = epochMs }
    }

    suspend fun recordEventUploadSucceeded(epochMs: Long) {
        dataStore.edit { it[KEY_LAST_EVENT_UPLOAD_SUCCEEDED_AT] = epochMs }
    }

    suspend fun recordJobClaimed(epochMs: Long) {
        dataStore.edit { it[KEY_LAST_JOB_CLAIM_AT] = epochMs }
    }

    suspend fun recordSmsSubmitted(epochMs: Long) {
        dataStore.edit { it[KEY_LAST_SMS_SUBMITTED_AT] = epochMs }
    }

    suspend fun recordDeliveryCallback(epochMs: Long) {
        dataStore.edit { it[KEY_LAST_DELIVERY_CALLBACK_AT] = epochMs }
    }

    suspend fun setLocalRecipientPolicy(policy: LocalRecipientPolicy) {
        dataStore.edit { it[KEY_LOCAL_RECIPIENT_POLICY] = policy.name }
    }

    suspend fun setEstimatedSegmentCostBdt(amount: String) {
        dataStore.edit { it[KEY_ESTIMATED_SEGMENT_COST_BDT] = amount.trim() }
    }

    suspend fun addLocalAllowedTestNumber(e164: String) {
        dataStore.edit {
            val current = it[KEY_LOCAL_ALLOWED_NUMBERS] ?: emptySet()
            it[KEY_LOCAL_ALLOWED_NUMBERS] = current + e164
        }
    }

    suspend fun removeLocalAllowedTestNumber(e164: String) {
        dataStore.edit {
            val current = it[KEY_LOCAL_ALLOWED_NUMBERS] ?: emptySet()
            it[KEY_LOCAL_ALLOWED_NUMBERS] = current - e164
        }
    }

    suspend fun setLocalHistoryRetentionDays(days: Int) {
        dataStore.edit { it[KEY_HISTORY_RETENTION_DAYS] = days.coerceIn(1, 365) }
    }

    suspend fun setThemePreference(preference: ThemePreference) {
        dataStore.edit { it[KEY_THEME_PREFERENCE] = preference.name }
    }

    companion object {
        // Preserved v1.x keys
        private val KEY_BACKEND_BASE_URL = stringPreferencesKey("backend_base_url")
        private val KEY_DEVICE_NAME = stringPreferencesKey("device_name")
        private val KEY_SELECTED_SIM_SUB_ID = intPreferencesKey("selected_sim_sub_id")
        private val KEY_SELECTED_SIM_SLOT_INDEX = intPreferencesKey("selected_sim_slot_index")
        private val KEY_LOCAL_RECIPIENT_POLICY = stringPreferencesKey("local_recipient_policy")
        private val KEY_LOCAL_ALLOWED_NUMBERS = stringSetPreferencesKey("local_allowed_numbers")
        private val KEY_ESTIMATED_SEGMENT_COST_BDT = stringPreferencesKey("estimated_segment_cost_bdt")
        private val KEY_HISTORY_RETENTION_DAYS = intPreferencesKey("history_retention_days")
        private val KEY_THEME_PREFERENCE = stringPreferencesKey("theme_preference")

        // V2.0.0 & V2.0.1 Production persistent gateway, backup SIM, durable wake-up, and FID registration keys
        private val KEY_GATEWAY_ENABLED = booleanPreferencesKey("v2_gateway_enabled")
        private val KEY_BACKUP_SIM_SUB_ID = intPreferencesKey("v2_backup_sim_sub_id")
        private val KEY_BACKUP_SIM_SLOT_INDEX = intPreferencesKey("v2_backup_sim_slot_index")
        private val KEY_BACKUP_SIM_AUTHORIZED = booleanPreferencesKey("v2_backup_sim_authorized")
        private val KEY_PUSH_TARGET_TYPE = stringPreferencesKey("v2_push_target_type")
        private val KEY_LAST_PUSH_TARGET_HASH = stringPreferencesKey("v2_last_push_target_hash")
        private val KEY_LAST_PUSH_TARGET_TYPE = stringPreferencesKey("v2_last_push_target_type")
        private val KEY_LAST_PUSH_APP_VERSION = stringPreferencesKey("v2_last_push_app_version")
        private val KEY_LAST_FCM_REGISTERED_AT = longPreferencesKey("v2_last_fcm_registered_at")
        private val KEY_LAST_PUSH_REGISTERED_AT = longPreferencesKey("v2_last_push_registered_at")
        private val KEY_LAST_WAKEUP_AT = longPreferencesKey("v2_last_wakeup_at")
        private val KEY_PENDING_WAKEUP_SYNC = booleanPreferencesKey("v2_pending_wakeup_sync")
        private val KEY_PENDING_WAKEUP_REASON = stringPreferencesKey("v2_pending_wakeup_reason")
        private val KEY_LAST_SUCCESSFUL_SYNC_AT = longPreferencesKey("v2_last_successful_sync_at")
        private val KEY_LAST_PUSH_SYNC_AT = longPreferencesKey("v2_last_push_sync_at")
        private val KEY_LAST_RECOVERY_SYNC_AT = longPreferencesKey("v2_last_recovery_sync_at")
        private val KEY_LAST_JOB_CLAIM_AT = longPreferencesKey("v2_last_job_claim_at")
        private val KEY_LAST_SMS_SUBMITTED_AT = longPreferencesKey("v2_last_sms_submitted_at")
        private val KEY_LAST_DELIVERY_CALLBACK_AT = longPreferencesKey("v2_last_delivery_callback_at")
        private val KEY_RECOVERY_INTERVAL_SECONDS = intPreferencesKey("v2_recovery_interval_seconds")

        // V2.0.2 Persistent connection outcome, race-free wake timestamp, and WorkManager stage diagnostics
        private val KEY_PENDING_WAKEUP_AT = longPreferencesKey("v2_pending_wakeup_at")
        private val KEY_LAST_SYNC_REASON = stringPreferencesKey("v2_last_sync_reason")
        private val KEY_LAST_SYNC_READY = booleanPreferencesKey("v2_last_sync_ready")
        private val KEY_LAST_CONN_FAILURE_AT = longPreferencesKey("v2_last_conn_failure_at")
        private val KEY_LAST_CONN_FAILURE_CODE = stringPreferencesKey("v2_last_conn_failure_code")
        private val KEY_LAST_CONN_FAILURE_MSG = stringPreferencesKey("v2_last_conn_failure_msg")
        private val KEY_LAST_TOKEN_REVOKED = booleanPreferencesKey("v2_last_token_revoked")
        private val KEY_LAST_WAKE_PERSISTED_AT = longPreferencesKey("v2_last_wake_persisted_at")
        private val KEY_LAST_WORK_ENQUEUED_AT = longPreferencesKey("v2_last_work_enqueued_at")
        private val KEY_LAST_WORK_STARTED_AT = longPreferencesKey("v2_last_work_started_at")
        private val KEY_LAST_WORK_BLOCKED_AT = longPreferencesKey("v2_last_work_blocked_at")
        private val KEY_LAST_BACKEND_SYNC_STARTED_AT = longPreferencesKey("v2_last_backend_sync_started_at")
        private val KEY_LAST_BACKEND_SYNC_FAILED_AT = longPreferencesKey("v2_last_backend_sync_failed_at")
        private val KEY_LAST_EVENT_UPLOAD_SUCCEEDED_AT = longPreferencesKey("v2_last_event_upload_succeeded_at")
        private val KEY_LAST_WORK_ID = stringPreferencesKey("v2_last_work_id")
        private val KEY_LAST_WORK_STATE = stringPreferencesKey("v2_last_work_state")
        private val KEY_LAST_WORK_RUN_ATTEMPT = intPreferencesKey("v2_last_work_run_attempt")

        // V2.0.3 Dedicated device mode, urgent wake notifications, FCM priority & deep-idle diagnostics
        private val KEY_DEDICATED_DEVICE_MODE = booleanPreferencesKey("v2_dedicated_device_mode")
        private val KEY_URGENT_WAKE_NOTIFICATIONS_ENABLED = booleanPreferencesKey("v2_urgent_wake_notifications_enabled")
        private val KEY_LAST_FCM_ORIGINAL_PRIORITY = stringPreferencesKey("v2_last_fcm_original_priority")
        private val KEY_LAST_FCM_DELIVERED_PRIORITY = stringPreferencesKey("v2_last_fcm_delivered_priority")
        private val KEY_LAST_FCM_DEPRIORITIZED = booleanPreferencesKey("v2_last_fcm_deprioritized")
        private val KEY_LAST_WORK_EXPEDITED_REQUESTED = booleanPreferencesKey("v2_last_work_expedited_requested")
        private val KEY_LAST_DELETED_MESSAGES_AT = longPreferencesKey("v2_last_deleted_messages_at")

        // V2.0.4 Deprioritization counters and pending wake echo metadata
        private val KEY_DEPRIORITIZED_COUNT = intPreferencesKey("v2_deprioritized_count")
        private val KEY_LAST_DEPRIORITIZED_AT = longPreferencesKey("v2_last_deprioritized_at")
        private val KEY_PENDING_WAKE_MESSAGE_ID = stringPreferencesKey("v2_pending_wake_message_id")
        private val KEY_PENDING_WAKE_RECEIVED_AT = longPreferencesKey("v2_pending_wake_received_at")
        private val KEY_PENDING_WAKE_ORIGINAL_PRIORITY = stringPreferencesKey("v2_pending_wake_original_priority")
        private val KEY_PENDING_WAKE_DELIVERED_PRIORITY = stringPreferencesKey("v2_pending_wake_delivered_priority")
    }
}
