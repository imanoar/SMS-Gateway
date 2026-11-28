package com.example.domain

enum class SmsEncoding(val label: String) {
    GSM_7("GSM-7"),
    UCS_2("UCS-2 (Unicode)")
}

data class SmsSegmentEstimate(
    val characterCount: Int,
    val codeUnitCount: Int,
    val encoding: SmsEncoding,
    val segmentCount: Int,
    val maxCharsPerSegment: Int,
    val remainingInCurrentSegment: Int,
    val exceedsSafetyLimit: Boolean
)

/**
 * Pure Kotlin GSM-7 / UCS-2 SMS segmentation calculator supporting English and Bengali Unicode.
 * Used for live UI preview, validation, and JVM unit tests; actual real dispatch uses
 * Android's native SmsManager.divideMessage() and verifies segment limits before sending.
 */
object SmsSegmentCalculator {

    private val gsmBasicChars: Set<Char> = setOf(
        '@', '£', '$', '¥', 'è', 'é', 'ù', 'ì', 'ò', 'Ç', '\n', 'Ø', 'ø', '\r', 'Å', 'å',
        'Δ', '_', 'Φ', 'Γ', 'Λ', 'Ω', 'Π', 'Ψ', 'Σ', 'Θ', 'Ξ', 'Æ', 'æ', 'ß', 'É',
        ' ', '!', '"', '#', '¤', '%', '&', '\'', '(', ')', '*', '+', ',', '-', '.', '/',
        '0', '1', '2', '3', '4', '5', '6', '7', '8', '9', ':', ';', '<', '=', '>', '?',
        '¡', 'A', 'B', 'C', 'D', 'E', 'F', 'G', 'H', 'I', 'J', 'K', 'L', 'M', 'N', 'O',
        'P', 'Q', 'R', 'S', 'T', 'U', 'V', 'W', 'X', 'Y', 'Z', 'Ä', 'Ö', 'Ñ', 'Ü', '§',
        '¿', 'a', 'b', 'c', 'd', 'e', 'f', 'g', 'h', 'i', 'j', 'k', 'l', 'm', 'n', 'o',
        'p', 'q', 'r', 's', 't', 'u', 'v', 'w', 'x', 'y', 'z', 'ä', 'ö', 'ñ', 'ü', 'à'
    )

    private val gsmExtendedChars: Set<Char> = setOf(
        '^', '{', '}', '\\', '[', '~', ']', '|', '€'
    )

    fun estimate(message: String, maxAllowedSegments: Int = SafetyLimits.MAX_SMS_SEGMENTS): SmsSegmentEstimate {
        if (message.isEmpty()) {
            return SmsSegmentEstimate(
                characterCount = 0,
                codeUnitCount = 0,
                encoding = SmsEncoding.GSM_7,
                segmentCount = 0,
                maxCharsPerSegment = 160,
                remainingInCurrentSegment = 160,
                exceedsSafetyLimit = false
            )
        }

        var isGsm7 = true
        var gsmSeptets = 0
        for (ch in message) {
            when {
                ch in gsmBasicChars -> gsmSeptets += 1
                ch in gsmExtendedChars -> gsmSeptets += 2
                else -> {
                    isGsm7 = false
                    break
                }
            }
        }

        return if (isGsm7) {
            if (gsmSeptets <= 160) {
                SmsSegmentEstimate(
                    characterCount = message.length,
                    codeUnitCount = gsmSeptets,
                    encoding = SmsEncoding.GSM_7,
                    segmentCount = 1,
                    maxCharsPerSegment = 160,
                    remainingInCurrentSegment = 160 - gsmSeptets,
                    exceedsSafetyLimit = 1 > maxAllowedSegments
                )
            } else {
                val segments = (gsmSeptets + 152) / 153
                val capacity = segments * 153
                SmsSegmentEstimate(
                    characterCount = message.length,
                    codeUnitCount = gsmSeptets,
                    encoding = SmsEncoding.GSM_7,
                    segmentCount = segments,
                    maxCharsPerSegment = 153,
                    remainingInCurrentSegment = capacity - gsmSeptets,
                    exceedsSafetyLimit = segments > maxAllowedSegments
                )
            }
        } else {
            val ucs2Units = message.length // UTF-16 code units
            if (ucs2Units <= 70) {
                SmsSegmentEstimate(
                    characterCount = message.length,
                    codeUnitCount = ucs2Units,
                    encoding = SmsEncoding.UCS_2,
                    segmentCount = 1,
                    maxCharsPerSegment = 70,
                    remainingInCurrentSegment = 70 - ucs2Units,
                    exceedsSafetyLimit = 1 > maxAllowedSegments
                )
            } else {
                val segments = (ucs2Units + 66) / 67
                val capacity = segments * 67
                SmsSegmentEstimate(
                    characterCount = message.length,
                    codeUnitCount = ucs2Units,
                    encoding = SmsEncoding.UCS_2,
                    segmentCount = segments,
                    maxCharsPerSegment = 67,
                    remainingInCurrentSegment = capacity - ucs2Units,
                    exceedsSafetyLimit = segments > maxAllowedSegments
                )
            }
        }
    }
}
