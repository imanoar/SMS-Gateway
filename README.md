# Tukri SMS Gateway — V2.0.1 Production Android Application

**Tukri SMS Gateway V2.0.1** (`bd.tukri.smsgateway.prototype`, `versionName = 2.0.1`, `versionCode = 5`) is an administrator-operated, standalone native Android SMS gateway built with Kotlin, Jetpack Compose (Material 3), Room, WorkManager, OkHttp, and modern FID-based Firebase Cloud Messaging (FCM).

It connects securely to the Cloudflare Workers backend (`https://sms.tukri.bd/api/v1`) and dispatches authorized real SMS messages through physical dual-SIM Android telephony (`SmsManager`), operating reliably in the background without requiring the UI to stay open and without using an indefinite `dataSync` foreground service.

---

## 1. What's New in V2.0.1

- **Real Firebase Project Integrated (`tukri-sms-gateway`, `#785150209403`):**
  - Compiled `app/google-services.json` matching `bd.tukri.smsgateway.prototype` (`google_app_id = 1:785150209403:android:3e7cd249f6bcc7cdf121de`).
  - Enforces `MissingGoogleServicesStrategy.ERROR` in `app/build.gradle.kts` and validates the loaded Firebase project ID/number at startup without silently falling back to `UNCONFIGURED`.
- **Modern FID-Based FCM Registration (`firebase-bom:35.1.0` / `firebase-messaging` v25.1.0+):**
  - Enables `<meta-data android:name="firebase_messaging_installation_id_enabled" android:value="true" />` in `AndroidManifest.xml`.
  - Uses `FirebaseMessaging.getInstance().register()` / `unregister()` and `FirebaseMessagingService.onRegistered(installationId)` / `onUnregistered(installationId)`. Never calls legacy `getToken()`/`onNewToken()` and never treats raw `FirebaseInstallations.id` as proof of FCM registration.
  - Persists FCM-confirmed FID encrypted in Android Keystore so pre-pairing `onRegistered` callbacks upload automatically once paired.
  - Uploads `{"provider":"fcm","targetType":"fid","target":"<FID>","appVersion":"2.0.1"}` to `PUT /api/v1/devices/push-registration`, deduplicating unchanged uploads via SHA-256 fingerprint and marking `REGISTERED` only when backend confirms `ok=true, data.registered=true`.
- **Race-Free Durable Wake-Ups & Bounded Drain Continuation:**
  - Persists a durable `pendingWakeUpSync` flag in DataStore before WorkManager enqueue so wake-ups arriving right before worker finish or process death are never dropped.
  - Chains `ExistingWorkPolicy.APPEND_OR_REPLACE` continuations for mid-run wake-ups and bounded `moreEligible` drain caps (`MAX_DRAIN_ITERATIONS_PER_CYCLE = 10`).
- **Audited HTTP 409 Event Handling & Backend Compatibility:**
  - Accepts backend `/health` `"environment": "standalone-prototype"` alongside production/staging/preview while enforcing `service == "tukri-sms-engine"`, `apiVersion == "1"`, HTTPS, and `status == "healthy"`.
  - Closes outbox rows on HTTP `409` **only** for known obsolete/duplicate conflict codes (`DUPLICATE_EVENT`, `OBSOLETE_EVENT`, `ALREADY_REPORTED`, `EVENT_ALREADY_RECORDED`, `JOB_ALREADY_CLOSED`, `ATTEMPT_ALREADY_CLOSED`, `ATTEMPT_EXPIRED`); unexpected `409` conflicts are preserved and surfaced in Diagnostics/History/Dashboard for operator diagnosis.
- **15 Operational Dashboard Indicators & Sanitized Diagnostics:**
  - Clearly distinguishes `firebaseConfigLoaded`, `firebaseInitialized`, `fcmRegistered`, `backendRegistered`, `isConnected`, `gatewayEnabled`, `periodicRecoveryScheduled`, `lastWakeUp`, `lastPushSync`, `lastRecoverySync`, `lastJobClaim`, `lastSmsSubmitted`, `lastDeliveryCallback`, `pendingUploads`, and `lastError`.
  - Preserves verified v1.1.1 `AndroidSmsDispatcher` and `SmsCallbackReceiver` native telephony.

---

## 2. Build Artifact & Checksum

| Property | Value |
|---|---|
| **Artifact Path** | `app/build/outputs/apk/debug/app-debug.apk` |
| **Application ID** | `bd.tukri.smsgateway.prototype` |
| **Version** | `2.0.1` (`versionCode = 5`) |
| **SDK Targets** | `minSdk = 26`, `targetSdk = 36` |
| **Firebase Project** | `tukri-sms-gateway` (`785150209403`, App ID `1:785150209403:android:3e7cd249f6bcc7cdf121de`) |
| **File Size** | `20 MB` (`20,827,147` bytes) |
| **Signing Config** | `debugConfig` (`debug.keystore` — installs cleanly in-place over V2.0.0 and V1.1.1 debug APKs) |
| **SHA-256 Checksum** | `cf69994816f6ff95e6922d8e29079bfd6ece7832856670faaa94fd91c8df82c9` |

