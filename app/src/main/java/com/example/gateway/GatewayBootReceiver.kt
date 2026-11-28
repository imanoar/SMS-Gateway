package com.example.gateway

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.UserManager
import com.example.TukriGatewayApp
import com.example.diagnostics.DiagnosticSeverity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * Restores WorkManager scheduling and triggers recovery sync after device reboot,
 * post-boot credential unlock, or app update — strictly ONLY if the administrator
 * previously enabled the gateway persistently and device credentials exist.
 *
 * Limitations documented honestly:
 * - Android Direct Boot locks credential-encrypted storage (DataStore, Room, Keystore)
 *   until the user unlocks the device at least once after reboot (`ACTION_USER_UNLOCKED`).
 * - Force-stopped apps will not receive broadcasts until relaunched by the operator.
 */
class GatewayBootReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        if (action !in SUPPORTED_ACTIONS) return

        val userManager = context.getSystemService(UserManager::class.java)
        val isUnlocked = userManager?.isUserUnlocked ?: true
        val app = context.applicationContext as? TukriGatewayApp ?: return

        if (!isUnlocked) {
            app.container.diagnosticLogStore.logService(
                title = "Boot Recovery Deferred (Device Locked)",
                summary = "Received $action before first user unlock. Waiting for ACTION_USER_UNLOCKED to access encrypted credentials.",
                severity = DiagnosticSeverity.WARN
            )
            return
        }

        val pendingResult = goAsync()
        receiverScope.launch {
            try {
                app.container.gatewayCoordinator.handleBootOrUpdateRecovery(action)
            } finally {
                pendingResult.finish()
            }
        }
    }

    companion object {
        private val SUPPORTED_ACTIONS = setOf(
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_MY_PACKAGE_REPLACED,
            Intent.ACTION_USER_UNLOCKED
        )
        private val receiverScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }
}
