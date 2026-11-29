package com.example

import android.app.Activity
import android.content.Context
import android.telephony.SmsManager
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.data.local.AppDatabase
import com.example.data.local.MessageRecordEntity
import com.example.data.local.MessageRepository
import com.example.data.network.ApiResult
import com.example.data.network.BeginJobResponseData
import com.example.data.prefs.AppPreferencesRepository
import com.example.diagnostics.DiagnosticLogStore
import com.example.domain.DeliveryConfirmationStatus
import com.example.domain.DeviceTelemetry
import com.example.domain.DispatchMode
import com.example.domain.GatewayErrorCode
import com.example.domain.LocalRecipientPolicy
import com.example.domain.MessageSource
import com.example.domain.MessageStatus
import com.example.domain.MobileDataState
import com.example.domain.PushTargetType
import com.example.domain.SafetyLimits
import com.example.domain.SignalStrengthInfo
import com.example.domain.SimSlotInfo
import com.example.domain.SmsEncoding
import com.example.domain.SyncReason
import com.example.gateway.AdminManualDispatchOutcome
import com.example.gateway.AdminManualSmsDispatcher
import com.example.gateway.BackgroundWorkScheduler
import com.example.gateway.GatewayCoordinator
import com.example.push.FcmRegistrationTriggerResult
import com.example.push.FirebaseRuntimeStatus
import com.example.push.PushRegistrationManager
import com.example.push.PushTargetProvider
import com.example.security.CredentialStorage
import com.example.security.PairedCredentials
import com.example.telephony.SmsDispatchResult
import com.example.telephony.SmsDispatcher
import com.example.telephony.TelemetryProvider
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.time.Instant
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class GatewayIntegrationRobolectricTest {

    private lateinit var context: Context
    private lateinit var database: AppDatabase
    private lateinit var messageRepository: MessageRepository
    private lateinit var preferencesRepository: AppPreferencesRepository
    private lateinit var credentialStorage: TestCredentialStorage
    private lateinit var telemetryProvider: TestTelemetryProvider
    private lateinit var smsDispatcher: TestSmsDispatcher
    private lateinit var fakeApi: FakeGatewayApiClient
    private lateinit var fakePushProvider: TestPushTargetProvider
    private lateinit var pushManager: PushRegistrationManager
    private lateinit var fakeScheduler: TestWorkScheduler
    private lateinit var diagnostics: DiagnosticLogStore
    private lateinit var adminManualDispatcher: AdminManualSmsDispatcher
    private lateinit var coordinator: GatewayCoordinator
    private lateinit var dsFile: File
    private var currentTimeMs = 1_760_000_000_000L

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        database = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        messageRepository = MessageRepository(database, clock = { currentTimeMs })
        dsFile = File(context.cacheDir, "test_prefs_${UUID.randomUUID()}.preferences_pb")
        val dataStore = PreferenceDataStoreFactory.create(
            scope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
            produceFile = { dsFile }
        )
        preferencesRepository = AppPreferencesRepository(dataStore)
        credentialStorage = TestCredentialStorage()
        telemetryProvider = TestTelemetryProvider(physicalReadyTelemetry())
        diagnostics = DiagnosticLogStore(clock = { currentTimeMs })
        smsDispatcher = TestSmsDispatcher()
        fakeApi = FakeGatewayApiClient(clock = { currentTimeMs })
        fakePushProvider = TestPushTargetProvider()
        pushManager = PushRegistrationManager(
            pushTargetProvider = fakePushProvider,
            gatewayApi = fakeApi,
            preferencesRepository = preferencesRepository,
            credentialStorage = credentialStorage,
            diagnosticLogStore = diagnostics,
            clock = { currentTimeMs }
        )
        fakeScheduler = TestWorkScheduler()

        adminManualDispatcher = AdminManualSmsDispatcher(
            messageRepository = messageRepository,
            telemetryProvider = telemetryProvider,
            smsDispatcher = smsDispatcher,
            diagnosticLogStore = diagnostics,
            clock = { currentTimeMs }
        )

        coordinator = GatewayCoordinator(
            messageRepository = messageRepository,
            preferencesRepository = preferencesRepository,
            credentialStorage = credentialStorage,
            telemetryProvider = telemetryProvider,
            gatewayApi = fakeApi,
            smsDispatcher = smsDispatcher,
            pushRegistrationManager = pushManager,
            workScheduler = fakeScheduler,
            diagnosticLogStore = diagnostics,
            clock = { currentTimeMs }
        )
    }

    @After
    fun tearDown() {
        database.close()
        dsFile.delete()
    }

    @Test
    fun `admin manual SMS utility accepts valid BD number after explicit confirmation and enforces strict allowlist when configured`() = runTest {
        preferencesRepository.setSelectedSim(subscriptionId = 101, slotIndex = 0)
        val settings = preferencesRepository.getSnapshot()

        val outcome = adminManualDispatcher.dispatch(
            rawRecipient = "01812345678",
            messageBody = "Tukri V2 Admin Manual Test",
            selectedSubscriptionId = 101,
            settings = settings,
            explicitUserConfirmedReal = true,
            explicitRecipientAuthorized = true
        )
        assertTrue(outcome is AdminManualDispatchOutcome.Dispatched)
        assertEquals(1, smsDispatcher.realDispatchCalls.size)
        assertEquals("+8801812345678", smsDispatcher.realDispatchCalls.first().to)

        // Unconfirmed request never calls SmsManager
        val blockedUnconfirmed = adminManualDispatcher.dispatch(
            rawRecipient = "01711223344",
            messageBody = "Blocked",
            selectedSubscriptionId = 101,
            settings = settings,
            explicitUserConfirmedReal = false,
            explicitRecipientAuthorized = true
        )
        assertTrue(blockedUnconfirmed is AdminManualDispatchOutcome.Blocked)
        assertEquals(1, smsDispatcher.realDispatchCalls.size)

        // Strict Allowlist mode blocks unlisted recipient
        preferencesRepository.setLocalRecipientPolicy(LocalRecipientPolicy.STRICT_ALLOWLIST)
        preferencesRepository.addLocalAllowedTestNumber("+8801711000001")
        val strictSettings = preferencesRepository.getSnapshot()
        val strictBlocked = adminManualDispatcher.dispatch(
            rawRecipient = "01999887766",
            messageBody = "Blocked strict",
            selectedSubscriptionId = 101,
            settings = strictSettings,
            explicitUserConfirmedReal = true,
            explicitRecipientAuthorized = true
        )
        assertTrue(strictBlocked is AdminManualDispatchOutcome.Blocked)
        assertEquals(GatewayErrorCode.RECIPIENT_NOT_ALLOWLISTED, (strictBlocked as AdminManualDispatchOutcome.Blocked).errorCode)
        assertEquals(1, smsDispatcher.realDispatchCalls.size)
    }

    @Test
    fun `Bengali Unicode UCS-2 segmentation allows up to 3 segments and blocks 4 segments`() = runTest {
        preferencesRepository.setSelectedSim(subscriptionId = 101, slotIndex = 0)
        val settings = preferencesRepository.getSnapshot()

        val twoPartBengali = "টুকরি এসএমএস গেটওয়ে ভ্যালিডেশন — ".repeat(3)
        val ok = adminManualDispatcher.dispatch("01711223344", twoPartBengali, 101, settings, true, true)
        assertTrue(ok is AdminManualDispatchOutcome.Dispatched)
        assertEquals(2, (ok as AdminManualDispatchOutcome.Dispatched).segmentCount)
        assertEquals(SmsEncoding.UCS_2.label, messageRepository.getById(ok.messageId)?.encoding)

        val fourPartBengali = "ক".repeat(202)
        val blocked = adminManualDispatcher.dispatch("01711223344", fourPartBengali, 101, settings, true, true)
        assertTrue(blocked is AdminManualDispatchOutcome.Blocked)
        assertEquals(GatewayErrorCode.SEGMENT_LIMIT_EXCEEDED, (blocked as AdminManualDispatchOutcome.Blocked).errorCode)
        assertEquals(1, smsDispatcher.realDispatchCalls.size)
    }

    @Test
    fun `duplicate concurrent manual send invokes SmsManager only once`() = runTest {
        preferencesRepository.setSelectedSim(subscriptionId = 101, slotIndex = 0)
        val settings = preferencesRepository.getSnapshot()

        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val blockingSms = object : SmsDispatcher {
            var callCount = 0
            override fun divideAndCountSegments(message: String, subscriptionId: Int?): Int = 1
            override fun dispatchRealSms(messageId: String, recipientE164: String, message: String, subscriptionId: Int): SmsDispatchResult {
                callCount++
                started.complete(Unit)
                while (!release.isCompleted) Thread.sleep(5)
                return SmsDispatchResult.Submitted(1)
            }
        }
        val guarded = AdminManualSmsDispatcher(messageRepository, telemetryProvider, blockingSms, diagnostics) { currentTimeMs }

        val first = async(Dispatchers.Default) {
            guarded.dispatch("01711223344", "Double tap", 101, settings, true, true)
        }
        started.await()
        val second = guarded.dispatch("01711223344", "Double tap", 101, settings, true, true)
        release.complete(Unit)

        assertTrue(first.await() is AdminManualDispatchOutcome.Dispatched)
        assertTrue(second is AdminManualDispatchOutcome.AlreadyInProgress)
        assertEquals(1, blockingSms.callCount)
    }

    @Test
    fun `pairing handles expired, invalid, valid, and reused codes and never auto-enables gateway`() = runTest {
        val expired = coordinator.pairDevice(FakeGatewayApiClient.TEST_BASE_URL, "GW-01", "EXPIRED-0000")
        assertTrue(expired is ApiResult.Failure)
        assertEquals(GatewayErrorCode.EXPIRED_PAIRING_CODE.wireCode, (expired as ApiResult.Failure).code)

        val invalid = coordinator.pairDevice(FakeGatewayApiClient.TEST_BASE_URL, "GW-01", "WRONG-CODE")
        assertTrue(invalid is ApiResult.Failure)

        val valid = coordinator.pairDevice(FakeGatewayApiClient.TEST_BASE_URL, "GW-01", FakeGatewayApiClient.DEFAULT_PAIRING_CODE)
        assertTrue(valid is ApiResult.Success)
        assertNotNull(credentialStorage.loadCredentials())
        assertTrue(coordinator.sessionStatus.value.isPaired)
        assertFalse("Pairing must NEVER auto-enable gateway", coordinator.sessionStatus.value.gatewayEnabled)
        assertFalse("Persistent gatewayEnabled must remain false after pairing", preferencesRepository.getSnapshot().gatewayEnabled)

        val reused = coordinator.pairDevice(FakeGatewayApiClient.TEST_BASE_URL, "GW-01", FakeGatewayApiClient.DEFAULT_PAIRING_CODE)
        assertTrue(reused is ApiResult.Failure)
    }

    @Test
    fun `remote job uses begin as sole recipient authority for both strict allowlist and one-time dynamic recipient`() = runTest {
        pairAndEnableGateway()
        preferencesRepository.setLocalRecipientPolicy(LocalRecipientPolicy.STRICT_ALLOWLIST)
        preferencesRepository.addLocalAllowedTestNumber("+8801700000001")
        preferencesRepository.setSelectedSim(subscriptionId = 102, slotIndex = 1)

        // Dynamic one-time-approved recipient NOT in local strict allowlist -> /begin authorizes -> dispatches once
        val oneTimeJob = fakeApi.enqueueJob(
            toE164 = "+8801899999999",
            message = "Authorized solely by /begin",
            mode = "real",
            oneTimeManualApproved = true
        )
        coordinator.runSyncCycle(SyncReason.PUSH)

        assertEquals(1, smsDispatcher.realDispatchCalls.size)
        assertEquals("+8801899999999", smsDispatcher.realDispatchCalls.first().to)
        assertEquals(102, smsDispatcher.realDispatchCalls.first().subscriptionId)
        assertEquals(1, fakeApi.beginRequests.first().second.simSlot)

        // Native sent -> delivered callbacks progress truthfully
        messageRepository.recordSegmentSentCallback(oneTimeJob.jobId, 0, Activity.RESULT_OK, true, null, null)
        assertEquals(MessageStatus.SENT.wireValue, messageRepository.getById(oneTimeJob.jobId)?.status)
        messageRepository.recordSegmentDeliveryCallback(oneTimeJob.jobId, 0, Activity.RESULT_OK, true)
        assertEquals(MessageStatus.DELIVERED.wireValue, messageRepository.getById(oneTimeJob.jobId)?.status)

        // Backend /begin rejection -> 0 additional SmsManager calls
        val rejectedJob = fakeApi.enqueueJob("+8801999999999", "Rejected by /begin", mode = "real")
        fakeApi.rejectedRecipientJobIds.add(rejectedJob.jobId)
        coordinator.runSyncCycle(SyncReason.PUSH)
        assertEquals(1, smsDispatcher.realDispatchCalls.size)
        assertEquals(GatewayErrorCode.RECIPIENT_NOT_ALLOWLISTED.wireCode, messageRepository.getByJobId(rejectedJob.jobId)?.errorCode)
    }

    @Test
    fun `expired begin authorization and mismatched jobId attemptId or status cause zero SmsManager calls`() = runTest {
        pairAndEnableGateway()
        preferencesRepository.setSelectedSim(101, 0)

        val expiredAuthJob = fakeApi.enqueueJob("+8801711000001", "Expired auth")
        fakeApi.beginResponseInterceptor = { jobId, req ->
            ApiResult.Success(BeginJobResponseData(jobId, req.attemptId, "submitting", Instant.ofEpochMilli(currentTimeMs - 5_000L).toString()))
        }
        coordinator.runSyncCycle(SyncReason.PUSH)
        assertEquals(GatewayErrorCode.EXPIRED_AUTHORIZATION.wireCode, messageRepository.getByJobId(expiredAuthJob.jobId)?.errorCode)

        val futureAuth = Instant.ofEpochMilli(currentTimeMs + 30_000L).toString()
        val mismatchJob = fakeApi.enqueueJob("+8801711000001", "Mismatch job")
        fakeApi.beginResponseInterceptor = { _, req ->
            ApiResult.Success(BeginJobResponseData("wrong-job", req.attemptId, "submitting", futureAuth))
        }
        coordinator.runSyncCycle(SyncReason.PUSH)
        assertEquals(GatewayErrorCode.AUTHORIZATION_MISMATCH.wireCode, messageRepository.getByJobId(mismatchJob.jobId)?.errorCode)

        val badStatusJob = fakeApi.enqueueJob("+8801711000001", "Wrong status")
        fakeApi.beginResponseInterceptor = { jobId, req ->
            ApiResult.Success(BeginJobResponseData(jobId, req.attemptId, "claimed", futureAuth))
        }
        coordinator.runSyncCycle(SyncReason.PUSH)
        assertEquals(GatewayErrorCode.AUTHORIZATION_MISMATCH.wireCode, messageRepository.getByJobId(badStatusJob.jobId)?.errorCode)

        fakeApi.beginResponseInterceptor = null
        assertEquals(0, smsDispatcher.realDispatchCalls.size)
    }

    @Test
    fun `duplicate sync or begin replay never invokes SmsManager twice for the same attempt`() = runTest {
        pairAndEnableGateway()
        preferencesRepository.setSelectedSim(101, 0)

        val job = fakeApi.enqueueJob("+8801711000001", "Single dispatch only")
        coordinator.runSyncCycle(SyncReason.PUSH)
        assertEquals(1, smsDispatcher.realDispatchCalls.size)

        fakeApi.reEnqueueExistingJob(job)
        coordinator.runSyncCycle(SyncReason.PUSH)
        assertEquals("SmsManager must NEVER be called twice for the same attempt", 1, smsDispatcher.realDispatchCalls.size)
    }

    @Test
    fun `partial multipart result marks UNKNOWN and never auto-retries`() = runTest {
        val msgId = "multi-1"
        messageRepository.upsertMessage(
            MessageRecordEntity(
                id = msgId, source = MessageSource.REMOTE.wireValue, jobId = msgId, attemptId = "att-1",
                recipientE164 = "+8801711000001", maskedRecipient = "+88017******01",
                messageBody = "Long message", encoding = "GSM-7", segmentCount = 2,
                mode = DispatchMode.REAL.wireValue, simSubscriptionId = 101, simSlotIndex = 0,
                simDisplayName = "SIM 1", status = MessageStatus.SUBMITTING.wireValue,
                dispatchIntentCommitted = true, authorizedUntilEpochMs = null, expiresAtEpochMs = null,
                leaseExpiresAtEpochMs = null, sentParts = 0, deliveredParts = 0, failedParts = 0,
                deliveryConfirmationStatus = DeliveryConfirmationStatus.PENDING.name,
                errorCode = null, errorMessage = null, createdAtEpochMs = currentTimeMs,
                sentAtEpochMs = null, deliveredAtEpochMs = null, updatedAtEpochMs = currentTimeMs
            )
        )
        messageRepository.initializeSegments(msgId, 2)
        messageRepository.recordSegmentSentCallback(msgId, 0, Activity.RESULT_OK, true, null, null)
        messageRepository.recordSegmentSentCallback(msgId, 1, SmsManager.RESULT_ERROR_GENERIC_FAILURE, false, "SMS_SEND_FAILED", "Carrier error")

        val updated = messageRepository.getById(msgId)!!
        assertEquals(MessageStatus.UNKNOWN.wireValue, updated.status)
        assertEquals(GatewayErrorCode.PARTIAL_MULTIPART_RESULT.wireCode, updated.errorCode)
        assertEquals(1, updated.sentParts)
        assertEquals(1, updated.failedParts)
    }

    @Test
    fun `process-restart crash recovery transitions committed in-flight dispatch to UNKNOWN without resending`() = runTest {
        pairAndEnableGateway()
        preferencesRepository.setSelectedSim(101, 0)

        val job = fakeApi.enqueueJob("+8801711000001", "Crash mid-flight")
        coordinator.runSyncCycle(SyncReason.PUSH)
        assertEquals(1, smsDispatcher.realDispatchCalls.size)

        // Simulate process restart occurring after the dispatch was committed and >90s elapsed
        val restartedAtMs = currentTimeMs + 5_000L
        currentTimeMs += SafetyLimits.SUBMISSION_CALLBACK_TIMEOUT_MS + 10_000L
        val restartedCoordinator = GatewayCoordinator(
            messageRepository = messageRepository,
            preferencesRepository = preferencesRepository,
            credentialStorage = credentialStorage,
            telemetryProvider = telemetryProvider,
            gatewayApi = fakeApi,
            smsDispatcher = smsDispatcher,
            pushRegistrationManager = pushManager,
            workScheduler = fakeScheduler,
            diagnosticLogStore = diagnostics,
            clock = { currentTimeMs },
            processStartWallTimeProvider = { restartedAtMs }
        )
        restartedCoordinator.runCrashAndTimeoutRecovery()

        val recovered = messageRepository.getById(job.jobId)!!
        assertEquals(MessageStatus.UNKNOWN.wireValue, recovered.status)
        assertEquals(GatewayErrorCode.UNKNOWN_SUBMISSION_OUTCOME.wireCode, recovered.errorCode)
        assertEquals(1, smsDispatcher.realDispatchCalls.size)
        assertEquals("unknown", messageRepository.getPendingRemoteEvents().first().status)
    }

    @Test
    fun `offline event upload failure retries with identical eventId without resending SMS`() = runTest {
        pairAndEnableGateway()
        preferencesRepository.setSelectedSim(101, 0)

        val job = fakeApi.enqueueJob("+8801711000001", "Offline event retry")
        coordinator.runSyncCycle(SyncReason.PUSH)
        assertEquals(1, smsDispatcher.realDispatchCalls.size)

        fakeApi.simulateNetworkFailure = true
        messageRepository.recordSegmentSentCallback(job.jobId, 0, Activity.RESULT_OK, true, null, null)
        val pendingEv = messageRepository.getPendingRemoteEvents().first()

        assertEquals(0, coordinator.flushPendingRemoteEvents())
        assertEquals(pendingEv.eventId, messageRepository.getPendingRemoteEvents().first().eventId)
        assertEquals(1, messageRepository.getPendingRemoteEvents().first().retryCount)

        fakeApi.simulateNetworkFailure = false
        assertEquals(1, coordinator.flushPendingRemoteEvents())
        assertTrue(messageRepository.getPendingRemoteEvents().isEmpty())
        assertTrue(fakeApi.receivedEvents.any { it.eventId == pendingEv.eventId })
        assertEquals(1, smsDispatcher.realDispatchCalls.size)
    }

    @Test
    fun `expired job rejected before begin and revoked token disables gateway and cancels workers`() = runTest {
        pairAndEnableGateway()
        preferencesRepository.setSelectedSim(101, 0)

        val expiredJob = fakeApi.enqueueJob("+8801711000001", "Already expired", expiresInSeconds = -10)
        coordinator.runSyncCycle(SyncReason.PUSH)
        val expiredRec = messageRepository.getByJobId(expiredJob.jobId)
        assertEquals(MessageStatus.RELEASED.wireValue, expiredRec?.status)
        assertEquals(GatewayErrorCode.EXPIRED_JOB.wireCode, expiredRec?.errorCode)
        assertTrue(fakeApi.releaseRequests.any { it.first == expiredJob.jobId })
        assertEquals(0, smsDispatcher.realDispatchCalls.size)

        fakeApi.tokenRevoked = true
        coordinator.runSyncCycle(SyncReason.RECOVERY)
        assertTrue(coordinator.sessionStatus.value.tokenRevoked)
        assertFalse(coordinator.sessionStatus.value.gatewayEnabled)
        assertFalse(preferencesRepository.getSnapshot().gatewayEnabled)
        assertTrue(fakeScheduler.cancelCount > 0)
    }

    private suspend fun pairAndEnableGateway() {
        val pair = coordinator.pairDevice(
            FakeGatewayApiClient.TEST_BASE_URL,
            "Gateway 01",
            FakeGatewayApiClient.DEFAULT_PAIRING_CODE
        )
        assertTrue(pair is ApiResult.Success)
        val enabled = coordinator.enableGateway()
        assertTrue(enabled.isSuccess)
    }

    companion object {
        fun physicalReadyTelemetry(): DeviceTelemetry = DeviceTelemetry(
            hasTelephonyHardware = true,
            isLikelyEmulator = false,
            smsPermissionGranted = true,
            phoneStatePermissionGranted = true,
            notificationPermissionGranted = true,
            activeSims = listOf(
                SimSlotInfo(101, 0, "Grameenphone", "GP", true, true, "Active"),
                SimSlotInfo(102, 1, "Robi", "Robi", true, true, "Active")
            ),
            simDetectionLimitation = null,
            mobileNetworkAvailable = true,
            airplaneModeOn = false,
            internetConnected = true,
            networkType = "wifi",
            batteryLevel = 88,
            isBatteryOptimizationIgnored = true,
            isRestrictedPermissionHintApplicable = false,
            signalStrength = SignalStrengthInfo(-82, 28, 4, "Excellent", false, null, 101, "SIM 1 • Grameenphone"),
            mobileDataState = MobileDataState.CONNECTED,
            networkUnstableWarning = null
        )
    }
}

