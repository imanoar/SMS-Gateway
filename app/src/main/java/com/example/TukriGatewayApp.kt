package com.example

import android.app.Application
import com.example.di.AppContainer
import com.example.domain.SafetyLimits
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

class TukriGatewayApp : Application() {

    lateinit var container: AppContainer
        private set

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onCreate() {
        super.onCreate()
        com.example.push.GatewayNotificationHelper.ensureChannelsCreated(this)
        container = AppContainer(this)
        container.telemetryProvider.startMonitoring()
        container.connectivitySyncMonitor.start()
        container.diagnosticLogStore.logService(
            title = "Application Started",
            summary = "Tukri SMS Gateway v${SafetyLimits.APP_VERSION} initialized (event-driven background architecture)."
        )
        appScope.launch {
            container.pushRegistrationManager.initializeFirebaseAndEnsureRegistration()
            container.gatewayCoordinator.ensureStartupRestored()
        }
    }
}
