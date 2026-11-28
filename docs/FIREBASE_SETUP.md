# Tukri SMS Gateway V2.0.1 — Firebase & Modern FID FCM Setup Guide

Tukri SMS Gateway V2.0.1 uses **Firebase Cloud Messaging (FCM)** exclusively as a lightweight, data-only wake-up channel to trigger `POST /api/v1/devices/sync` when new SMS jobs are queued on `https://sms.tukri.bd`.

No Firestore database, Firebase Auth, Analytics, or third-party push broker is used.

---

## 1. Integrated Firebase Project Configuration

The approved client-side Firebase configuration is integrated at `app/google-services.json` and compiled via the Google Services Gradle plugin (`MissingGoogleServicesStrategy.ERROR`):

| Field | Verified Value |
|---|---|
| **Firebase Project Name** | `Tukri SMS Gateway` |
| **Firebase Project ID** | `tukri-sms-gateway` |
| **Firebase Project Number (`gcm_defaultSenderId`)** | `785150209403` |
| **Android Package ID** | `bd.tukri.smsgateway.prototype` |
| **Firebase Android App ID (`google_app_id`)** | `1:785150209403:android:3e7cd249f6bcc7cdf121de` |
| **Firebase Android BoM** | `35.1.0` (`firebase-messaging` v25.1.0+) |

At startup (`TukriGatewayApp.onCreate`), `PushRegistrationManager.initializeFirebaseAndEnsureRegistration()` inspects the compiled Firebase resources and initialized `FirebaseApp.options`, verifying that `projectId == "tukri-sms-gateway"` and `gcmSenderId == "785150209403"`. Any mismatch is surfaced explicitly on Dashboard and in Diagnostics rather than silently falling back to `UNCONFIGURED`.

> **Security Hygiene:**
> - **NEVER** place a Firebase Admin SDK service-account JSON (`*-firebase-adminsdk-*.json`) or private key inside the Android repository or APK. Server-side FCM signing credentials belong exclusively in Cloudflare Workers secrets on `https://sms.tukri.bd`.
> - Raw FIDs and device bearer tokens are never written to plaintext DataStore or logged unmasked in Diagnostics.

---

## 2. Modern FID-Based FCM Registration Architecture

V2.0.1 adopts Firebase Messaging's modern **Firebase Installation ID (FID)** registration model introduced in `firebase-messaging` v25.1.0+ (`firebase-bom:35.1.0`):

1. **Manifest Opt-In (`app/src/main/AndroidManifest.xml`):**
   ```xml
   <meta-data
       android:name="firebase_messaging_installation_id_enabled"
       android:value="true" />
   ```
   > **Important SDK Rule:** Enabling `firebase_messaging_installation_id_enabled=true` disables legacy `getToken()` / `deleteToken()` app-wide (calling them throws `IllegalStateException`). V2.0.1 removes all calls to `getToken()`, `deleteToken()`, and `onNewToken()`.

2. **Registration Lifecycle (`PushRegistrationManager` + `TukriFirebaseMessagingService`):**
   - Calls `FirebaseMessaging.getInstance().register()` to request FCM registration for the device's FID.
   - **Never** treats raw `FirebaseInstallations.getInstance().id` as proof of FCM registration.
   - Waits for the authoritative `TukriFirebaseMessagingService.onRegistered(installationId: String)` callback from FCM.
   - Encrypts and persists the FCM-confirmed FID in Android Keystore (`SecureCredentialStore.saveFcmRegisteredFid`) — preserved across re-pairing so a pre-pairing `onRegistered` callback uploads immediately once the device pairs.
   - Handles `TukriFirebaseMessagingService.onUnregistered(installationId: String)` by clearing cached FCM confirmation, updating Dashboard health (`fcmRegistered = false`, `backendRegistered = false`), and triggering re-registration when appropriate.
   - Uploads `{"provider":"fcm","targetType":"fid","target":"<FID>","appVersion":"2.0.1"}` to `PUT /api/v1/devices/push-registration`.
   - Marks state **`REGISTERED`** (`backendRegistered = true`) **only** when the backend returns HTTP `200` with `ok = true` and `data.registered = true`.
   - Deduplicates unchanged uploads using a SHA-256 fingerprint of `("fcm", "fid", fid, appVersion)`.

3. **Google Play Services Prerequisite on Physical Devices:**
   - Firebase's modern FID-based FCM registration requires **Google Play Services `>= 261200000`** on the target Android handset.
   - If the phone has an older Google Play Services version, update Google Play Services via Play Store before validating live FCM registration.

---

## 3. Four-Stage Operational Verification on Dashboard

Dashboard's **Firebase & FCM FID Registration** card separates all four stages so operators can pinpoint failures immediately:

1. **Firebase Config Loaded:** `Yes` (`tukri-sms-gateway` / `#785150209403` compiled from `app/google-services.json`).
2. **Firebase Initialized:** `Yes` (`FirebaseApp` initialized and validated against expected project ID & sender ID).
3. **FCM FID Registered:** `Yes` once `FirebaseMessagingService.onRegistered(installationId)` fires and is persisted encrypted.
4. **Backend Registered:** `Yes` once `PUT /api/v1/devices/push-registration` succeeds with `ok = true` and `data.registered = true`.

---

## 4. Expected Diagnostic Sequence on a Physical Handset

After installing V2.0.1 (`app-debug.apk`, `versionCode = 5`) and pairing with `https://sms.tukri.bd`, filter **Diagnostics** by **Push/FCM** and **HTTP** and verify:

1. `FIREBASE_INITIALIZED` — confirms `tukri-sms-gateway` (`#785150209403`) loaded cleanly.
2. `FCM_REGISTRATION_STARTED` — confirms `FirebaseMessaging.getInstance().register()` requested.
3. `FCM_REGISTRATION_SUCCEEDED` — confirms `onRegistered(installationId)` fired (raw FID redacted as `***REDACTED_xxxx`).
4. `BACKEND_PUSH_REGISTRATION_SUCCEEDED` — confirms `PUT /api/v1/devices/push-registration` returned `HTTP 200` (`registered = true`, `targetType = "fid"`, `appVersion = "2.0.1"`).
5. When the backend enqueues a job while the phone screen is locked:
   - `FCM_WAKE_RECEIVED` → `BACKGROUND_WORK_ENQUEUED` → `BACKGROUND_WORK_STARTED` → `JOB_CLAIMED` → `DISPATCH_AUTHORIZED` → `SMS_SENT` → `SMS_DELIVERED` → `EVENT_UPLOAD_SUCCEEDED`.

To manually force a fresh FID registration cycle (unregister + register + upload), open **Settings → Refresh FCM FID Registration**.
