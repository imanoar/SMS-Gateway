package com.example

import android.app.Activity
import android.content.Context
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.data.local.AppDatabase
import com.example.data.local.MessageRecordEntity
import com.example.data.local.MessageRepository
import com.example.data.network.ApiResult
import com.example.data.prefs.AppPreferencesRepository
import com.example.diagnostics.DiagnosticLogStore
import com.example.domain.DeliveryConfirmationStatus
import com.example.domain.GatewayErrorCode
import com.example.domain.MessageSource
import com.example.domain.MessageStatus
import com.example.domain.PushRegistrationState
import com.example.domain.SafetyLimits
import com.example.domain.SimSlotInfo
import com.example.domain.SyncReason
import com.example.gateway.GatewayCoordinator
import com.example.gateway.SyncCycleOutcome
import com.example.push.FirebasePushTargetProvider
import com.example.push.PushRegistrationManager
import com.example.push.PushSyncOutcome
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.UUID

/**
 * Comprehensive V2.0.1 production background execution, Firebase initialization,
 * modern FID FCM registration lifecycle (onRegistered / onUnregistered / rotation / pre-pairing),
 * durable wake-up coalescing, bounded drain continuation, persistent enablement,
 * boot recovery, Backup SIM pre-begin selection, timeout recovery, audited HTTP 409 handling,
 * and v1.1.1 / v2.0.0 upgrade migration tests.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class GatewayV2BackgroundRobolectricTest {

    private lateinit var context: Context
    private lateinit var database: AppDatabase
    private lateinit var messageRepository: MessageRepository
    private lateinit var preferencesRepository: AppPreferencesRepository
    private lateinit var rawDataStore: androidx.datastore.core.DataStore<androidx.datastore.preferences.core.Preferences>
    private lateinit var credentialStorage: TestCredentialStorage
    private lateinit var telemetryProvider: TestTelemetryProvider
    private lateinit var smsDispatcher: TestSmsDispatcher
    private lateinit var fakeApi: FakeGatewayApiClient
    private lateinit var fakePushProvider: TestPushTargetProvider
    private lateinit var pushManager: PushRegistrationManager
    private lateinit var fakeScheduler: TestWorkScheduler
    private lateinit var diagnostics: DiagnosticLogStore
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
        dsFile = File(context.cacheDir, "v2_bg_prefs_${UUID.randomUUID()}.preferences_pb")
        rawDataStore = PreferenceDataStoreFactory.create(
            scope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
            produceFile = { dsFile }
        )
        preferencesRepository = AppPreferencesRepository(rawDataStore)
        credentialStorage = TestCredentialStorage()
        telemetryProvider = TestTelemetryProvider(GatewayIntegrationRobolectricTest.physicalReadyTelemetry())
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
        coordinator = createCoordinator()
    }

    @After
    fun tearDown() {
        database.close()
        dsFile.delete()
    }

    private fun createCoordinator(): GatewayCoordinator = GatewayCoordinator(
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

    // 1. Actual compiled app/google-services.json Firebase initialization & mismatch validation
    @Test
    fun `actual compiled google-services resources initialize approved tukri-sms-gateway Firebase project and catch mismatches`() {
        val realProvider = FirebasePushTargetProvider(context)
        val status = realProvider.inspectFirebaseStatus()

        assertTrue("Compiled google-services.json must be loaded", status.configLoaded)
        assertTrue("FirebaseApp must initialize from compiled google-services.json", status.initialized)
        assertEquals("tukri-sms-gateway", status.projectId)
        assertEquals("785150209403", status.projectNumber)
        assertNull("Approved Firebase config must have zero mismatch", status.mismatchReason)
        assertTrue(status.isReady)

        // Mismatch reporting verification
        val badProject = FirebasePushTargetProvider.validateExpectedFirebaseConfig(
            projectId = "wrong-project",
            projectNumber = "785150209403",
            packageName = "bd.tukri.smsgateway.prototype"
        )
        assertNotNull(badProject)
        assertTrue(badProject!!.contains("wrong-project"))

        val badNumber = FirebasePushTargetProvider.validateExpectedFirebaseConfig(
            projectId = "tukri-sms-gateway",
            projectNumber = "111111111111",
            packageName = "bd.tukri.smsgateway.prototype"
        )
        assertNotNull(badNumber)
        assertTrue(badNumber!!.contains("111111111111"))
    }

    // 2. Modern FID registration lifecycle: register(), pre-pairing onRegistered(fid), backend ack, dedupe, rotation, unregister, masking
    @Test
    fun `modern FID registration awaits onRegistered callback, persists pre-pairing FID, uploads on pair, handles rotation and unregistration, and masks diagnostics`() = runTest {
        // Missing/invalid Firebase config -> UNCONFIGURED with specific error
        fakePushProvider.configured = false
        assertEquals(PushSyncOutcome.Unconfigured, pushManager.syncRegistrationIfNeeded())
        assertEquals(PushRegistrationState.UNCONFIGURED, pushManager.health.value.state)
        assertFalse(pushManager.health.value.firebaseConfigLoaded)

        // Valid Firebase config -> startup calls FirebaseMessaging.register() but does NOT pretend registered before onRegistered()
        fakePushProvider.configured = true
        pushManager.initializeFirebaseAndEnsureRegistration()
        assertEquals(1, fakePushProvider.registerTriggerCount)
        assertTrue(pushManager.health.value.firebaseConfigLoaded)
        assertTrue(pushManager.health.value.firebaseInitialized)
        assertFalse("Must NOT mark FCM registered before onRegistered(fid)", pushManager.health.value.fcmRegistered)
        assertFalse(pushManager.health.value.backendRegistered)
        assertTrue(diagnostics.logs.value.any { it.title == "FIREBASE_INITIALIZED" })
        assertTrue(diagnostics.logs.value.any { it.title == "FCM_REGISTRATION_STARTED" })

        // FCM delivers authoritative onRegistered(fid) BEFORE backend pairing -> stored encrypted, NOT yet backend-registered
        val secretFid1 = "c9K8_ACTUAL_FCM_REGISTERED_FID_001"
        val prePairOutcome = pushManager.onFcmInstallationRegistered(secretFid1)
        assertEquals(PushSyncOutcome.NotPaired, prePairOutcome)
        assertEquals(secretFid1, credentialStorage.loadFcmRegisteredFid())
        assertTrue(pushManager.health.value.fcmRegistered)
        assertFalse(pushManager.health.value.backendRegistered)
        assertEquals(PushRegistrationState.FCM_REGISTERED_UNPAIRED, pushManager.health.value.state)
        assertTrue(diagnostics.logs.value.any { it.title == "FCM_REGISTRATION_SUCCEEDED" })

        // Pairing automatically uploads the already-persisted FID with targetType="fid" and appVersion="2.0.1"
        val pairRes = coordinator.pairDevice(FakeGatewayApiClient.TEST_BASE_URL, "GW-V2", FakeGatewayApiClient.DEFAULT_PAIRING_CODE)
        assertTrue(pairRes is ApiResult.Success)
        assertEquals(1, fakeApi.pushRegistrations.size)
        assertEquals("fcm", fakeApi.pushRegistrations.first().provider)
        assertEquals("fid", fakeApi.pushRegistrations.first().targetType)
        assertEquals(secretFid1, fakeApi.pushRegistrations.first().target)
        assertEquals(BuildConfig.VERSION_NAME, fakeApi.pushRegistrations.first().appVersion)
        assertTrue(pushManager.health.value.backendRegistered)
        assertEquals(PushRegistrationState.REGISTERED, pushManager.health.value.state)
        assertTrue(diagnostics.logs.value.any { it.title == "BACKEND_PUSH_REGISTRATION_SUCCEEDED" })

        // Identical FID + appVersion -> deduplicated via SHA-256 fingerprint
        assertEquals(PushSyncOutcome.UnchangedSkipped, pushManager.syncRegistrationIfNeeded())
        assertEquals(1, fakeApi.pushRegistrations.size)

        // Backend registered=false must NOT mark REGISTERED
        fakeApi.simulatePushNotAcknowledgedOnce = true
        val unacked = pushManager.syncRegistrationIfNeeded(force = true)
        assertTrue(unacked is PushSyncOutcome.Failed)
        assertFalse("Must not mark backendRegistered when registered=false", pushManager.health.value.backendRegistered)
        assertEquals(PushRegistrationState.FAILED, pushManager.health.value.state)

        // FID rotation via onRegistered(newFid) -> persists new FID and uploads immediately
        val secretFid2 = "z7M2_ROTATED_FCM_FID_002"
        val rotated = pushManager.onFcmInstallationRegistered(secretFid2)
        assertEquals(PushSyncOutcome.Registered, rotated)
        assertEquals(secretFid2, fakeApi.pushRegistrations.last().target)
        assertEquals(PushRegistrationState.REGISTERED, pushManager.health.value.state)

        // Temporary backend failure -> FAILED state -> retry succeeds
        fakeApi.simulatePushFailureOnce = true
        val failed = coordinator.retryPushRegistration(forceRefreshFcm = false)
        assertTrue(failed is PushSyncOutcome.Failed)
        assertEquals(PushRegistrationState.FAILED, pushManager.health.value.state)

        val recovered = coordinator.retryPushRegistration(forceRefreshFcm = false)
        assertEquals(PushSyncOutcome.Registered, recovered)
        assertEquals(PushRegistrationState.REGISTERED, pushManager.health.value.state)

        // Unregistration callback clears FID & backend state truthfully
        pushManager.onFcmInstallationUnregistered(secretFid2)
        assertNull(credentialStorage.loadFcmRegisteredFid())
        assertFalse(pushManager.health.value.fcmRegistered)
        assertFalse(pushManager.health.value.backendRegistered)
        assertEquals(PushRegistrationState.NOT_REGISTERED, pushManager.health.value.state)

        // Security audit: raw FIDs must NEVER appear anywhere in Diagnostics logs
        val allLogText = diagnostics.logs.value.joinToString("\n") { "${it.title} ${it.summary} ${it.payload.orEmpty()}" }
        assertFalse("Raw FID #1 must NEVER leak in diagnostics", allLogText.contains(secretFid1))
        assertFalse("Raw FID #2 must NEVER leak in diagnostics", allLogText.contains(secretFid2))
    }

    // 3. Persistent gateway enablement survives process recreation, boot recovery & durable pending wake-up recovery
    @Test
    fun `persistent gatewayEnabled and durable pending wake-up survive process recreation and boot recovery`() = runTest {
        pairAndSelectSim()
        assertFalse(preferencesRepository.getSnapshot().gatewayEnabled)

        // Boot recovery while disabled -> must NOT schedule periodic or immediate work
        fakeScheduler.periodicIntervals.clear()
        fakeScheduler.immediateReasons.clear()
        coordinator.handleBootOrUpdateRecovery(android.content.Intent.ACTION_BOOT_COMPLETED)
        assertTrue(fakeScheduler.periodicIntervals.isEmpty())
        assertTrue(fakeScheduler.immediateReasons.isEmpty())

        // Enable persistently -> schedules periodic recovery
        assertTrue(coordinator.enableGateway().isSuccess)
        assertTrue(preferencesRepository.getSnapshot().gatewayEnabled)
        assertTrue(fakeScheduler.periodicIntervals.isNotEmpty())

        // Persist a push wake-up as if process was killed immediately after onMessageReceived
        coordinator.onPushWakeUpReceived()
        assertTrue("Durable pendingWakeUpSync must be persisted in DataStore", preferencesRepository.getSnapshot().pendingWakeUpSync)

        // Simulate full process death & recreation with a brand-new GatewayCoordinator
        val recreatedScheduler = TestWorkScheduler()
        val recreatedCoordinator = GatewayCoordinator(
            messageRepository = messageRepository,
            preferencesRepository = preferencesRepository,
            credentialStorage = credentialStorage,
            telemetryProvider = telemetryProvider,
            gatewayApi = fakeApi,
            smsDispatcher = smsDispatcher,
            pushRegistrationManager = pushManager,
            workScheduler = recreatedScheduler,
            diagnosticLogStore = diagnostics,
            clock = { currentTimeMs }
        )
        recreatedCoordinator.restorePersistentStateOnStartup()
        assertTrue("Enabled state MUST persist across process recreation", recreatedCoordinator.sessionStatus.value.gatewayEnabled)
        assertEquals(1, recreatedScheduler.periodicIntervals.size)
        assertTrue("Persisted pending wake-up MUST enqueue recovery sync after process restart", SyncReason.PUSH in recreatedScheduler.immediateReasons)

        // Boot recovery when enabled -> schedules immediate RECOVERY sync
        recreatedCoordinator.handleBootOrUpdateRecovery(android.content.Intent.ACTION_BOOT_COMPLETED)
        assertTrue(SyncReason.RECOVERY in recreatedScheduler.immediateReasons)

        // Explicit Disable Gateway -> persists false, cancels workers, sends claim=false sync, stays disabled on restart
        recreatedCoordinator.disableGateway("Operator disabled", isEmergencyStop = true)
        assertFalse(preferencesRepository.getSnapshot().gatewayEnabled)
        assertTrue(recreatedScheduler.cancelCount > 0)
        assertEquals(false, fakeApi.syncRequests.last().claim)
        assertEquals(false, fakeApi.syncRequests.last().realArmed)

        val afterDisableRestart = createCoordinator()
        afterDisableRestart.restorePersistentStateOnStartup()
        assertFalse("Disabled gateway MUST stay disabled after restart", afterDisableRestart.sessionStatus.value.gatewayEnabled)
    }

    // 4. Bounded moreEligible drain, continuation scheduling after cap, and race-free mid-run coalesced wake-up
    @Test
    fun `bounded moreEligible drain schedules durable continuation at cap and coalesces mid-run push wake-ups`() = runTest {
        pairAndSelectSim()
        assertTrue(coordinator.enableGateway().isSuccess)
        fakeApi.syncRequests.clear()

        // Enqueue 12 jobs (> MAX_DRAIN_ITERATIONS_PER_CYCLE = 10) to verify bounded cap + continuation
        repeat(12) { idx ->
            fakeApi.enqueueJob("+8801711000001", "Queued Job ${idx + 1}")
        }

        val firstCycle = coordinator.runSyncCycle(SyncReason.PUSH)
        assertTrue(firstCycle is SyncCycleOutcome.Completed)
        val completed1 = firstCycle as SyncCycleOutcome.Completed
        assertEquals(SafetyLimits.MAX_DRAIN_ITERATIONS_PER_CYCLE, completed1.processedJobs)
        assertTrue("Must signal continuation when moreEligible remains after cap", completed1.needsContinuation)
        assertEquals(SyncReason.DRAIN, completed1.continuationReason)
        assertTrue("Durable drain continuation flag must be persisted", preferencesRepository.getSnapshot().pendingWakeUpSync)

        // Continuation cycle finishes the remaining 2 jobs cleanly
        val secondCycle = coordinator.runSyncCycle(SyncReason.DRAIN)
        assertTrue(secondCycle is SyncCycleOutcome.Completed)
        val completed2 = secondCycle as SyncCycleOutcome.Completed
        assertEquals(2, completed2.processedJobs)
        assertFalse(completed2.needsContinuation)
        assertFalse(preferencesRepository.getSnapshot().pendingWakeUpSync)
        assertEquals(12, smsDispatcher.realDispatchCalls.size)

        // Test coalesced wake-up arriving while a sync cycle is mid-flight
        val syncEntered = CompletableDeferred<Unit>()
        val releaseSync = CompletableDeferred<Unit>()
        var intercepted = false
        fakeApi.enqueueJob("+8801711000001", "In-Flight Job")
        fakeApi.onSyncCalled = {
            if (!intercepted) {
                intercepted = true
                syncEntered.complete(Unit)
                while (!releaseSync.isCompleted) Thread.sleep(5)
            }
        }

        fakeScheduler.continuationReasons.clear()
        val runningCycle = async(Dispatchers.Default) {
            coordinator.runSyncCycle(SyncReason.PUSH)
        }
        syncEntered.await()
        // New job + duplicate wake-ups arrive while first sync is locked
        fakeApi.enqueueJob("+8801711000001", "Mid-Run Coalesced Job")
        coordinator.onPushWakeUpReceived()
        coordinator.onPushWakeUpReceived()
        assertTrue("Mid-run wake-up must also chain APPEND_OR_REPLACE continuation", SyncReason.PUSH in fakeScheduler.continuationReasons)
        releaseSync.complete(Unit)

        val coalescedOutcome = runningCycle.await()
        fakeApi.onSyncCalled = null
        assertTrue(coalescedOutcome is SyncCycleOutcome.Completed)
        assertEquals("All 14 jobs must execute once each", 14, smsDispatcher.realDispatchCalls.size)
        assertTrue(diagnostics.logs.value.any { it.title == "JOB_CLAIMED" })
        assertTrue(diagnostics.logs.value.any { it.title == "DISPATCH_AUTHORIZED" })
    }

    // 5. Production rejects non-real (simulate) remote job mode with UNSUPPORTED_JOB_MODE
    @Test
    fun `production V2 rejects non-real simulate remote job with UNSUPPORTED_JOB_MODE and zero SmsManager calls`() = runTest {
        pairAndSelectSim()
        assertTrue(coordinator.enableGateway().isSuccess)

        val simJob = fakeApi.enqueueJob("+8801711000001", "Legacy simulate job", mode = "simulate")
        coordinator.runSyncCycle(SyncReason.PUSH)

        assertEquals(0, smsDispatcher.realDispatchCalls.size)
        val stored = messageRepository.getByJobId(simJob.jobId)!!
        assertEquals(MessageStatus.RELEASED.wireValue, stored.status)
        assertEquals(GatewayErrorCode.UNSUPPORTED_JOB_MODE.wireCode, stored.errorCode)
        assertTrue(fakeApi.releaseRequests.any { it.first == simJob.jobId })
    }

    // 6. Duplicate native callbacks are idempotent & bounded SUBMITTING callback timeout -> UNKNOWN
    @Test
    fun `duplicate native callbacks never emit duplicate events and bounded 90s callback timeout marks UNKNOWN`() = runTest {
        pairAndSelectSim()
        assertTrue(coordinator.enableGateway().isSuccess)

        val job1 = fakeApi.enqueueJob("+8801711000001", "Duplicate callback guard")
        coordinator.runSyncCycle(SyncReason.PUSH)

        messageRepository.recordSegmentSentCallback(job1.jobId, 0, Activity.RESULT_OK, true, null, null)
        messageRepository.recordSegmentSentCallback(job1.jobId, 0, Activity.RESULT_OK, true, null, null)
        messageRepository.recordSegmentDeliveryCallback(job1.jobId, 0, Activity.RESULT_OK, true)
        messageRepository.recordSegmentDeliveryCallback(job1.jobId, 0, Activity.RESULT_OK, true)

        val events = messageRepository.getPendingRemoteEvents()
        assertEquals("Exactly 1 sent + 1 delivered event should be queued", 2, events.size)
        coordinator.flushPendingRemoteEvents()
        assertTrue(diagnostics.logs.value.any { it.title == "EVENT_UPLOAD_SUCCEEDED" })

        val stuckJob = fakeApi.enqueueJob("+8801711000001", "No callback arrives")
        coordinator.runSyncCycle(SyncReason.PUSH)
        assertEquals(MessageStatus.SUBMITTING.wireValue, messageRepository.getById(stuckJob.jobId)?.status)

        currentTimeMs += SafetyLimits.SUBMISSION_CALLBACK_TIMEOUT_MS + 1_000L
        val timedOut = messageRepository.resolveTimedOutSubmissions(SafetyLimits.SUBMISSION_CALLBACK_TIMEOUT_MS)
        assertEquals(1, timedOut.size)
        val updated = messageRepository.getById(stuckJob.jobId)!!
        assertEquals(MessageStatus.UNKNOWN.wireValue, updated.status)
        assertEquals(GatewayErrorCode.CALLBACK_TIMEOUT.wireCode, updated.errorCode)
        assertEquals("unknown", messageRepository.getPendingRemoteEvents().first().status)
        assertEquals("Never resend timed-out submission", 2, smsDispatcher.realDispatchCalls.size)
    }

    // 7. Optional authorized Backup SIM pre-begin selection vs disabled silent fallback
    @Test
    fun `authorized Backup SIM is used pre-begin when Primary SIM disappears while unauthorized SIM never silently switches`() = runTest {
        pairAndSelectSim()
        assertTrue(coordinator.enableGateway().isSuccess)

        telemetryProvider.update(
            GatewayIntegrationRobolectricTest.physicalReadyTelemetry().copy(
                activeSims = listOf(SimSlotInfo(102, 1, "Robi", "Robi", true, true, "Active"))
            )
        )

        fakeApi.enqueueJob("+8801711000001", "Must not silently switch SIM")
        coordinator.runSyncCycle(SyncReason.PUSH)
        assertEquals(0, smsDispatcher.realDispatchCalls.size)
        assertEquals(false, fakeApi.syncRequests.last().claim)

        preferencesRepository.setBackupSim(subscriptionId = 102, slotIndex = 1, authorized = true)
        coordinator.runSyncCycle(SyncReason.PUSH)
        assertEquals(1, smsDispatcher.realDispatchCalls.size)
        assertEquals(102, smsDispatcher.realDispatchCalls.first().subscriptionId)
        assertEquals(1, fakeApi.beginRequests.last().second.simSlot)
    }

    // 8. V2.0.4 HTTP 4xx event rejection closes permanently without blocking retries, 503 retries, and HTTP 429 enforces Retry-After
    @Test
    fun `HTTP 409 closes non-retryable events cleanly without blocking newer events, and HTTP 429 enforces Retry-After`() = runTest {
        pairAndSelectSim()
        assertTrue(coordinator.enableGateway().isSuccess)

        // Real backend 409 (INVALID_TRANSITION) -> closed permanently as rejected
        messageRepository.enqueueRemoteEvent("j-409-inv", "j-409-inv", "a-409-inv", MessageStatus.SENT, 1, 0, 0, null)
        fakeApi.simulateEventConflict409 = true
        fakeApi.simulateEventConflictCode = "INVALID_TRANSITION"
        coordinator.flushPendingRemoteEvents()
        assertTrue("409 INVALID_TRANSITION must close event permanently", messageRepository.getPendingRemoteEvents().isEmpty())

        // 409 EVENT_CONFLICT -> closed permanently with error recorded (not stuck pending forever)
        messageRepository.enqueueRemoteEvent("j-409-conf", "j-409-conf", "a-409-conf", MessageStatus.SENT, 1, 0, 0, null)
        fakeApi.simulateEventConflictCode = "EVENT_CONFLICT"
        coordinator.flushPendingRemoteEvents()
        fakeApi.simulateEventConflict409 = false

        assertTrue("409 EVENT_CONFLICT must not remain pending", messageRepository.getPendingRemoteEvents().isEmpty())
        assertTrue(
            "409 EVENT_CONFLICT must log ERROR diagnostic",
            diagnostics.logs.value.any { it.title.contains("409 EVENT_CONFLICT") && it.severity == com.example.diagnostics.DiagnosticSeverity.ERROR }
        )

        // HTTP 429 Retry-After = 30s
        fakeApi.simulateRateLimitRetryAfterSec = 30L
        val rateLimited = coordinator.runSyncCycle(SyncReason.PUSH)
        assertTrue(rateLimited is SyncCycleOutcome.TransientFailure)

        val callsBefore = fakeApi.syncRequests.size
        val duringBackoff = coordinator.runSyncCycle(SyncReason.PUSH)
        assertTrue(duringBackoff is SyncCycleOutcome.TransientFailure)
        assertEquals(callsBefore, fakeApi.syncRequests.size)

        currentTimeMs += 31_000L
        val afterBackoff = coordinator.runSyncCycle(SyncReason.PUSH)
        assertTrue(afterBackoff is SyncCycleOutcome.Completed)
    }

    // 9. Legacy v1.1.1 DataStore & Room row upgrade compatibility
    @Test
    fun `legacy v1_1_1 DataStore keys and simulated Room history rows load cleanly in V2_0_1`() = runTest {
        rawDataStore.edit { prefs ->
            prefs[stringPreferencesKey("backend_base_url")] = "https://sms.tukri.bd"
            prefs[intPreferencesKey("selected_sim_sub_id")] = 102
            prefs[intPreferencesKey("selected_sim_slot_index")] = 1
        }
        val migrated = preferencesRepository.getSnapshot()
        assertEquals("https://sms.tukri.bd", migrated.backendBaseUrl)
        assertEquals(102, migrated.selectedSimSubscriptionId)
        assertEquals(1, migrated.selectedSimSlotIndex)
        assertFalse("Upgraded installs default gatewayEnabled=false until enabled", migrated.gatewayEnabled)

        messageRepository.upsertMessage(
            MessageRecordEntity(
                id = "legacy-sim-1", source = MessageSource.REMOTE.wireValue, jobId = "legacy-sim-1", attemptId = "a1",
                recipientE164 = "+8801711000001", maskedRecipient = "+88017******01",
                messageBody = "Legacy v1.1.1 sim", encoding = "GSM-7", segmentCount = 1,
                mode = "simulate", simSubscriptionId = 102, simSlotIndex = 1, simDisplayName = "SIM 2",
                status = MessageStatus.SIMULATED.wireValue, dispatchIntentCommitted = false,
                authorizedUntilEpochMs = null, expiresAtEpochMs = null, leaseExpiresAtEpochMs = null,
                sentParts = 0, deliveredParts = 0, failedParts = 0,
                deliveryConfirmationStatus = DeliveryConfirmationStatus.NOT_APPLICABLE.name,
                errorCode = null, errorMessage = null, createdAtEpochMs = currentTimeMs,
                sentAtEpochMs = currentTimeMs, deliveredAtEpochMs = null, updatedAtEpochMs = currentTimeMs
            )
        )
        assertEquals(1, messageRepository.observeRemoteMessages().first().size)
        val today = messageRepository.observeTodayStatusCounts().first()
        assertEquals("Legacy simulated rows must not inflate today's real sent metric", 0, today.sentToday)
    }

    private suspend fun pairAndSelectSim() {
        preferencesRepository.setSelectedSim(subscriptionId = 101, slotIndex = 0)
        val res = coordinator.pairDevice(
            FakeGatewayApiClient.TEST_BASE_URL,
            "Dedicated Gateway 01",
            FakeGatewayApiClient.DEFAULT_PAIRING_CODE
        )
        assertTrue(res is ApiResult.Success)
    }
}
