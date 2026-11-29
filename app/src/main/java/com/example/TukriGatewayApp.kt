package com.example

import android.app.Application
import android.os.SystemClock
import com.example.di.AppContainer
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
        processStartElapsedRealtimeMs = SystemClock.elapsedRealtime()
        processStartWallTimeMs = System.currentTimeMillis()
        com.example.push.GatewayNotificationHelper.ensureChannelsCreated(this)
        container = AppContainer(this)
        container.telemetryProvider.startMonitoring()
        container.connectivitySyncMonitor.start()
        container.diagnosticLogStore.logService(
            title = "Application Started",
            summary = "Tukri SMS Gateway v${BuildConfig.VERSION_NAME} initialized (event-driven background architecture)."
        )
        appScope.launch {
            container.pushRegistrationManager.initializeFirebaseAndEnsureRegistration()
            container.gatewayCoordinator.ensureStartupRestored()
        }
    }

    companion object {
        @Volatile
        var processStartElapsedRealtimeMs: Long = SystemClock.elapsedRealtime()
            internal set

        @Volatile
        var processStartWallTimeMs: Long = System.currentTimeMillis()
            internal set
    }
}
