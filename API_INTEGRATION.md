# Tukri SMS Gateway V2.0.1 — Backend API & FCM Integration Contract

This document defines the V2.0.1 production contract between **Tukri SMS Gateway** (`bd.tukri.smsgateway.prototype`, `versionName = 2.0.1`, `versionCode = 5`) and the Cloudflare Workers backend (`https://sms.tukri.bd`).

## 1. Base URL, Transport & Authentication

- **Origin:** `https://sms.tukri.bd` (configurable in Settings; strictly HTTPS, no credentials in URL; both `https://sms.tukri.bd` and `https://sms.tukri.bd/api/v1` normalize cleanly without duplicating `/api/v1`)
- **API Base:** `https://sms.tukri.bd/api/v1`
- **Content-Type:** `application/json` (camelCase fields, UTC ISO-8601 timestamps)
- **Authentication:** `Authorization: Bearer <deviceToken>` on all authenticated device endpoints (`/push-registration`, `/sync`, `/jobs/{jobId}/begin`, `/jobs/{jobId}/events`)
- **Envelope:** All JSON responses use:
  ```json
  {
    "ok": true,
    "data": { ... },
    "error": null
  }
  ```
  Error responses return `"ok": false` with `"error": { "code": "...", "message": "..." }`.

---

## 2. Production Endpoints

### 2.1 `GET /health`
Unauthenticated pre-flight compatibility check before pairing or operator connectivity verification.

**Response (`200 OK`):**
```json
{
  "ok": true,
  "data": {
    "service": "tukri-sms-engine",
    "environment": "standalone-prototype",
    "apiVersion": "1",
    "status": "healthy"
  }
}
```
Client validates HTTPS, `service == "tukri-sms-engine"`, `apiVersion == "1"`, and `status == "healthy"`. `"standalone-prototype"`, `"production"`, `"staging"`, and `"preview"` environments are all accepted.

---

### 2.2 `POST /api/v1/devices/pair`
Exchanges a single-use administrator pairing code for a long-lived device bearer token (stored encrypted via Android Keystore AES-256-GCM).

**Request:**
```json
{
  "pairingCode": "TUKRI-XXXX-XXXX",
  "deviceName": "Tukri Gateway Phone 01",
  "appVersion": "2.0.1"
}
```

