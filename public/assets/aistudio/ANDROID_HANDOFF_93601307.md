# Android gateway handoff

**Deployed origin** https://sms.tukri.bd

**API base** https://sms.tukri.bd/api/v1

Enter the origin if the Android application appends `/api/v1` itself. If its configuration expects the complete API base, enter the second URL and append only endpoint paths relative to that base. The public health endpoint is `GET /health` at the origin. The provided Android app can use this contract without an admin or client key on the phone.

Except for pairing and health, send `Authorization: Bearer <credential>`. Use `Content-Type: application/json` for JSON bodies. Successful responses are `{"ok":true,"data":{...}}`. Errors are `{"ok":false,"error":{"code":"ERROR_CODE","message":"Human-readable explanation"}}`. All network timestamps are UTC ISO 8601 and IDs are UUIDs. The UUIDs, timestamps and credential placeholders below are illustrative.

## Prototype v1.1 and compatibility

The Android routes remain on API v1. Pairing, heartbeat, claim, begin and event request/response bodies are unchanged. The dashboard and REST clients can optionally request a job-specific recipient approval. The Worker holds that job until an administrator approves the stored message. The first successful begin consumes the approval, and any retries of begin remain tied to the original attempt.

For **remote jobs already returned by claim**, the server's successful begin response determines recipient authorization for that exact job. Heartbeat `allowedTestNumbers` still contains the persistent Strict Allowlist. A recipient approved for one job will be absent from that list unless it was already registered. If the current app locally rejects claimed remote jobs based on that list, first coordinate an app update so it uses the existing begin response for this remote recipient check. Keep local-mode recipient restrictions and all device arming, SIM, permission, deadline and duplicate-send checks. Verify this on a physical test device before relying on one-time approvals.

See [manual API testing](MANUAL_API_TESTING.md) for the new administrator and REST operations.

## Pairing and heartbeat

**`POST /api/v1/admin/pairing-codes`** uses the admin key. It is available in the dashboard.

```json
{"deviceName":"Gateway 01"}
```

Response data

```json
{"pairingCode":"<single-use-code>","expiresAt":"2026-11-28T04:15:00.000Z"}
```

**`POST /api/v1/devices/pair`** requires no bearer credential.

```json
{"pairingCode":"<single-use-code>","deviceName":"Gateway 01","appVersion":"1.0.0"}
```

Response data

```json
{"deviceId":"9a58f751-c350-439d-821d-fc59daba5a93","deviceToken":"<one-time-device-token>","pollIntervalSeconds":10,"heartbeatIntervalSeconds":30}
```

**`POST /api/v1/devices/heartbeat`** uses the device token.

```json
{"appVersion":"1.0.0","batteryLevel":95,"smsPermission":true,"ready":true,"realArmed":false,"simSlot":1,"network":"wifi"}
```

Response data

```json
{"serverTime":"2026-11-28T04:11:00.000Z","paused":false,"realSmsEnabled":false,"allowedTestNumbers":[],"pollIntervalSeconds":10,"heartbeatIntervalSeconds":30}
```

Use a nonnegative SIM slot index or null when no SIM is selected. Battery level can be null if unavailable. A heartbeat that is 90 seconds old marks the device offline. To disconnect, stop heartbeat and polling. An administrator can revoke the device token immediately and generate a fresh pairing code.

## Dispatch

**`POST /api/v1/sms/send`** is called by the dashboard or a REST client using the admin or client API key. It requires an `Idempotency-Key` header.

```json
{"to":"01700000000","message":"Hello · বাংলা পরীক্ষা","mode":"simulate"}
```

Response data for a new job (HTTP 202)

```json
{"jobId":"88377689-945a-4449-93f0-ba19e562e5b0","status":"queued","mode":"simulate","createdAt":"2026-11-28T04:11:00.000Z","expiresAt":"2026-11-28T04:16:00.000Z"}
```

**`POST /api/v1/devices/jobs/claim`** uses the device token and body `{}`. Response data is either `{"job":null}` or:

```json
{"job":{"jobId":"88377689-945a-4449-93f0-ba19e562e5b0","attemptId":"a2cf788c-b282-49d0-a91c-2460202dbb7d","to":"+8801700000000","message":"Hello · বাংলা পরীক্ষা","mode":"simulate","expiresAt":"2026-11-28T04:16:00.000Z","leaseExpiresAt":"2026-11-28T04:12:40.000Z"}}
```

**`POST /api/v1/devices/jobs/{jobId}/begin`** uses the device token.

```json
{"attemptId":"a2cf788c-b282-49d0-a91c-2460202dbb7d","segmentCount":1,"simSlot":null}
```

Response data

```json
{"jobId":"88377689-945a-4449-93f0-ba19e562e5b0","attemptId":"a2cf788c-b282-49d0-a91c-2460202dbb7d","status":"submitting","authorizedUntil":"2026-11-28T04:11:25.000Z"}
```

**`POST /api/v1/devices/jobs/{jobId}/events`** uses the device token.

```json
{"attemptId":"a2cf788c-b282-49d0-a91c-2460202dbb7d","eventId":"9eb741d6-307b-40a9-8ba5-c90108e3641d","status":"simulated","sentParts":0,"deliveredParts":0,"failedParts":0,"errorCode":null}
```

Response data

```json
{"jobId":"88377689-945a-4449-93f0-ba19e562e5b0","status":"simulated","updatedAt":"2026-11-28T04:11:13.000Z"}
```

**`GET /api/v1/sms/{jobId}`** uses the job owner's client key or the admin key.

```json
{"jobId":"88377689-945a-4449-93f0-ba19e562e5b0","status":"simulated","mode":"simulate","to":"+88017••••••00","deviceId":"9a58f751-c350-439d-821d-fc59daba5a93","segmentCount":1,"createdAt":"2026-11-28T04:11:00.000Z","updatedAt":"2026-11-28T04:11:13.000Z","expiresAt":"2026-11-28T04:16:00.000Z","errorCode":null,"delivery":{"sentParts":0,"deliveredParts":0,"failedParts":0,"sentAt":null,"deliveredAt":null}}
```

## State and timeouts

The normal flow is `queued → claimed → submitting → sent → delivered`. Simulation ends at `simulated`. The server can also record `failed`, `unknown`, `expired`, or `cancelled`. A claim can be retried until its 90-second lease expires. A job expires five minutes after acceptance. Authorization lasts no more than 15 seconds and is capped by job expiration. Repeat begin with the same attempt ID, SIM slot and segment count before the original authorization expires. Only act once on that authorization and only if it is still valid.

If submission may have occurred, do not invoke telephony a second time. The backend marks an unreported submitting job unknown 120 seconds after authorization expires. Timely, sufficient delayed evidence can resolve that unknown event. Delivery evidence can arrive after job expiration. The seven-day default retention period bounds late reporting and idempotency. See [Android integration](ANDROID_INTEGRATION.md) for callback counting, reconnects, authentication errors and safe retries.
