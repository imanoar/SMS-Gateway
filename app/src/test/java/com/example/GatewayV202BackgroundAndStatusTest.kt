package com.example

import android.app.Activity
import android.util.Log
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.ListenableWorker
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.TestListenableWorkerBuilder
import androidx.work.testing.WorkManagerTestInitHelper
import androidx.work.workDataOf
import com.example.data.local.AppDatabase
import com.example.data.local.MessageRepository
import com.example.data.network.ApiResult
import com.example.data.prefs.AppPreferencesRepository
import com.example.diagnostics.DiagnosticLogStore
import com.example.diagnostics.DiagnosticMasker
import com.example.domain.BackendConnectionState
import com.example.domain.ConnectionEvaluationInput
import com.example.domain.ConnectionStatusEvaluator
import com.example.domain.SafetyLimits
import com.example.domain.SyncReason
import com.example.gateway.BackgroundWorkScheduler
import com.example.gateway.GatewayCoordinator
import com.example.gateway.GatewaySyncWorker
import com.example.gateway.SyncCycleOutcome
import com.example.gateway.WorkManagerGatewayScheduler
import com.example.push.PushRegistrationManager
import com.example.push.TukriFirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * Targeted V2.0.2 automated test suite verifying:
 * 1. Idle V2 gateway connection status (never falsely OFFLINE after idle gaps like 16:46 -> 16:53)
 * 2. Process restart restoration (persisted READY_AWAITING_WAKEUP, timestamps, sanitized disk logs)
 * 3. FCM-triggered worker execution end-to-end without any Activity or ViewModel
 * 4. Real WorkManager unique work chain recovery (CANCELLED / FAILED / backoff chains never block PUSH)
 * 5. Race-free pending wake persistence (crash pre-enqueue, HTTP failure, mid-flight newer wake-up)
 * 6. Delayed & failed backend requests -> BACKEND_UNREACHABLE -> recovery -> CONNECTED_RECENTLY_SYNCED
 * 7. Dashboard foreground readiness check deduplication & zero-HTTP idle path
 * 8. Full cold-start background operation without an Activity + DiagnosticMasker hardening
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class GatewayV202BackgroundAndStatusTest {

    private lateinit var app: TukriGatewayApp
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
    private lateinit var diagFile: File
    private lateinit var dsFile: File
    private lateinit var coordinator: GatewayCoordinator
    private var currentTimeMs = 1_760_000_000_000L

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext() as TukriGatewayApp
        val wmConfig = Configuration.Builder()
            .setMinimumLoggingLevel(Log.DEBUG)
            .setExecutor(SynchronousExecutor())
            .build()
        WorkManagerTestInitHelper.initializeTestWorkManager(app, wmConfig)

        database = Room.inMemoryDatabaseBuilder(app, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        messageRepository = MessageRepository(database, clock = { currentTimeMs })
        dsFile = File(app.cacheDir, "v202_prefs_${UUID.randomUUID()}.preferences_pb")
        diagFile = File(app.cacheDir, "v202_diag_${UUID.randomUUID()}.json")
        val dataStore = PreferenceDataStoreFactory.create(
            scope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
            produceFile = { dsFile }
        )
        preferencesRepository = AppPreferencesRepository(dataStore)
        credentialStorage = TestCredentialStorage()
        telemetryProvider = TestTelemetryProvider(GatewayIntegrationRobolectricTest.physicalReadyTelemetry())
        diagnostics = DiagnosticLogStore(clock = { currentTimeMs }, storageFile = diagFile)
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
        coordinator = buildCoordinator(fakeScheduler, diagnostics)
    }

    @After
    fun tearDown() {
        database.close()
        dsFile.delete()
        diagFile.delete()
    }

    private fun buildCoordinator(
        scheduler: BackgroundWorkScheduler = fakeScheduler,
        logStore: DiagnosticLogStore = diagnostics
    ): GatewayCoordinator = GatewayCoordinator(
        messageRepository = messageRepository,
        preferencesRepository = preferencesRepository,
        credentialStorage = credentialStorage,
        telemetryProvider = telemetryProvider,
        gatewayApi = fakeApi,
        smsDispatcher = smsDispatcher,
        pushRegistrationManager = pushManager,
        workScheduler = scheduler,
        diagnosticLogStore = logStore,
        clock = { currentTimeMs }
    )

    // 1. Idle V2 gateway status (Note 14 16:46 -> 16:53 regression & all 9 states)
    @Test
    fun `idle V2 gateway reports READY_AWAITING_WAKEUP rather than OFFLINE across 15m recovery cadence`() {
        val baseTime = 1_760_000_000_000L

        // Recently synced (2 minutes ago) -> CONNECTED_RECENTLY_SYNCED
        val recent = ConnectionStatusEvaluator.evaluate(
            ConnectionEvaluationInput(
                isPaired = true,
                tokenRevoked = false,
                gatewayEnabled = true,
                isSyncing = false,
                internetConnected = true,
                lastSuccessfulSyncEpochMs = baseTime,
                lastSyncReason = SyncReason.PUSH,
                lastSyncReady = true,
                lastConnectionFailureEpochMs = null,
                lastConnectionFailureCode = null,
                lastConnectionFailureMessage = null,
                recoveryIntervalSeconds = 900,
                nowEpochMs = baseTime + 2 * 60_000L
            )
        )
        assertEquals(BackendConnectionState.CONNECTED_RECENTLY_SYNCED, recent.state)
        assertTrue(recent.isHealthyForIdle)

        // Exact Note 14 scenario: last sync 7 minutes ago (16:46 -> 16:53) with 15m recovery -> READY_AWAITING_WAKEUP
        val idleSevenMin = ConnectionStatusEvaluator.evaluate(
            ConnectionEvaluationInput(
                isPaired = true,
                tokenRevoked = false,
                gatewayEnabled = true,
                isSyncing = false,
                internetConnected = true,
                lastSuccessfulSyncEpochMs = baseTime,
                lastSyncReason = SyncReason.PUSH,
                lastSyncReady = true,
                lastConnectionFailureEpochMs = null,
                lastConnectionFailureCode = null,
                lastConnectionFailureMessage = null,
                recoveryIntervalSeconds = 900,
                nowEpochMs = baseTime + 7 * 60_000L
            )
        )
        assertEquals(BackendConnectionState.READY_AWAITING_WAKEUP, idleSevenMin.state)
        assertEquals("READY", idleSevenMin.state.shortBadge)
        assertTrue("Healthy idle gateway must NEVER appear offline", idleSevenMin.isHealthyForIdle)

        // Overdue (> 2 * 15m + 2m grace = 32m) -> STALE_SYNC_OVERDUE
        val overdue = ConnectionStatusEvaluator.evaluate(
            ConnectionEvaluationInput(
                isPaired = true,
                tokenRevoked = false,
                gatewayEnabled = true,
                isSyncing = false,
                internetConnected = true,
                lastSuccessfulSyncEpochMs = baseTime,
                lastSyncReason = SyncReason.RECOVERY,
                lastSyncReady = true,
                lastConnectionFailureEpochMs = null,
                lastConnectionFailureCode = null,
                lastConnectionFailureMessage = null,
                recoveryIntervalSeconds = 900,
                nowEpochMs = baseTime + 35 * 60_000L
            )
        )
        assertEquals(BackendConnectionState.STALE_SYNC_OVERDUE, overdue.state)
        assertFalse(overdue.isHealthyForIdle)

        // No network -> NO_NETWORK
        val noNet = ConnectionStatusEvaluator.evaluate(
            ConnectionEvaluationInput(
                isPaired = true,
                tokenRevoked = false,
                gatewayEnabled = true,
                isSyncing = false,
                internetConnected = false,
                lastSuccessfulSyncEpochMs = baseTime,
                lastSyncReason = SyncReason.PUSH,
                lastSyncReady = true,
                lastConnectionFailureEpochMs = null,
                lastConnectionFailureCode = null,
                lastConnectionFailureMessage = null,
                recoveryIntervalSeconds = 900,
                nowEpochMs = baseTime + 60_000L
            )
        )
        assertEquals(BackendConnectionState.NO_NETWORK, noNet.state)

        // Actual failure newer than last success -> BACKEND_UNREACHABLE
        val unreachable = ConnectionStatusEvaluator.evaluate(
            ConnectionEvaluationInput(
                isPaired = true,
                tokenRevoked = false,
                gatewayEnabled = true,
                isSyncing = false,
                internetConnected = true,
                lastSuccessfulSyncEpochMs = baseTime,
                lastSyncReason = SyncReason.PUSH,
                lastSyncReady = true,
                lastConnectionFailureEpochMs = baseTime + 60_000L,
                lastConnectionFailureCode = "BACKEND_UNREACHABLE",
                lastConnectionFailureMessage = "HTTP 503",
                recoveryIntervalSeconds = 900,
                nowEpochMs = baseTime + 120_000L
            )
        )
        assertEquals(BackendConnectionState.BACKEND_UNREACHABLE, unreachable.state)

        // Revoked token -> AUTHENTICATION_FAILED
        val authFailed = ConnectionStatusEvaluator.evaluate(
            ConnectionEvaluationInput(
                isPaired = true,
                tokenRevoked = true,
                gatewayEnabled = false,
                isSyncing = false,
                internetConnected = true,
                lastSuccessfulSyncEpochMs = baseTime,
                lastSyncReason = SyncReason.PUSH,
                lastSyncReady = true,
                lastConnectionFailureEpochMs = baseTime + 30_000L,
                lastConnectionFailureCode = "REVOKED_DEVICE_TOKEN",
                lastConnectionFailureMessage = "401",
                recoveryIntervalSeconds = 900,
                nowEpochMs = baseTime + 60_000L
            )
        )
        assertEquals(BackendConnectionState.AUTHENTICATION_FAILED, authFailed.state)

        // Never synced while enabled -> STALE_SYNC_OVERDUE (NOT CONNECTED or READY merely because Firebase exists)
        val neverSynced = ConnectionStatusEvaluator.evaluate(
            ConnectionEvaluationInput(
                isPaired = true,
                tokenRevoked = false,
                gatewayEnabled = true,
                isSyncing = false,
                internetConnected = true,
                lastSuccessfulSyncEpochMs = null,
                lastSyncReason = null,
                lastSyncReady = null,
                lastConnectionFailureEpochMs = null,
                lastConnectionFailureCode = null,
                lastConnectionFailureMessage = null,
                recoveryIntervalSeconds = 900,
                nowEpochMs = baseTime
            )
        )
        assertEquals(BackendConnectionState.STALE_SYNC_OVERDUE, neverSynced.state)
        assertFalse(neverSynced.isHealthyForIdle)
    }

    // 2. Process restart restores truthful READY_AWAITING_WAKEUP state + sanitized persisted diagnostics
    @Test
    fun `process restart restores READY_AWAITING_WAKEUP instead of OFFLINE and preserves sanitized logs on disk`() = runTest {
        pairAndEnableGateway()
        assertEquals(BackendConnectionState.CONNECTED_RECENTLY_SYNCED, coordinator.sessionStatus.value.connectionState)

        // Record a diagnostic entry containing sensitive values to verify on-disk masking
        diagnostics.logPush(
            title = "FCM_WAKE_RECEIVED",
            summary = "Wake received",
            payload = """{"deviceToken":"SUPER_SECRET_TOKEN","to":"01712345678","otp":"998877"}"""
        )

        // Advance clock 7 minutes (Note 14 16:46 -> 16:53 gap) & simulate OS process kill + recreation
        currentTimeMs += 7 * 60_000L
        val recreatedScheduler = TestWorkScheduler()
        val recreatedDiagnostics = DiagnosticLogStore(clock = { currentTimeMs }, storageFile = diagFile)
        val recreatedCoordinator = buildCoordinator(recreatedScheduler, recreatedDiagnostics)

        recreatedCoordinator.ensureStartupRestored()

        val status = recreatedCoordinator.sessionStatus.value
        assertTrue(status.gatewayEnabled)
        assertEquals(BackendConnectionState.READY_AWAITING_WAKEUP, status.connectionState)
        assertTrue(status.isConnected)
        assertNotNull(status.lastSyncEpochMs)
        // Cold-start startup restore MUST use forceUpdate=false (KEEP) so periodic timer is not disturbed
        assertEquals(listOf(false), recreatedScheduler.periodicForceUpdates)

        // Verify persisted sanitized logs survived recreation with secrets masked
        assertTrue(recreatedDiagnostics.logs.value.any { it.title == "FCM_WAKE_RECEIVED" })
        val diskText = diagFile.readText()
        assertFalse("Device token must NEVER be written to disk logs", diskText.contains("SUPER_SECRET_TOKEN"))
        assertFalse("Raw BD mobile must NEVER be written to disk logs", diskText.contains("01712345678"))
        assertFalse("Raw OTP must NEVER be written to disk logs", diskText.contains("998877"))
    }

    // 3 & 8. FCM-triggered worker execution & full background operation with ZERO Activity or ViewModel
    @Test
    fun `FCM wake-up triggers WorkManager GatewaySyncWorker to claim, authorize, dispatch SMS and upload events without any Activity`() = runTest {
        pairAndEnableGateway()
        fakeApi.syncRequests.clear()

        val realWorkScheduler = WorkManagerGatewayScheduler(app, diagnostics)
        val headlessCoordinator = buildCoordinator(realWorkScheduler, diagnostics)
        headlessCoordinator.ensureStartupRestored()

        // Wire Application container (no Activity, no ViewModel instantiated!)
        app.container.preferencesRepository = preferencesRepository
        app.container.credentialStorage = credentialStorage
        app.container.telemetryProvider = telemetryProvider
        app.container.diagnosticLogStore = diagnostics
        app.container.workScheduler = realWorkScheduler
        app.container.gatewayCoordinator = headlessCoordinator

        val queued = fakeApi.enqueueJob(
            toE164 = "+8801711000001",
            message = "Headless FCM background SMS"
        )

        // Deliver a real RemoteMessage to TukriFirebaseMessagingService
        val fcmService = Robolectric.buildService(TukriFirebaseMessagingService::class.java).create().get()
        val remoteMessage = RemoteMessage.Builder("785150209403@fcm.googleapis.com")
            .setMessageId("msg-v202-1")
            .addData("type", "sms_jobs_available")
            .addData("version", "2")
            .addData("pendingCount", "1")
            .build()
        fcmService.onMessageReceived(remoteMessage)

        assertTrue(preferencesRepository.getSnapshot().pendingWakeUpSync)
        assertTrue(diagnostics.logs.value.any { it.title == "FCM_WAKE_RECEIVED" })
        assertTrue(diagnostics.logs.value.any { it.title == "WAKE_PERSISTED" })
        assertTrue(diagnostics.logs.value.any { it.title == "WORK_ENQUEUE_REQUESTED" })
        assertTrue(diagnostics.logs.value.any { it.title == "WORK_ENQUEUE_SUCCEEDED" })

        val wm = WorkManager.getInstance(app)
        val enqueuedInfos = wm.getWorkInfosForUniqueWork(WorkManagerGatewayScheduler.UNIQUE_SYNC_WORK_NAME)
            .get(3, TimeUnit.SECONDS)
        assertTrue("Real WorkManager unique sync work must be enqueued", enqueuedInfos.isNotEmpty())
        assertEquals(WorkInfo.State.ENQUEUED, enqueuedInfos.first().state)

        // Execute the real GatewaySyncWorker directly via TestListenableWorkerBuilder (zero Activity!)
        val worker = TestListenableWorkerBuilder<GatewaySyncWorker>(app)
            .setInputData(workDataOf(GatewaySyncWorker.KEY_SYNC_REASON to SyncReason.PUSH.wireValue))
            .build()
        val workerResult = worker.doWork()
        assertEquals(ListenableWorker.Result.success(), workerResult)

        // Verify full sync -> begin -> dispatch -> event pipeline
        assertEquals(1, fakeApi.syncRequests.size)
        assertEquals(SyncReason.PUSH.wireValue, fakeApi.syncRequests.first().reason)
        assertEquals(1, fakeApi.beginRequests.size)
        assertEquals(1, smsDispatcher.realDispatchCalls.size)
        assertEquals("+8801711000001", smsDispatcher.realDispatchCalls.first().to)
        assertFalse("Pending wake-up must be cleared after successful sync", preferencesRepository.getSnapshot().pendingWakeUpSync)

        // Simulate native sent + delivered callbacks and upload events
        messageRepository.recordSegmentSentCallback(queued.jobId, 0, Activity.RESULT_OK, true, null, null)
        messageRepository.recordSegmentDeliveryCallback(queued.jobId, 0, Activity.RESULT_OK, true)
        val uploaded = headlessCoordinator.flushPendingRemoteEvents()
        assertEquals(2, uploaded)

        val logTitles = diagnostics.logs.value.map { it.title }.toSet()
        assertTrue("Missing WORK_STARTED", "WORK_STARTED" in logTitles)
        assertTrue("Missing BACKEND_SYNC_STARTED", "BACKEND_SYNC_STARTED" in logTitles)
        assertTrue("Missing BACKEND_SYNC_SUCCEEDED", "BACKEND_SYNC_SUCCEEDED" in logTitles)
        assertTrue("Missing JOB_CLAIMED", "JOB_CLAIMED" in logTitles)
        assertTrue("Missing DISPATCH_AUTHORIZED", "DISPATCH_AUTHORIZED" in logTitles)
        assertTrue("Missing EVENT_UPLOAD_SUCCEEDED", "EVENT_UPLOAD_SUCCEEDED" in logTitles)
    }

    // 4. Real WorkManager unique work chain recovery (CANCELLED / existing ENQUEUED never blocks PUSH)
    @Test
    fun `WorkManagerGatewayScheduler replaces CANCELLED or stale ENQUEUED unique work chain on fresh PUSH wake-up`() {
        val scheduler = WorkManagerGatewayScheduler(app, diagnostics)
        val wm = WorkManager.getInstance(app)

        // 1. Enqueue initial work then cancel it (leaving historical CANCELLED chain)
        val first = scheduler.enqueueImmediateSync(SyncReason.RECOVERY, replaceExisting = false)
        assertTrue(first.succeeded)
        wm.cancelUniqueWork(WorkManagerGatewayScheduler.UNIQUE_SYNC_WORK_NAME).result.get(3, TimeUnit.SECONDS)

        val cancelledInfos = wm.getWorkInfosForUniqueWork(WorkManagerGatewayScheduler.UNIQUE_SYNC_WORK_NAME)
            .get(3, TimeUnit.SECONDS)
        assertEquals(WorkInfo.State.CANCELLED, cancelledInfos.first().state)

        // 2. Fresh PUSH wake-up MUST detect CANCELLED chain and use REPLACE so new work is ENQUEUED
        val pushAfterCancel = scheduler.enqueueImmediateSync(SyncReason.PUSH, replaceExisting = false)
        assertTrue(pushAfterCancel.succeeded)
        assertEquals("REPLACE", pushAfterCancel.policy)

        val snapshot = scheduler.inspectWorkStatus()
        assertEquals("ENQUEUED", snapshot.uniqueSyncState)
        assertEquals(pushAfterCancel.workId, snapshot.uniqueSyncWorkId)

        // 3. Another urgent PUSH replacing an enqueued work also succeeds cleanly
        val secondPush = scheduler.enqueueImmediateSync(SyncReason.PUSH, replaceExisting = false)
        assertTrue(secondPush.succeeded)
        assertEquals("REPLACE", secondPush.policy)

        // 4. Periodic recovery uses KEEP when already scheduled and forceUpdate=false
        scheduler.schedulePeriodicRecovery(900, forceUpdate = true)
        val periodicBefore = wm.getWorkInfosForUniqueWork(WorkManagerGatewayScheduler.UNIQUE_PERIODIC_RECOVERY_NAME)
            .get(3, TimeUnit.SECONDS)
        assertEquals(1, periodicBefore.size)
        val originalPeriodicId = periodicBefore.first().id

        scheduler.schedulePeriodicRecovery(900, forceUpdate = false)
        val periodicAfter = wm.getWorkInfosForUniqueWork(WorkManagerGatewayScheduler.UNIQUE_PERIODIC_RECOVERY_NAME)
            .get(3, TimeUnit.SECONDS)
        assertEquals("KEEP must preserve existing periodic recovery work", originalPeriodicId, periodicAfter.first().id)
    }

    // 5. Durable pending wake persistence across enqueue failure, HTTP failure, and mid-flight newer wake-up
    @Test
    fun `pending wake-up survives enqueue failure, HTTP failure, and mid-flight concurrent FCM wake-up`() = runTest {
        pairAndEnableGateway()
        fakeApi.syncRequests.clear()

        // Case A: Enqueue fails after WAKE_PERSISTED -> pendingWakeUpSync remains true for restart recovery
        fakeScheduler.failNextEnqueue = true
        coordinator.onPushWakeUpReceived()
        assertTrue(preferencesRepository.getSnapshot().pendingWakeUpSync)

        // Case B: HTTP fails during sync -> pendingWakeUpSync MUST NOT be cleared prematurely
        fakeApi.simulateNetworkFailure = true
        val failedOutcome = coordinator.runSyncCycle(SyncReason.PUSH)
        assertTrue(failedOutcome is SyncCycleOutcome.TransientFailure)
        assertTrue("HTTP failure must preserve pendingWakeUpSync on disk", preferencesRepository.getSnapshot().pendingWakeUpSync)

        // Case C: Mid-flight newer FCM wake-up arrives while HTTP is in progress -> must NOT be erased by older sync pass
        fakeApi.simulateNetworkFailure = false
        val syncEntered = CompletableDeferred<Unit>()
        val releaseSync = CompletableDeferred<Unit>()
        var firstCall = true
        fakeApi.enqueueJob("+8801711000001", "Job 1")
        fakeApi.onSyncCalled = {
            if (firstCall) {
                firstCall = false
                syncEntered.complete(Unit)
                while (!releaseSync.isCompleted) Thread.sleep(5)
            }
        }

        val running = async(Dispatchers.Default) {
            coordinator.runSyncCycle(SyncReason.PUSH)
        }
        syncEntered.await()

        // Advance clock by 2 seconds so newer wake-up has strictly newer timestamp
        currentTimeMs += 2_000L
        fakeApi.enqueueJob("+8801711000001", "Job 2 arriving mid-HTTP")
        coordinator.onPushWakeUpReceived()
        releaseSync.complete(Unit)

        val completed = running.await()
        fakeApi.onSyncCalled = null
        assertTrue(completed is SyncCycleOutcome.Completed)
        assertEquals("Both initial and mid-flight jobs must be processed", 2, smsDispatcher.realDispatchCalls.size)
        assertFalse("After all passes succeed, pendingWakeUpSync clears cleanly", preferencesRepository.getSnapshot().pendingWakeUpSync)
    }

    // 6. Delayed & failed backend requests persist BACKEND_UNREACHABLE, retry without FAILED chain, and recover
    @Test
    fun `failed backend sync persists BACKEND_UNREACHABLE across restart, retries cleanly in worker, and recovers on success`() = runTest {
        pairAndEnableGateway()
        fakeApi.simulateNetworkFailure = true

        app.container.diagnosticLogStore = diagnostics
        app.container.workScheduler = fakeScheduler
        app.container.gatewayCoordinator = coordinator

        // First attempt returns Result.retry() and logs BACKEND_SYNC_FAILED + WORK_BLOCKED_OR_DELAYED
        val workerAttempt1 = TestListenableWorkerBuilder<GatewaySyncWorker>(app)
            .setInputData(workDataOf(GatewaySyncWorker.KEY_SYNC_REASON to SyncReason.PUSH.wireValue))
            .setRunAttemptCount(0)
            .build()
        assertEquals(ListenableWorker.Result.retry(), workerAttempt1.doWork())
        assertEquals(BackendConnectionState.BACKEND_UNREACHABLE, coordinator.sessionStatus.value.connectionState)
        assertTrue(diagnostics.logs.value.any { it.title == "BACKEND_SYNC_FAILED" })
        assertTrue(diagnostics.logs.value.any { it.title == "WORK_BLOCKED_OR_DELAYED" })

        // Exhausted attempt returns Result.success() (NEVER Result.failure() so unique work chain cannot permanently stall!)
        val workerAttemptMax = TestListenableWorkerBuilder<GatewaySyncWorker>(app)
            .setInputData(workDataOf(GatewaySyncWorker.KEY_SYNC_REASON to SyncReason.PUSH.wireValue))
            .setRunAttemptCount(5)
            .build()
        assertEquals(ListenableWorker.Result.success(), workerAttemptMax.doWork())

        // Process restart preserves BACKEND_UNREACHABLE truthfully
        val recreated = buildCoordinator()
        recreated.ensureStartupRestored()
        assertEquals(BackendConnectionState.BACKEND_UNREACHABLE, recreated.sessionStatus.value.connectionState)

        // Backend recovers -> subsequent sync transitions back to CONNECTED_RECENTLY_SYNCED
        fakeApi.simulateNetworkFailure = false
        currentTimeMs += 30_000L
        val recovered = recreated.runSyncCycle(SyncReason.RECOVERY)
        assertTrue(recovered is SyncCycleOutcome.Completed)
        assertEquals(BackendConnectionState.CONNECTED_RECENTLY_SYNCED, recreated.sessionStatus.value.connectionState)
        assertTrue(recreated.sessionStatus.value.isConnected)
    }

    // 7. Dashboard foreground refresh is zero-HTTP when healthy idle and deduplicated (60s cooldown) when justified
    @Test
    fun `Dashboard foreground refresh skips HTTP when healthy idle and deduplicates justified refresh within 60s`() = runTest {
        pairAndEnableGateway()
        fakeApi.syncRequests.clear()

        // 7 minutes idle -> healthy READY_AWAITING_WAKEUP -> Dashboard open triggers ZERO HTTP calls
        currentTimeMs += 7 * 60_000L
        coordinator.refreshDashboardReadinessIfJustified()
        assertEquals(BackendConnectionState.READY_AWAITING_WAKEUP, coordinator.sessionStatus.value.connectionState)
        assertEquals("Healthy idle Dashboard open must not spam /sync", 0, fakeApi.syncRequests.size)

        // Advance to 35 minutes -> STALE_SYNC_OVERDUE -> Dashboard open triggers ONE justified refresh
        currentTimeMs += 28 * 60_000L
        coordinator.refreshDashboardReadinessIfJustified()
        assertEquals(1, fakeApi.syncRequests.size)
        assertEquals(BackendConnectionState.CONNECTED_RECENTLY_SYNCED, coordinator.sessionStatus.value.connectionState)

        // Immediate second Dashboard open with pending wake-up within 60s cooldown -> deduplicated (0 extra HTTP)
        preferencesRepository.markPendingWakeUp(SyncReason.PUSH, currentTimeMs)
        currentTimeMs += 5_000L
        coordinator.refreshDashboardReadinessIfJustified()
        assertEquals("60s foreground refresh cooldown must deduplicate rapid resumes", 1, fakeApi.syncRequests.size)

        // After 61s cooldown with pending wake-up still set -> justified refresh runs once
        currentTimeMs += 61_000L
        coordinator.refreshDashboardReadinessIfJustified()
        assertEquals(2, fakeApi.syncRequests.size)
    }

    // 8b. DiagnosticMasker redacts local BD numbers, +880 numbers, OTPs, tokens, and FIDs
    @Test
    fun `DiagnosticMasker redacts local BD numbers, international numbers, OTPs, bearer tokens, and FIDs`() {
        val raw = """Authorization: Bearer tok_secret_999 {"target":"fid_secret_abc123","to":"01812345678","alt":"+8801711223344","otp":"482910"}"""
        val masked = DiagnosticMasker.sanitize(raw)!!
        assertFalse(masked.contains("tok_secret_999"))
        assertFalse(masked.contains("fid_secret_abc123"))
        assertFalse(masked.contains("01812345678"))
        assertFalse(masked.contains("01711223344"))
        assertFalse(masked.contains("482910"))
    }

    private suspend fun pairAndEnableGateway() {
        preferencesRepository.setSelectedSim(subscriptionId = 101, slotIndex = 0)
        val pair = coordinator.pairDevice(
            FakeGatewayApiClient.TEST_BASE_URL,
            "Note 14 Gateway",
            FakeGatewayApiClient.DEFAULT_PAIRING_CODE
        )
        assertTrue(pair is ApiResult.Success)
        val enabled = coordinator.enableGateway()
        assertTrue(enabled.isSuccess)
    }
}
