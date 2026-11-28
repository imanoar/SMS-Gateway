package com.example.domain

sealed interface PhoneValidationResult {
    data class Valid(val e164: String, val masked: String) : PhoneValidationResult
    data class Invalid(val reason: String) : PhoneValidationResult
}

/**
 * Validates and normalizes Bangladeshi mobile numbers to E.164 (+8801XXXXXXXXX).
 * Supports operator prefixes 013 through 019 (standard BTRC mobile allocations).
 */
object PhoneNormalizer {

    private val bdE164Regex = Regex("^\\+8801[3-9]\\d{8}$")

    fun normalizeBangladeshiMobile(rawInput: String): PhoneValidationResult {
        val cleaned = rawInput
            .trim()
            .replace(" ", "")
            .replace("-", "")
            .replace("(", "")
            .replace(")", "")

        if (cleaned.isEmpty()) {
            return PhoneValidationResult.Invalid("Mobile number cannot be empty.")
        }

        val candidate = when {
            cleaned.startsWith("+880") -> cleaned
            cleaned.startsWith("00880") -> "+880" + cleaned.removePrefix("00880")
            cleaned.startsWith("880") -> "+$cleaned"
            cleaned.startsWith("01") -> "+88$cleaned"
            else -> return PhoneValidationResult.Invalid(
                "Enter a Bangladeshi mobile number starting with 01, 8801, or +8801."
            )
        }

        if (!bdE164Regex.matches(candidate)) {
            return PhoneValidationResult.Invalid(
                "Invalid Bangladeshi mobile format. Expected +8801[3-9]XXXXXXXX (11 local digits)."
            )
        }

        return PhoneValidationResult.Valid(
            e164 = candidate,
            masked = maskRecipient(candidate)
        )
    }

    fun maskRecipient(e164OrRaw: String): String {
        val trimmed = e164OrRaw.trim()
        if (trimmed.length < 7) return "****"
        val prefix = trimmed.take(6) // e.g. +88017
        val suffix = trimmed.takeLast(2) // e.g. 89
        val hiddenCount = (trimmed.length - prefix.length - suffix.length).coerceAtLeast(4)
        return prefix + "*".repeat(hiddenCount) + suffix
    }
}
