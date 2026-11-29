package com.example

import android.Manifest
import android.app.NotificationManager
import android.content.Context
import android.os.Build
import android.os.Bundle
import android.util.Log
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.ExistingWorkPolicy
import androidx.work.ListenableWorker
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.TestListenableWorkerBuilder
import androidx.work.testing.WorkManagerTestInitHelper
import androidx.work.workDataOf
import com.example.data.local.AppDatabase
import com.example.data.local.MessageRepository
import com.example.data.network.ApiResult
import com.example.data.network.HttpGatewayApiClient
import com.example.data.prefs.AppPreferencesRepository
import com.example.diagnostics.DiagnosticLogStore
import com.example.domain.BackendConnectionState
import com.example.domain.DeepIdleEnvironmentSnapshot
import com.example.domain.SyncReason
import com.example.gateway.GatewayCoordinator
import com.example.gateway.GatewaySyncWorker
import com.example.gateway.WorkManagerGatewayScheduler
import com.example.push.GatewayNotificationHelper
import com.example.push.PushRegistrationManager
import com.example.push.TukriFirebaseMessagingService
import com.example.push.UrgentNotificationPostResult
import com.example.telephony.DeliveryReportOutcome
import com.example.telephony.DeliveryReportParser
import com.google.firebase.messaging.RemoteMessage
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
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
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * Targeted V2.0.5 test suite verifying fixes F1–F6:
 * 1. SyncDiagnosticsDto JSON wire field names match backend contract (and drop old names)
 * 2. urgentAlertsReady accuracy across notifications off, setting off, and channel < HIGH
 * 3. PUSH enqueue uses REPLACE when prior sync work is in backoff, and APPEND_OR_REPLACE while running
 * 4. HIGH wake with IMPORTANCE_DEFAULT still calls notify(); IMPORTANCE_NONE does not
 * 5. Keystore DecryptFailed causes GatewaySyncWorker -> Result.retry() & keeps pending wake; Absent -> unpaired
 * 6. DiagnosticLogStore persists within ~2s even under continuous 500ms log bursts + worker/FCM flushToDisk()
 * 7. CDMA 3GPP2 delivery status bit extraction (0=delivered, 1/2<<24=pending, 3<<24=failed)
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class GatewayV205FixesTest {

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

    private var currentTimeMs = 1_760_800_000_000L

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        GatewayNotificationHelper.resetCooldownForTest()
        GatewayNotificationHelper.ensureChannelsCreated(app)

        val wmConfig = Configuration.Builder()
            .setMinimumLoggingLevel(Log.DEBUG)
            .setExecutor(SynchronousExecutor())
            .build()
        WorkManagerTestInitHelper.initializeTestWorkManager(app, wmConfig)

        database = Room.inMemoryDatabaseBuilder(app, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        messageRepository = MessageRepository(database, clock = { currentTimeMs })
        dsFile = File(app.cacheDir, "v205_prefs_${UUID.randomUUID()}.preferences_pb")
        diagFile = File(app.cacheDir, "v205_diag_${UUID.randomUUID()}.json")
        preferencesRepository = AppPreferencesRepository(
            PreferenceDataStoreFactory.create(
                scope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
                produceFile = { dsFile }
            )
        )
        credentialStorage = TestCredentialStorage()
        telemetryProvider = TestTelemetryProvider(readyTelemetry())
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
        coordinator = createCoordinator(fakeScheduler)
    }

    private fun readyTelemetry(
        notificationsEnabled: Boolean = true,
        urgentChannelEnabled: Boolean = true,
        urgentChannelImportance: Int? = NotificationManager.IMPORTANCE_HIGH
    ) = GatewayIntegrationRobolectricTest.physicalReadyTelemetry().copy(
        deepIdleSnapshot = DeepIdleEnvironmentSnapshot(
            isDeviceIdleMode = true,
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
            notificationsEnabled = notificationsEnabled,
            urgentChannelEnabled = urgentChannelEnabled,
            urgentChannelImportance = urgentChannelImportance,
            playServicesAvailable = true,
            playServicesVersionCode = 261_300_000L,
            playServicesSupportsFid = true
        )
    )

    private fun createCoordinator(
        scheduler: com.example.gateway.BackgroundWorkScheduler,
        diagStore: DiagnosticLogStore = diagnostics
    ) = GatewayCoordinator(
        messageRepository = messageRepository,
        preferencesRepository = preferencesRepository,
        credentialStorage = credentialStorage,
        telemetryProvider = telemetryProvider,
        gatewayApi = fakeApi,
        smsDispatcher = smsDispatcher,
        pushRegistrationManager = pushManager,
        workScheduler = scheduler,
        diagnosticLogStore = diagStore,
        clock = { currentTimeMs }
    )

    private fun wireContainer(
        coord: GatewayCoordinator = coordinator,
        scheduler: com.example.gateway.BackgroundWorkScheduler = fakeScheduler,
        diagStore: DiagnosticLogStore = diagnostics
    ) {
        app.container.messageRepository = messageRepository
        app.container.preferencesRepository = preferencesRepository
        app.container.credentialStorage = credentialStorage
        app.container.telemetryProvider = telemetryProvider
        app.container.diagnosticLogStore = diagStore
        app.container.pushRegistrationManager = pushManager
        app.container.workScheduler = scheduler
        app.container.gatewayCoordinator = coord
    }

    private suspend fun pairAndEnable(coord: GatewayCoordinator = coordinator) {
        preferencesRepository.setSelectedSim(subscriptionId = 101, slotIndex = 0)
        assertTrue(
            coord.pairDevice(
                FakeGatewayApiClient.TEST_BASE_URL,
                "Redmi Note 14",
                FakeGatewayApiClient.DEFAULT_PAIRING_CODE
            ) is ApiResult.Success
        )
        pushManager.onFcmInstallationRegistered("fid_v205_registered_987654321")
        assertTrue(coord.enableGateway().isSuccess)
        fakeApi.syncRequests.clear()
        fakeScheduler.immediateReasons.clear()
    }

    @After
    fun tearDown() {
        database.close()
        dsFile.delete()
        diagFile.delete()
        GatewayNotificationHelper.resetCooldownForTest()
    }

    // Test 1 (F1): Serialized sync diagnostics JSON uses exact backend field names and none of the old names
    @Test
    fun t1_serializedSyncDiagnostics_containsExactBackendNamesAndNoOldNames() = runTest {
        assertEquals("2.0.5", BuildConfig.VERSION_NAME)
        assertEquals(9, BuildConfig.VERSION_CODE)

        pairAndEnable()
        coordinator.runSyncCycle(SyncReason.OPERATOR)
        val req = fakeApi.syncRequests.last()
        assertNotNull(req.diagnostics)

        val encoded = HttpGatewayApiClient.encodeSyncRequestStrict(req)
        val root = Json.parseToJsonElement(encoded).jsonObject
        val diag = root["diagnostics"]!!.jsonObject

        // Required V2.0.5 backend field names
        assertTrue("Expected sdkInt", diag.containsKey("sdkInt"))
        assertTrue("Expected deviceIdle", diag.containsKey("deviceIdle"))
        assertTrue("Expected batteryOptimizationIgnored", diag.containsKey("batteryOptimizationIgnored"))
        assertTrue("Expected dataSaverRestricted", diag.containsKey("dataSaverRestricted"))
        assertTrue("Expected notificationsPermitted", diag.containsKey("notificationsPermitted"))
        assertTrue("Expected urgentAlertsReady", diag.containsKey("urgentAlertsReady"))
        assertTrue("Expected urgentAlertsReady=true when all checks pass", diag["urgentAlertsReady"]!!.jsonPrimitive.boolean)

        // None of the old mismatched names may appear
        assertFalse("Old name androidSdk must not appear", diag.containsKey("androidSdk"))
        assertFalse("Old name doze must not appear", diag.containsKey("doze"))
        assertFalse("Old name batteryOptExempt must not appear", diag.containsKey("batteryOptExempt"))
        assertFalse("Old name dataSaver must not appear", diag.containsKey("dataSaver"))
        assertFalse("Old name notificationsEnabled must not appear", diag.containsKey("notificationsEnabled"))
    }

    // Test 2 (F1): urgentAlertsReady is false when notifications off, setting off, or channel < HIGH
    @Test
    fun t2_urgentAlertsReady_falseWhenNotificationsOff_settingOff_orChannelBelowHigh() = runTest {
        pairAndEnable()

        // All enabled & channel HIGH -> true
        telemetryProvider.update(readyTelemetry(notificationsEnabled = true, urgentChannelEnabled = true, urgentChannelImportance = NotificationManager.IMPORTANCE_HIGH))
        coordinator.setUrgentWakeNotificationsEnabled(true)
        coordinator.runSyncCycle(SyncReason.OPERATOR)
        assertTrue(fakeApi.syncRequests.last().diagnostics!!.urgentAlertsReady)

        // (a) Notifications disabled -> false
        telemetryProvider.update(readyTelemetry(notificationsEnabled = false, urgentChannelEnabled = false, urgentChannelImportance = NotificationManager.IMPORTANCE_HIGH))
        coordinator.runSyncCycle(SyncReason.OPERATOR)
        assertFalse(fakeApi.syncRequests.last().diagnostics!!.urgentAlertsReady)

        // (b) In-app Urgent Operational Wake Alerts toggle off -> false
        telemetryProvider.update(readyTelemetry(notificationsEnabled = true, urgentChannelEnabled = true, urgentChannelImportance = NotificationManager.IMPORTANCE_HIGH))
        coordinator.setUrgentWakeNotificationsEnabled(false)
        coordinator.runSyncCycle(SyncReason.OPERATOR)
        assertFalse(fakeApi.syncRequests.last().diagnostics!!.urgentAlertsReady)

        // (c) Channel importance below HIGH (IMPORTANCE_DEFAULT) -> false
        coordinator.setUrgentWakeNotificationsEnabled(true)
        telemetryProvider.update(readyTelemetry(notificationsEnabled = true, urgentChannelEnabled = false, urgentChannelImportance = NotificationManager.IMPORTANCE_DEFAULT))
        coordinator.runSyncCycle(SyncReason.OPERATOR)
        assertFalse(fakeApi.syncRequests.last().diagnostics!!.urgentAlertsReady)
    }

    // Test 3 (F2): PUSH enqueue uses REPLACE when previous work is in backoff, APPEND_OR_REPLACE while running
    @Test
    fun t3_pushEnqueue_usesReplaceDuringBackoff_andAppendOrReplaceWhileCycleRunning() = runTest {
        val realScheduler = WorkManagerGatewayScheduler(app, diagnostics)
        val realCoord = createCoordinator(realScheduler)
        pairAndEnable(realCoord)

        // Simulate an earlier failed sync sitting in WorkManager backoff delay (ENQUEUED with initialDelay)
        val wm = WorkManager.getInstance(app)
        val delayedBackoffReq = OneTimeWorkRequestBuilder<GatewaySyncWorker>()
            .setInitialDelay(10, TimeUnit.MINUTES)
            .setInputData(workDataOf(GatewaySyncWorker.KEY_SYNC_REASON to SyncReason.RECOVERY.wireValue))
            .build()
        wm.enqueueUniqueWork(
            WorkManagerGatewayScheduler.UNIQUE_SYNC_WORK_NAME,
            ExistingWorkPolicy.REPLACE,
            delayedBackoffReq
        ).result.get(3, TimeUnit.SECONDS)

        diagnostics.clear()
        // PUSH arrives via non-blocking FCM path while no cycle is running -> MUST use REPLACE
        realCoord.onPushWakeUpReceived(
            originalPriority = "HIGH",
            deliveredPriority = "HIGH",
            nonBlockingEnqueue = true
        )

        val replaceLog = diagnostics.logs.value.firstOrNull { it.title == "WORK_ENQUEUE_SUCCEEDED" }
        assertNotNull(replaceLog)
        assertTrue(
            "PUSH enqueue during idle/backoff must use REPLACE, got: ${replaceLog!!.summary}",
            replaceLog.summary.contains("policy=REPLACE")
        )
        val oldWorkInfo = wm.getWorkInfoById(delayedBackoffReq.id).get(3, TimeUnit.SECONDS)
        assertEquals(
            "Old backoff work must be CANCELLED by REPLACE",
            WorkInfo.State.CANCELLED,
            oldWorkInfo?.state
        )

        // Now start a live sync cycle and hold it mid-flight so syncCycleMutex is locked
        val syncEntered = CompletableDeferred<Unit>()
        val releaseSync = CompletableDeferred<Unit>()
        var intercepted = false
        fakeApi.onSyncCalled = {
            if (!intercepted) {
                intercepted = true
                syncEntered.complete(Unit)
                while (!releaseSync.isCompleted) Thread.sleep(5)
            }
        }
        val runningCycle = async(Dispatchers.Default) {
            realCoord.runSyncCycle(SyncReason.OPERATOR)
        }
        syncEntered.await()

        diagnostics.clear()
        // PUSH arrives via non-blocking FCM path while sync cycle IS running -> MUST use APPEND_OR_REPLACE
        realCoord.onPushWakeUpReceived(
            originalPriority = "HIGH",
            deliveredPriority = "HIGH",
            nonBlockingEnqueue = true
        )

        val appendLog = diagnostics.logs.value.firstOrNull { it.title == "WORK_ENQUEUE_SUCCEEDED" }
        assertNotNull(appendLog)
        assertTrue(
            "PUSH enqueue while cycle is running must use APPEND_OR_REPLACE, got: ${appendLog!!.summary}",
            appendLog.summary.contains("policy=APPEND_OR_REPLACE")
        )

        releaseSync.complete(Unit)
        runningCycle.await()
        fakeApi.onSyncCalled = null
    }

    // Test 4 (F3): HIGH wake with IMPORTANCE_DEFAULT still calls notify(); IMPORTANCE_NONE does not
    @Test
    fun t4_highWake_notifiesAtImportanceDefault_andBlocksAtImportanceNone() = runTest {
        pairAndEnable()
        coordinator.ensureStartupRestored()
        wireContainer()
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val nm = app.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        shadowOf(nm).setNotificationsEnabled(true)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            GatewayNotificationHelper.ensureChannelsCreated(app)
            val channel = nm.getNotificationChannel(GatewayNotificationHelper.CHANNEL_URGENT_GATEWAY_WAKE)!!

            // Downgrade channel to IMPORTANCE_DEFAULT: readiness is false, yet HIGH wake MUST still call notify()
            channel.importance = NotificationManager.IMPORTANCE_DEFAULT
            assertFalse(GatewayNotificationHelper.inspectReadiness(app).channelEnabled)

            nm.cancelAll()
            val highBundle = Bundle().apply {
                putString("google.original_priority", "high")
                putString("google.delivered_priority", "high")
                putString("type", "sms_jobs_available")
                putString("version", "2")
            }
            val fcmService = Robolectric.buildService(TukriFirebaseMessagingService::class.java).create().get()
            fcmService.onMessageReceived(RemoteMessage(highBundle))
            assertTrue(
                "HIGH wake at IMPORTANCE_DEFAULT must still call notify()",
                shadowOf(nm).allNotifications.isNotEmpty()
            )

            // Disable channel completely (IMPORTANCE_NONE): must NOT call notify()
            GatewayNotificationHelper.resetCooldownForTest()
            nm.cancelAll()
            channel.importance = NotificationManager.IMPORTANCE_NONE
            val blockedRes = GatewayNotificationHelper.postUrgentWakeNotificationIfEligible(app, 1, diagnostics)
            assertTrue("IMPORTANCE_NONE must return Blocked", blockedRes is UrgentNotificationPostResult.Blocked)

            fcmService.onMessageReceived(RemoteMessage(highBundle))
            assertTrue(
                "HIGH wake at IMPORTANCE_NONE must not post a notification",
                shadowOf(nm).allNotifications.isEmpty()
            )

            // Restore channel for cleanliness
            channel.importance = NotificationManager.IMPORTANCE_HIGH
        }
    }

    // Test 5 (F4): DecryptFailed -> GatewaySyncWorker returns Result.retry() & keeps pending wake; Absent -> unpaired
    @Test
    fun t5_keystoreDecryptFailed_retriesWorkerAndKeepsPendingWake_whileAbsentMarksUnpaired() = runTest {
        pairAndEnable()
        coordinator.ensureStartupRestored()
        wireContainer()

        // Persist a pending wake, then trigger transient Keystore decrypt failure
        preferencesRepository.markPendingWakeUp(SyncReason.PUSH, currentTimeMs, wakeMessageId = "wake-decrypt-1")
        credentialStorage.simulateDecryptFailure = true

        val retryWorker = TestListenableWorkerBuilder<GatewaySyncWorker>(app)
            .setInputData(workDataOf(GatewaySyncWorker.KEY_SYNC_REASON to SyncReason.PUSH.wireValue))
            .build()
        val retryResult = retryWorker.doWork()
        assertEquals(
            "Transient Keystore DecryptFailed must make GatewaySyncWorker return Result.retry()",
            ListenableWorker.Result.retry(),
            retryResult
        )
        assertTrue(
            "Pending wake must be preserved on DecryptFailed",
            preferencesRepository.getSnapshot().pendingWakeUpSync
        )
        assertTrue(
            "Device must remain paired on transient DecryptFailed",
            coordinator.sessionStatus.value.isPaired
        )
        assertFalse(
            "Connection state must NOT report UNPAIRED on transient DecryptFailed",
            coordinator.sessionStatus.value.connectionState == BackendConnectionState.UNPAIRED
        )

        // True Absent credentials -> reports unpaired and completes without retry
        credentialStorage.simulateDecryptFailure = false
        credentialStorage.clearCredentials()

        val absentWorker = TestListenableWorkerBuilder<GatewaySyncWorker>(app)
            .setInputData(workDataOf(GatewaySyncWorker.KEY_SYNC_REASON to SyncReason.PUSH.wireValue))
            .build()
        val absentResult = absentWorker.doWork()
        assertEquals(ListenableWorker.Result.success(), absentResult)
        assertFalse(
            "Absent credentials must mark isPaired=false",
            coordinator.sessionStatus.value.isPaired
        )
        assertEquals(
            BackendConnectionState.UNPAIRED,
            coordinator.sessionStatus.value.connectionState
        )
    }

    // Test 6 (F5): Diagnostics reach disk within ~2s even while logs arrive every 500ms, and worker/FCM flush immediately
    @Test
    fun t6_diagnosticsPersistWithin2SecondsUnderContinuous500msBurst_andFlushAtWorkerEnd() = runTest {
        val throttledFile = File(app.cacheDir, "v205_throttled_${UUID.randomUUID()}.json")
        try {
            val throttledStore = DiagnosticLogStore(
                storageFile = throttledFile,
                persistDebounceMs = 2_000L
            )
            // Log every 500ms for 2.5s (5 logs) — previously this starved writes forever
            throttledStore.logPush("FCM_WAKE_RECEIVED", "Burst entry 0")
            for (i in 1..5) {
                Thread.sleep(500L)
                throttledStore.logService("WORK_STARTED", "Burst entry $i")
            }
            // Allow tiny scheduling jitter after the 2s window
            var persisted = ""
            val deadline = System.currentTimeMillis() + 800L
            while (System.currentTimeMillis() < deadline) {
                if (throttledFile.exists()) {
                    persisted = throttledFile.readText(Charsets.UTF_8)
                    if (persisted.contains("FCM_WAKE_RECEIVED")) break
                }
                Thread.sleep(50L)
            }
            assertTrue(
                "First unsaved diagnostic must reach disk within ~2s even under 500ms bursts",
                persisted.contains("FCM_WAKE_RECEIVED")
            )

            // Also verify worker end calls flushToDisk() immediately even with a huge 30s debounce
            val workerFlushFile = File(app.cacheDir, "v205_worker_flush_${UUID.randomUUID()}.json")
            try {
                val slowStore = DiagnosticLogStore(
                    storageFile = workerFlushFile,
                    persistDebounceMs = 30_000L
                )
                val flushCoord = createCoordinator(fakeScheduler, diagStore = slowStore)
                pairAndEnable(flushCoord)
                flushCoord.ensureStartupRestored()
                wireContainer(coord = flushCoord, diagStore = slowStore)

                val worker = TestListenableWorkerBuilder<GatewaySyncWorker>(app)
                    .setInputData(workDataOf(GatewaySyncWorker.KEY_SYNC_REASON to SyncReason.OPERATOR.wireValue))
                    .build()
                assertEquals(ListenableWorker.Result.success(), worker.doWork())
                assertTrue(
                    "GatewaySyncWorker must flush WORK_STARTED to disk before exiting",
                    workerFlushFile.exists() && workerFlushFile.readText(Charsets.UTF_8).contains("WORK_STARTED")
                )
            } finally {
                workerFlushFile.delete()
            }
        } finally {
            throttledFile.delete()
        }
    }

    // Test 7 (F6): CDMA 3GPP2 status bit extraction (0=delivered, 1/2<<24=pending, 3<<24=failed)
    @Test
    fun t7_cdma3gpp2DeliveryStatus_mapsErrorClassBitsAccurately() {
        val delivered = DeliveryReportParser.classifyStatus(rawStatus = 0, is3gpp2 = true, format = "3gpp2")
        assertTrue("CDMA 0 must be Delivered", delivered is DeliveryReportOutcome.Delivered)

        val deliveredWithMsgStatus = DeliveryReportParser.classifyStatus(rawStatus = (0 shl 24) or (0x02 shl 16), is3gpp2 = true, format = "3gpp2")
        assertTrue("CDMA errorClass 0 must be Delivered", deliveredWithMsgStatus is DeliveryReportOutcome.Delivered)

        val pendingClass1 = DeliveryReportParser.classifyStatus(rawStatus = 1 shl 24, is3gpp2 = true, format = "3gpp2")
        assertTrue("CDMA 1 << 24 must be Pending", pendingClass1 is DeliveryReportOutcome.Pending)

        val pendingClass2 = DeliveryReportParser.classifyStatus(rawStatus = 2 shl 24, is3gpp2 = true, format = "3gpp2")
        assertTrue("CDMA 2 << 24 must be Pending", pendingClass2 is DeliveryReportOutcome.Pending)

        val failedClass3 = DeliveryReportParser.classifyStatus(rawStatus = 3 shl 24, is3gpp2 = true, format = "3gpp2")
        assertTrue("CDMA 3 << 24 must be PermanentFailure", failedClass3 is DeliveryReportOutcome.PermanentFailure)

        // Ensure 3GPP GSM/LTE branch stays unchanged
        assertTrue(DeliveryReportParser.classifyStatus(0x00, is3gpp2 = false, format = "3gpp") is DeliveryReportOutcome.Delivered)
        assertTrue(DeliveryReportParser.classifyStatus(0x20, is3gpp2 = false, format = "3gpp") is DeliveryReportOutcome.Pending)
        assertTrue(DeliveryReportParser.classifyStatus(0x46, is3gpp2 = false, format = "3gpp") is DeliveryReportOutcome.PermanentFailure)
    }
}
