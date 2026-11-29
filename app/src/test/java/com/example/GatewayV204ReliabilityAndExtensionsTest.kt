package com.example

import android.Manifest
import android.app.Activity
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.os.Build
import android.os.Bundle
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.work.ListenableWorker
import androidx.work.testing.TestListenableWorkerBuilder
import com.example.data.local.AppDatabase
import com.example.data.local.MessageRecordEntity
import com.example.data.local.MessageRepository
import com.example.data.network.ApiResult
import com.example.data.network.BeginJobResponseData
import com.example.data.network.GatewaySyncRequest
import com.example.data.network.GatewaySyncResponseData
import com.example.data.network.HttpGatewayApiClient
import com.example.data.network.JobEventResponseData
import com.example.data.network.ReleaseJobResponseData
import com.example.data.prefs.AppPreferencesRepository
import com.example.diagnostics.DiagnosticLogStore
import com.example.diagnostics.DiagnosticSeverity
import com.example.domain.DeepIdleEnvironmentSnapshot
import com.example.domain.DeliveryConfirmationStatus
import com.example.domain.DispatchMode
import com.example.domain.GatewayErrorCode
import com.example.domain.MessageSource
import com.example.domain.MessageStatus
import com.example.domain.SafetyLimits
import com.example.domain.SyncReason
import com.example.gateway.EventSyncWorker
import com.example.gateway.GatewayCoordinator
import com.example.gateway.JobClaimService
import com.example.gateway.SyncCycleOutcome
import com.example.push.GatewayNotificationHelper
import com.example.push.PushRegistrationManager
import com.example.push.TukriFirebaseMessagingService
import com.example.push.UrgentNotificationPostResult
import com.example.telephony.DeliveryReportOutcome
import com.example.telephony.DeliveryReportParser
import com.google.firebase.messaging.RemoteMessage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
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
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.time.Instant
import java.util.UUID

