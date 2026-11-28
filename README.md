# Tukri SMS Gateway — V2.0.3 Deep-Idle & Dedicated Device Reliability

**Tukri SMS Gateway V2.0.3** (`bd.tukri.smsgateway.prototype`, `versionName = 2.0.3`, `versionCode = 7`) is an administrator-operated, standalone native Android SMS gateway built with Kotlin, Jetpack Compose (Material 3), Room, WorkManager, OkHttp, and modern FID-based Firebase Cloud Messaging (FCM).

It connects securely to the Cloudflare Workers backend (`https://sms.tukri.bd/api/v1`) and dispatches authorized real SMS messages through physical dual-SIM Android telephony (`SmsManager`), preserving the verified native SMS dispatcher (`AndroidSmsDispatcher`), native callback receiver (`SmsCallbackReceiver`), Room database, credentials, and duplicate-prevention guarantees.

---

## 1. Evidence-Based Deep-Idle Diagnosis & V2.0.3 Upgrade

### 1.1 Why Prolonged Screen-Off Inactivity Caused Job Expiry on Redmi Note 14
Recent screen-off tests succeed because Android does not enter **Deep Doze** immediately when the display turns off. After prolonged unplugged screen-off inactivity, however:
- **Normal-priority FCM** and **WorkManager periodic recovery** are intentionally held back by Android Deep Doze until maintenance windows (which stretch to 30m → 60m → 120m+), exceeding short-TTL remote SMS job windows.
- **FCM Priority Deprioritization**: Even if the backend sends `android.priority = "HIGH"` data-only messages, Google Play Services automatically downgrades future messages to `NORMAL` over a rolling 7-day window if the app fails to post a user-visible notification promptly.
- **OEM Background Controls (Xiaomi / Redmi HyperOS)**: HyperOS aggressively throttles or kills background apps unless manual OEM settings (Background Autostart, App Battery Saver = No restrictions, Background data) are enabled — states that standard Android APIs cannot query directly.

### 1.2 What's Upgraded in V2.0.3
1. **Persisted Sanitized Deep-Idle Operational Diagnostics (`DeepIdleEnvironmentSnapshot`)**:
   - Captures real OS telemetry locally into the on-device masked ring buffer (`sanitized_diagnostics.json`) with **zero continuous backend telemetry upload**: `PowerManager.isDeviceIdleMode`, `isPowerSaveMode`, `isIgnoringBatteryOptimizations`, `ActivityManager.isBackgroundRestricted`, `UsageStatsManager.getAppStandbyBucket()` (API 28+), charging state & power source (`AC`/`USB`/`Wireless`/`Dock`/`Unplugged`), `NET_CAPABILITY_VALIDATED`, Google Play Services version, FCM `originalPriority`/`priority`/deprioritization detection, `onDeletedMessages()` timestamps, and WorkManager `expeditedRequested` + enqueue-to-start `delayMs`.
2. **Compliant Coordinated Urgent FCM Mode (`GatewayNotificationHelper` + `TukriFirebaseMessagingService`)**:
   - Supports coordinated `android.priority = "HIGH"` data-only wake-ups from `https://sms.tukri.bd`.
   - Immediately posts a **masked operator alert** (`Tukri SMS Gateway` / `"Queued SMS job wake-up received"`) on dedicated high-importance channel `tukri_urgent_gateway_wake` *before* network sync so FCM does not deprioritize future high-priority wake-ups. Contains **zero PII** (no phone numbers, OTPs, SMS bodies, or tokens), uses a single coalesced ID with a 30-second cooldown, and **never requires a user tap** to claim or dispatch SMS.
   - Detects and logs `FCM_PRIORITY_DEPRIORITIZED` when `originalPriority == HIGH` is delivered as `NORMAL`, surfacing an actionable warning on Dashboard.
   - Overrides **`onDeletedMessages()`** to persist durable wake-up state and schedule immediate WorkManager recovery whenever FCM coalesces/drops offline messages.
