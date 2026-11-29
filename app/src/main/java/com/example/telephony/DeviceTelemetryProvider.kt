package com.example.telephony

import android.Manifest
import android.annotation.SuppressLint
import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import android.telephony.CellSignalStrength
import android.telephony.SignalStrength
import android.telephony.SubscriptionManager
import android.telephony.TelephonyCallback
import android.telephony.TelephonyManager
import androidx.core.content.ContextCompat
import com.example.diagnostics.DiagnosticLogStore
import com.example.diagnostics.DiagnosticSeverity
import com.example.domain.DeepIdleEnvironmentSnapshot
import com.example.domain.DeviceTelemetry
import com.example.domain.MobileDataState
import com.example.domain.SignalStrengthInfo
import com.example.domain.SimSlotInfo
import com.example.push.GatewayNotificationHelper
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

interface TelemetryProvider {
    val telemetryFlow: StateFlow<DeviceTelemetry>
    fun refresh(): DeviceTelemetry
    fun setSelectedSubscriptionId(subscriptionId: Int?) {}
    fun startMonitoring() {}
    fun stopMonitoring() {}
}

/**
 * Inspects real Android telephony hardware, SIM subscriptions, live per-subscription signal strength (dBm & ASU),
 * mobile data state, network connectivity, battery level, and runtime permissions.
 * Signal strength is reported strictly as advisory RF telemetry and is NEVER used to prove or block SMS delivery.
 */