**Response (`200 OK`):**
```json
{
  "ok": true,
  "data": {
    "deviceId": "dev_01J...",
    "deviceToken": "tok_...",
    "recoveryIntervalSeconds": 900,
    "pollIntervalSeconds": 10,
    "heartbeatIntervalSeconds": 30
  }
}
```
- `recoveryIntervalSeconds` defaults to `900` (15 minutes; clamped client-side to Android WorkManager's minimum 15-minute periodic interval).
- Error codes: `INVALID_PAIRING_CODE` (`400`), `EXPIRED_PAIRING_CODE` (`410`).

---

### 2.3 `PUT /api/v1/devices/push-registration`
Registers or refreshes the device's FCM-confirmed **Firebase Installation ID (FID)** with the backend. Called automatically once paired and `TukriFirebaseMessagingService.onRegistered(installationId)` has confirmed FCM registration, on FID rotation, on app version upgrade (`2.0.0 → 2.0.1`), or on operator manual refresh (`Refresh FCM FID Registration`).

**Request:**
```json
{
  "provider": "fcm",
  "targetType": "fid",
  "target": "<FCM_CONFIRMED_FIREBASE_INSTALLATION_ID>",
  "appVersion": "2.0.1"
}
```
- `provider`: `"fcm"`
- `targetType`: `"fid"` (modern FID-based FCM registration via `firebase-messaging` v25.1.0+ and `firebase_messaging_installation_id_enabled=true`).
- `target`: The FID delivered by `FirebaseMessagingService.onRegistered(installationId)` — never an unconfirmed raw `FirebaseInstallations.id`. Always redacted in Diagnostics logs by `DiagnosticMasker`.
- **Deduplication:** `PushRegistrationManager` computes a SHA-256 fingerprint of `("fcm", "fid", fid, appVersion)` and skips redundant uploads unless forced or the fingerprint changes.

**Response (`200 OK`):**
```json
{
  "ok": true,
  "data": {
    "registered": true,
    "updatedAt": "2026-11-28T10:00:00Z"
  }
}
```
- The client transitions Push Registration state to **`REGISTERED`** **only** when HTTP `200` returns `ok == true` AND `data.registered == true`. If `data.registered == false`, the upload is recorded as `FAILED` and retried later.

---

### 2.4 `POST /api/v1/devices/sync`
Combines device readiness telemetry and optional single-job claim in one event-driven request (no idle 10s polling).

**Request:**
```json
{
  "appVersion": "2.0.1",
  "batteryLevel": 84,
  "smsPermission": true,
  "ready": true,
  "realArmed": true,
  "simSlot": 1,
  "network": "wifi",
  "reason": "push",
  "claim": true
}
```
- `reason`: `"push"` | `"recovery"` | `"network"` | `"operator"` | `"drain"`
- `claim`: `true` only when the gateway is persistently enabled (`gatewayEnabled == true`), `SEND_SMS` + `READ_PHONE_STATE` permissions are granted, and an active Primary or Authorized Backup SIM subscription is ready. Otherwise `false` (health-only sync).
- `simSlot`: Active physical SIM slot index (`0` or `1`, or `null` when unavailable).

**Response (`200 OK`):**
```json
{
  "ok": true,
  "data": {
    "serverTime": "2026-11-28T10:00:00Z",
    "paused": false,
    "realSmsEnabled": true,
    "recoveryIntervalSeconds": 900,
    "moreEligible": true,
    "job": {
      "jobId": "job_01J...",
      "attemptId": "att_01J...",
      "to": "+8801711000001",
      "message": "Your Tukri verification code is 482910.",
      "mode": "real",
      "expiresAt": "2026-11-28T10:05:00Z",
      "leaseExpiresAt": "2026-11-28T10:02:00Z"
    }
  }
}
```
- **Production real-only enforcement:** `job.mode` MUST be `"real"`. Any non-`"real"` mode (such as `"simulate"`) is rejected client-side (`UNSUPPORTED_JOB_MODE`) without invoking `SmsManager`.
- **Bounded drain with durable continuation:** When `moreEligible == true` and `job != null`, `GatewayCoordinator` issues follow-up `/sync` calls with `reason = "drain"` up to `SafetyLimits.MAX_DRAIN_ITERATIONS_PER_CYCLE` (`10` jobs per worker invocation). If `moreEligible` remains `true` at the cap, `GatewaySyncWorker` chains a unique continuation worker (`ExistingWorkPolicy.APPEND_OR_REPLACE`).
- **Rate limiting (`429 Too Many Requests`):** Honors the `Retry-After` HTTP header before rescheduling `GatewaySyncWorker`.
- **Token revocation (`401 Unauthorized`):** Immediately sets `gatewayEnabled = false`, cancels scheduled work, clears stored device credentials, and surfaces `REVOKED_DEVICE_TOKEN` on Dashboard.

---

### 2.5 `POST /api/v1/devices/jobs/{jobId}/begin`
**Sole authority for remote recipient authorization.** The Android client validates phone format (`+8801[3-9]XXXXXXXX`), expiry, segment limit, active SIM availability (resolving Primary SIM or Authorized Backup SIM *before* calling `/begin`), and Room duplicate-attempt protection, then requests dispatch authorization from `/begin`.

The client does **not** reject claimed remote jobs based on any local allowlist. Both backend Strict Allowlist and One-Time Manual Test Approval policies are enforced exclusively by the backend here.

**Request:**
```json
{
  "attemptId": "att_01J...",
  "segmentCount": 1,
  "simSlot": 1
}
```

**Response (`200 OK`):**
```json
{
  "ok": true,
  "data": {
    "jobId": "job_01J...",
    "attemptId": "att_01J...",
    "status": "submitting",
    "authorizedUntil": "2026-11-28T10:01:00Z"
  }
}
```
Only after HTTP `200 OK` with `ok == true` does the client invoke `AndroidSmsDispatcher` (`SmsManager`). If `/begin` returns `403`, `409`, `410`, or a network error, `SmsManager` is never called.

---

### 2.6 `POST /api/v1/devices/jobs/{jobId}/events`
Reports durable, idempotent SMS lifecycle transitions triggered by native `SmsCallbackReceiver` intents (`RESULT_OK` sent parts, carrier delivery reports, radio/generic failures) or bounded 90s `SUBMITTING` callback timeout (`UNKNOWN`).

**Request:**
```json
{
  "attemptId": "att_01J...",
  "eventId": "550e8400-e29b-41d4-a716-446655440000",
  "status": "delivered",
  "sentParts": 1,
  "deliveredParts": 1,
  "failedParts": 0,
  "errorCode": null
}
```
- `status`: `"sent"` | `"delivered"` | `"failed"` | `"unknown"`
- `eventId`: Stable UUID per outbox row (`PendingJobEventEntity`) so backend deduplicates retries safely.
- **Audited HTTP `409 Conflict` Handling:**
  - **Known obsolete/duplicate codes** (`DUPLICATE_EVENT`, `OBSOLETE_EVENT`, `ALREADY_REPORTED`, `EVENT_ALREADY_RECORDED`, `JOB_ALREADY_CLOSED`, `ATTEMPT_ALREADY_CLOSED`, `ATTEMPT_EXPIRED`): cleanly close the outbox row and log `Event Upload Obsolete (409 <CODE>)`.
  - **Unexpected `409` conflicts** (e.g., `OWNERSHIP_CONFLICT`, `INVALID_STATE_TRANSITION`): **NOT silently discarded**. The client stops retrying that attempt in the current cycle, records `HTTP 409 (<CODE>): <message>` on the outbox row and message timeline, logs an error in Diagnostics, and surfaces the code on Dashboard (`lastError`) for operator investigation. `EventSyncWorker` avoids tight infinite retry loops when only retained unexpected `409` conflicts remain.
- **Offline / `5xx` / `429`:** Outbox row remains queued in Room and is retried by `EventSyncWorker` with `NetworkType.CONNECTED` and exponential backoff.

---

## 3. FCM Data-Only Wake-Up Payload Contract

When a new SMS job becomes eligible for a paired device, the Cloudflare backend sends a **data-only** FCM v1 message (no `notification` block, and **zero** phone numbers, SMS text, or credentials) targeting the device's registered FID:

```json
{
  "message": {
    "token": "<registered_fcm_fid>",
    "android": {
      "priority": "NORMAL",
      "collapse_key": "tukri_sms_jobs",
      "ttl": "300s"
    },
    "data": {
      "type": "sms_jobs_available",
      "version": "2",
      "pendingCount": "1"
    }
  }
}
```

- `FcmWakeUpParser` requires `data["type"] == "sms_jobs_available"` and `data["version"] == "2"`.
- Malformed or unknown payloads are safely ignored and logged as warnings in Diagnostics.
- Receiving a valid wake-up emits `FCM_WAKE_RECEIVED`, persists `pendingWakeUpSync = true` in DataStore synchronously on FCM's worker thread, and enqueues `GatewaySyncWorker` (`reason = "push"`).

---

## 4. Verification Status

All V2.0.1 API request/response schemas, `"standalone-prototype"` health compatibility, FID push registration (`targetType="fid"`, `appVersion="2.0.1"`), audited `409` conflict classification, `401`/`429` handling, and bounded drain behavior have been verified via automated JVM & Robolectric tests against `FakeGatewayApiClient`.

Live end-to-end verification against `https://sms.tukri.bd` (including live server-side FCM v1 delivery to `tukri-sms-gateway` FIDs and live carrier SMS dispatch) must be executed on a physical dual-SIM Android phone once the backend FCM pipeline is deployed.
