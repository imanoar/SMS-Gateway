package com.example

import com.example.data.network.ApiEnvelope
import com.example.data.network.BackendUrlValidator
import com.example.data.network.BeginJobRequest
import com.example.data.network.BeginJobResponseData
import com.example.data.network.GatewaySyncRequest
import com.example.data.network.GatewaySyncResponseData
import com.example.data.network.HealthData
import com.example.data.network.HttpGatewayApiClient
import com.example.data.network.JobEventRequest
import com.example.data.network.JobEventResponseData
import com.example.data.network.PairDeviceRequest
import com.example.data.network.PairDeviceResponseData
import com.example.data.network.PushRegistrationRequest
import com.example.data.network.PushRegistrationResponseData
import com.example.diagnostics.DiagnosticMasker
import com.example.domain.DispatchMode
import com.example.domain.SyncReason
import com.example.push.FcmWakeUpParser
import com.example.push.FcmWakeUpValidation
import kotlinx.serialization.encodeToString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ApiContractSerializationTest {

    private val json = HttpGatewayApiClient.defaultJson()

    @Test
    fun `validates strict HTTPS backend URLs and never duplicates api v1 path`() {
        assertTrue(BackendUrlValidator.validateHttpsBaseUrl("https://sms.tukri.bd").isSuccess)
        assertEquals(
            "https://sms.tukri.bd",
            BackendUrlValidator.validateHttpsBaseUrl("https://sms.tukri.bd/").getOrThrow()
        )
        assertEquals(
            "https://sms.tukri.bd",
            BackendUrlValidator.validateHttpsBaseUrl("https://sms.tukri.bd/api/v1").getOrThrow()
        )
        assertEquals(
            "https://sms.tukri.bd/api/v1",
            BackendUrlValidator.apiBaseUrl("https://sms.tukri.bd/api/v1/")
        )
        assertTrue(BackendUrlValidator.validateHttpsBaseUrl("http://sms.tukri.bd").isFailure)
        assertTrue(BackendUrlValidator.validateHttpsBaseUrl("https://user:pass@sms.tukri.bd").isFailure)
        assertTrue(BackendUrlValidator.validateHttpsBaseUrl("not-a-url").isFailure)
    }

    @Test
    fun `validates health endpoint service, version, and status across standalone-prototype and production environments`() {
        val prodHealth = HealthData("tukri-sms-engine", "production", "1", "healthy")
        assertTrue(BackendUrlValidator.validateHealthCompatibility(prodHealth).isSuccess)

        val standalonePrototypeHealth = prodHealth.copy(environment = "standalone-prototype")
        assertTrue(BackendUrlValidator.validateHealthCompatibility(standalonePrototypeHealth).isSuccess)

        val stagingHealth = prodHealth.copy(environment = "staging")
        assertTrue(BackendUrlValidator.validateHealthCompatibility(stagingHealth).isSuccess)

        assertTrue(BackendUrlValidator.validateHealthCompatibility(prodHealth.copy(apiVersion = "2")).isFailure)
        assertTrue(BackendUrlValidator.validateHealthCompatibility(prodHealth.copy(service = "other")).isFailure)
        assertTrue(BackendUrlValidator.validateHealthCompatibility(prodHealth.copy(status = "degraded")).isFailure)
    }

    @Test
    fun `serializes and parses all V2 API contract payloads including push-registration and sync`() {
        val pairReqJson = json.encodeToString(PairDeviceRequest("CODE123", "Gateway 01", "2.0.0"))
        assertTrue(pairReqJson.contains("\"pairingCode\":\"CODE123\""))
        assertTrue(pairReqJson.contains("\"appVersion\":\"2.0.0\""))

        val pairEnvelope = json.decodeFromString(
            ApiEnvelope.serializer(PairDeviceResponseData.serializer()),
            """{"ok":true,"data":{"deviceId":"dev-1","deviceToken":"tok-1","recoveryIntervalSeconds":900}}"""
        )
        assertTrue(pairEnvelope.ok)
        assertEquals("dev-1", pairEnvelope.data?.deviceId)
        assertEquals(900, pairEnvelope.data?.recoveryIntervalSeconds)

        // PUT /api/v1/devices/push-registration (FID primary mode for v2.0.1)
        val pushFidReq = json.encodeToString(
            PushRegistrationRequest("fcm", "fid", "fid_secret_456", "2.0.1")
        )
        assertTrue(pushFidReq.contains("\"provider\":\"fcm\""))
        assertTrue(pushFidReq.contains("\"targetType\":\"fid\""))
        assertTrue(pushFidReq.contains("\"target\":\"fid_secret_456\""))
        assertTrue(pushFidReq.contains("\"appVersion\":\"2.0.1\""))

        val pushResp = json.decodeFromString(
            ApiEnvelope.serializer(PushRegistrationResponseData.serializer()),
            """{"ok":true,"data":{"registered":true,"updatedAt":"2026-11-27T10:00:00Z"}}"""
        )
        assertEquals(true, pushResp.data?.registered)

        // POST /api/v1/devices/sync with all 5 reason values + nullable simSlot/batteryLevel
        SyncReason.entries.forEach { reason ->
            val syncReqJson = json.encodeToString(
                GatewaySyncRequest("2.0.0", 90, true, true, true, 0, "wifi", reason.wireValue, true)
            )
            assertTrue(syncReqJson.contains("\"reason\":\"${reason.wireValue}\""))
            assertTrue(syncReqJson.contains("\"claim\":true"))
        }

        val syncNullSimJson = json.encodeToString(
            GatewaySyncRequest("2.0.0", null, false, false, false, null, "none", "operator", false)
        )
        assertTrue(syncNullSimJson.contains("\"batteryLevel\":null"))
        assertTrue(syncNullSimJson.contains("\"simSlot\":null"))
        assertTrue(syncNullSimJson.contains("\"claim\":false"))

        val syncResp = json.decodeFromString(
            ApiEnvelope.serializer(GatewaySyncResponseData.serializer()),
            """{"ok":true,"data":{"serverTime":"2026-11-27T10:00:00Z","paused":false,"realSmsEnabled":true,"recoveryIntervalSeconds":900,"job":{"jobId":"j1","attemptId":"a1","to":"+8801711000001","message":"Hello","mode":"real","expiresAt":"2026-11-27T11:00:00Z","leaseExpiresAt":"2026-11-27T10:05:00Z"},"moreEligible":true}}"""
        )
        assertNotNull(syncResp.data?.job)
        val syncData = syncResp.data!!
        assertTrue(syncData.moreEligible)
        assertEquals(900, syncData.recoveryIntervalSeconds)
        assertEquals(DispatchMode.REAL, DispatchMode.fromProductionWireStrict("real"))
        assertNull("Production must reject simulate mode", DispatchMode.fromProductionWireStrict("simulate"))

        val beginReqJson = json.encodeToString(BeginJobRequest("a1", 2, 1))
        assertTrue(beginReqJson.contains("\"segmentCount\":2"))
        assertTrue(beginReqJson.contains("\"simSlot\":1"))

        val beginResp = json.decodeFromString(
            ApiEnvelope.serializer(BeginJobResponseData.serializer()),
            """{"ok":true,"data":{"jobId":"j1","attemptId":"a1","status":"submitting","authorizedUntil":"2026-11-27T10:01:00Z"}}"""
        )
        assertEquals("submitting", beginResp.data?.status)

        val eventReqJson = json.encodeToString(
            JobEventRequest("a1", "ev-1", "sent", 1, 0, 0, null)
        )
        assertTrue(eventReqJson.contains("\"eventId\":\"ev-1\""))
        assertTrue(eventReqJson.contains("\"errorCode\":null"))

        val eventResp = json.decodeFromString(
            ApiEnvelope.serializer(JobEventResponseData.serializer()),
            """{"ok":true,"data":{"jobId":"j1","status":"sent","updatedAt":"2026-11-27T10:00:30Z"}}"""
        )
        assertEquals("sent", eventResp.data?.status)
    }

    @Test
    fun `FcmWakeUpParser validates type and version strictly and ignores malformed payloads`() {
        val valid = FcmWakeUpParser.parse(mapOf("type" to "sms_jobs_available", "version" to "2", "pendingCount" to "3"))
        assertTrue(valid is FcmWakeUpValidation.ValidWakeUp)
        assertEquals(3, (valid as FcmWakeUpValidation.ValidWakeUp).jobHintCount)

        assertTrue(FcmWakeUpParser.parse(emptyMap()) is FcmWakeUpValidation.Ignored)
        assertTrue(FcmWakeUpParser.parse(mapOf("type" to "sms_jobs_available", "version" to "1")) is FcmWakeUpValidation.Ignored)
        assertTrue(FcmWakeUpParser.parse(mapOf("type" to "other", "version" to "2")) is FcmWakeUpValidation.Ignored)
    }

    @Test
    fun `DiagnosticMasker redacts FCM targets, tokens, pairing codes, phone numbers, and SMS bodies`() {
        val raw = """{"provider":"fcm","targetType":"token","target":"dX8_REAL_FCM_TOKEN_999","deviceToken":"SECRET_BEARER","pairingCode":"PAIR99","to":"+8801712345678","message":"OTP 123456"}"""
        val masked = DiagnosticMasker.sanitize(raw)!!
        assertFalse(masked.contains("dX8_REAL_FCM_TOKEN_999"))
        assertFalse(masked.contains("SECRET_BEARER"))
        assertFalse(masked.contains("PAIR99"))
        assertFalse(masked.contains("01712345678"))
        assertFalse(masked.contains("OTP 123456"))
    }
}