class TestCredentialStorage : CredentialStorage {
    private val _flow = MutableStateFlow<PairedCredentials?>(null)
    private var fcmFid: String? = null
    var simulateDecryptFailure: Boolean = false
    override val credentialsFlow: StateFlow<PairedCredentials?> = _flow
    override fun loadCredentials(): PairedCredentials? = if (simulateDecryptFailure) null else _flow.value
    override fun loadCredentialsDetailed(): com.example.security.CredentialLoadResult {
        if (simulateDecryptFailure) {
            return com.example.security.CredentialLoadResult.DecryptFailed("Simulated Keystore decrypt failure")
        }
        val creds = _flow.value
        return if (creds != null) {
            com.example.security.CredentialLoadResult.Loaded(creds)
        } else {
            com.example.security.CredentialLoadResult.Absent
        }
    }
    override fun saveCredentials(credentials: PairedCredentials) { _flow.value = credentials }
    override fun clearCredentials() { _flow.value = null }
    override fun loadFcmRegisteredFid(): String? = fcmFid
    override fun saveFcmRegisteredFid(installationId: String) { fcmFid = installationId }
    override fun clearFcmRegisteredFid() { fcmFid = null }
}

class TestTelemetryProvider(initial: DeviceTelemetry) : TelemetryProvider {
    private val _flow = MutableStateFlow(initial)
    override val telemetryFlow: StateFlow<DeviceTelemetry> = _flow
    override fun refresh(): DeviceTelemetry = _flow.value
    fun update(next: DeviceTelemetry) { _flow.value = next }
}