class AndroidDeviceTelemetryProvider(
    private val context: Context,
    private val diagnosticLogStore: DiagnosticLogStore? = null,
    private val clock: () -> Long = { System.currentTimeMillis() }
) : TelemetryProvider {

    private var monitoredSubscriptionId: Int? = null
    private var latestCallbackSignal: SignalStrength? = null
    private var latestCallbackDataState: Int? = null
    private var telephonyCallback: Any? = null
    private var monitoredTm: TelephonyManager? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private var monitoringStarted = false
    private var lastLoggedSignalLevel: Int? = null
    private var lastSignalLogEpochMs: Long = 0L

    private val telephonyCallbackExecutor = java.util.concurrent.Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "tukri-telephony-cb").apply { isDaemon = true }
    }

    private val _telemetryFlow = MutableStateFlow(captureTelemetry())
    override val telemetryFlow: StateFlow<DeviceTelemetry> = _telemetryFlow.asStateFlow()

    override fun setSelectedSubscriptionId(subscriptionId: Int?) {
        if (monitoredSubscriptionId == subscriptionId) return
        monitoredSubscriptionId = subscriptionId
        latestCallbackSignal = null
        latestCallbackDataState = null
        if (monitoringStarted) {
            stopMonitoring()
            startMonitoring()
        }
        refresh()
    }

    override fun refresh(): DeviceTelemetry {
        val snapshot = captureTelemetry()
        _telemetryFlow.value = snapshot
        return snapshot
    }

    @SuppressLint("MissingPermission")
    override fun startMonitoring() {
        if (monitoringStarted) return
        val baseTm = context.getSystemService(TelephonyManager::class.java) ?: return
        if (!context.packageManager.hasSystemFeature(PackageManager.FEATURE_TELEPHONY)) return

        val subId = monitoredSubscriptionId
        val targetTm = if (subId != null && subId >= 0) {
            try {
                baseTm.createForSubscriptionId(subId)
            } catch (_: Exception) {
                baseTm
            }
        } else {
            baseTm
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            try {
                val cb = object : TelephonyCallback(),
                    TelephonyCallback.SignalStrengthsListener,
                    TelephonyCallback.DataConnectionStateListener {
                    override fun onSignalStrengthsChanged(signalStrength: SignalStrength) {
                        latestCallbackSignal = signalStrength
                        val updated = refresh()
                        val sig = updated.signalStrength
                        val now = clock()
                        val shouldLog = lastLoggedSignalLevel == null ||
                            (sig.level != lastLoggedSignalLevel && (now - lastSignalLogEpochMs) >= SIGNAL_LOG_MIN_INTERVAL_MS)
                        if (shouldLog) {
                            lastLoggedSignalLevel = sig.level
                            lastSignalLogEpochMs = now
                            val simContext = sig.forSimLabel ?: subId?.let { "subId=$it" } ?: "default subscription"
                            diagnosticLogStore?.logTelemetry(
                                title = "Signal Strength Update ($simContext)",
                                summary = "Level ${sig.level}/4 • ${sig.dbm?.let { "$it dBm" } ?: "dBm N/A"} • ${sig.asu?.let { "ASU $it" } ?: "ASU N/A"} (${sig.qualityLabel}) — advisory only",
                                severity = if (sig.isUnstable) DiagnosticSeverity.WARN else DiagnosticSeverity.INFO
                            )
                        }
                    }

                    override fun onDataConnectionStateChanged(state: Int, networkType: Int) {
                        latestCallbackDataState = state
                        val updated = refresh()
                        diagnosticLogStore?.logTelemetry(
                            title = "Mobile Data State Changed",
                            summary = updated.mobileDataState.label,
                            severity = if (updated.mobileDataState.isUnstable) DiagnosticSeverity.WARN else DiagnosticSeverity.INFO
                        )
                    }
                }
                targetTm.registerTelephonyCallback(telephonyCallbackExecutor, cb)
                telephonyCallback = cb
                monitoredTm = targetTm
                monitoringStarted = true
                diagnosticLogStore?.logTelephony(
                    title = "Telephony Monitoring Active",
                    summary = "Registered TelephonyCallback on background executor (${subId?.let { "subId=$it" } ?: "default subscription"}) for signal & data state."
                )
            } catch (e: SecurityException) {
                diagnosticLogStore?.logTelephony(
                    title = "Telephony Monitoring Limited",
                    summary = "READ_PHONE_STATE permission needed for live mobile data listener (${e.message ?: "security"}).",
                    severity = DiagnosticSeverity.WARN
                )
            } catch (_: Exception) {
                // Gracefully fall back to on-demand snapshot refresh
            }
        }

        // Register ConnectivityManager callback so the Dashboard connectivity badge updates live on drops/changes
        if (networkCallback == null) {
            val cm = context.getSystemService(ConnectivityManager::class.java)
            if (cm != null) {
                val cb = object : ConnectivityManager.NetworkCallback() {
                    override fun onAvailable(network: Network) {
                        refresh()
                    }

                    override fun onLost(network: Network) {
                        refresh()
                    }

                    override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
                        refresh()
                    }
                }
                try {
                    cm.registerDefaultNetworkCallback(cb)
                    networkCallback = cb
                    monitoringStarted = true
                } catch (_: Exception) {
                    // Gracefully fall back to snapshot refresh
                }
            }
        }
    }

    override fun stopMonitoring() {
        if (!monitoringStarted) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val tm = monitoredTm ?: context.getSystemService(TelephonyManager::class.java)
            val cb = telephonyCallback as? TelephonyCallback
            if (tm != null && cb != null) {
                try {
                    tm.unregisterTelephonyCallback(cb)
                } catch (_: Exception) {
                }
            }
        }
        val netCb = networkCallback
        if (netCb != null) {
            val cm = context.getSystemService(ConnectivityManager::class.java)
            try {
                cm?.unregisterNetworkCallback(netCb)
            } catch (_: Exception) {
            }
        }
        telephonyCallback = null
        monitoredTm = null
        networkCallback = null
        monitoringStarted = false
    }

    @SuppressLint("MissingPermission")
    private fun captureTelemetry(): DeviceTelemetry {
        val pm = context.packageManager
        val hasTelephony = pm.hasSystemFeature(PackageManager.FEATURE_TELEPHONY)
        val isEmulator = isLikelyEmulatorDevice()

        val smsGranted = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.SEND_SMS
        ) == PackageManager.PERMISSION_GRANTED

        val phoneStateGranted = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.READ_PHONE_STATE
        ) == PackageManager.PERMISSION_GRANTED

        val notifGranted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }

        val airplaneModeOn = Settings.Global.getInt(
            context.contentResolver,
            Settings.Global.AIRPLANE_MODE_ON,
            0
        ) != 0

        val baseTm = context.getSystemService(TelephonyManager::class.java)
        val (sims, simLimitation) = readActiveSims(hasTelephony, phoneStateGranted)
        val activeSelectedSim = sims.firstOrNull { it.subscriptionId == monitoredSubscriptionId }
        val effectiveTm = if (baseTm != null && activeSelectedSim != null) {
            try {
                baseTm.createForSubscriptionId(activeSelectedSim.subscriptionId)
            } catch (_: Exception) {
                baseTm
            }
        } else {
            baseTm
        }

        val simReady = effectiveTm?.simState == TelephonyManager.SIM_STATE_READY || sims.isNotEmpty()
        val mobileNetworkAvailable = hasTelephony && !airplaneModeOn && simReady

        val signalInfo = readSignalStrength(
            tm = effectiveTm,
            hasTelephony = hasTelephony,
            airplaneModeOn = airplaneModeOn,
            simReady = simReady,
            selectedSim = activeSelectedSim
        )
        val dataState = readMobileDataState(effectiveTm, hasTelephony, airplaneModeOn, phoneStateGranted)
        val (internetConnected, networkType, hasValidatedNet) = readNetworkConnectivity()
        val batteryLevel = readBatteryLevel()

        val powerManager = context.getSystemService(PowerManager::class.java)
        val batteryOptIgnored = powerManager?.isIgnoringBatteryOptimizations(context.packageName) ?: false
        val isDeviceIdleMode = try {
            powerManager?.isDeviceIdleMode ?: false
        } catch (_: Exception) {
            false
        }
        val isPowerSaveMode = try {
            powerManager?.isPowerSaveMode ?: false
        } catch (_: Exception) {
            false
        }
        val platformRestrictions = readPlatformRestrictions()
        val (standbyBucket, standbyLabel) = readAppStandbyBucket()
        val (isCharging, chargingSourceLabel, chargingWireValue) = readChargingStatus()
        val notifReadiness = GatewayNotificationHelper.inspectReadiness(context)
        val lastExitReason = readLastProcessExitReason()

        val deepIdleSnapshot = DeepIdleEnvironmentSnapshot(
            isDeviceIdleMode = isDeviceIdleMode,
            isPowerSaveMode = isPowerSaveMode,
            isIgnoringBatteryOptimizations = batteryOptIgnored,
            isBackgroundRestricted = platformRestrictions.isBackgroundRestricted,
            isDataSaverRestricting = platformRestrictions.isDataSaverRestricting,
            appStandbyBucket = standbyBucket,
            appStandbyBucketLabel = standbyLabel,
            isCharging = isCharging,
            chargingSourceLabel = chargingSourceLabel,
            chargingWireValue = chargingWireValue,
            internetConnected = internetConnected,
            networkValidated = hasValidatedNet,
            networkType = networkType,
            playServicesAvailable = platformRestrictions.playServicesAvailable,
            playServicesVersionCode = platformRestrictions.playServicesVersionCode,
            playServicesSupportsFid = platformRestrictions.playServicesSupportsFid,
            notificationsEnabled = notifReadiness.notificationsEnabled,
            urgentChannelEnabled = notifReadiness.channelEnabled,
            urgentChannelImportance = notifReadiness.channelImportance,
            lastExitReason = lastExitReason
        )

        val unstableWarning = buildNetworkUnstableWarning(
            airplaneModeOn = airplaneModeOn,
            hasTelephony = hasTelephony,
            signal = signalInfo,
            dataState = dataState,
            internetConnected = internetConnected,
            networkType = networkType,
            hasValidatedNet = hasValidatedNet
        )

        return DeviceTelemetry(
            hasTelephonyHardware = hasTelephony,
            isLikelyEmulator = isEmulator,
            smsPermissionGranted = smsGranted,
            phoneStatePermissionGranted = phoneStateGranted,
            notificationPermissionGranted = notifGranted,
            activeSims = sims,
            simDetectionLimitation = simLimitation,
            mobileNetworkAvailable = mobileNetworkAvailable,
            airplaneModeOn = airplaneModeOn,
            internetConnected = internetConnected,
            networkType = networkType,
            batteryLevel = batteryLevel,
            isBatteryOptimizationIgnored = batteryOptIgnored,
            isRestrictedPermissionHintApplicable = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && !smsGranted,
            signalStrength = signalInfo,
            mobileDataState = dataState,
            networkUnstableWarning = unstableWarning,
            platformRestrictions = platformRestrictions,
            deepIdleSnapshot = deepIdleSnapshot
        )
    }

    private fun readPlatformRestrictions(): com.example.domain.PlatformRestrictionReport {
        val manufacturer = Build.MANUFACTURER?.takeIf { it.isNotBlank() } ?: "Unknown"
        val brand = Build.BRAND?.takeIf { it.isNotBlank() } ?: manufacturer
        val model = Build.MODEL?.takeIf { it.isNotBlank() } ?: "Unknown"
        val release = Build.VERSION.RELEASE?.takeIf { it.isNotBlank() } ?: "Unknown"
        val combinedVendor = "$manufacturer $brand $model".lowercase()
        val isXiaomi = combinedVendor.contains("xiaomi") ||
            combinedVendor.contains("redmi") ||
            combinedVendor.contains("poco")

        val isBgRestricted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            try {
                val am = context.getSystemService(android.app.ActivityManager::class.java)
                am?.isBackgroundRestricted ?: false
            } catch (_: Exception) {
                false
            }
        } else {
            false
        }

        val isDataSaverRestricting = try {
            val cm = context.getSystemService(ConnectivityManager::class.java)
            cm?.restrictBackgroundStatus == ConnectivityManager.RESTRICT_BACKGROUND_STATUS_ENABLED
        } catch (_: Exception) {
            false
        }

        val playServicesVersion: Long? = try {
            val pkgInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.packageManager.getPackageInfo(
                    "com.google.android.gms",
                    PackageManager.PackageInfoFlags.of(0)
                )
            } else {
                @Suppress("DEPRECATION")
                context.packageManager.getPackageInfo("com.google.android.gms", 0)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                pkgInfo.longVersionCode
            } else {
                @Suppress("DEPRECATION")
                pkgInfo.versionCode.toLong()
            }
        } catch (_: Exception) {
            null
        }
        val playAvailable = playServicesVersion != null
        val supportsFid = playServicesVersion != null &&
            playServicesVersion >= com.example.domain.SafetyLimits.MIN_PLAY_SERVICES_VERSION_FOR_FID

        return com.example.domain.PlatformRestrictionReport(
            manufacturer = manufacturer,
            brand = brand,
            model = model,
            androidRelease = release,
            sdkInt = Build.VERSION.SDK_INT,
            isXiaomiOrRedmi = isXiaomi,
            isBackgroundRestricted = isBgRestricted,
            isDataSaverRestricting = isDataSaverRestricting,
            playServicesAvailable = playAvailable,
            playServicesVersionCode = playServicesVersion,
            playServicesSupportsFid = supportsFid
        )
    }

    @SuppressLint("MissingPermission")
    private fun readSignalStrength(
        tm: TelephonyManager?,
        hasTelephony: Boolean,
        airplaneModeOn: Boolean,
        simReady: Boolean,
        selectedSim: SimSlotInfo?
    ): SignalStrengthInfo {
        val simLabel = selectedSim?.let { "SIM ${it.displaySlotNumber} • ${it.carrierName}" }
        val subId = selectedSim?.subscriptionId
        if (!hasTelephony || tm == null) {
            return SignalStrengthInfo(
                level = 0,
                qualityLabel = "No Modem",
                isUnstable = true,
                unstableWarning = "Device has no cellular radio hardware.",
                forSubscriptionId = subId,
                forSimLabel = simLabel
            )
        }
        if (airplaneModeOn) {
            return SignalStrengthInfo(
                level = 0,
                qualityLabel = "Radio Off",
                isUnstable = true,
                unstableWarning = "Airplane Mode is active — cellular radio disabled.",
                forSubscriptionId = subId,
                forSimLabel = simLabel
            )
        }
        val signal: SignalStrength? = latestCallbackSignal ?: if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            try {
                tm.signalStrength
            } catch (_: Exception) {
                null
            }
        } else {
            null
        }

        if (signal == null) {
            return SignalStrengthInfo(
                level = 0,
                qualityLabel = if (simReady) "No Signal Reading" else "No Active SIM",
                isUnstable = true,
                unstableWarning = if (simReady) {
                    "Modem signal reading unavailable for ${simLabel ?: "default SIM"}. Advisory only — does not prove SMS will fail."
                } else {
                    "Insert or activate a SIM card."
                },
                forSubscriptionId = subId,
                forSimLabel = simLabel
            )
        }

        val cellStrengths: List<CellSignalStrength> = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            signal.cellSignalStrengths
        } else {
            emptyList()
        }
        // On 4G/5G devices, cellSignalStrengths may include UNAVAILABLE entries alongside the active radio.
        // Pick the strongest valid entry that reports real dBm/ASU measurements.
        val primaryCell = cellStrengths
            .firstOrNull { it.dbm in -150..-30 && it.asuLevel in 0..99 }
            ?: cellStrengths.firstOrNull { it.dbm in -150..-30 }
            ?: cellStrengths.firstOrNull { it.asuLevel in 0..99 }
            ?: cellStrengths.firstOrNull()
        val rawDbm = primaryCell?.dbm?.takeIf { it in -150..-30 }
        val rawAsu = primaryCell?.asuLevel?.takeIf { it in 0..99 }
        val level = (primaryCell?.level ?: signal.level).coerceIn(0, 4)

        val qualityLabel = when (level) {
            4 -> "Excellent"
            3 -> "Good"
            2 -> "Fair"
            1 -> "Weak"
            else -> "No Signal"
        }

        val isWeak = level <= 1 || (rawDbm != null && rawDbm <= -110) || (rawAsu != null && rawAsu <= 5)
        val warning = when {
            level == 0 -> "Low/no RF signal reported (${simLabel ?: "default SIM"}). Advisory only — actual SMS outcome depends on carrier callback."
            isWeak -> "Weak cellular RF signal (${rawDbm?.let { "$it dBm" } ?: "Level $level/4"}). Advisory only — carrier delivery may be delayed."
            else -> null
        }

        return SignalStrengthInfo(
            dbm = rawDbm,
            asu = rawAsu,
            level = level,
            qualityLabel = qualityLabel,
            isUnstable = isWeak,
            unstableWarning = warning,
            forSubscriptionId = subId,
            forSimLabel = simLabel
        )
    }

    @SuppressLint("MissingPermission")
    private fun readMobileDataState(
        tm: TelephonyManager?,
        hasTelephony: Boolean,
        airplaneModeOn: Boolean,
        phoneStateGranted: Boolean
    ): MobileDataState {
        if (!hasTelephony || tm == null) return MobileDataState.UNAVAILABLE
        if (airplaneModeOn) return MobileDataState.DISCONNECTED
        val state = latestCallbackDataState ?: try {
            if (phoneStateGranted) tm.dataState else TelephonyManager.DATA_UNKNOWN
        } catch (_: SecurityException) {
            TelephonyManager.DATA_UNKNOWN
        }
        return when (state) {
            TelephonyManager.DATA_CONNECTED -> MobileDataState.CONNECTED
            TelephonyManager.DATA_CONNECTING -> MobileDataState.CONNECTING
            TelephonyManager.DATA_SUSPENDED -> MobileDataState.SUSPENDED
            TelephonyManager.DATA_DISCONNECTED -> MobileDataState.DISCONNECTED
            else -> if (tm.simState == TelephonyManager.SIM_STATE_READY) {
                MobileDataState.DISCONNECTED
            } else {
                MobileDataState.UNAVAILABLE
            }
        }
    }

    private fun buildNetworkUnstableWarning(
        airplaneModeOn: Boolean,
        hasTelephony: Boolean,
        signal: SignalStrengthInfo,
        dataState: MobileDataState,
        internetConnected: Boolean,
        networkType: String,
        hasValidatedNet: Boolean
    ): String? {
        return when {
            airplaneModeOn -> "Airplane Mode enabled: mobile network and SMS radio are offline."
            !internetConnected -> "No internet connectivity: remote gateway polling paused until reconnected."
            !hasValidatedNet -> "Network connected ($networkType) without validated internet access — connection may be unstable."
            networkType == "cellular" && dataState == MobileDataState.SUSPENDED ->
                "Mobile data suspended (e.g., active voice call or carrier throttle). Gateway sync may stall."
            networkType == "cellular" && dataState == MobileDataState.CONNECTING ->
                "Mobile data is reconnecting — remote API calls may time out."
            networkType == "cellular" && dataState == MobileDataState.DISCONNECTED ->
                "Mobile data disconnected — remote gateway connection is unstable."
            hasTelephony && signal.isUnstable && signal.unstableWarning != null ->
                signal.unstableWarning
            else -> null
        }
    }

    @SuppressLint("MissingPermission")
    private fun readActiveSims(
        hasTelephony: Boolean,
        phoneStateGranted: Boolean
    ): Pair<List<SimSlotInfo>, String?> {
        if (!hasTelephony) {
            return emptyList<SimSlotInfo>() to "This device does not report Android telephony hardware."
        }
        if (!phoneStateGranted) {
            return emptyList<SimSlotInfo>() to "Grant READ_PHONE_STATE permission to inspect active SIM slots and carrier names."
        }
        return try {
            val sm = context.getSystemService(SubscriptionManager::class.java)
            val list = sm?.activeSubscriptionInfoList.orEmpty()
            if (list.isEmpty()) {
                emptyList<SimSlotInfo>() to "No active SIM subscriptions detected. Insert a SIM card or verify SIM is enabled in Android Settings."
            } else {
                val mapped = list.map { info ->
                    val carrier = info.carrierName?.toString()?.takeIf { it.isNotBlank() } ?: "Unknown Carrier"
                    val display = info.displayName?.toString()?.takeIf { it.isNotBlank() } ?: carrier
                    SimSlotInfo(
                        subscriptionId = info.subscriptionId,
                        simSlotIndex = info.simSlotIndex,
                        carrierName = carrier,
                        displayName = display,
                        isActive = true,
                        isSmsCapable = true,
                        statusDescription = "Active • SIM ${info.simSlotIndex + 1} • subId=${info.subscriptionId} • backend slot=${info.simSlotIndex}"
                    )
                }.sortedBy { it.simSlotIndex }
                mapped to null
            }
        } catch (e: SecurityException) {
            emptyList<SimSlotInfo>() to "OS restricted SIM subscription inspection: ${e.message ?: "permission required"}"
        } catch (e: Exception) {
            emptyList<SimSlotInfo>() to "Unable to query SIM subscriptions: ${e.message ?: "unknown error"}"
        }
    }

    private fun readNetworkConnectivity(): Triple<Boolean, String, Boolean> {
        val cm = context.getSystemService(ConnectivityManager::class.java)
            ?: return Triple(false, "none", false)
        val activeNetwork = cm.activeNetwork ?: return Triple(false, "none", false)
        val caps = cm.getNetworkCapabilities(activeNetwork) ?: return Triple(false, "none", false)
        val hasInternet = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        val validated = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        val type = when {
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "cellular"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "ethernet"
            else -> "none"
        }
        return Triple(hasInternet, if (hasInternet) type else "none", validated)
    }

    private fun readBatteryLevel(): Int {
        val bm = context.getSystemService(BatteryManager::class.java)
        val pct = bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: -1
        return if (pct in 0..100) pct else 100
    }

    private fun readChargingStatus(): Triple<Boolean, String, String?> {
        return try {
            val intent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            val status = intent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
            val plugged = intent?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0
            val bm = context.getSystemService(BatteryManager::class.java)
            val isCharging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
                status == BatteryManager.BATTERY_STATUS_FULL ||
                plugged != 0 ||
                (bm?.isCharging == true)
            val (source, wire) = when {
                (plugged and BatteryManager.BATTERY_PLUGGED_AC) != 0 -> "AC" to "ac"
                (plugged and BatteryManager.BATTERY_PLUGGED_USB) != 0 -> "USB" to "usb"
                (plugged and BatteryManager.BATTERY_PLUGGED_WIRELESS) != 0 -> "Wireless" to "wireless"
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                    (plugged and BatteryManager.BATTERY_PLUGGED_DOCK) != 0 -> "Dock" to "dock"
                isCharging -> "Charging" to null
                else -> "Unplugged" to "none"
            }
            Triple(isCharging, source, wire)
        } catch (_: Exception) {
            val bmCharging = try {
                context.getSystemService(BatteryManager::class.java)?.isCharging == true
            } catch (_: Exception) {
                false
            }
            Triple(bmCharging, if (bmCharging) "Charging" else "Unplugged", if (bmCharging) null else "none")
        }
    }

    private fun readLastProcessExitReason(): String? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        return try {
            val am = context.getSystemService(android.app.ActivityManager::class.java) ?: return null
            val info = am.getHistoricalProcessExitReasons(context.packageName, 0, 1).firstOrNull() ?: return null
            mapExitReason(info.reason)
        } catch (_: Exception) {
            null
        }
    }

    private fun readAppStandbyBucket(): Pair<Int?, String> {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) {
            return null to "PRE_API_28"
        }
        return try {
            val usm = context.getSystemService(UsageStatsManager::class.java)
            val bucket = usm?.appStandbyBucket ?: return null to "UNKNOWN"
            val label = when (bucket) {
                5 -> "EXEMPTED"
                UsageStatsManager.STANDBY_BUCKET_ACTIVE -> "ACTIVE"
                UsageStatsManager.STANDBY_BUCKET_WORKING_SET -> "WORKING_SET"
                UsageStatsManager.STANDBY_BUCKET_FREQUENT -> "FREQUENT"
                UsageStatsManager.STANDBY_BUCKET_RARE -> "RARE"
                45 -> "RESTRICTED"
                else -> "BUCKET_$bucket"
            }
            bucket to label
        } catch (_: Exception) {
            null to "UNAVAILABLE"
        }
    }

    companion object {
        const val SIGNAL_LOG_MIN_INTERVAL_MS = 5 * 60_000L

        internal fun mapExitReason(reason: Int): String = when (reason) {
            android.app.ApplicationExitInfo.REASON_EXIT_SELF -> "EXIT_SELF"
            android.app.ApplicationExitInfo.REASON_SIGNALED -> "SIGNALED"
            android.app.ApplicationExitInfo.REASON_LOW_MEMORY -> "LOW_MEMORY"
            android.app.ApplicationExitInfo.REASON_CRASH -> "CRASH"
            android.app.ApplicationExitInfo.REASON_CRASH_NATIVE -> "CRASH_NATIVE"
            android.app.ApplicationExitInfo.REASON_ANR -> "ANR"
            android.app.ApplicationExitInfo.REASON_INITIALIZATION_FAILURE -> "INITIALIZATION_FAILURE"
            android.app.ApplicationExitInfo.REASON_PERMISSION_CHANGE -> "PERMISSION_CHANGE"
            android.app.ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> "EXCESSIVE_RESOURCE_USAGE"
            android.app.ApplicationExitInfo.REASON_USER_REQUESTED -> "USER_REQUESTED"
            android.app.ApplicationExitInfo.REASON_USER_STOPPED -> "USER_STOPPED"
            android.app.ApplicationExitInfo.REASON_DEPENDENCY_DIED -> "DEPENDENCY_DIED"
            android.app.ApplicationExitInfo.REASON_OTHER -> "OTHER"
            android.app.ApplicationExitInfo.REASON_FREEZER -> "FREEZER"
            android.app.ApplicationExitInfo.REASON_PACKAGE_STATE_CHANGE -> "PACKAGE_STATE_CHANGE"
            android.app.ApplicationExitInfo.REASON_PACKAGE_UPDATED -> "PACKAGE_UPDATED"
            else -> "REASON_$reason"
        }

        fun isLikelyEmulatorDevice(): Boolean {
            val fingerprint = Build.FINGERPRINT.lowercase()
            val model = Build.MODEL.lowercase()
            val brand = Build.BRAND.lowercase()
            val device = Build.DEVICE.lowercase()
            val product = Build.PRODUCT.lowercase()
            val hardware = Build.HARDWARE.lowercase()
            return fingerprint.startsWith("generic") ||
                fingerprint.contains("emulator") ||
                model.contains("emulator") ||
                model.contains("android sdk built for") ||
                hardware.contains("goldfish") ||
                hardware.contains("ranchu") ||
                product.contains("sdk") ||
                (brand.startsWith("generic") && device.startsWith("generic"))
        }
    }
}
