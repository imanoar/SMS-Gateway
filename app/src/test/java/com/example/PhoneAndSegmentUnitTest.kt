package com.example

import com.example.diagnostics.DiagnosticLogStore
import com.example.diagnostics.DiagnosticMasker
import com.example.domain.PhoneNormalizer
import com.example.domain.PhoneValidationResult
import com.example.domain.SmsEncoding
import com.example.domain.SmsSegmentCalculator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PhoneAndSegmentUnitTest {

    @Test
    fun `normalizes valid Bangladeshi mobile numbers to E164`() {
        val inputs = listOf(
            "01711223344",
            "8801711223344",
            "+8801711223344",
            "00880 1711-223344",
            "+880 (1711) 223-344"
        )
        for (raw in inputs) {
            val res = PhoneNormalizer.normalizeBangladeshiMobile(raw)
            assertTrue("Expected valid for $raw", res is PhoneValidationResult.Valid)
            val valid = res as PhoneValidationResult.Valid
            assertEquals("+8801711223344", valid.e164)
            assertEquals("+88017******44", valid.masked)
        }
    }

    @Test
    fun `rejects invalid Bangladeshi mobile numbers`() {
        val invalids = listOf(
            "",
            "01112345678", // invalid operator prefix
            "01212345678",
            "+14155551234", // non-BD
            "0171122334", // too short
            "017112233445" // too long
        )
        for (raw in invalids) {
            val res = PhoneNormalizer.normalizeBangladeshiMobile(raw)
            assertTrue("Expected invalid for $raw", res is PhoneValidationResult.Invalid)
        }
    }

    @Test
    fun `calculates GSM-7 single and multipart segments accurately`() {
        val single = SmsSegmentCalculator.estimate("A".repeat(160))
        assertEquals(SmsEncoding.GSM_7, single.encoding)
        assertEquals(1, single.segmentCount)
        assertFalse(single.exceedsSafetyLimit)

        val twoParts = SmsSegmentCalculator.estimate("A".repeat(161))
        assertEquals(SmsEncoding.GSM_7, twoParts.encoding)
        assertEquals(2, twoParts.segmentCount)
        assertFalse(twoParts.exceedsSafetyLimit)

        val threeParts = SmsSegmentCalculator.estimate("A".repeat(459))
        assertEquals(3, threeParts.segmentCount)
        assertFalse(threeParts.exceedsSafetyLimit)

        val fourParts = SmsSegmentCalculator.estimate("A".repeat(460))
        assertEquals(4, fourParts.segmentCount)
        assertTrue(fourParts.exceedsSafetyLimit)
    }

    @Test
    fun `calculates Bengali Unicode UCS-2 segments accurately`() {
        val bengaliShort = "টুকরি এসএমএস গেটওয়ে টেস্ট"
        val est1 = SmsSegmentCalculator.estimate(bengaliShort)
        assertEquals(SmsEncoding.UCS_2, est1.encoding)
        assertEquals(1, est1.segmentCount)
        assertFalse(est1.exceedsSafetyLimit)

        val bengali71 = "ক".repeat(71)
        val est2 = SmsSegmentCalculator.estimate(bengali71)
        assertEquals(SmsEncoding.UCS_2, est2.encoding)
        assertEquals(2, est2.segmentCount)
        assertFalse(est2.exceedsSafetyLimit)

        val bengali202 = "ক".repeat(202)
        val est4 = SmsSegmentCalculator.estimate(bengali202)
        assertEquals(SmsEncoding.UCS_2, est4.encoding)
        assertEquals(4, est4.segmentCount)
        assertTrue(est4.exceedsSafetyLimit)
    }

    @Test
    fun `diagnostic masker redacts bearer tokens, pairing codes, SMS bodies, and phone numbers`() {
        val raw = """Authorization: Bearer super_secret_token_9876 {"pairingCode":"PAIR-9988","deviceToken":"tok_abcdef1234","to":"+8801712345678","message":"Secret OTP 123456"}"""
        val masked = DiagnosticMasker.sanitize(raw)!!

        assertFalse(masked.contains("super_secret_token"))
        assertFalse(masked.contains("PAIR-9988"))
        assertFalse(masked.contains("tok_abcdef"))
        assertFalse(masked.contains("+8801712345678"))
        assertFalse(masked.contains("Secret OTP 123456"))
        assertTrue(masked.contains("REDACTED"))
        assertTrue(masked.contains("+88017******78"))
        assertTrue(masked.contains("REDACTED_SMS_BODY"))

        val store = DiagnosticLogStore()
        store.logHttp("POST", "/api/v1/devices/pair", 200, 12, raw, raw)
        val entry = store.logs.value.first()
        val payloadText = entry.payload ?: ""
        assertFalse(payloadText.contains("PAIR-9988"))
        assertFalse(payloadText.contains("tok_abcdef"))
    }

    @Test
    fun `connectivity status badge classifies stable, unstable cellular data, and offline states accurately`() {
        val base = com.example.domain.DeviceTelemetry(
            hasTelephonyHardware = true,
            isLikelyEmulator = false,
            smsPermissionGranted = true,
            phoneStatePermissionGranted = true,
            notificationPermissionGranted = true,
            activeSims = emptyList(),
            simDetectionLimitation = null,
            mobileNetworkAvailable = true,
            airplaneModeOn = false,
            internetConnected = true,
            networkType = "wifi",
            batteryLevel = 80,
            isBatteryOptimizationIgnored = true,
            isRestrictedPermissionHintApplicable = false,
            signalStrength = com.example.domain.SignalStrengthInfo(dbm = -80, asu = 30, level = 4, qualityLabel = "Excellent", isUnstable = false, unstableWarning = null),
            mobileDataState = com.example.domain.MobileDataState.CONNECTED,
            networkUnstableWarning = null
        )

        assertEquals(
            com.example.ui.components.ConnectivityBadgeState.STABLE,
            com.example.ui.components.resolveConnectivityBadgeState(base)
        )

        val unstableCellular = base.copy(
            networkType = "cellular",
            mobileDataState = com.example.domain.MobileDataState.SUSPENDED,
            networkUnstableWarning = "Mobile data suspended"
        )
        assertEquals(
            com.example.ui.components.ConnectivityBadgeState.UNSTABLE,
            com.example.ui.components.resolveConnectivityBadgeState(unstableCellular)
        )

        val offline = base.copy(internetConnected = false, networkType = "none")
        assertEquals(
            com.example.ui.components.ConnectivityBadgeState.OFFLINE,
            com.example.ui.components.resolveConnectivityBadgeState(offline)
        )

        val airplane = base.copy(airplaneModeOn = true)
        assertEquals(
            com.example.ui.components.ConnectivityBadgeState.OFFLINE,
            com.example.ui.components.resolveConnectivityBadgeState(airplane)
        )
    }
}