/**
 * Comprehensive V2.0.4 regression & reliability suite covering Parts A1–A9, B1–B4, and D1–D10.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class GatewayV204ReliabilityAndExtensionsTest {

    private lateinit var app: TukriGatewayApp
    private lateinit var database: AppDatabase
    private lateinit var messageRepository: MessageRepository
    private lateinit var dsFile: File
    private lateinit var diagFile: File
    private lateinit var preferencesRepository: AppPreferencesRepository
    private lateinit var credentialStorage: TestCredentialStorage
    private lateinit var telemetryProvider: TestTelemetryProvider
    private lateinit var fakeApi: FakeGatewayApiClient
    private lateinit var smsDispatcher: TestSmsDispatcher
    private lateinit var diagnostics: DiagnosticLogStore
    private lateinit var fakePushProvider: TestPushTargetProvider
    private lateinit var pushManager: PushRegistrationManager
    private lateinit var fakeScheduler: TestWorkScheduler
    private lateinit var coordinator: GatewayCoordinator

    private var currentTimeMs = 1_760_500_000_000L
    private var processStartMs = 1_760_499_900_000L

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        GatewayNotificationHelper.resetCooldownForTest()
        database = Room.inMemoryDatabaseBuilder(app, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        messageRepository = MessageRepository(database, clock = { currentTimeMs })
        dsFile = File(app.cacheDir, "v204_test_${UUID.randomUUID()}.preferences_pb")
        diagFile = File(app.cacheDir, "v204_diag_${UUID.randomUUID()}.json")
        preferencesRepository = AppPreferencesRepository(
            PreferenceDataStoreFactory.create(
                scope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
                produceFile = { dsFile }
            )
        )
        credentialStorage = TestCredentialStorage()
        telemetryProvider = TestTelemetryProvider(
            GatewayIntegrationRobolectricTest.physicalReadyTelemetry().copy(
                deepIdleSnapshot = DeepIdleEnvironmentSnapshot(
                    isDeviceIdleMode = false,
                    isPowerSaveMode = false,
                    isIgnoringBatteryOptimizations = true,
                    isBackgroundRestricted = false,
                    isDataSaverRestricting = false,
                    appStandbyBucket = 10,
                    appStandbyBucketLabel = "ACTIVE",
                    isCharging = true,
                    chargingSourceLabel = "AC",
                    chargingWireValue = "ac",
                    lastExitReason = "EXIT_SELF",
                    internetConnected = true,
                    networkValidated = true,
                    networkType = "wifi",
                    notificationsEnabled = true,
                    urgentChannelEnabled = true,
                    urgentChannelImportance = NotificationManager.IMPORTANCE_HIGH,
                    playServicesAvailable = true,
                    playServicesVersionCode = 261_300_000L,
                    playServicesSupportsFid = true
                )
            )
        )
        fakeApi = FakeGatewayApiClient(clock = { currentTimeMs })
        smsDispatcher = TestSmsDispatcher()
        diagnostics = DiagnosticLogStore(clock = { currentTimeMs }, storageFile = diagFile)
        fakePushProvider = TestPushTargetProvider()
        pushManager = PushRegistrationManager(
            preferencesRepository = preferencesRepository,
            credentialStorage = credentialStorage,
            gatewayApi = fakeApi,
            pushTargetProvider = fakePushProvider,
            diagnosticLogStore = diagnostics,
            clock = { currentTimeMs }
        )
        fakeScheduler = TestWorkScheduler()
        coordinator = buildCoordinator()
    }

    private fun buildCoordinator(procStartProvider: () -> Long = { processStartMs }): GatewayCoordinator =
        GatewayCoordinator(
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
            processStartWallTimeProvider = procStartProvider
        )

    private fun wireContainer() {
        app.container.messageRepository = messageRepository
        app.container.preferencesRepository = preferencesRepository
        app.container.credentialStorage = credentialStorage
        app.container.telemetryProvider = telemetryProvider
        app.container.diagnosticLogStore = diagnostics
        app.container.pushRegistrationManager = pushManager
        app.container.workScheduler = fakeScheduler
        app.container.gatewayCoordinator = coordinator
    }

    private suspend fun pairAndEnable() {
        preferencesRepository.setSelectedSim(subscriptionId = 101, slotIndex = 0)
        assertTrue(
            coordinator.pairDevice(
                FakeGatewayApiClient.TEST_BASE_URL,
                "Redmi Note 14",
                FakeGatewayApiClient.DEFAULT_PAIRING_CODE
            ) is ApiResult.Success
        )
        pushManager.onFcmInstallationRegistered("fid_v204_registered_1234567890")
        assertTrue(coordinator.enableGateway().isSuccess)
        fakeApi.syncRequests.clear()
        fakeApi.releaseRequests.clear()
        fakeApi.beginRequests.clear()
        fakeScheduler.immediateReasons.clear()
    }

    @After
    fun tearDown() {
        database.close()
        dsFile.delete()
        diagFile.delete()
        GatewayNotificationHelper.resetCooldownForTest()
    }

    // D1: EventSyncWorker does not clobber live submitting job; crash recovery is process-start gated & >90s;
    // late callbacks refine UNKNOWN -> SENT -> DELIVERED without resending.
    @Test
    fun d1_eventSyncWorkerPreservesLiveSubmitting_andLateCallbacksRefineUnknownWithoutResend() = runTest {
        pairAndEnable()
        wireContainer()

        val job = fakeApi.enqueueJob("+8801711000001", "Live dispatch awaiting callback")
        coordinator.runSyncCycle(SyncReason.PUSH)
        assertEquals(1, smsDispatcher.realDispatchCalls.size)
        assertEquals(MessageStatus.SUBMITTING.wireValue, messageRepository.getById(job.jobId)?.status)

        // EventSyncWorker runs while SMS is still awaiting its SENT PendingIntent -> must NOT mark UNKNOWN
        val eventWorker = TestListenableWorkerBuilder<EventSyncWorker>(app).build()
        assertEquals(ListenableWorker.Result.success(), eventWorker.doWork())
        assertEquals(
            "EventSyncWorker must never mark live in-flight SUBMITTING job as UNKNOWN",
            MessageStatus.SUBMITTING.wireValue,
            messageRepository.getById(job.jobId)?.status
        )

        // Fresh process start BEFORE 90s elapsed -> still must not recover prematurely
        val postDispatchProcessStart = currentTimeMs + 5_000L
        currentTimeMs += 20_000L
        val earlyRestartCoord = buildCoordinator { postDispatchProcessStart }
        earlyRestartCoord.runCrashAndTimeoutRecovery()
        assertEquals(
            "Crash recovery must wait until row is older than 90s",
            MessageStatus.SUBMITTING.wireValue,
            messageRepository.getById(job.jobId)?.status
        )

        // Advance past 90s and run process-start recovery -> transitions to UNKNOWN once
        currentTimeMs += SafetyLimits.SUBMISSION_CALLBACK_TIMEOUT_MS
        val restartedCoord = buildCoordinator { postDispatchProcessStart }
        restartedCoord.runCrashAndTimeoutRecovery()
        val unknownRec = messageRepository.getById(job.jobId)!!
        assertEquals(MessageStatus.UNKNOWN.wireValue, unknownRec.status)
        assertEquals(GatewayErrorCode.UNKNOWN_SUBMISSION_OUTCOME.wireCode, unknownRec.errorCode)

        // Late SENT callback refines UNKNOWN -> SENT and enqueues a new 'sent' event without resending SMS
        messageRepository.recordSegmentSentCallback(job.jobId, 0, Activity.RESULT_OK, true, null, null)
        val refinedSent = messageRepository.getById(job.jobId)!!
        assertEquals(MessageStatus.SENT.wireValue, refinedSent.status)
        assertNull(refinedSent.errorCode)

        // Late DELIVERED callback refines SENT -> DELIVERED
        messageRepository.recordSegmentDeliveryCallback(job.jobId, 0, Activity.RESULT_OK, true)
        val refinedDelivered = messageRepository.getById(job.jobId)!!
        assertEquals(MessageStatus.DELIVERED.wireValue, refinedDelivered.status)
        val pendingStatuses = messageRepository.getPendingRemoteEvents().map { it.status }
        assertTrue(pendingStatuses.contains("unknown"))
        assertTrue(pendingStatuses.contains("sent"))
        assertTrue(pendingStatuses.contains("delivered"))
        assertEquals("Never resend SMS after late callback refinement", 1, smsDispatcher.realDispatchCalls.size)
    }

    // D2: 3GPP GSM SMS-STATUS-REPORT PDU parsing (0x00 Delivered, 0x20 Pending, 0x46 PermanentFailure, missing/corrupt Unconfirmed)
    @Test
    fun d2_deliveryReportParser_handles3gppStatusBytesAccurately() = runTest {
        // Construct valid 3GPP SMS-STATUS-REPORT PDUs (with 0-length SMSC header):
        // [0]=0x00 (SMSC len=0), [1]=0x06 (TP-MTI=SMS-STATUS-REPORT), [2]=0x01 (TP-MR),
        // [3]=0x04 (4 digits), [4]=0x81 (TOA), [5..6]=0x21,0x43 (recipient digits),
        // [7..13]=SCTS (7 bytes), [14..20]=DT (7 bytes), [21]=TP-Status
        fun build3gppStatusReportPdu(tpStatus: Int): ByteArray = byteArrayOf(
            0x00, 0x06, 0x01,
            0x04, 0x81.toByte(), 0x21, 0x43,
            0x62, 0x11, 0x82.toByte(), 0x21, 0x00, 0x00, 0x00,
            0x62, 0x11, 0x82.toByte(), 0x21, 0x00, 0x05, 0x00,
            tpStatus.toByte()
        )

        val delivered = DeliveryReportParser.parse(build3gppStatusReportPdu(0x00), "3gpp")
        assertTrue(delivered is DeliveryReportOutcome.Delivered)
        assertEquals(0x00, (delivered as DeliveryReportOutcome.Delivered).tpStatus)

        val pending = DeliveryReportParser.parse(build3gppStatusReportPdu(0x20), "3gpp")
        assertTrue(pending is DeliveryReportOutcome.Pending)
        assertEquals(0x20, (pending as DeliveryReportOutcome.Pending).tpStatus)

        val permFail = DeliveryReportParser.parse(build3gppStatusReportPdu(0x46), "3gpp")
        assertTrue(permFail is DeliveryReportOutcome.PermanentFailure)
        assertEquals(0x46, (permFail as DeliveryReportOutcome.PermanentFailure).tpStatus)

        assertTrue(DeliveryReportParser.parse(null, "3gpp") is DeliveryReportOutcome.Unconfirmed)
        assertTrue(DeliveryReportParser.parse(byteArrayOf(0x01, 0x02), "3gpp") is DeliveryReportOutcome.Unconfirmed)

        // Verify pending status report does not finalize a SENT record, and permanent failure preserves SENT
        val msgId = "dlr-test-1"
        messageRepository.upsertMessage(
            MessageRecordEntity(
                id = msgId, source = MessageSource.REMOTE.wireValue, jobId = msgId, attemptId = "att-dlr",
                recipientE164 = "+8801711000001", maskedRecipient = "+88017******01",
                messageBody = "DLR test", encoding = "GSM-7", segmentCount = 1,
                mode = DispatchMode.REAL.wireValue, simSubscriptionId = 101, simSlotIndex = 0,
                simDisplayName = "SIM 1", status = MessageStatus.SENT.wireValue,
                dispatchIntentCommitted = true, authorizedUntilEpochMs = null, expiresAtEpochMs = null,
                leaseExpiresAtEpochMs = null, sentParts = 1, deliveredParts = 0, failedParts = 0,
                deliveryConfirmationStatus = DeliveryConfirmationStatus.PENDING.name,
                errorCode = null, errorMessage = null, createdAtEpochMs = currentTimeMs,
                sentAtEpochMs = currentTimeMs, deliveredAtEpochMs = null, updatedAtEpochMs = currentTimeMs
            )
        )
        messageRepository.initializeSegments(msgId, 1)
        messageRepository.recordSegmentDeliveryPending(msgId, 0, 0x20)
        assertEquals(MessageStatus.SENT.wireValue, messageRepository.getById(msgId)?.status)
        assertEquals(DeliveryConfirmationStatus.PENDING.name, messageRepository.getById(msgId)?.deliveryConfirmationStatus)
        assertTrue("Pending DLR must not emit delivered event", messageRepository.getPendingRemoteEvents().isEmpty())

        messageRepository.recordSegmentDeliveryCallback(msgId, 0, 0x46, delivered = false)
        assertEquals("Permanent DLR failure must preserve SENT status", MessageStatus.SENT.wireValue, messageRepository.getById(msgId)?.status)
        assertEquals(DeliveryConfirmationStatus.UNAVAILABLE.name, messageRepository.getById(msgId)?.deliveryConfirmationStatus)
        assertTrue("Permanent DLR failure must not emit delivered event", messageRepository.getPendingRemoteEvents().isEmpty())
    }

    // D3: Non-retryable 4xx event codes close permanently and NEVER block newer events for same attemptId;
    // 503 EVENT_RETRY / 408 / 429 / 500 stay pending and retry.
    @Test
    fun d3_eventUpload_closesNonRetryable4xxWithoutBlockingAttempt_andRetries503EventRetry() = runTest {
        pairAndEnable()

        val attemptId = "att-shared-1"
        val ev1 = messageRepository.enqueueRemoteEvent("j1", "j1", attemptId, MessageStatus.UNKNOWN, 0, 0, 0, "CALLBACK_TIMEOUT")
        currentTimeMs += 1000L
        val ev2 = messageRepository.enqueueRemoteEvent("j1", "j1", attemptId, MessageStatus.SENT, 1, 0, 0, null)
        currentTimeMs += 1000L
        val ev3 = messageRepository.enqueueRemoteEvent("j2", "j2", "att-2", MessageStatus.SENT, 1, 0, 0, null)
        currentTimeMs += 1000L
        val ev4 = messageRepository.enqueueRemoteEvent("j3", "j3", "att-3", MessageStatus.SENT, 1, 0, 0, null)
        currentTimeMs += 1000L
        val ev5 = messageRepository.enqueueRemoteEvent("j4", "j4", "att-4", MessageStatus.SENT, 1, 0, 0, null)

        fakeApi.eventResponseInterceptor = { _, req ->
            when (req.eventId) {
                ev1.eventId -> ApiResult.Failure("EVENT_CONFLICT", "Conflicting event", httpStatus = 409, isConflict = true)
                ev2.eventId -> ApiResult.Success(JobEventResponseData("j1", "sent", Instant.ofEpochMilli(currentTimeMs).toString()))
                ev3.eventId -> ApiResult.Failure("INVALID_EVIDENCE", "Bad segment evidence", httpStatus = 422)
                ev4.eventId -> ApiResult.Failure("NOT_FOUND", "Job purged", httpStatus = 404)
                ev5.eventId -> ApiResult.Failure("EVENT_RETRY", "Temporary D1 contention", httpStatus = 503)
                else -> null
            }
        }

        val uploaded = coordinator.flushPendingRemoteEvents()
        assertEquals("ev2 for the SAME attemptId must succeed even after ev1 got 409 EVENT_CONFLICT", 1, uploaded)

        val remaining = messageRepository.getPendingRemoteEvents()
        assertEquals("Only 503 EVENT_RETRY must remain pending", 1, remaining.size)
        assertEquals(ev5.eventId, remaining.first().eventId)

        // Confirm ev1, ev3, ev4 are marked uploaded=true with rejected error detail in Room
        val j1Events = database.pendingRemoteEventDao().observeByMessageId("j1").first()
        val ev1Row = j1Events.first { it.eventId == ev1.eventId }
        assertTrue(ev1Row.uploaded)
        assertTrue(ev1Row.lastError?.contains("409 EVENT_CONFLICT") == true)

        // On retry, 503 EVENT_RETRY succeeds
        fakeApi.eventResponseInterceptor = null
        assertEquals(1, coordinator.flushPendingRemoteEvents())
        assertTrue(messageRepository.getPendingRemoteEvents().isEmpty())
    }

    // D4: /begin retries up to 3 attempts with identical BeginJobRequest on transient failure;
    // failing all 3 releases with BEGIN_UNCONFIRMED and schedules sync without dispatching SMS; 403 does not retry.
    @Test
    fun d4_beginRetriesTransientFailuresUpTo3Times_andReleasesBeginUnconfirmedOnExhaustion() = runTest {
        pairAndEnable()

        // Case A: First /begin times out, second succeeds -> dispatches SMS once with identical request
        var attemptCounter = 0
        val jobRetryOk = fakeApi.enqueueJob("+8801711000001", "Retry begin ok")
        fakeApi.beginResponseInterceptor = { jobId, req ->
            attemptCounter++
            if (attemptCounter == 1) {
                ApiResult.Failure("NETWORK_ERROR", "Socket timeout", isNetworkError = true)
            } else {
                ApiResult.Success(
                    BeginJobResponseData(
                        jobId = jobId,
                        attemptId = req.attemptId,
                        status = "submitting",
                        authorizedUntil = Instant.ofEpochMilli(currentTimeMs + 45_000L).toString()
                    )
                )
            }
        }
        coordinator.runSyncCycle(SyncReason.PUSH)
        assertEquals(2, fakeApi.beginRequests.size)
        assertEquals(fakeApi.beginRequests[0].second, fakeApi.beginRequests[1].second)
        assertEquals(1, smsDispatcher.realDispatchCalls.size)
        assertTrue("Must not call /release when /begin succeeded", fakeApi.releaseRequests.isEmpty())

        // Case B: All 3 /begin attempts fail transiently -> 0 extra SMS, calls /release with BEGIN_UNCONFIRMED, schedules sync
        fakeApi.beginRequests.clear()
        fakeApi.releaseRequests.clear()
        fakeScheduler.immediateReasons.clear()
        val jobUnconfirmed = fakeApi.enqueueJob("+8801711000001", "Begin always 503")
        fakeApi.beginResponseInterceptor = { _, _ ->
            ApiResult.Failure("INTERNAL_ERROR", "Transient 503", httpStatus = 503)
        }
        coordinator.runSyncCycle(SyncReason.PUSH)
        assertEquals("Should retry /begin up to 3 total attempts", 3, fakeApi.beginRequests.size)
        assertEquals("Never dispatch SMS when /begin is unconfirmed", 1, smsDispatcher.realDispatchCalls.size)
        assertEquals(1, fakeApi.releaseRequests.size)
        assertEquals(jobUnconfirmed.jobId, fakeApi.releaseRequests.first().first)
        assertEquals(GatewayErrorCode.BEGIN_UNCONFIRMED.wireCode, fakeApi.releaseRequests.first().second.errorCode)

        // Case C: Non-retryable 403 -> fails on first attempt, zero retries
        fakeApi.beginRequests.clear()
        fakeApi.releaseRequests.clear()
        fakeApi.enqueueJob("+8801711000001", "Begin 403 forbidden")
        fakeApi.beginResponseInterceptor = { _, _ ->
            ApiResult.Failure("RECIPIENT_NOT_ALLOWLISTED", "Forbidden", httpStatus = 403)
        }
        coordinator.runSyncCycle(SyncReason.PUSH)
        assertEquals("Non-retryable 403 must not retry /begin", 1, fakeApi.beginRequests.size)
        assertEquals(1, smsDispatcher.realDispatchCalls.size)
        fakeApi.beginResponseInterceptor = null
    }

    // D5: Pre-begin local rejection calls /release, marks RELEASED on 200, handles 404 gracefully,
    // and fails closed on untrusted server clock (serverClockOffsetMs == null).
    @Test
    fun d5_preBeginLocalRejectionCallsRelease_andUntrustedClockFailsClosed() = runTest {
        pairAndEnable()

        // 1. Pre-begin airplane mode rejection calls /release with AIRPLANE_MODE and marks local RELEASED
        val jobAirplane = fakeApi.enqueueJob("+8801711000001", "Airplane mode pre-begin")
        telemetryProvider.update(
            telemetryProvider.refresh().copy(airplaneModeOn = true)
        )
        coordinator.jobClaimService.processClaimedJob(
            creds = credentialStorage.loadCredentials()!!,
            api = fakeApi,
            job = jobAirplane,
            expectedSessionToken = 1L
        )
        assertEquals(0, fakeApi.beginRequests.size)
        assertEquals(1, fakeApi.releaseRequests.size)
        assertEquals(GatewayErrorCode.AIRPLANE_MODE.wireCode, fakeApi.releaseRequests.first().second.errorCode)
        assertEquals(MessageStatus.RELEASED.wireValue, messageRepository.getById(jobAirplane.jobId)?.status)
        assertTrue("Released jobs must not emit /events", messageRepository.getPendingRemoteEvents().isEmpty())

        // 2. Backend returning 404 on /release (old backend) is handled gracefully
        fakeApi.releaseRequests.clear()
        fakeApi.releaseResponseInterceptor = { _, _ ->
            ApiResult.Failure("NOT_FOUND", "Endpoint not implemented", httpStatus = 404)
        }
        val job404 = fakeApi.enqueueJob("+8801711000001", "Old backend 404 release")
        coordinator.jobClaimService.processClaimedJob(
            creds = credentialStorage.loadCredentials()!!,
            api = fakeApi,
            job = job404,
            expectedSessionToken = 1L
        )
        assertEquals(1, fakeApi.releaseRequests.size)
        assertEquals(MessageStatus.FAILED.wireValue, messageRepository.getById(job404.jobId)?.status)
        fakeApi.releaseResponseInterceptor = null

        // 3. Untrusted server clock (serverClockOffsetMs == null) fails closed with CLOCK_UNTRUSTED before /begin
        telemetryProvider.update(telemetryProvider.refresh().copy(airplaneModeOn = false))
        val freshCoordinator = buildCoordinator() // Never synced -> serverClockOffsetMs is null
        val jobClock = fakeApi.enqueueJob("+8801711000001", "No clock offset yet")
        fakeApi.releaseRequests.clear()
        freshCoordinator.jobClaimService.processClaimedJob(
            creds = credentialStorage.loadCredentials()!!,
            api = fakeApi,
            job = jobClock,
            expectedSessionToken = 0L
        )
        assertEquals(0, fakeApi.beginRequests.size)
        assertEquals(0, smsDispatcher.realDispatchCalls.size)
        assertEquals(GatewayErrorCode.CLOCK_UNTRUSTED.wireCode, messageRepository.getById(jobClock.jobId)?.errorCode)
        assertEquals(GatewayErrorCode.CLOCK_UNTRUSTED.wireCode, fakeApi.releaseRequests.first().second.errorCode)
    }

    // D6: Sync with B1 diagnostics + B2 wake echo -> 422 INVALID_INPUT -> immediate plain retry preserves job claim;
    // subsequent sync within 6h omits extensions; strict JSON omits null diagnostics/wake keys.
    @Test
    fun d6_syncExtensions422InvalidInputFallback_preservesClaimAndSuppressesFor6Hours() = runTest {
        pairAndEnable()

        // Verify strict JSON serializer omits top-level diagnostics & wake when null while preserving explicit nulls on batteryLevel/simSlot
        val plainJson = HttpGatewayApiClient.encodeSyncRequestStrict(
            HttpGatewayApiClient.defaultJson(),
            GatewaySyncRequest(
                appVersion = BuildConfig.VERSION_NAME,
                batteryLevel = null,
                smsPermission = true,
                ready = true,
                realArmed = true,
                simSlot = null,
                network = "wifi",
                reason = "push",
                claim = true,
                diagnostics = null,
                wake = null
            )
        )
        assertTrue(plainJson.contains("\"batteryLevel\":null"))
        assertTrue(plainJson.contains("\"simSlot\":null"))
        assertFalse("Plain sync JSON must omit 'diagnostics' key", plainJson.contains("\"diagnostics\""))
        assertFalse("Plain sync JSON must omit 'wake' key", plainJson.contains("\"wake\""))

        // Persist a pending FCM wake with messageId so B2 wake echo is attached
        coordinator.recordPendingWakeOnly(
            wakeMessageId = "0:1760500000%abc123",
            receivedAtEpochMs = currentTimeMs,
            originalPriority = "HIGH",
            deliveredPriority = "HIGH",
            deprioritized = false
        )
        val job = fakeApi.enqueueJob("+8801711000001", "Claimed via 422 fallback")

        // Backend rejects any sync with diagnostics or wake via 422 INVALID_INPUT
        fakeApi.syncResponseInterceptor = { req ->
            if (req.diagnostics != null || req.wake != null) {
                ApiResult.Failure("INVALID_INPUT", "Unexpected top-level keys", httpStatus = 422)
            } else {
                null
            }
        }

        val outcome = coordinator.runSyncCycle(SyncReason.PUSH)
        assertTrue(outcome is SyncCycleOutcome.Completed)
        assertEquals("Job must still be claimed and dispatched after 422 fallback", 1, smsDispatcher.realDispatchCalls.size)
        assertEquals(job.jobId, smsDispatcher.realDispatchCalls.first().messageId)

        // First call had diagnostics (all 19 B1 fields) + wake (B2), second call was plain retry
        assertEquals(2, fakeApi.syncRequests.size)
        val extendedReq = fakeApi.syncRequests[0]
        val extendedDiag = extendedReq.diagnostics
        assertNotNull(extendedDiag)
        assertEquals("ac", extendedDiag!!.charging)
        assertEquals("EXIT_SELF", extendedDiag.lastExitReason)
        assertNotNull(extendedReq.wake)
        assertEquals("0:1760500000%abc123", extendedReq.wake!!.messageId)

        val fallbackReq = fakeApi.syncRequests[1]
        assertNull(fallbackReq.diagnostics)
        assertNull(fallbackReq.wake)

        // Subsequent sync 1 hour later must omit extensions automatically (6h memory suppression)
        fakeApi.syncRequests.clear()
        currentTimeMs += 3600_000L
        coordinator.runSyncCycle(SyncReason.RECOVERY)
        assertEquals(1, fakeApi.syncRequests.size)
        assertNull(fakeApi.syncRequests.first().diagnostics)
        assertNull(fakeApi.syncRequests.first().wake)
        fakeApi.syncResponseInterceptor = null
    }

    // D7: Backend pushRegistration="invalid"/"missing" forces push re-registration, rate-limited to once per 10 minutes
    @Test
    fun d7_syncPushRegistrationHint_triggersForcedReRegistrationRateLimitedTo10Min() = runTest {
        pairAndEnable()
        val initialRegTriggers = fakePushProvider.registerTriggerCount

        fakeApi.pushRegistrationStatus = "invalid"
        coordinator.runSyncCycle(SyncReason.RECOVERY)
        assertEquals(
            "pushRegistration=invalid should force FCM re-registration once",
            initialRegTriggers + 1,
            fakePushProvider.registerTriggerCount
        )

        // 2 minutes later -> still within 10-minute cooldown -> no duplicate forced re-registration
        currentTimeMs += 2 * 60_000L
        fakeApi.pushRegistrationStatus = "missing"
        coordinator.runSyncCycle(SyncReason.RECOVERY)
        assertEquals(
            "Forced push re-registration must be rate-limited to once per 10 minutes",
            initialRegTriggers + 1,
            fakePushProvider.registerTriggerCount
        )

        // 11 minutes later -> allowed again
        currentTimeMs += 11 * 60_000L
        coordinator.runSyncCycle(SyncReason.RECOVERY)
        assertEquals(
            "After 10 minutes, forced push re-registration should fire again",
            initialRegTriggers + 2,
            fakePushProvider.registerTriggerCount
        )
    }

    // D8: Notification channel readiness requires IMPORTANCE_HIGH; cooldown calls notify() silently;
    // disabled-gateway HIGH wake posts "Tukri gateway is disabled. Open the app."
    @Test
    fun d8_notificationReadinessRequiresHigh_cooldownNotifiesSilently_andDisabledHighWakePostsMinimalAlert() = runTest {
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val nm = app.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        shadowOf(nm).setNotificationsEnabled(true)

        // Downgrade channel to IMPORTANCE_DEFAULT -> must report NOT ready
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            GatewayNotificationHelper.ensureChannelsCreated(app)
            val channel = nm.getNotificationChannel(GatewayNotificationHelper.CHANNEL_URGENT_GATEWAY_WAKE)!!
            channel.importance = NotificationManager.IMPORTANCE_DEFAULT
            assertFalse(
                "IMPORTANCE_DEFAULT must NOT count as ready for urgent wakes",
                GatewayNotificationHelper.inspectReadiness(app).channelEnabled
            )
            // Restore IMPORTANCE_HIGH -> ready
            channel.importance = NotificationManager.IMPORTANCE_HIGH
            assertTrue(GatewayNotificationHelper.inspectReadiness(app).channelEnabled)
        }

        // Cooldown call still invokes notify() silently (PostedSilent)
        var t = 1_760_600_000_000L
        assertEquals(
            UrgentNotificationPostResult.Posted,
            GatewayNotificationHelper.postUrgentWakeNotificationIfEligible(app, 1, diagnostics, clock = { t })
        )
        t += 5_000L
        assertEquals(
            UrgentNotificationPostResult.PostedSilent,
            GatewayNotificationHelper.postUrgentWakeNotificationIfEligible(app, 2, diagnostics, clock = { t })
        )
        assertTrue(shadowOf(nm).allNotifications.isNotEmpty())

        // Disabled-gateway HIGH FCM wake posts "Tukri gateway is disabled. Open the app."
        nm.cancelAll()
        wireContainer()
        val bundle = Bundle().apply {
            putString("google.original_priority", "high")
            putString("google.delivered_priority", "high")
            putString("type", "sms_jobs_available")
            putString("version", "2")
        }
        val fcmService = Robolectric.buildService(TukriFirebaseMessagingService::class.java).create().get()
        fcmService.onMessageReceived(RemoteMessage(bundle))

        val disabledText = shadowOf(nm).allNotifications.joinToString(" ") { n ->
            "${n.extras.getString("android.title")} ${n.extras.getString("android.text")}"
        }
        assertTrue(
            "Disabled HIGH wake must post minimal alert text, got: $disabledText",
            disabledText.contains("Tukri gateway is disabled. Open the app.")
        )
    }

    // D9: Separate telemetry ring does not evict main logs; allowlisted HTTP metadata logs zero secrets;
    // terminal remote event upload redacts content; 7-day remote prune removes old remote rows.
    @Test
    fun d9_separateTelemetryRing_allowlistedHttpLogs_remoteRedactionAnd7DayPrune() = runTest {
        // 1. Separate telemetry ring: 120 telemetry logs must NOT evict main push/HTTP/service logs
        diagnostics.logPush("FCM_WAKE_SENTINEL", "Important FCM event")
        repeat(120) { i ->
            diagnostics.logTelemetry("Signal Strength Changed", "dBm=${-80 - (i % 20)}")
        }
        assertTrue(
            "Main diagnostic ring must retain FCM_WAKE_SENTINEL after 120 telemetry logs",
            diagnostics.logs.value.any { it.title == "FCM_WAKE_SENTINEL" }
        )
        assertTrue(
            "Telemetry ring must stay capped at 40 entries",
            diagnostics.logs.value.count { it.title == "Signal Strength Changed" } <= 40
        )

        // 2. Allowlisted HTTP metadata logging contains only method, path, status, errorCode, durationMs
        diagnostics.logHttpMetadata(
            method = "POST",
            path = "/api/v1/devices/sync",
            httpStatus = 200,
            errorCode = null,
            durationMs = 142L
        )
        val httpLog = diagnostics.logs.value.first { it.title == "POST /api/v1/devices/sync" }
        assertEquals(
            "Allowlisted HTTP log must contain only allowlisted metadata fields",
            "method=POST path=/api/v1/devices/sync status=200 durationMs=142",
            httpLog.payload
        )
        assertTrue(httpLog.summary.contains("HTTP 200"))
        assertTrue(httpLog.summary.contains("142ms"))

        // 3. Remote message content redaction after terminal event upload + 7-day remote prune
        pairAndEnable()
        val sensitiveBody = "Your Tukri OTP is 654321"
        val job = fakeApi.enqueueJob("+8801711000001", sensitiveBody)
        coordinator.runSyncCycle(SyncReason.PUSH)
        messageRepository.recordSegmentSentCallback(job.jobId, 0, Activity.RESULT_OK, true, null, null)
        messageRepository.recordSegmentDeliveryCallback(job.jobId, 0, Activity.RESULT_OK, true)
        coordinator.flushPendingRemoteEvents()

        val redacted = messageRepository.getById(job.jobId)!!
        assertEquals("Raw recipientE164 must be cleared after terminal upload", "", redacted.recipientE164)
        assertFalse("SMS OTP body must be cleared after terminal upload", redacted.messageBody.contains("654321"))
        assertTrue("Redacted body must retain length metadata", redacted.messageBody.contains("${sensitiveBody.length} chars"))
        assertEquals("+88017******01", redacted.maskedRecipient)

        // 7-day remote history prune removes old remote rows
        currentTimeMs += (SafetyLimits.REMOTE_HISTORY_RETENTION_DAYS + 1) * 24L * 60L * 60L * 1000L
        messageRepository.pruneRemoteHistory(SafetyLimits.REMOTE_HISTORY_RETENTION_DAYS)
        assertNull("Remote record older than 7 days must be pruned", messageRepository.getById(job.jobId))
    }

    // D10: Keystore DecryptFailed vs Absent distinction preserves gatewayEnabled & pending wake on transient decrypt error
    @Test
    fun d10_keystoreDecryptFailurePreservesGatewayEnabledAndPendingWake_whileAbsentDisables() = runTest {
        pairAndEnable()
        assertTrue(preferencesRepository.getSnapshot().gatewayEnabled)

        // Simulate transient Keystore decrypt failure on startup + wake
        credentialStorage.simulateDecryptFailure = true
        val restoredAfterDecryptErr = buildCoordinator()
        restoredAfterDecryptErr.restorePersistentStateOnStartup()

        assertTrue(
            "Transient Keystore DecryptFailed must NOT disable gatewayEnabled",
            preferencesRepository.getSnapshot().gatewayEnabled
        )
        assertTrue(restoredAfterDecryptErr.sessionStatus.value.gatewayEnabled)

        restoredAfterDecryptErr.onPushWakeUpReceived(
            originalPriority = "HIGH",
            deliveredPriority = "HIGH",
            deprioritized = false,
            wakeMessageId = "wake-decrypt-err-1",
            receivedAtEpochMs = currentTimeMs
        )
        assertTrue(
            "Pending wake must still be persisted during transient Keystore DecryptFailed",
            preferencesRepository.getSnapshot().pendingWakeUpSync
        )

        // Contrast: genuine Absent credentials disables gatewayEnabled on startup restore
        credentialStorage.simulateDecryptFailure = false
        credentialStorage.clearCredentials()
        val restoredAbsent = buildCoordinator()
        restoredAbsent.restorePersistentStateOnStartup()
        assertFalse(
            "Genuinely Absent credentials must disable gatewayEnabled",
            preferencesRepository.getSnapshot().gatewayEnabled
        )
    }
}