3. **Dedicated Gateway Device Mode (Dashboard + Settings)**:
   - Explicit operator toggle persisted in DataStore (`dedicatedDeviceMode`) plus toggle for Urgent Operational Wake Alerts (`urgentWakeNotificationsEnabled`).
   - Clearly separates **Observable Android System States** (Battery Optimization, Background Restricted, App Standby Bucket, Doze, Power Saver, Charging/Source, Validated Network, Play Services FID version, Urgent Notification Channel) from the **Manual OEM Verification Checklist (Xiaomi / Redmi HyperOS)** — honestly stating that Android APIs cannot programmatically verify HyperOS Autostart or battery saver state.
   - Surfaces proactive Dashboard warnings when Dedicated Gateway Mode is unplugged (Deep Doze risk), Power Saver is enabled, FCM is deprioritized, or the Urgent Wake Channel is disabled, along with legitimate system settings shortcuts (`ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS`, `ACTION_CHANNEL_NOTIFICATION_SETTINGS`) and an on-demand Deep-Idle Diagnostic Snapshot button.
4. **Honest Android 14/15/16 Foreground Service Evaluation**:
   - Intentionally does **not** add an indefinite foreground service: `dataSync` enforces a 6-hour/24-hour timeout and blocks `BOOT_COMPLETED` starts on Android 15+, `remoteMessaging` is strictly restricted to cross-device user messaging transfer, `shortService` times out after 3 minutes, and `specialUse` adds Play review friction while still not overriding Deep Doze network restrictions or HyperOS process kills on its own.
   - Continuous external AC/USB power (prevents Deep Doze) + coordinated `android.priority = "HIGH"` FCM + Battery Optimization Unrestricted + manual HyperOS checklist is the compliant, durable architecture. See [`docs/BACKGROUND_ARCHITECTURE.md`](docs/BACKGROUND_ARCHITECTURE.md).

---

## 2. Build Artifact & Checksum

| Property | Value |
|---|---|
| **Artifact Path** | `app/build/outputs/apk/debug/app-debug.apk` |
| **Application ID** | `bd.tukri.smsgateway.prototype` |
| **Version** | `2.0.3` (`versionCode = 7`) |
| **SDK Targets** | `minSdk = 26`, `targetSdk = 36` |
| **Firebase Project** | `tukri-sms-gateway` (`785150209403`, App ID `1:785150209403:android:3e7cd249f6bcc7cdf121de`) |
| **File Size** | `20,880,550` bytes (`~19.91 MiB`) |
| **Signing Config** | `debugConfig` (`debug.keystore` — installs cleanly in-place over V2.0.2, V2.0.1, V2.0.0, and V1.1.1 debug APKs) |
| **SHA-256 Checksum** | `a6e50f8ea6cf3ac52f57ccc9bbda5b1f27a58ca572eecd921a6a1c4275424149` |

> **Release Signing Note:** `assembleRelease` expects operator-provided `KEYSTORE_PATH` (or `my-upload-key.jks`), `STORE_PASSWORD`, and `KEY_PASSWORD` environment variables (not present in this cloud build environment). See [`docs/DEDICATED_DEVICE_SETUP.md`](docs/DEDICATED_DEVICE_SETUP.md).

---

## 3. Automated Test Verification

Executed `gradle :app:testDebugUnitTest --rerun-tasks` against the complete JVM & Robolectric test suite (**49 / 49 passed, 0 failed, 0 skipped**):

