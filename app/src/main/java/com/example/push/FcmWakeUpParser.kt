package com.example.push

import com.example.domain.SafetyLimits

sealed interface FcmWakeUpValidation {
    data class ValidWakeUp(
        val type: String,
        val version: String,
        val jobHintCount: Int?,
        val isUrgentHint: Boolean = false
    ) : FcmWakeUpValidation

    data class Ignored(val reason: String) : FcmWakeUpValidation
}

/**
 * Validates incoming FCM data-only wake-up payloads.
 *
 * Security & privacy invariant:
 * - FCM payloads are treated strictly as untrusted wake-up hints.
 * - Never trusts or extracts SMS bodies, phone numbers, credentials, or dispatch commands from FCM.
 * - Only accepts `type == "sms_jobs_available"` and `version == "2"`.
 */
object FcmWakeUpParser {

    fun parse(data: Map<String, String>): FcmWakeUpValidation {
        val type = data["type"]?.trim()
        val version = data["version"]?.trim()

        if (type.isNullOrBlank()) {
            return FcmWakeUpValidation.Ignored("Missing FCM wake-up 'type' field.")
        }
        if (type != SafetyLimits.SUPPORTED_FCM_WAKEUP_TYPE) {
            return FcmWakeUpValidation.Ignored("Unsupported FCM payload type '$type'.")
        }
        if (version != SafetyLimits.SUPPORTED_FCM_WAKEUP_VERSION) {
            return FcmWakeUpValidation.Ignored("Unsupported FCM payload version '${version ?: "<missing>"}'.")
        }
        val hintCount = data["pendingCount"]?.trim()?.toIntOrNull()?.takeIf { it >= 0 }
        val urgentFlag = data["urgent"]?.trim()?.equals("true", ignoreCase = true) == true ||
            data["priority"]?.trim()?.equals("high", ignoreCase = true) == true
        return FcmWakeUpValidation.ValidWakeUp(
            type = type,
            version = version,
            jobHintCount = hintCount,
            isUrgentHint = urgentFlag
        )
    }
}
