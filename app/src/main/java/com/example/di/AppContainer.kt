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

/**
 * Production V2 dependency container wired cleanly with zero mock backends or simulation dispatchers.
 */
class AppContainer(context: Context) {

    private val appContext = context.applicationContext

    val diagnosticLogStore: DiagnosticLogStore = DiagnosticLogStore()

    val database: AppDatabase = AppDatabase.create(appContext)
    val messageRepository: MessageRepository = MessageRepository(database)
    val preferencesRepository: AppPreferencesRepository = AppPreferencesRepository(appContext)
    val credentialStorage: CredentialStorage = AndroidKeystoreCredentialStore(appContext)

    val telemetryProvider: TelemetryProvider = AndroidDeviceTelemetryProvider(
        context = appContext,
        diagnosticLogStore = diagnosticLogStore
    )

    val gatewayApi: GatewayApi = HttpGatewayApiClient(
        diagnosticLogStore = diagnosticLogStore
    )

    val smsDispatcher: SmsDispatcher = AndroidSmsDispatcher(
        context = appContext,
        diagnosticLogStore = diagnosticLogStore
    )

    val pushTargetProvider: PushTargetProvider = FirebasePushTargetProvider(appContext)

    val pushRegistrationManager: PushRegistrationManager = PushRegistrationManager(
        pushTargetProvider = pushTargetProvider,
        gatewayApi = gatewayApi,
        preferencesRepository = preferencesRepository,
        credentialStorage = credentialStorage,
        diagnosticLogStore = diagnosticLogStore
    )

    val workScheduler: BackgroundWorkScheduler = WorkManagerGatewayScheduler(
        context = appContext,
        diagnosticLogStore = diagnosticLogStore
    )

    val adminManualSmsDispatcher: AdminManualSmsDispatcher = AdminManualSmsDispatcher(
        messageRepository = messageRepository,
        telemetryProvider = telemetryProvider,
        smsDispatcher = smsDispatcher,
        diagnosticLogStore = diagnosticLogStore
    )

    val gatewayCoordinator: GatewayCoordinator = GatewayCoordinator(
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

    val connectivitySyncMonitor: ConnectivitySyncMonitor = ConnectivitySyncMonitor(
        context = appContext,
        diagnosticLogStore = diagnosticLogStore,
        onNetworkRestored = { gatewayCoordinator.onNetworkRestored() }
    )
}