| Test Class | Tests | Status | Coverage Summary |
|---|---|---|---|
| `GatewayV203DeepIdleAndUrgentFcmTest` | 8 | Passed | Sanitized `DeepIdleEnvironmentSnapshot` formatting & PII safety, high-priority urgent FCM masked alert + background dispatch without user tap, FCM `HIGH → NORMAL` deprioritization detection & persisted health flags, graceful `URGENT_NOTIFICATION_BLOCKED` handling when notification permission is denied, `onDeletedMessages()` durable wake recovery (and skip when disabled), 30s urgent alert cooldown coalescing, DataStore persistence for Dedicated Device Mode & Urgent Wake Alerts, real WorkManager `expeditedRequested = true` enqueue verification |
| `GatewayV202BackgroundAndStatusTest` | 8 | Passed | Idle V2 gateway status (`READY_AWAITING_WAKEUP` at 7m idle vs `OFFLINE`, all 9 states + Firebase-only guard), process restart restoration + sanitized disk log persistence, headless `TukriFirebaseMessagingService` → real `WorkManager` → `GatewaySyncWorker` end-to-end execution with zero Activity/ViewModel, real `WorkManagerTestInitHelper` `CANCELLED`/stale chain replacement & `KEEP` periodic preservation, race-free `pendingWakeUpSync` persistence, delayed/failed backend persistence & recovery, Dashboard foreground refresh zero-HTTP idle path & 60s cooldown deduplication, `DiagnosticMasker` redaction |
| `GatewayV2BackgroundRobolectricTest` | 9 | Passed | Real compiled `google-services.json` Firebase initialization & mismatch detection, modern FID lifecycle (`register`, pre-pairing `onRegistered`, backend `registered=false` vs `true`, SHA-256 dedupe, rotation, `onUnregistered`, raw FID masking), persistent `gatewayEnabled` & boot recovery, bounded drain continuation at cap=10, Backup SIM pre-`/begin` failover, 90s `SUBMITTING` timeout → `UNKNOWN`, audited `409` & `429 Retry-After` backoff, v1.1.1/v2.0.0 migration |
| `GatewayIntegrationRobolectricTest` | 11 | Passed | Pairing, `/begin` sole recipient authority (Strict Allowlist & One-Time Approval), non-`real` mode rejection, duplicate-attempt guard, sent/delivered/failed callbacks, `401` token revocation, offline event outbox, admin manual SMS confirmation |
| `PhoneAndSegmentUnitTest` | 6 | Passed | Bangladeshi mobile normalization (`+8801[3-9]XXXXXXXX`) and GSM-7 / UCS-2 Bengali Unicode segment counting |
| `ApiContractSerializationTest` | 5 | Passed | HTTPS URL normalization, `/health` (`"standalone-prototype"`), V2 `/push-registration`, `/sync`, `/begin`, `/events`, `FcmWakeUpParser`, `DiagnosticMasker` |
| `ExampleRobolectricTest` | 1 | Passed | Application context & startup smoke check |
| `ExampleUnitTest` | 1 | Passed | Base JVM test harness sanity check |

---

## 4. Honest Verification Scope & Required Physical-Device Testing

All 49 automated tests run on the JVM using Robolectric shadows, `WorkManagerTestInitHelper`, and an isolated test-only `FakeGatewayApiClient`. **JVM and Robolectric tests do NOT prove physical Redmi Note 14 Deep Doze survival, real Google Play Services FCM high-priority delivery, HyperOS background retention, live `https://sms.tukri.bd` backend behavior, or carrier SIM dispatch.**

Before treating prolonged screen-off deep-idle reliability as verified in production:
1. **Backend Coordination (`https://sms.tukri.bd`):** Configure FCM wake-ups for urgent queued SMS jobs with `android.priority = "HIGH"` (data-only payload, no `notification` block, no SMS body/recipient/OTP) per [`API_INTEGRATION.md`](API_INTEGRATION.md).
2. **In-Place Install & Dedicated Device Setup:** Install `app-debug.apk` (`2.0.3`, `versionCode = 7`) over `2.0.2` on the Redmi Note 14, enable **Dedicated Gateway Device Mode** and **Urgent Operational Wake Alerts** in Settings, keep the device connected to continuous external AC/USB power for dedicated operation, verify all **Observable Android System States**, and manually complete the **Xiaomi / Redmi HyperOS Background Checklist**.
3. **Execute the 13-Scenario Physical Deep-Idle Runbook:** Follow the full test protocol (including official `adb shell dumpsys deviceidle` Deep Doze / App Standby commands, unplugged vs plugged 30–60+ minute idle soak, FCM priority/deprioritization inspection, and client-key cURL + Web Playground triggers) in [`docs/DEDICATED_DEVICE_SETUP.md`](docs/DEDICATED_DEVICE_SETUP.md).

---

## 5. Documentation Index

- [`API_INTEGRATION.md`](API_INTEGRATION.md) — V2.0.3 HTTP API & coordinated `android.priority = "HIGH"` data-only FID FCM contract
- [`docs/FIREBASE_SETUP.md`](docs/FIREBASE_SETUP.md) — Integrated `tukri-sms-gateway` config & modern FID FCM registration lifecycle
- [`docs/BACKGROUND_ARCHITECTURE.md`](docs/BACKGROUND_ARCHITECTURE.md) — V2.0.3 Deep Doze diagnosis, hardened flow, anti-deprioritization alert design, Android 14/15/16 FGS evaluation, and HyperOS limits
- [`docs/DEDICATED_DEVICE_SETUP.md`](docs/DEDICATED_DEVICE_SETUP.md) — Dedicated Gateway Mode setup, observable vs manual HyperOS checklist, official ADB Doze/Standby commands, and 13-scenario Redmi Note 14 physical deep-idle test runbook