class TestSmsDispatcher : SmsDispatcher {
    data class Call(val messageId: String, val to: String, val message: String, val subscriptionId: Int)
    val realDispatchCalls = mutableListOf<Call>()

    override fun divideAndCountSegments(message: String, subscriptionId: Int?): Int =
        com.example.domain.SmsSegmentCalculator.estimate(message).segmentCount.coerceAtLeast(1)

    override fun dispatchRealSms(messageId: String, recipientE164: String, message: String, subscriptionId: Int): SmsDispatchResult {
        realDispatchCalls.add(Call(messageId, recipientE164, message, subscriptionId))
        return SmsDispatchResult.Submitted(divideAndCountSegments(message, subscriptionId))
    }
}

class TestPushTargetProvider(
    var configured: Boolean = true,
    var mismatchReason: String? = null,
    var failRegistrationOnce: Boolean = false
) : PushTargetProvider {
    var registerTriggerCount: Int = 0
    var unregisterTriggerCount: Int = 0

    override fun inspectFirebaseStatus(): FirebaseRuntimeStatus {
        if (!configured) {
            return FirebaseRuntimeStatus(
                configLoaded = false,
                initialized = false,
                mismatchReason = mismatchReason ?: "google-services.json missing"
            )
        }
        return FirebaseRuntimeStatus(
            configLoaded = true,
            initialized = true,
            projectId = com.example.domain.SafetyLimits.EXPECTED_FIREBASE_PROJECT_ID,
            projectNumber = com.example.domain.SafetyLimits.EXPECTED_FIREBASE_PROJECT_NUMBER,
            applicationId = "1:785150209403:android:3e7cd249f6bcc7cdf121de",
            mismatchReason = mismatchReason
        )
    }

    override suspend fun requestFcmRegistration(): FcmRegistrationTriggerResult {
        val status = inspectFirebaseStatus()
        if (!status.isReady) {
            return FcmRegistrationTriggerResult.Unconfigured(status.mismatchReason ?: "Unconfigured")
        }
        registerTriggerCount++
        if (failRegistrationOnce) {
            failRegistrationOnce = false
            return FcmRegistrationTriggerResult.Failed("Simulated FCM register() failure")
        }
        return FcmRegistrationTriggerResult.Triggered
    }

    override suspend fun requestFcmUnregistration(): FcmRegistrationTriggerResult {
        val status = inspectFirebaseStatus()
        if (!status.isReady) {
            return FcmRegistrationTriggerResult.Unconfigured(status.mismatchReason ?: "Unconfigured")
        }
        unregisterTriggerCount++
        return FcmRegistrationTriggerResult.Triggered
    }
}

