package com.example.push

import android.Manifest
import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.example.MainActivity
import com.example.R
import com.example.diagnostics.DiagnosticLogStore
import com.example.diagnostics.DiagnosticSeverity
import java.util.concurrent.atomic.AtomicLong

data class NotificationReadiness(
    val notificationsEnabled: Boolean,
    val channelExists: Boolean,
    val channelEnabled: Boolean,
    val channelImportance: Int?
)

sealed interface UrgentNotificationPostResult {
    data object Posted : UrgentNotificationPostResult
    data object PostedSilent : UrgentNotificationPostResult
    data class Blocked(val reason: String) : UrgentNotificationPostResult

    val isPosted: Boolean
        get() = this is Posted || this is PostedSilent
}

/**
 * Manages the dedicated Urgent Operational Notification channel for high-priority FCM wake-ups.
 *
 * Official Firebase / Android Doze Compliance (V2.0.4):
 * - High-priority FCM messages (`android.priority = "high"`) wake devices from Android Doze and
 *   grant temporary expedited WorkManager eligibility, ONLY IF the app displays a genuine
 *   user-visible notification upon receipt. Otherwise FCM automatically deprioritizes future
 *   messages to normal priority over a 7-day rolling window.
 * - ALWAYS calls `notify()` for every HIGH wake so FCM never sees a silent HIGH message.
 * - Throttles ONLY sound/vibration via `setSilent(true)` within the 30-second cooldown window.
 * - Channel counts as ready ONLY when importance >= `IMPORTANCE_HIGH`.
 * - Notifications posted here are strictly masked operator alerts: they NEVER contain customer
 *   phone numbers, SMS text, OTPs, credentials, or raw FIDs.
 * - Background SMS dispatch NEVER waits for the operator to tap the notification.
 */
object GatewayNotificationHelper {

    const val CHANNEL_URGENT_GATEWAY_WAKE = "tukri_urgent_gateway_wake"
    const val NOTIFICATION_ID_URGENT_WAKE = 2003
    private const val URGENT_NOTIFICATION_COOLDOWN_MS = 30_000L

    private val lastAlertedEpochMs = AtomicLong(0L)

    fun ensureChannelsCreated(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = context.getSystemService(NotificationManager::class.java) ?: return
        val existing = nm.getNotificationChannel(CHANNEL_URGENT_GATEWAY_WAKE)
        if (existing == null) {
            val channel = NotificationChannel(
                CHANNEL_URGENT_GATEWAY_WAKE,
                context.getString(R.string.notification_channel_urgent_wake_name),
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = context.getString(R.string.notification_channel_urgent_wake_desc)
                enableVibration(false)
                setShowBadge(false)
            }
            nm.createNotificationChannel(channel)
        }
    }

    fun inspectReadiness(context: Context): NotificationReadiness {
        val runtimeGranted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
        val appNotificationsEnabled = runtimeGranted && try {
            NotificationManagerCompat.from(context).areNotificationsEnabled()
        } catch (_: Exception) {
            false
        }

        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            return NotificationReadiness(
                notificationsEnabled = appNotificationsEnabled,
                channelExists = true,
                channelEnabled = appNotificationsEnabled,
                channelImportance = if (appNotificationsEnabled) NotificationManager.IMPORTANCE_HIGH else NotificationManager.IMPORTANCE_NONE
            )
        }

