package com.example.diagnostics

import com.example.domain.PhoneNormalizer
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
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

/**
 * Redacts credentials, bearer tokens, pairing codes, FCM registration targets,
 * raw phone numbers, and SMS content before any log entry enters Diagnostics.
 */
object DiagnosticMasker {
    private val bearerRegex = Regex("(?i)(Bearer\\s+)([A-Za-z0-9._\\-~+/]+=*)")
    private val secretFieldRegex = Regex(
        """(?i)"(deviceToken|pairingCode|token|target|fcmToken|installationId|fid|authorization|password|apiKey|secret)"\s*:\s*"([^"]*)""""
    )
    private val messageFieldRegex = Regex(
        """(?i)"(message)"\s*:\s*"((?:\\.|[^"\\])*)""""
    )
    private val bdPhoneRegex = Regex("""\+8801[3-9]\d{8}""")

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
        return if (result.length > 1500) result.take(1500) + "…[truncated]" else result
    }
}

/**
 * Thread-safe in-memory ring buffer capturing real-time HTTP, Telephony, Push/FCM, and Worker logs
 * for the Diagnostics screen. Never persists raw payloads to disk or emits credentials to Logcat.
 */
class DiagnosticLogStore(
    private val maxEntries: Int = 350,
    private val clock: () -> Long = { System.currentTimeMillis() }
) {
    private val _logs = MutableStateFlow<List<DiagnosticLogEntry>>(emptyList())
    val logs: StateFlow<List<DiagnosticLogEntry>> = _logs.asStateFlow()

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
        _logs.update { current ->
            val next = listOf(entry) + current
            if (next.size > maxEntries) next.take(maxEntries) else next
        }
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
        val severity = when {
            error != null -> DiagnosticSeverity.ERROR
            httpStatus != null && httpStatus >= 500 -> DiagnosticSeverity.ERROR
            httpStatus != null && httpStatus >= 400 -> DiagnosticSeverity.WARN
            else -> DiagnosticSeverity.INFO
        }
        val statusText = httpStatus?.let { "HTTP $it" } ?: "NETWORK_ERR"
        val combinedPayload = buildString {
            if (!requestPayload.isNullOrBlank()) {
                append("REQ: ").append(requestPayload)
            }
            if (!responsePayload.isNullOrBlank()) {
                if (isNotEmpty()) append("\n")
                append("RES: ").append(responsePayload)
            }
            if (!error.isNullOrBlank()) {
                if (isNotEmpty()) append("\n")
                append("ERR: ").append(error)
            }
        }.ifBlank { null }

        log(
            category = DiagnosticCategory.HTTP,
            severity = severity,
            title = "$method $path",
            summary = "$statusText • ${durationMs}ms",
            payload = combinedPayload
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

    fun clear() {
        _logs.value = emptyList()
    }
}
