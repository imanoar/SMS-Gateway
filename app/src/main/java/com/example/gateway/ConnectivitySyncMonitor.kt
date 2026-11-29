package com.example.gateway

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import com.example.diagnostics.DiagnosticLogStore
import com.example.diagnostics.DiagnosticSeverity
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Observes Android network connectivity transitions (offline <-> validated online)
 * and notifies [GatewayCoordinator] to update truthful connection state and schedule
 * coalesced recovery sync + pending event uploads on restoration.
 * Debounced to prevent sync storms on flapping cellular connections.
 */
class ConnectivitySyncMonitor(
    context: Context,
    private val diagnosticLogStore: DiagnosticLogStore,
    private val onNetworkRestored: () -> Unit,
    private val onNetworkLost: () -> Unit = {},
    private val onConnectivityChanged: (Boolean) -> Unit = {},
    private val clock: () -> Long = { System.currentTimeMillis() }
) {
    private val connectivityManager =
        context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
    private val isRegistered = AtomicBoolean(false)
    private val wasOffline = AtomicBoolean(false)
    private val lastTriggerEpochMs = AtomicLong(0L)

    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            val previouslyOffline = wasOffline.getAndSet(false)
            onConnectivityChanged(true)
            if (previouslyOffline) {
                triggerDebouncedRestore("Network connection became available")
            }
        }

        override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
            val hasInternet = capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            val validated = hasInternet &&
                capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
            if (validated) {
                val previouslyOffline = wasOffline.getAndSet(false)
                onConnectivityChanged(true)
                if (previouslyOffline) {
                    triggerDebouncedRestore("Validated internet connectivity restored")
                }
            } else if (!hasInternet) {
                wasOffline.set(true)
                onConnectivityChanged(false)
            }
        }

        override fun onLost(network: Network) {
            val active = connectivityManager?.activeNetwork
            val caps = active?.let { connectivityManager.getNetworkCapabilities(it) }
            val stillOnline = caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
            if (!stillOnline) {
                wasOffline.set(true)
                onConnectivityChanged(false)
                diagnosticLogStore.logService(
                    title = "Network Connectivity Lost",
                    summary = "Device lost validated internet connectivity. Enqueueing network-constrained recovery sync so work runs automatically once network returns.",
                    severity = DiagnosticSeverity.WARN
                )
                onNetworkLost()
            }
        }
    }

    fun start() {
        val cm = connectivityManager ?: return
        if (!isRegistered.compareAndSet(false, true)) return
        try {
            val caps = cm.activeNetwork?.let { cm.getNetworkCapabilities(it) }
            val initiallyOnline = caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
            wasOffline.set(!initiallyOnline)
            cm.registerDefaultNetworkCallback(callback)
        } catch (e: Exception) {
            isRegistered.set(false)
            diagnosticLogStore.logService(
                title = "Connectivity Monitor Unavailable",
                summary = "Unable to register default network callback: ${e.message}",
                severity = DiagnosticSeverity.WARN
            )
        }
    }

    fun stop() {
        if (!isRegistered.compareAndSet(true, false)) return
        try {
            connectivityManager?.unregisterNetworkCallback(callback)
        } catch (_: Exception) {
            // Safe cleanup
        }
    }

    private fun triggerDebouncedRestore(reason: String) {
        val now = clock()
        val prev = lastTriggerEpochMs.get()
        if (now - prev < DEBOUNCE_WINDOW_MS) return
        if (lastTriggerEpochMs.compareAndSet(prev, now)) {
            diagnosticLogStore.logService(
                title = "Network Restored — Triggering Sync",
                summary = "$reason. Scheduling recovery sync and pending event flush."
            )
            onNetworkRestored()
        }
    }

    companion object {
        private const val DEBOUNCE_WINDOW_MS = 5_000L
    }
}