        val nm = context.getSystemService(NotificationManager::class.java)
        val channel = nm?.getNotificationChannel(CHANNEL_URGENT_GATEWAY_WAKE)
        val importance = channel?.importance
        // Channel counts as ready ONLY when importance >= IMPORTANCE_HIGH
        val channelEnabled = appNotificationsEnabled &&
            channel != null &&
            importance != null &&
            importance >= NotificationManager.IMPORTANCE_HIGH
        return NotificationReadiness(
            notificationsEnabled = appNotificationsEnabled,
            channelExists = channel != null,
            channelEnabled = channelEnabled,
            channelImportance = importance
        )
    }

    @SuppressLint("MissingPermission")
    fun postUrgentWakeNotificationIfEligible(
        context: Context,
        jobHintCount: Int? = null,
        diagnosticLogStore: DiagnosticLogStore? = null,
        clock: () -> Long = { System.currentTimeMillis() }
    ): UrgentNotificationPostResult {
        val contentText = if (jobHintCount != null && jobHintCount > 0) {
            "Processing authorized remote SMS queue in background (hint: $jobHintCount pending)."
        } else {
            context.getString(R.string.urgent_wake_notification_body)
        }
        return postMaskedHighWakeNotificationInternal(
            context = context,
            title = context.getString(R.string.urgent_wake_notification_title),
            contentText = contentText,
            diagnosticLogStore = diagnosticLogStore,
            clock = clock
        )
    }

    /**
     * Posts a minimal masked notification when a HIGH wake arrives while the gateway is disabled,
     * unpaired, or the urgent-alerts toggle is off, so FCM still observes a visible notification
     * and does not deprioritize future messages.
     */
    @SuppressLint("MissingPermission")
    fun postDisabledGatewayHighWakeNotification(
        context: Context,
        diagnosticLogStore: DiagnosticLogStore? = null,
        clock: () -> Long = { System.currentTimeMillis() }
    ): UrgentNotificationPostResult {
        return postMaskedHighWakeNotificationInternal(
            context = context,
            title = context.getString(R.string.urgent_wake_disabled_title),
            contentText = context.getString(R.string.urgent_wake_disabled_body),
            diagnosticLogStore = diagnosticLogStore,
            clock = clock
        )
    }

    @SuppressLint("MissingPermission")
    private fun postMaskedHighWakeNotificationInternal(
        context: Context,
        title: String,
        contentText: String,
        diagnosticLogStore: DiagnosticLogStore?,
        clock: () -> Long
    ): UrgentNotificationPostResult {
        ensureChannelsCreated(context)
        val readiness = inspectReadiness(context)
        if (!readiness.notificationsEnabled) {
            val reason = "POST_NOTIFICATIONS permission or app notifications disabled by Android/operator. " +
                "FCM may deprioritize future high-priority wake-ups to normal priority."
            diagnosticLogStore?.logPush(
                title = "URGENT_NOTIFICATION_BLOCKED",
                summary = reason,
                severity = DiagnosticSeverity.WARN
            )
            return UrgentNotificationPostResult.Blocked(reason)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            readiness.channelImportance == NotificationManager.IMPORTANCE_NONE
        ) {
            val reason = "Notification channel '$CHANNEL_URGENT_GATEWAY_WAKE' is disabled " +
                "(IMPORTANCE_NONE). FCM may deprioritize high-priority wake-ups."
            diagnosticLogStore?.logPush(
                title = "URGENT_NOTIFICATION_BLOCKED",
                summary = reason,
                severity = DiagnosticSeverity.WARN
            )
            return UrgentNotificationPostResult.Blocked(reason)
        }

        val now = clock()
        val prev = lastAlertedEpochMs.get()
        val withinCooldown = prev > 0L && (now - prev) < URGENT_NOTIFICATION_COOLDOWN_MS
        val silent = if (withinCooldown) {
            true
        } else {
            !lastAlertedEpochMs.compareAndSet(prev, now)
        }

        val launchIntent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pendingIntent = PendingIntent.getActivity(
            context,
            NOTIFICATION_ID_URGENT_WAKE,
            launchIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notification = NotificationCompat.Builder(context, CHANNEL_URGENT_GATEWAY_WAKE)
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setContentTitle(title)
            .setContentText(contentText)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .setAutoCancel(true)
            .setOnlyAlertOnce(true)
            .setSilent(silent)
            .setContentIntent(pendingIntent)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .build()

        return try {
            NotificationManagerCompat.from(context).notify(NOTIFICATION_ID_URGENT_WAKE, notification)
            diagnosticLogStore?.logPush(
                title = if (silent) "URGENT_NOTIFICATION_POSTED_SILENT" else "URGENT_NOTIFICATION_POSTED",
                summary = if (silent) {
                    "Posted silent masked operator alert within ${URGENT_NOTIFICATION_COOLDOWN_MS / 1000}s alert cooldown (notify() always invoked)."
                } else {
                    "Posted masked operator alert on channel $CHANNEL_URGENT_GATEWAY_WAKE (zero customer PII)."
                }
            )
            if (silent) UrgentNotificationPostResult.PostedSilent else UrgentNotificationPostResult.Posted
        } catch (e: SecurityException) {
            val reason = "SecurityException posting urgent wake notification: ${e.message ?: "permission denied"}"
            diagnosticLogStore?.logPush(
                title = "URGENT_NOTIFICATION_BLOCKED",
                summary = reason,
                severity = DiagnosticSeverity.WARN
            )
            UrgentNotificationPostResult.Blocked(reason)
        } catch (e: Exception) {
            val reason = "Unable to post urgent wake notification: ${e.message ?: e.javaClass.simpleName}"
            diagnosticLogStore?.logPush(
                title = "URGENT_NOTIFICATION_BLOCKED",
                summary = reason,
                severity = DiagnosticSeverity.WARN
            )
            UrgentNotificationPostResult.Blocked(reason)
        }
    }

    internal fun resetCooldownForTest() {
        lastAlertedEpochMs.set(0L)
    }
}
