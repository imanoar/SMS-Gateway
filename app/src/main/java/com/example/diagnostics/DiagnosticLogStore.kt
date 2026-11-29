package com.example.diagnostics

import com.example.domain.PhoneNormalizer
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.util.UUID

enum class DiagnosticCategory(val label: String) {
    HTTP("HTTP"),
    TELEPHONY("Telephony"),
    PUSH("Push/FCM"),
    SERVICE("Worker")
}

enum class DiagnosticSeverity(val label: String) {
    INFO("INFO"),
    WARN("WARN"),
    ERROR("ERROR")
}

data class DiagnosticLogEntry(
    val id: String = UUID.randomUUID().toString(),
    val timestampEpochMs: Long = System.currentTimeMillis(),
    val category: DiagnosticCategory,
    val severity: DiagnosticSeverity,
    val title: String,
    val summary: String,
    val payload: String? = null
)

@Serializable
private data class PersistedDiagnosticEntry(
    val id: String,
    val timestampEpochMs: Long,
    val category: String,
    val severity: String,
    val title: String,
    val summary: String,
    val payload: String? = null
)

/**
 * Redacts credentials, bearer tokens, pairing codes, FCM registration targets/FIDs,
 * OTP values, raw phone numbers, and SMS content before any log entry enters Diagnostics
 * or persisted sanitized history.
 */
object DiagnosticMasker {
    private val bearerRegex = Regex("(?i)(Bearer\\s+)([A-Za-z0-9._\\-~+/]+=*)")
    private val secretFieldRegex = Regex(
        """(?i)"(deviceToken|pairingCode|token|target|fcmToken|installationId|fid|authorization|password|apiKey|secret|otp|otpCode|verificationCode)"\s*:\s*"([^"]*)""""
    )
    private val messageFieldRegex = Regex(
        """(?i)"(message)"\s*:\s*"((?:\\.|[^"\\])*)""""
    )
    private val bdPhoneRegex = Regex("""\+8801[3-9]\d{8}""")
    private val localBdPhoneRegex = Regex("""(?<!\d)01[3-9]\d{8}(?!\d)""")

    fun sanitize(raw: String?): String? {
        if (raw == null) return null
        var result = raw
        result = bearerRegex.replace(result) { match ->
            val prefix = match.groupValues[1]
            val token = match.groupValues[2]
            val suffix = if (token.length > 4) token.takeLast(4) else "****"
            "${prefix}***REDACTED_$suffix"
        }
        result = secretFieldRegex.replace(result) { match ->
            val key = match.groupValues[1]
            val value = match.groupValues[2]
            val suffix = if (value.length > 4) value.takeLast(4) else ""
            """"$key":"***REDACTED${if (suffix.isNotEmpty()) "_$suffix" else ""}""""
        }
        result = messageFieldRegex.replace(result) { match ->
            val key = match.groupValues[1]
            val content = match.groupValues[2]
            """"$key":"[REDACTED_SMS_BODY len=${content.length}]""""
        }
        result = bdPhoneRegex.replace(result) { match ->
            PhoneNormalizer.maskRecipient(match.value)
        }
        result = localBdPhoneRegex.replace(result) { match ->
            PhoneNormalizer.maskRecipient("+88${match.value}")
        }
        return if (result.length > 1500) result.take(1500) + "…[truncated]" else result
    }
}

/**
 * Thread-safe ring buffer capturing real-time HTTP, Telephony, Push/FCM, and Worker logs
 * for the Diagnostics screen.
 *
 * When [storageFile] is supplied (production app), persists ONLY already-masked entries
 * (capped at [maxPersistedEntries]) so operators can diagnose background FCM / WorkManager /
 * HTTP failures even after Android/OEM process recreation.
 */
