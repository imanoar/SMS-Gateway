# Tukri SMS Gateway V2.0.3 — Backend API & Coordinated Urgent FCM Contract

This document defines the V2.0.3 production contract between **Tukri SMS Gateway** (`bd.tukri.smsgateway.prototype`, `versionName = 2.0.3`, `versionCode = 7`) and the Cloudflare Workers backend (`https://sms.tukri.bd`).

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
  "appVersion": "2.0.3"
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
Registers or refreshes the device's FCM-confirmed **Firebase Installation ID (FID)** with the backend. Called automatically once paired and `TukriFirebaseMessagingService.onRegistered(installationId)` has confirmed FCM registration, on FID rotation, on app version upgrade (`2.0.2 → 2.0.3`), or on operator manual refresh (`Refresh FCM FID Registration`).

**Request:**
```json
{
  "provider": "fcm",
  "targetType": "fid",
  "target": "<FCM_CONFIRMED_FIREBASE_INSTALLATION_ID>",
  "appVersion": "2.0.3"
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
- Transitions Push Registration state to **`REGISTERED`** **only** when HTTP `200` returns `ok == true` AND `data.registered == true`.

---

### 2.4 `POST /api/v1/devices/sync`
Combines device readiness telemetry and optional single-job claim in one event-driven request (zero idle 10s polling, zero continuous diagnostic telemetry upload).

**Request:**
```json
{
  "appVersion": "2.0.3",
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
- `claim`: `true` only when the gateway is persistently enabled (`gatewayEnabled == true`), `SEND_SMS` + `READ_PHONE_STATE` permissions are granted, and an active Primary or Authorized Backup SIM subscription is ready.
- Deep-idle operational telemetry (`doze`, `powerSave`, `standbyBucket`, `charging`, `networkValidated`, `fcmPriority`) is persisted **strictly locally** in sanitized Diagnostics (`sanitized_diagnostics.json`) and is **not** continuously uploaded to the Cloudflare backend.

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
- **Production real-only enforcement:** `job.mode` MUST be `"real"`. Non-`"real"` modes are rejected (`UNSUPPORTED_JOB_MODE`).
- **Bounded drain with durable continuation:** Up to `10` sequential jobs per worker invocation (`MAX_DRAIN_ITERATIONS_PER_CYCLE`), chaining `APPEND_OR_REPLACE` if `moreEligible == true`.

---

### 2.5 `POST /api/v1/devices/jobs/{jobId}/begin`
**Sole authority for remote recipient authorization.** The Android client validates phone format (`+8801[3-9]XXXXXXXX`), expiry, segment limit, active SIM availability, and Room duplicate-attempt protection, then requests authorization from `/begin`. Both backend Strict Allowlist and One-Time Manual Test Approval policies are enforced exclusively here.

### 2.6 `POST /api/v1/devices/jobs/{jobId}/events`
Reports durable, idempotent SMS lifecycle transitions (`sent`, `delivered`, `failed`, `unknown`) with a stable `eventId` UUID per outbox row and audited HTTP `409 Conflict` handling.

---

## 3. FCM Data-Only Wake-Up Contract & V2.0.3 Coordinated Urgent FCM Mode

### 3.1 Why Normal-Priority FCM Alone Fails During Prolonged Deep Doze
Android Deep Doze intentionally **defers normal-priority FCM messages** and **defers WorkManager periodic recovery** until Doze maintenance windows (which stretch to 30m → 60m → 120m+ when unplugged). When SMS jobs have short expiration windows (e.g., 5–10 minutes), jobs expire before a normal-priority wake-up or maintenance window arrives.

### 3.2 Recommended Coordinated Urgent Operational Wake-Up Payload (Backend Coordination)
To wake a dedicated gateway device reliably from Android Doze while remaining fully compliant with Firebase Cloud Messaging policies, the Cloudflare backend should send a **data-only** FCM v1 message with `android.priority = "HIGH"` (still containing **zero** phone numbers, SMS bodies, OTPs, or credentials):

```json
{
  "message": {
    "token": "<registered_fcm_fid>",
    "android": {
      "priority": "HIGH",
      "collapse_key": "tukri_sms_jobs",
      "ttl": "300s"
    },
    "data": {
      "type": "sms_jobs_available",
      "version": "2",
      "pendingCount": "1",
      "urgent": "true"
    }
  }
}
```

### 3.3 Android Client Behavior (V2.0.3)
- **Strict Payload Validation:** `FcmWakeUpParser` requires `type == "sms_jobs_available"` and `version == "2"`. Optional `pendingCount` (non-negative int) and `urgent == "true"` (or `priority == "high"`) hints are parsed safely without ever trusting SMS data from FCM.
- **Compliant Masked Urgent Alert (Anti-Deprioritization):** When a high-priority or urgent wake-up arrives while the gateway is enabled and `Urgent Operational Wake Alerts` is ON (default ON):
  1. `TukriFirebaseMessagingService.onMessageReceived` **immediately** posts a strictly masked, non-sensitive operator notification on channel `tukri_urgent_gateway_wake` (*"Tukri Gateway: Remote SMS Wake-Up — Processing authorized remote SMS queue in background"*, zero customer phone numbers/OTPs/message text, coalesced via single ID `2003` + 30-second rate-limit cooldown) **before** performing any network call.
  2. This satisfies Google Play Services' rule that high-priority FCM messages must produce a user-visible notification (otherwise FCM automatically deprioritizes future messages to `NORMAL` over a 7-day rolling window).
  3. Background WorkManager sync runs **immediately without requiring the operator to tap the notification**.
- **Deprioritization Detection:** `TukriFirebaseMessagingService` inspects `RemoteMessage.originalPriority` vs `RemoteMessage.priority`. If Google Play Services downgraded `HIGH → NORMAL`, the app logs `FCM_PRIORITY_DEPRIORITIZED` (`WARN`), persists `lastFcmDeprioritized = true`, and surfaces a warning banner on the Dashboard.
- **`onDeletedMessages()` Recovery:** If FCM collapses or drops queued wake-ups during prolonged idle/offline periods, `TukriFirebaseMessagingService.onDeletedMessages()` logs `FCM_MESSAGES_DELETED` with the full deep-idle snapshot, persists a durable pending wake-up, and schedules immediate WorkManager recovery.
- **Backward Compatibility:** Normal-priority V2.0.2 wake-ups (`android.priority = "NORMAL"`, no `urgent` field) continue to work identically without posting notifications.

---

## 4. Verification Status

All V2.0.3 API schemas, FID push registration (`appVersion = "2.0.3"`), urgent high-priority FCM wake-up handling, deprioritization detection, `onDeletedMessages()` recovery, and deep-idle snapshot sanitization are verified via automated JVM & Robolectric tests against `FakeGatewayApiClient`.

Live end-to-end verification of high-priority FCM delivery from `https://sms.tukri.bd` during prolonged physical Doze on the Redmi Note 14 requires physical-device testing (see [`docs/DEDICATED_DEVICE_SETUP.md`](docs/DEDICATED_DEVICE_SETUP.md)).
