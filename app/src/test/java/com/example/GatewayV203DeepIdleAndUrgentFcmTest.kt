package com.example

import android.Manifest
import android.app.NotificationManager
import android.content.Context
import android.os.Bundle
import android.util.Log
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.ListenableWorker
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.TestListenableWorkerBuilder
import androidx.work.testing.WorkManagerTestInitHelper
import androidx.work.workDataOf
import com.example.data.local.AppDatabase
import com.example.data.local.MessageRepository
import com.example.data.network.ApiResult
import com.example.data.prefs.AppPreferencesRepository
import com.example.diagnostics.DiagnosticLogStore
import com.example.domain.DeepIdleEnvironmentSnapshot
import com.example.domain.SafetyLimits
import com.example.domain.SyncReason
import com.example.gateway.GatewayCoordinator
import com.example.gateway.GatewaySyncWorker
import com.example.gateway.WorkManagerGatewayScheduler
import com.example.push.FcmWakeUpParser
import com.example.push.FcmWakeUpValidation
import com.example.push.GatewayNotificationHelper
import com.example.push.PushRegistrationManager
import com.example.push.TukriFirebaseMessagingService
import com.example.push.UrgentNotificationPostResult
import com.google.firebase.messaging.RemoteMessage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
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
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.util.UUID