class DiagnosticLogStore(
    private val maxEntries: Int = 350,
    private val maxTelemetryEntries: Int = 40,
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val storageFile: File? = null,
    private val maxPersistedEntries: Int = 180,
    private val persistDebounceMs: Long = 0L
) {
    private val ringLock = Any()
    private val persistLock = Any()
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val persistExecutor = java.util.concurrent.Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "tukri-diag-persist").apply { isDaemon = true }
    }
    private var pendingPersistTask: java.util.concurrent.ScheduledFuture<*>? = null

    private val mainEntries = ArrayDeque<DiagnosticLogEntry>()
    private val telemetryEntries = ArrayDeque<DiagnosticLogEntry>()

    private val _logs = MutableStateFlow<List<DiagnosticLogEntry>>(emptyList())
    val logs: StateFlow<List<DiagnosticLogEntry>> = _logs.asStateFlow()

    init {
        val loaded = loadPersistedEntries()
        synchronized(ringLock) {
            loaded.forEach { entry ->
                if (mainEntries.size < maxEntries) {
                    mainEntries.addLast(entry)
                }
            }
            _logs.value = snapshotMergedLocked()
        }
    }

    fun log(
        category: DiagnosticCategory,
        severity: DiagnosticSeverity = DiagnosticSeverity.INFO,
        title: String,
        summary: String,
        payload: String? = null
    ) {
        val entry = DiagnosticLogEntry(
            timestampEpochMs = clock(),
            category = category,
            severity = severity,
            title = DiagnosticMasker.sanitize(title) ?: title,
            summary = DiagnosticMasker.sanitize(summary) ?: summary,
            payload = DiagnosticMasker.sanitize(payload)
        )
        val merged: List<DiagnosticLogEntry>
        synchronized(ringLock) {
            mainEntries.addFirst(entry)
            while (mainEntries.size > maxEntries) {
                mainEntries.removeLast()
            }
            merged = snapshotMergedLocked()
        }
        _logs.value = merged
        schedulePersist()
    }

    /**
     * Records low-priority RF / cellular signal telemetry into a separate, smaller ring buffer
     * so signal churn can never evict FCM, WorkManager, HTTP, or SMS dispatch diagnostics.
     */
    fun logTelemetry(
        title: String,
        summary: String,
        severity: DiagnosticSeverity = DiagnosticSeverity.INFO,
        payload: String? = null
    ) {
        val entry = DiagnosticLogEntry(
            timestampEpochMs = clock(),
            category = DiagnosticCategory.TELEPHONY,
            severity = severity,
            title = DiagnosticMasker.sanitize(title) ?: title,
            summary = DiagnosticMasker.sanitize(summary) ?: summary,
            payload = DiagnosticMasker.sanitize(payload)
        )
        val merged: List<DiagnosticLogEntry>
        synchronized(ringLock) {
            telemetryEntries.addFirst(entry)
            while (telemetryEntries.size > maxTelemetryEntries) {
                telemetryEntries.removeLast()
            }
            merged = snapshotMergedLocked()
        }
        _logs.value = merged
        // Telemetry ring is kept in memory without thrashing disk writes on every RF update.
    }

    /**
     * Logs strictly allowlisted HTTP metadata: method, path, HTTP status, error code, and duration.
     * Never records request or response bodies.
     */
    fun logHttpMetadata(
        method: String,
        path: String,
        httpStatus: Int?,
        errorCode: String?,
        durationMs: Long
    ) {
        val severity = when {
            httpStatus == null -> DiagnosticSeverity.ERROR
            httpStatus >= 500 -> DiagnosticSeverity.ERROR
            httpStatus >= 400 -> DiagnosticSeverity.WARN
            else -> DiagnosticSeverity.INFO
        }
        val statusText = httpStatus?.let { "HTTP $it" } ?: "NETWORK_ERR"
        val summary = buildString {
            append("$statusText • ${durationMs}ms")
            if (!errorCode.isNullOrBlank()) {
                append(" • code=$errorCode")
            }
        }
        val allowlistedPayload = buildString {
            append("method=$method path=$path status=${httpStatus ?: "NONE"} durationMs=$durationMs")
            if (!errorCode.isNullOrBlank()) {
                append(" errorCode=$errorCode")
            }
        }
        log(
            category = DiagnosticCategory.HTTP,
            severity = severity,
            title = "$method $path",
            summary = summary,
            payload = allowlistedPayload
        )
    }

    fun logHttp(
        method: String,
        path: String,
        httpStatus: Int?,
        durationMs: Long,
        requestPayload: String?,
        responsePayload: String?,
        error: String? = null
    ) {
        logHttpMetadata(
            method = method,
            path = path,
            httpStatus = httpStatus,
            errorCode = error?.take(64),
            durationMs = durationMs
        )
    }

    fun logTelephony(
        title: String,
        summary: String,
        severity: DiagnosticSeverity = DiagnosticSeverity.INFO,
        payload: String? = null
    ) {
        log(
            category = DiagnosticCategory.TELEPHONY,
            severity = severity,
            title = title,
            summary = summary,
            payload = payload
        )
    }

    fun logPush(
        title: String,
        summary: String,
        severity: DiagnosticSeverity = DiagnosticSeverity.INFO,
        payload: String? = null
    ) {
        log(
            category = DiagnosticCategory.PUSH,
            severity = severity,
            title = title,
            summary = summary,
            payload = payload
        )
    }

    fun logService(
        title: String,
        summary: String,
        severity: DiagnosticSeverity = DiagnosticSeverity.INFO,
        payload: String? = null
    ) {
        log(
            category = DiagnosticCategory.SERVICE,
            severity = severity,
            title = title,
            summary = summary,
            payload = payload
        )
    }

    fun flushToDisk() {
        val snapshot = synchronized(ringLock) { mainEntries.toList() }
        synchronized(persistLock) {
            pendingPersistTask?.cancel(false)
            pendingPersistTask = null
        }
        persistEntriesSafe(snapshot)
    }

    fun clear() {
        synchronized(ringLock) {
            mainEntries.clear()
            telemetryEntries.clear()
        }
        _logs.value = emptyList()
        val file = storageFile ?: return
        synchronized(persistLock) {
            pendingPersistTask?.cancel(false)
            pendingPersistTask = null
            try {
                if (file.exists()) file.delete()
            } catch (_: Exception) {
                // Best-effort clear
            }
        }
    }

    private fun snapshotMergedLocked(): List<DiagnosticLogEntry> {
        if (telemetryEntries.isEmpty()) return mainEntries.toList()
        if (mainEntries.isEmpty()) return telemetryEntries.toList()
        return (mainEntries + telemetryEntries).sortedByDescending { it.timestampEpochMs }
    }

    private fun schedulePersist() {
        if (storageFile == null) return
        if (persistDebounceMs <= 0L) {
            val snapshot = synchronized(ringLock) { mainEntries.toList() }
            persistEntriesSafe(snapshot)
            return
        }
        synchronized(persistLock) {
            val existing = pendingPersistTask
            if (existing != null && !existing.isDone && !existing.isCancelled) {
                return
            }
            pendingPersistTask = persistExecutor.schedule(
                {
                    synchronized(persistLock) {
                        pendingPersistTask = null
                    }
                    val snapshot = synchronized(ringLock) { mainEntries.toList() }
                    persistEntriesSafe(snapshot)
                },
                persistDebounceMs,
                java.util.concurrent.TimeUnit.MILLISECONDS
            )
        }
    }

    private fun loadPersistedEntries(): List<DiagnosticLogEntry> {
        val file = storageFile ?: return emptyList()
        if (!file.exists()) return emptyList()
        return synchronized(persistLock) {
            try {
                val raw = file.readText(Charsets.UTF_8)
                if (raw.isBlank()) return@synchronized emptyList()
                val decoded = json.decodeFromString<List<PersistedDiagnosticEntry>>(raw)
                decoded.take(maxEntries).map { item ->
                    DiagnosticLogEntry(
                        id = item.id,
                        timestampEpochMs = item.timestampEpochMs,
                        category = DiagnosticCategory.entries.firstOrNull { it.name == item.category }
                            ?: DiagnosticCategory.SERVICE,
                        severity = DiagnosticSeverity.entries.firstOrNull { it.name == item.severity }
                            ?: DiagnosticSeverity.INFO,
                        title = DiagnosticMasker.sanitize(item.title) ?: item.title,
                        summary = DiagnosticMasker.sanitize(item.summary) ?: item.summary,
                        payload = DiagnosticMasker.sanitize(item.payload)
                    )
                }
            } catch (_: Exception) {
                emptyList()
            }
        }
    }

    private fun persistEntriesSafe(entries: List<DiagnosticLogEntry>) {
        val file = storageFile ?: return
        synchronized(persistLock) {
            try {
                val toPersist = entries.take(maxPersistedEntries).map { e ->
                    PersistedDiagnosticEntry(
                        id = e.id,
                        timestampEpochMs = e.timestampEpochMs,
                        category = e.category.name,
                        severity = e.severity.name,
                        title = e.title,
                        summary = e.summary,
                        payload = e.payload
                    )
                }
                val encoded = json.encodeToString(toPersist)
                val tmp = File(file.parentFile, "${file.name}.tmp")
                tmp.writeText(encoded, Charsets.UTF_8)
                if (!tmp.renameTo(file)) {
                    file.writeText(encoded, Charsets.UTF_8)
                    tmp.delete()
                }
            } catch (_: Exception) {
                // Never crash runtime logging due to transient disk I/O issues
            }
        }
    }
}
