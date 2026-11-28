# Tukri SMS Gateway V2.0.1 — Dedicated Device Setup, Release Signing & Soak-Test Runbook

This runbook guides administrators through installing, upgrading, hardening, and soak-testing **Tukri SMS Gateway V2.0.1** (`bd.tukri.smsgateway.prototype`, `versionName = 2.0.1`, `versionCode = 5`) on a dedicated Android handset.

---

## 1. Upgrading From V2.0.0 or V1.1.1 to V2.0.1 (In-Place)

- **Package ID:** `bd.tukri.smsgateway.prototype` (unchanged)
- **Version:** `2.0.1` (`versionCode = 5`, clean in-place upgrade over V2.0.0 `versionCode = 4` and V1.1.1 `versionCode = 3`)
- **Room Schema Version:** `1` (unchanged — message history and duplicate-attempt records are preserved)
- **Credentials & Settings:** Android Keystore encrypted bearer credentials and DataStore preferences (`backendBaseUrl`, `deviceId`, `selectedSimSlot`, etc.) migrate automatically. Upgrading from V2.0.0 preserves `gatewayEnabled`; upgrading from V1.1.1 defaults `gatewayEnabled = false` until explicitly enabled by the operator.
- **Signing Compatibility:** `app/build/outputs/apk/debug/app-debug.apk` uses the preserved workspace `debug.keystore` (`debugConfig`), allowing direct in-place installation over prior debug APKs.

### Rollback Procedure
1. Disable **Background Gateway** on Dashboard to halt remote claiming and cancel WorkManager schedules.
2. Because Android blocks downgrading `versionCode` in-place, rolling back to an earlier version requires exporting/reviewing any needed diagnostics, uninstalling V2.0.1, installing the prior APK, and re-pairing with a fresh pairing code.

---

## 2. Sideloading, Permissions & Google Play Services Prerequisite

1. **Google Play Services Version Check (Required for FID FCM):**
   - Modern FID-based FCM registration (`firebase-messaging` v25.1.0+ with `firebase_messaging_installation_id_enabled=true`) requires **Google Play Services `>= 261200000`**.
   - Check **Android Settings → Apps → Google Play services** (or update via Play Store) before testing live FCM registration.
2. **Android 13–16 Restricted Settings Unlock (Sideloaded APKs):**
   - Install `app-debug.apk` (or signed release APK).
   - Open **Android Settings → Apps → Tukri SMS Gateway → ⋮ (top-right) → Allow restricted settings**.
   - Open **Tukri SMS Gateway** and grant:
     - **SMS** (`SEND_SMS`) — required to dispatch messages via physical SIM
     - **Phone** (`READ_PHONE_STATE`) — required for dual-SIM slot detection & signal telemetry
     - **Notifications** (`POST_NOTIFICATIONS`) — required for operator status alerts

---

## 3. Dedicated Handset Power & OEM Background Hardening

### Universal Android Settings
- **Battery Usage:** Settings → Apps → Tukri SMS Gateway → Battery → **Unrestricted**.
- **Mobile Data & Wi-Fi:** Enable **Unrestricted data usage** and **Background data**.
- **Adaptive Battery:** Disable **Adaptive Battery** on dedicated gateway phones.
- **Power & SIM PIN:** Keep connected to stable USB power and disable SIM card PIN locks so cellular radio recovers automatically after power-loss reboots.
- **Post-Reboot Unlock:** Unlock the screen once after any reboot so Android decrypts Keystore/Room/DataStore (`ACTION_USER_UNLOCKED`) and `GatewayBootReceiver` resumes background sync automatically.

### OEM-Specific Settings
| Vendor | Required Settings |
|---|---|
| **Xiaomi / Redmi / POCO (MIUI / HyperOS)** | Security → Permissions → **Background Autostart = ON**; App Battery Saver = **No restrictions**; Lock app in Recents if desired. |
| **Samsung (One UI)** | Device Care → Battery → Background usage limits → add Tukri SMS Gateway to **Never auto sleeping apps**; App Battery = **Unrestricted**. |
| **OPPO / Realme / OnePlus (ColorOS / OxygenOS)** | App Info → Battery usage → enable **Allow foreground activity**, **Allow background activity**, and **Allow auto launch**. |
| **Vivo / iQOO (FuntouchOS / OriginOS)** | Settings → Battery → Background power consumption management → **High background power usage**; iManager → Autostart = **ON**. |

---

## 4. Release Signing Migration Guide (Production Upload Keystore)

`app/build.gradle.kts` preserves the existing `release` signing configuration expecting environment variables:
- `KEYSTORE_PATH` (defaults to `./my-upload-key.jks`)
- `STORE_PASSWORD`
- `KEY_PASSWORD`
- `keyAlias = "upload"`

To build a production release-signed APK outside this cloud environment:
1. Generate an upload keystore once and store it in your secret manager (never commit `.jks` files or passwords):
   ```bash
   keytool -genkeypair -v -keystore my-upload-key.jks -alias upload \
     -keyalg RSA -keysize 2048 -validity 10000
   ```