/**
 * Targeted V2.0.3 automated test suite verifying:
 * 1. Deep-idle environment snapshot diagnostics & strict disk sanitization (zero PII/secrets)
 * 2. High-priority / urgent FCM wake-up posts masked operator alert (zero phone/SMS text) AND
 *    dispatches background SMS without requiring notification tap
 * 3. FCM priority deprioritization detection (`originalPriority=HIGH, deliveredPriority=NORMAL`)
 * 4. Denied notification permission / disabled urgent channel logs `URGENT_NOTIFICATION_BLOCKED`
 *    cleanly without crashing or blocking background SMS sync
 * 5. `TukriFirebaseMessagingService.onDeletedMessages()` triggers durable wake-up & recovery sync
 *    when enabled, and skips cleanly when disabled
 * 6. `GatewaySyncWorker` logs enqueue-to-start latency (`delayMs`), `expeditedRequested`, and
 *    deep-idle environment snapshot at `WORK_STARTED`
 * 7. Dedicated Gateway Device Mode & Urgent Wake Alerts settings persist across DataStore reload
 * 8. Urgent wake notification cooldown prevents burst notification spam while never throttling sync
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class GatewayV203DeepIdleAndUrgentFcmTest {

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
    private var currentTimeMs = 1_760_100_000_000L

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext() as TukriGatewayApp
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
        dsFile = File(app.cacheDir, "v203_prefs_${UUID.randomUUID()}.preferences_pb")
        diagFile = File(app.cacheDir, "v203_diag_${UUID.randomUUID()}.json")
        val dataStore = PreferenceDataStoreFactory.create(
            scope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
            produceFile = { dsFile }
        )
        preferencesRepository = AppPreferencesRepository(dataStore)
        credentialStorage = TestCredentialStorage()
        val deepIdleReadyTelemetry = GatewayIntegrationRobolectricTest.physicalReadyTelemetry().copy(
            deepIdleSnapshot = DeepIdleEnvironmentSnapshot(
                isDeviceIdleMode = true,
                isPowerSaveMode = false,
                isIgnoringBatteryOptimizations = true,
                isBackgroundRestricted = false,
                isDataSaverRestricting = false,
                appStandbyBucket = 10,
                appStandbyBucketLabel = "ACTIVE",
                isCharging = true,
                chargingSourceLabel = "USB",
                internetConnected = true,
                networkValidated = true,
                networkType = "wifi",
                playServicesAvailable = true,
                playServicesVersionCode = SafetyLimits.MIN_PLAY_SERVICES_VERSION_FOR_FID,
                playServicesSupportsFid = true,
                notificationsEnabled = true,
                urgentChannelEnabled = true,
                urgentChannelImportance = NotificationManager.IMPORTANCE_HIGH
            )
        )
        telemetryProvider = TestTelemetryProvider(deepIdleReadyTelemetry)
        diagnostics = DiagnosticLogStore(clock = { currentTimeMs }, storageFile = diagFile)
        smsDispatcher = TestSmsDispatcher()
        fakeApi = FakeGatewayApiClient()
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

    private fun wireAppContainerForServiceTests() {
        app.container.preferencesRepository = preferencesRepository
        app.container.credentialStorage = credentialStorage
        app.container.telemetryProvider = telemetryProvider
        app.container.diagnosticLogStore = diagnostics
        app.container.pushRegistrationManager = pushManager
        app.container.workScheduler = fakeScheduler
        app.container.gatewayCoordinator = coordinator
    }

    @After
    fun tearDown() {
        database.close()
        dsFile.delete()
        diagFile.delete()
        GatewayNotificationHelper.resetCooldownForTest()
    }

    private suspend fun pairAndEnable() {
        preferencesRepository.setSelectedSim(subscriptionId = 101, slotIndex = 0)
        val pair = coordinator.pairDevice(
            FakeGatewayApiClient.TEST_BASE_URL,
            "Redmi Note 14",
            FakeGatewayApiClient.DEFAULT_PAIRING_CODE
        )
        assertTrue("Expected pairing to succeed", pair is ApiResult.Success)
        val enabled = coordinator.enableGateway()
        assertTrue("Expected gateway enable to succeed", enabled.isSuccess)
        fakeScheduler.immediateReasons.clear()
        fakeScheduler.continuationReasons.clear()
    }

    @Test
    fun deepIdleDiagnosticSnapshot_capturesAllObservableFieldsAndPersistsSanitized() = runTest {
        assertEquals("2.0.5", BuildConfig.VERSION_NAME)
        assertEquals(9, BuildConfig.VERSION_CODE)

        val snap = coordinator.captureDeepIdleDiagnosticSnapshot()
        assertTrue(snap.isDeviceIdleMode)
        assertFalse(snap.isPowerSaveMode)
        assertTrue(snap.isIgnoringBatteryOptimizations)
        assertFalse(snap.isBackgroundRestricted)
        assertEquals("ACTIVE", snap.appStandbyBucketLabel)
        assertTrue(snap.isCharging)
        assertEquals("USB", snap.chargingSourceLabel)
        assertTrue(snap.networkValidated)
        assertTrue(snap.urgentChannelEnabled)

        val summary = snap.toSanitizedDiagnosticSummary()
        assertTrue(summary.contains("doze=true"))
        assertTrue(summary.contains("powerSave=false"))
        assertTrue(summary.contains("battOptIgnored=true"))
        assertTrue(summary.contains("bgRestricted=false"))
        assertTrue(summary.contains("standby=ACTIVE(10)"))
        assertTrue(summary.contains("charging=true(USB)"))
        assertTrue(summary.contains("validated=true"))
        assertTrue(summary.contains("urgentCh=true"))

        val diskText = diagFile.readText(Charsets.UTF_8)
        assertTrue(diskText.contains("DEEP_IDLE_ENV_SNAPSHOT"))
        assertTrue(diskText.contains("charging=true(USB)"))
        assertFalse(diskText.contains("Bearer "))
        assertFalse(diskText.contains("+88017"))
    }

    @Test
    fun highPriorityUrgentFcmWakeUp_postsMaskedAlert_persistsWake_andDispatchesWithoutTap() = runTest {
        pairAndEnable()
        coordinator.ensureStartupRestored()
        wireAppContainerForServiceTests()
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val nm = app.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        shadowOf(nm).setNotificationsEnabled(true)

        // Queue a real remote job containing a sensitive OTP & BD number
        fakeApi.enqueueJob(
            toE164 = "+8801712345678",
            message = "Your Tukri OTP is 948271"
        )

        val bundle = Bundle().apply {
            putString("google.original_priority", "high")
            putString("google.delivered_priority", "high")
            putString("type", "sms_jobs_available")
            putString("version", "2")
            putString("urgent", "true")
            putString("pendingCount", "1")
        }
        val remoteMessage = RemoteMessage(bundle)

        val parsed = FcmWakeUpParser.parse(remoteMessage.data)
        assertTrue(parsed is FcmWakeUpValidation.ValidWakeUp && parsed.isUrgentHint)

        val fcmService = Robolectric.buildService(TukriFirebaseMessagingService::class.java).create().get()
        fcmService.onMessageReceived(remoteMessage)

        // 1. Masked operator notification posted with ZERO phone numbers or OTP content
        val postedNotifications = shadowOf(nm).allNotifications
        assertTrue("Expected masked urgent notification to be posted", postedNotifications.isNotEmpty())
        val notifText = postedNotifications.joinToString(" ") { n ->
            "${n.extras.getString("android.title")} ${n.extras.getString("android.text")}"
        }
        assertTrue(notifText.contains("Tukri Gateway"))
        assertFalse("Must never expose customer phone number", notifText.contains("01712345678"))
        assertFalse("Must never expose OTP/SMS content", notifText.contains("948271"))

        // 2. Durable wake-up persisted and WorkManager immediate sync scheduled without tapping notification
        val persisted = preferencesRepository.getSnapshot()
        assertTrue(persisted.pendingWakeUpSync)
        assertEquals("HIGH", persisted.lastFcmOriginalPriority)
        assertEquals("HIGH", persisted.lastFcmDeliveredPriority)
        assertFalse(persisted.lastFcmDeprioritized)
        assertTrue(fakeScheduler.immediateReasons.contains(SyncReason.PUSH))

        // 3. Execute GatewaySyncWorker -> claims & dispatches SMS automatically with no Activity or tap
        val worker = TestListenableWorkerBuilder<GatewaySyncWorker>(app)
            .setInputData(
                workDataOf(
                    GatewaySyncWorker.KEY_SYNC_REASON to SyncReason.PUSH.wireValue,
                    GatewaySyncWorker.KEY_EXPEDITED_REQUESTED to true,
                    GatewaySyncWorker.KEY_ENQUEUED_AT_MS to (System.currentTimeMillis() - 250L)
                )
            )
            .build()
        val result = worker.doWork()
        assertEquals(ListenableWorker.Result.success(), result)
        assertEquals(1, smsDispatcher.realDispatchCalls.size)
        assertEquals("+8801712345678", smsDispatcher.realDispatchCalls.first().to)

        // 4. WORK_STARTED diagnostic contains expeditedRequested=true, delayMs, and deep-idle snapshot
        val workStartedLog = diagnostics.logs.value.firstOrNull { it.title == "WORK_STARTED" }
        assertNotNull(workStartedLog)
        assertTrue(workStartedLog!!.summary.contains("expeditedRequested=true"))
        assertTrue(workStartedLog.summary.contains("delayMs="))
        assertTrue(workStartedLog.payload?.contains("doze=true") == true)
    }

    @Test
    fun deprioritizedFcmWakeUp_logsWarningAndStillTriggersBackgroundSync() = runTest {
        pairAndEnable()
        coordinator.ensureStartupRestored()
        wireAppContainerForServiceTests()
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val nm = app.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        shadowOf(nm).setNotificationsEnabled(true)

        val bundle = Bundle().apply {
            putString("google.original_priority", "high")
            putString("google.delivered_priority", "normal")
            putString("type", "sms_jobs_available")
            putString("version", "2")
        }
        val fcmService = Robolectric.buildService(TukriFirebaseMessagingService::class.java).create().get()
        fcmService.onMessageReceived(RemoteMessage(bundle))

        val settings = preferencesRepository.getSnapshot()
        assertEquals("HIGH", settings.lastFcmOriginalPriority)
        assertEquals("NORMAL", settings.lastFcmDeliveredPriority)
        assertTrue(settings.lastFcmDeprioritized)
        assertTrue(coordinator.sessionStatus.value.workerHealth.lastFcmDeprioritized)
        assertTrue(diagnostics.logs.value.any { it.title == "FCM_PRIORITY_DEPRIORITIZED" })
        assertTrue(fakeScheduler.immediateReasons.contains(SyncReason.PUSH))
    }

    @Test
    fun deniedNotificationPermission_logsBlockedHonestlyWithoutCrashingOrBlockingSync() = runTest {
        pairAndEnable()
        coordinator.ensureStartupRestored()
        wireAppContainerForServiceTests()
        shadowOf(app).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val nm = app.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        shadowOf(nm).setNotificationsEnabled(false)

        val postResult = GatewayNotificationHelper.postUrgentWakeNotificationIfEligible(
            context = app,
            jobHintCount = 2,
            diagnosticLogStore = diagnostics
        )
        assertTrue(postResult is UrgentNotificationPostResult.Blocked)
        assertTrue(diagnostics.logs.value.any { it.title == "URGENT_NOTIFICATION_BLOCKED" })

        // Receiving a high-priority wake-up with denied notifications still schedules background sync cleanly
        val bundle = Bundle().apply {
            putString("google.original_priority", "high")
            putString("google.delivered_priority", "high")
            putString("type", "sms_jobs_available")
            putString("version", "2")
        }
        val fcmService = Robolectric.buildService(TukriFirebaseMessagingService::class.java).create().get()
        fcmService.onMessageReceived(RemoteMessage(bundle))

        assertTrue(preferencesRepository.getSnapshot().pendingWakeUpSync)
        assertTrue(fakeScheduler.immediateReasons.contains(SyncReason.PUSH))
    }

    @Test
    fun onDeletedMessages_triggersDurableRecoverySyncWhenEnabled_andSkipsWhenDisabled() = runTest {
        coordinator.ensureStartupRestored()
        wireAppContainerForServiceTests()

        // 1. Disabled/unpaired -> records deleted-messages timestamp but skips WorkManager sync
        val fcmService = Robolectric.buildService(TukriFirebaseMessagingService::class.java).create().get()
        fcmService.onDeletedMessages()

        assertTrue(diagnostics.logs.value.any { it.title == "FCM_MESSAGES_DELETED" })
        assertNotNull(preferencesRepository.getSnapshot().lastDeletedMessagesEpochMs)
        assertTrue(fakeScheduler.immediateReasons.isEmpty())

        // 2. Paired & enabled -> persists durable wake-up and enqueues immediate WorkManager PUSH sync
        pairAndEnable()
        currentTimeMs += 5_000L
        fcmService.onDeletedMessages()

        assertTrue(preferencesRepository.getSnapshot().pendingWakeUpSync)
        assertTrue(fakeScheduler.immediateReasons.contains(SyncReason.PUSH))
        assertTrue(diagnostics.logs.value.any { it.title == "WAKE_PERSISTED" && it.summary.contains("onDeletedMessages") })
    }

    @Test
    fun urgentWakeNotificationCooldown_coalescesBurstAlertsWithoutBlockingWorkManager() = runTest {
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val nm = app.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        shadowOf(nm).setNotificationsEnabled(true)

        var testClock = 1_760_200_000_000L
        val first = GatewayNotificationHelper.postUrgentWakeNotificationIfEligible(
            context = app,
            jobHintCount = 1,
            diagnosticLogStore = diagnostics,
            clock = { testClock }
        )
        assertEquals(UrgentNotificationPostResult.Posted, first)

        // 5 seconds later -> still calls notify() silently within 30s cooldown (A8)
        testClock += 5_000L
        val second = GatewayNotificationHelper.postUrgentWakeNotificationIfEligible(
            context = app,
            jobHintCount = 3,
            diagnosticLogStore = diagnostics,
            clock = { testClock }
        )
        assertEquals(UrgentNotificationPostResult.PostedSilent, second)
        assertTrue("notify() must still be invoked during cooldown", shadowOf(nm).allNotifications.isNotEmpty())

        // 35 seconds later -> eligible again
        testClock += 35_000L
        val third = GatewayNotificationHelper.postUrgentWakeNotificationIfEligible(
            context = app,
            jobHintCount = 2,
            diagnosticLogStore = diagnostics,
            clock = { testClock }
        )
        assertEquals(UrgentNotificationPostResult.Posted, third)
    }

    @Test
    fun dedicatedDeviceModeAndUrgentAlertPreference_persistAcrossReload() = runTest {
        assertFalse(preferencesRepository.getSnapshot().dedicatedDeviceMode)
        assertTrue(preferencesRepository.getSnapshot().urgentWakeNotificationsEnabled)

        coordinator.setDedicatedDeviceMode(true)
        coordinator.setUrgentWakeNotificationsEnabled(false)

        val reloaded = preferencesRepository.getSnapshot()
        assertTrue(reloaded.dedicatedDeviceMode)
        assertFalse(reloaded.urgentWakeNotificationsEnabled)
        assertTrue(diagnostics.logs.value.any { it.title == "Dedicated Gateway Mode Enabled" })
        assertTrue(diagnostics.logs.value.any { it.title == "Urgent Wake Notifications Disabled" })
    }

    @Test
    fun realWorkManagerScheduler_setsExpeditedFlagOnPushEnqueue() = runTest {
        val realScheduler = WorkManagerGatewayScheduler(app, diagnostics)
        val res = realScheduler.enqueueImmediateSync(SyncReason.PUSH, replaceExisting = true)
        assertTrue(res.succeeded)
        assertTrue("Expected expeditedRequested=true on API 36 for PUSH", res.expeditedRequested)
        assertTrue(diagnostics.logs.value.any { it.title == "WORK_ENQUEUE_SUCCEEDED" && it.summary.contains("expeditedRequested=true") })
    }
}
