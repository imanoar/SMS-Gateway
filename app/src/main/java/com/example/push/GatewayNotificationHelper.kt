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
    data object CoalescedByCooldown : UrgentNotificationPostResult
    data class Blocked(val reason: String) : UrgentNotificationPostResult
}

/**
 * Manages the dedicated Urgent Operational Notification channel for high-priority FCM wake-ups.
 *
 * Official Firebase / Android Doze Compliance:
 * - High-priority FCM messages (`android.priority = "high"`) wake devices from Android Doze and
 *   grant temporary expedited WorkManager eligibility, ONLY IF the app displays a genuine
 *   user-visible notification upon receipt. Otherwise FCM automatically deprioritizes future
 *   messages to normal priority over a 7-day rolling window.
 * - Notifications posted here are strictly masked operator alerts: they NEVER contain customer
 *   phone numbers, SMS text, OTPs, credentials, or raw FIDs.
 * - Background SMS dispatch NEVER waits for the operator to tap the notification.
 * - Coalesced onto a single stable notification ID with a 30-second alert cooldown to prevent spam.
 */
object GatewayNotificationHelper {

    const val CHANNEL_URGENT_GATEWAY_WAKE = "tukri_urgent_gateway_wake"
    const val NOTIFICATION_ID_URGENT_WAKE = 2003
    private const val URGENT_NOTIFICATION_COOLDOWN_MS = 30_000L

    private val lastPostedEpochMs = AtomicLong(0L)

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
        val channelEnabled = appNotificationsEnabled &&
            channel != null &&
            importance != NotificationManager.IMPORTANCE_NONE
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
        if (!readiness.channelEnabled) {
            val reason = "Notification channel '$CHANNEL_URGENT_GATEWAY_WAKE' is disabled " +
                "(importance=${readiness.channelImportance ?: -1}). FCM may deprioritize high-priority wake-ups."
            diagnosticLogStore?.logPush(
                title = "URGENT_NOTIFICATION_BLOCKED",
                summary = reason,
                severity = DiagnosticSeverity.WARN
            )
            return UrgentNotificationPostResult.Blocked(reason)
        }

        val now = clock()
        val prev = lastPostedEpochMs.get()
        if (prev > 0L && (now - prev) < URGENT_NOTIFICATION_COOLDOWN_MS) {
            diagnosticLogStore?.logPush(
                title = "URGENT_NOTIFICATION_COALESCED",
                summary = "Coalesced urgent wake alert within ${URGENT_NOTIFICATION_COOLDOWN_MS / 1000}s rate-limit window."
            )
            return UrgentNotificationPostResult.CoalescedByCooldown
        }
        if (!lastPostedEpochMs.compareAndSet(prev, now)) {
            return UrgentNotificationPostResult.CoalescedByCooldown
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

        val contentText = if (jobHintCount != null && jobHintCount > 0) {
            "Processing authorized remote SMS queue in background (hint: $jobHintCount pending)."
        } else {
            context.getString(R.string.urgent_wake_notification_body)
        }

        val notification = NotificationCompat.Builder(context, CHANNEL_URGENT_GATEWAY_WAKE)
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setContentTitle(context.getString(R.string.urgent_wake_notification_title))
            .setContentText(contentText)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .setAutoCancel(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(pendingIntent)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .build()

        return try {
            NotificationManagerCompat.from(context).notify(NOTIFICATION_ID_URGENT_WAKE, notification)
            diagnosticLogStore?.logPush(
                title = "URGENT_NOTIFICATION_POSTED",
                summary = "Posted masked operator alert on channel $CHANNEL_URGENT_GATEWAY_WAKE (zero customer PII)."
            )
            UrgentNotificationPostResult.Posted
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
        lastPostedEpochMs.set(0L)
    }
}