class TestWorkScheduler : BackgroundWorkScheduler {
    val immediateReasons = mutableListOf<SyncReason>()
    val continuationReasons = mutableListOf<SyncReason>()
    val periodicIntervals = mutableListOf<Int>()
    val periodicForceUpdates = mutableListOf<Boolean>()
    var cancelCount: Int = 0
    var eventSyncCount: Int = 0
    var failNextEnqueue: Boolean = false
    var statusSnapshot: com.example.gateway.WorkManagerStatusSnapshot = com.example.gateway.WorkManagerStatusSnapshot()

    override fun enqueueImmediateSync(
        reason: SyncReason,
        replaceExisting: Boolean,
        nonBlocking: Boolean
    ): com.example.gateway.WorkEnqueueResult {
        immediateReasons.add(reason)
        if (failNextEnqueue) {
            failNextEnqueue = false
            return com.example.gateway.WorkEnqueueResult(
                succeeded = false,
                workId = "failed-${immediateReasons.size}",
                policy = "FAILED",
                blockedOrDelayed = true,
                errorDetail = "Simulated enqueue failure"
            )
        }
        return com.example.gateway.WorkEnqueueResult(
            succeeded = true,
            workId = "imm-${immediateReasons.size}-${reason.wireValue}",
            policy = if (replaceExisting) "REPLACE" else "KEEP"
        )
    }

    override fun enqueueContinuationSync(reason: SyncReason): com.example.gateway.WorkEnqueueResult {
        continuationReasons.add(reason)
        return com.example.gateway.WorkEnqueueResult(
            succeeded = true,
            workId = "cont-${continuationReasons.size}-${reason.wireValue}",
            policy = "APPEND_OR_REPLACE"
        )
    }

    override fun schedulePeriodicRecovery(intervalSeconds: Int, forceUpdate: Boolean) {
        periodicIntervals.add(intervalSeconds)
        periodicForceUpdates.add(forceUpdate)
    }

    override fun cancelAllGatewayWork() {
        cancelCount++
    }

    override fun enqueueEventSync() {
        eventSyncCount++
    }

    override fun inspectWorkStatus(): com.example.gateway.WorkManagerStatusSnapshot = statusSnapshot
}
