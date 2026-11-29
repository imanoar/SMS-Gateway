package com.example.di

import android.content.Context
import com.example.data.local.AppDatabase
import com.example.data.local.MessageRepository
import com.example.data.network.GatewayApi
import com.example.data.network.HttpGatewayApiClient
import com.example.data.prefs.AppPreferencesRepository
import com.example.diagnostics.DiagnosticLogStore
import com.example.gateway.AdminManualSmsDispatcher
import com.example.gateway.BackgroundWorkScheduler
import com.example.gateway.ConnectivitySyncMonitor
import com.example.gateway.GatewayCoordinator
import com.example.gateway.WorkManagerGatewayScheduler
import com.example.push.FirebasePushTargetProvider
import com.example.push.PushRegistrationManager
import com.example.push.PushTargetProvider
import com.example.security.AndroidKeystoreCredentialStore
import com.example.security.CredentialStorage
import com.example.telephony.AndroidDeviceTelemetryProvider
import com.example.telephony.AndroidSmsDispatcher
import com.example.telephony.SmsDispatcher
import com.example.telephony.TelemetryProvider
import java.io.File

/**
 * Production V2.0.2 dependency container wired cleanly with zero mock backends or simulation dispatchers.
 */
class AppContainer(context: Context) {

    private val appContext = context.applicationContext

    var diagnosticLogStore: DiagnosticLogStore = DiagnosticLogStore(
        storageFile = File(appContext.filesDir, "sanitized_diagnostics.json"),
        persistDebounceMs = 2_000L
    )
        internal set

    val database: AppDatabase = AppDatabase.create(appContext)
    var messageRepository: MessageRepository = MessageRepository(database)
        internal set
    var preferencesRepository: AppPreferencesRepository = AppPreferencesRepository(appContext)
        internal set

    var credentialStorage: CredentialStorage = AndroidKeystoreCredentialStore(appContext)
        internal set

    var telemetryProvider: TelemetryProvider = AndroidDeviceTelemetryProvider(
        context = appContext,
        diagnosticLogStore = diagnosticLogStore
    )
        internal set

    val gatewayApi: GatewayApi = HttpGatewayApiClient(
        diagnosticLogStore = diagnosticLogStore
    )

    val smsDispatcher: SmsDispatcher = AndroidSmsDispatcher(
        context = appContext,
        diagnosticLogStore = diagnosticLogStore
    )

    val pushTargetProvider: PushTargetProvider = FirebasePushTargetProvider(appContext)

    var pushRegistrationManager: PushRegistrationManager = PushRegistrationManager(
        pushTargetProvider = pushTargetProvider,
        gatewayApi = gatewayApi,
        preferencesRepository = preferencesRepository,
        credentialStorage = credentialStorage,
        diagnosticLogStore = diagnosticLogStore
    )
        internal set

    var workScheduler: BackgroundWorkScheduler = WorkManagerGatewayScheduler(
        context = appContext,
        diagnosticLogStore = diagnosticLogStore
    )
        internal set

    val adminManualSmsDispatcher: AdminManualSmsDispatcher = AdminManualSmsDispatcher(
        messageRepository = messageRepository,
        telemetryProvider = telemetryProvider,
        smsDispatcher = smsDispatcher,
        diagnosticLogStore = diagnosticLogStore
    )

    var gatewayCoordinator: GatewayCoordinator = GatewayCoordinator(
        messageRepository = messageRepository,
        preferencesRepository = preferencesRepository,
        credentialStorage = credentialStorage,
        telemetryProvider = telemetryProvider,
        gatewayApi = gatewayApi,
        smsDispatcher = smsDispatcher,
        pushRegistrationManager = pushRegistrationManager,
        workScheduler = workScheduler,
        diagnosticLogStore = diagnosticLogStore
    )
        internal set

    val connectivitySyncMonitor: ConnectivitySyncMonitor = ConnectivitySyncMonitor(
        context = appContext,
        diagnosticLogStore = diagnosticLogStore,
        onNetworkRestored = { gatewayCoordinator.onNetworkRestored() },
        onNetworkLost = { gatewayCoordinator.onNetworkLost() },
        onConnectivityChanged = { online -> gatewayCoordinator.onConnectivityStateChanged(online) }
    )
}