> **Release Signing Note:** `assembleRelease` expects operator-provided `KEYSTORE_PATH` (or `my-upload-key.jks`), `STORE_PASSWORD`, and `KEY_PASSWORD` environment variables (not present in this cloud build environment). See [`docs/DEDICATED_DEVICE_SETUP.md`](docs/DEDICATED_DEVICE_SETUP.md).

---

## 3. Automated Test Verification

Executed `gradle :app:testDebugUnitTest --rerun-tasks` against the complete JVM & Robolectric test suite (**33 / 33 passed, 0 failed, 0 skipped**):

| Test Class | Tests | Status | Coverage Summary |
|---|---|---|---|
| `ApiContractSerializationTest` | 5 | Passed | HTTPS URL normalization, `/health` (`"standalone-prototype"`), V2.0.1 `/push-registration` (`targetType="fid"`, `appVersion="2.0.1"`), `/sync`, `/begin`, `/events`, `FcmWakeUpParser`, `DiagnosticMasker` |
| `GatewayIntegrationRobolectricTest` | 11 | Passed | Pairing, `/begin` sole recipient authority (Strict Allowlist & One-Time Approval), non-`real` mode rejection, duplicate-attempt guard, sent/delivered/failed callbacks, `401` token revocation, offline event outbox, admin manual SMS confirmation |
| `GatewayV2BackgroundRobolectricTest` | 9 | Passed | Real compiled `google-services.json` Firebase initialization & mismatch detection, modern FID lifecycle (`register`, pre-pairing `onRegistered`, backend `registered=false` vs `true`, SHA-256 dedupe, rotation, `onUnregistered`, raw FID masking), durable pending wake-up survival across process restart, bounded drain continuation at cap=10, Backup SIM pre-`/begin` failover, 90s `SUBMITTING` timeout → `UNKNOWN`, audited `409` (obsolete close vs unexpected conflict retention) & `429 Retry-After` backoff, v1.1.1/v2.0.0 migration |
| `PhoneAndSegmentUnitTest` | 6 | Passed | Bangladeshi mobile normalization (`+8801[3-9]XXXXXXXX`) and GSM-7 / UCS-2 Bengali Unicode segment counting |
| `ExampleRobolectricTest` | 1 | Passed | Application context & startup smoke check |
| `ExampleUnitTest` | 1 | Passed | Base JVM test harness sanity check |

---

## 4. Honest Verification Scope & Pending Physical-Device Checks

All automated tests run on the JVM using Robolectric shadows and an isolated test-only `FakeGatewayApiClient`. **No physical Android phone, Google Play Services runtime, live FCM delivery, live `https://sms.tukri.bd` server, or live carrier SIM dispatch was executed inside this cloud build environment.**

Before production cutover, verify on a physical dual-SIM Android phone (with Google Play Services `>= 261200000` required for FID-based FCM):
1. Install `app-debug.apk` (`2.0.1`, `versionCode = 5`) and confirm `FIREBASE_INITIALIZED`, `FCM_REGISTRATION_STARTED`, `FCM_REGISTRATION_SUCCEEDED`, and `BACKEND_PUSH_REGISTRATION_SUCCEEDED` in Diagnostics and **Backend Registered = Yes** on Dashboard.
2. Confirm the Cloudflare backend (`https://sms.tukri.bd`) stores the device's `targetType = "fid"` registration and sends data-only FCM v1 wake-ups (`type="sms_jobs_available", version="2"`) targeting that FID.
3. Complete the physical-device acceptance & 24–48h soak checklist (locked screen/Doze, Recents swipe, network recovery, reboot + first unlock, and real Robi/Grameenphone SMS delivery) in [`docs/DEDICATED_DEVICE_SETUP.md`](docs/DEDICATED_DEVICE_SETUP.md).

---

## 5. Documentation Index

- [`API_INTEGRATION.md`](API_INTEGRATION.md) — V2.0.1 HTTP API & FID FCM data-only payload contract
- [`docs/FIREBASE_SETUP.md`](docs/FIREBASE_SETUP.md) — Integrated `tukri-sms-gateway` config & modern FID FCM registration lifecycle
- [`docs/BACKGROUND_ARCHITECTURE.md`](docs/BACKGROUND_ARCHITECTURE.md) — Durable event-driven WorkManager + FCM lifecycle, audited 409 handling, and Android 15/16 compliance
- [`docs/DEDICATED_DEVICE_SETUP.md`](docs/DEDICATED_DEVICE_SETUP.md) — Dedicated phone hardening, OEM battery checklists, Google Play Services check, release signing, and soak-test runbook