2. Verify `app/google-services.json` (`tukri-sms-gateway` / `#785150209403`) is in place.
3. Export `KEYSTORE_PATH`, `STORE_PASSWORD`, and `KEY_PASSWORD` and run:
   ```bash
   gradle :app:assembleRelease
   ```
4. Switching from `debug.keystore` to an upload keystore changes the signing certificate, requiring a one-time uninstall + fresh install + re-pair.

---

## 5. Operator Troubleshooting Runbook

| Symptom | Check in App | Resolution |
|---|---|---|
| `FCM FID Registered` stays `No` (`PENDING`) | Dashboard / Diagnostics (`Push/FCM`) | Verify internet connectivity and Google Play Services `>= 261200000`, then tap **Refresh FCM FID Registration** in Settings. |
| `FCM FID Registered = Yes` but `Backend Registered = No` | Diagnostics (`HTTP` & `Push/FCM`) | Inspect `PUT /api/v1/devices/push-registration` status; confirm backend accepts `targetType="fid"` and returns `ok=true, data.registered=true`. |
| Gateway disabled with `REVOKED_DEVICE_TOKEN` | Dashboard / Diagnostics | Admin revoked token on `sms.tukri.bd`. Generate a new pairing code and re-pair in Settings. |
| Pending event shows `HTTP 409 (<CODE>)` | Diagnostics / History | Unexpected backend conflict (preserved for diagnosis, not silently discarded). Inspect backend job/attempt ownership state for that `jobId`. |
| Jobs stay queued while screen is off | Diagnostics (`Push/FCM` & `Worker`) | Verify OEM Battery = Unrestricted, Autostart = ON, and backend emits FCM `type="sms_jobs_available", version="2"` to the registered FID. Tap **Sync Now** to test HTTPS reachability. |
| `SIM_NOT_READY` errors | SIMs screen | Check active SIM signal/carrier registration, verify Primary SIM slot, or authorize a Backup SIM on the SIMs screen. |
| Message stuck in `SUBMITTING` | History / Diagnostics | After 90 seconds without a modem `SENT` callback, V2.0.1 marks the attempt `UNKNOWN` (`CALLBACK_TIMEOUT`) and reports via `/events` without double-sending. |

---

## 6. Physical-Device Acceptance & 24–48h Soak-Test Checklist

Verify every item on a physical dual-SIM Android phone before production cutover:

- [ ] Confirm Google Play Services `>= 261200000` and install V2.0.1 (`app-debug.apk`, `versionCode = 5`, SHA-256 `cf69994816f6ff95e6922d8e29079bfd6ece7832856670faaa94fd91c8df82c9`).
- [ ] Grant `SEND_SMS`, `READ_PHONE_STATE`, and `POST_NOTIFICATIONS`.
- [ ] Confirm Dashboard shows **Firebase Config Loaded = Yes** (`tukri-sms-gateway` / `#785150209403`) and **Firebase Initialized = Yes**.
- [ ] Verify `GET /health` succeeds against `https://sms.tukri.bd` (`environment="standalone-prototype"`) and pair cleanly.
- [ ] Confirm Diagnostics logs `FIREBASE_INITIALIZED` → `FCM_REGISTRATION_STARTED` → `FCM_REGISTRATION_SUCCEEDED` → `BACKEND_PUSH_REGISTRATION_SUCCEEDED` (with raw FID masked) and Dashboard shows **FCM FID Registered = Yes** and **Backend Registered = Yes**.
- [ ] Verify **SIMs** screen manual real-SMS verification (with `ConfirmationDialog`) dispatches and receives `SENT` + `DELIVERED` callbacks on Robi / Grameenphone SIM.
- [ ] Enable **Background Gateway**, minimize the app, lock the screen for >10 minutes (Doze entry), enqueue a remote real SMS job on `https://sms.tukri.bd`, and verify Diagnostics logs `FCM_WAKE_RECEIVED` → `BACKGROUND_WORK_ENQUEUED` → `BACKGROUND_WORK_STARTED` → `JOB_CLAIMED` → `DISPATCH_AUTHORIZED` → `SMS_SENT` → `SMS_DELIVERED` → `EVENT_UPLOAD_SUCCEEDED`.
- [ ] Swipe the app away from Recents, enqueue another remote SMS job, and verify end-to-end delivery still completes.
- [ ] Toggle Airplane Mode ON for 3 minutes, enqueue a job, toggle Airplane Mode OFF, and verify `ConnectivitySyncMonitor` + `EventSyncWorker` flush pending work and events cleanly.
- [ ] Reboot the phone, unlock once, and verify `GatewayBootReceiver` automatically resumes periodic recovery sync without opening the app.
- [ ] Complete a 24–48h soak test verifying zero duplicate SMS sends, no unexpected 409s, and no OEM battery kills.
