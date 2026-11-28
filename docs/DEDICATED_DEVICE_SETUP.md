# Tukri SMS Gateway V2.0.3 — Dedicated Device Setup, HyperOS Hardening & Redmi Note 14 Physical Deep-Idle Test Runbook

This runbook guides administrators through upgrading, hardening, operating, and physically soak-testing **Tukri SMS Gateway V2.0.3** (`bd.tukri.smsgateway.prototype`, `versionName = 2.0.3`, `versionCode = 7`) on a dedicated Android handset (including Xiaomi / Redmi Note 14 running HyperOS / MIUI).

---

## 1. Upgrading In-Place to V2.0.3

- **Package ID:** `bd.tukri.smsgateway.prototype` (unchanged)
- **Version:** `2.0.3` (`versionCode = 7`, installs cleanly in-place over V2.0.2 `versionCode = 6`, V2.0.1 `versionCode = 5`, V2.0.0 `versionCode = 4`, and V1.1.1 `versionCode = 3`)
- **Room Schema Version:** `1` (unchanged — message history, outbox rows, and duplicate-attempt records are preserved)
- **Credentials & Settings:** Android Keystore encrypted bearer credentials, confirmed FCM FID, selected SIM slot, and `gatewayEnabled` migrate automatically.
- **Signing Compatibility:** `app/build/outputs/apk/debug/app-debug.apk` uses the preserved workspace `debug.keystore` (`debugConfig`).

---

## 2. Dedicated Gateway Device Mode Setup (Observable vs. Manual HyperOS Settings)

Open **Settings → Dedicated Gateway Mode & Deep-Idle Readiness** in Tukri SMS Gateway V2.0.3:

1. **Enable `Dedicated Gateway Device Mode`:** Turns on continuous external power warnings, App Standby Bucket monitoring, Doze/Power Saver telemetry, and deep-idle readiness diagnostics.
2. **Keep `Urgent Operational Wake Alerts` ENABLED (Recommended):** When the Cloudflare backend sends high-priority data-only FCM wake-ups (`android.priority = "HIGH"`), V2.0.3 immediately posts a strictly masked alert (zero customer phone numbers/OTPs/SMS bodies) on the dedicated channel `tukri_urgent_gateway_wake` so Google Play Services does **not** deprioritize future high-priority wake-ups to `NORMAL`.
3. **Connect Continuous External AC/USB Power (Critical for 24/7 Gateway Operation):**
   - Android **never enters Deep Doze while plugged into AC/USB power**.
   - Confirm **External Power / Charging** shows **`CHARGING (AC)`** or **`CHARGING (USB)`**.
4. **Verify All Observable Android System States (Queried Directly by Android OS APIs):**
   - `Android Deep Doze Idle Mode`: `AWAKE`
   - `Android Power Saver`: `OFF`
   - `App Standby Bucket`: `EXEMPTED`, `ACTIVE`, or `WORKING_SET`
   - `SEND_SMS`: `GRANTED`
   - `READ_PHONE_STATE`: `GRANTED`
   - `Notifications & Urgent Wake Channel`: `READY` (tap **Urgent Wake Notification Channel Settings** if `CHANNEL OFF` or `DENIED`)
   - `Battery Optimization Exemption`: `UNRESTRICTED` (tap **Open Battery Optimization Settings** → set to **Unrestricted / Don't optimize**)
   - `Android Background Execution Unrestricted`: `UNRESTRICTED`
   - `Data Saver Background Data`: `ALLOWED`
   - `Validated Internet Connectivity`: `VALIDATED`
   - `Google Play Services (FID >= 26.12)`: `OK`
   - `FCM Backend Registration`: `REGISTERED`
5. **Complete Manual Xiaomi / Redmi HyperOS Verification (NOT Queryable by Android API):**
   Android provides no public API to read HyperOS Autostart or MIUI Security App lock status; operators must verify each item manually:
   - **Settings → Apps → Manage apps → Tukri SMS Gateway → Background autostart:** **ENABLED**.
   - **App Info → Battery saver:** **`No restrictions`** (never `Battery saver (Recommended)` or `Restrict background apps`).
   - **App Info → Restrict data usage:** Allow **Wi-Fi**, **Mobile data (SIM 1)**, and **Mobile data (SIM 2)**.
   - **Security App → Boost speed / Lock apps:** Lock Tukri SMS Gateway if HyperOS clears background apps on idle.
   - **Never tap `Force Stop`:** Android suppresses all FCM broadcasts, WorkManager jobs, and boot receivers after `Force Stop` until manual relaunch.
   - **Unlock Once After Reboot:** Unlock the screen at least once after reboot so Android Keystore & DataStore decrypt (`ACTION_USER_UNLOCKED`).

---

## 3. Physical Deep-Idle Test Runbook (Redmi Note 14 — 13 Required Scenarios)

> **Honest Verification Requirement:** JVM/Robolectric unit tests **cannot** prove physical Android Deep Doze, Google Play Services FCM transport, or HyperOS process survival. Run the 13 physical scenarios below on the Redmi Note 14 and record exact latency and Diagnostics entries for every run.

### Pre-Test Baseline Setup
1. Install V2.0.3 APK, open **Settings**, enable **Dedicated Gateway Device Mode**, confirm all observable checks are green, complete the manual HyperOS checklist, and tap **Capture Deep-Idle Diagnostic Snapshot**.
2. Confirm backend (`https://sms.tukri.bd`) has paired device FID registered and test sending both:
   - a **Client-Key cURL** SMS request, and
   - a **Web Dashboard Playground** SMS request.
3. For every scenario, record timestamps from **Diagnostics** (`sanitized_diagnostics.json` survives process recreation):
   - `T0` = Backend enqueue timestamp (UTC)
   - `T1` = `FCM_WAKE_RECEIVED` (check `origPriority`, `deliveredPriority`, `deprioritized`, and `doze=... standby=... charging=...`)
   - `T2` = `WORK_ENQUEUE_SUCCEEDED` (`expeditedRequested=...`)
   - `T3` = `WORK_STARTED` (`delayMs=...`)
   - `T4` = `BACKEND_SYNC_SUCCEEDED` + `JOB_CLAIMED`
   - `T5` = `SMS_SENT` (`RESULT_OK`)
   - `T6` = `SMS_DELIVERED` (carrier delivery callback) + `EVENT_UPLOAD_SUCCEEDED`

### Official Android ADB Doze & App Standby Verification Commands
Use these official Android developer commands to verify deterministic Doze/Standby behavior on the Redmi Note 14 over USB debugging before long real-time soak tests:

```bash
# 1. Simulate unplugged state while USB cable stays connected for adb logcat
adb shell dumpsys battery unplug

# 2. Step the device into Deep Doze Idle (repeat until output says "IDLE")
adb shell dumpsys deviceidle step
adb shell dumpsys deviceidle force-idle

# 3. Inspect current Doze state & App Standby Bucket
adb shell dumpsys deviceidle get deep
adb shell am get-standby-bucket bd.tukri.smsgateway.prototype

# 4. Optionally test App Standby restricted buckets (active | working_set | frequent | rare | restricted)
adb shell am set-standby-bucket bd.tukri.smsgateway.prototype rare

# 5. Send a test SMS from client-key cURL and Web Dashboard Playground while in IDLE,
#    then inspect Diagnostics or logcat for FCM_WAKE_RECEIVED -> WORK_STARTED -> SMS_DELIVERED.

# 6. CRITICAL — ALWAYS restore normal battery & Doze state immediately after testing!
adb shell dumpsys deviceidle unforce
adb shell dumpsys battery reset
adb shell am set-standby-bucket bd.tukri.smsgateway.prototype active
```

### 13 Physical Verification Scenarios

| # | Scenario | Power / OS State | Trigger | Expected Pass Criteria |
|---|---|---|---|---|
| **1** | **5-Minute Screen-Off Idle** | Screen OFF 5m, unplugged | Client-key cURL + Playground | Delivered before job expiry; `FCM_WAKE_RECEIVED` → `WORK_STARTED` → `SMS_DELIVERED` logged. |
| **2** | **15-Minute Screen-Off Idle** | Screen OFF 15m, unplugged | Client-key cURL + Playground | Delivered cleanly; inspect `origPriority`/`deliveredPriority` and `delayMs`. |
| **3** | **30-Minute Screen-Off Idle** | Screen OFF 30m, unplugged | Client-key cURL + Playground | With `android.priority=HIGH` + Urgent Alert ON: delivered immediately out of Doze. With `NORMAL`-only FCM: document any Doze batching honestly. |
| **4** | **60-Minute Screen-Off Idle** | Screen OFF 60m, unplugged | Client-key cURL + Playground | Compare high-priority urgent wake vs normal-priority FCM; verify zero silent job drops. |
| **5** | **120-Minute Screen-Off Idle** | Screen OFF 120m, unplugged | Client-key cURL + Playground | Confirm whether HyperOS kills process; verify `FCM_WAKE_RECEIVED` / `FCM_MESSAGES_DELETED` wakes cold process and delivers. |
| **6** | **Charging vs. Unplugged Comparison** | 60m screen OFF **plugged into AC/USB** vs **unplugged** | Same job payload both runs | Charging run stays `doze=false charging=true(AC/USB)` with low end-to-end latency; compare directly against unplugged run. |
| **7** | **Recents Swipe vs. Force Stop Distinction** | (a) Swipe app from Recents; (b) Tap **Force Stop** in Android Settings | Queue SMS job in each state | **(a) Recents swipe:** High-priority FCM wakes process and delivers automatically (if HyperOS Autostart ON). **(b) Force Stop:** Expected Android platform block (zero delivery until manual relaunch) — document clearly. |
| **8** | **Forced ADB Deep Doze (`force-idle`)** | `dumpsys battery unplug` + `dumpsys deviceidle force-idle` | Client-key cURL + Playground | With coordinated `HIGH` FCM + Urgent Wake Alert: masked alert appears, `WORK_STARTED` fires without tapping, SMS delivers; restore via `unforce` + `battery reset`. |
| **9** | **App Standby Bucket (`rare` / `restricted`)** | `am set-standby-bucket ... rare` | Queue SMS job | Diagnostics logs `standby=RARE(40)`; verify high-priority FCM wake + battery optimization exemption behavior; restore bucket to `active`. |
| **10** | **Network Drop & Recovery** | Airplane Mode ON for 10m while job queued, then Airplane Mode OFF | Queue job during outage | Dashboard shows `NO NETWORK`; on reconnect `ConnectivitySyncMonitor` logs `Network Restored — Triggering Sync`, claims unexpired job & flushes outbox. |
| **11** | **Device Reboot + First Unlock** | Reboot Redmi Note 14, unlock lock screen once (do NOT open app), wait 3m | Queue SMS job | `GatewayBootReceiver` restores periodic recovery automatically; incoming FCM wake dispatches SMS cleanly without opening UI. |
| **12** | **Overnight Screen-Off Idle (8+ Hours)** | Dedicated mode ON, continuous AC/USB power, screen OFF overnight | Queue 3 jobs at +4h, +8h, morning | All jobs delivered automatically with zero false `OFFLINE` state and zero `FCM_PRIORITY_DEPRIORITIZED` warnings. |
| **13** | **24–48 Hour Soak Test** | Continuous AC/USB power, periodic real test SMS bursts | Hourly/periodic jobs over 24–48h | Measure 100% delivery rate, zero duplicate SMS sends, zero memory/worker stuck states, verify `sanitized_diagnostics.json` contains zero raw phone numbers/OTPs/tokens. |

### Physical Test Latency Log Template

| Scenario # | Date/Time (BDT) | Power (`AC`/`Unplugged`) | FCM Priority (`orig→deliv`) | `doze` / `standby` | `T1-T0` (FCM) | `T3-T2` (`delayMs`) | `T6-T0` (Total) | Result / Notes |
|---|---|---|---|---|---|---|---|---|
| 1 | | | | | | | | |
| 2 | | | | | | | | |
| 3 | | | | | | | | |
| ... | | | | | | | | |
| 13 | | | | | | | | |

---

## 4. Release Signing Migration Guide

`app/build.gradle.kts` preserves the existing `release` signing configuration expecting `KEYSTORE_PATH`, `STORE_PASSWORD`, and `KEY_PASSWORD` (`keyAlias = "upload"`). Run `gradle :app:assembleRelease` outside this cloud build environment once your upload keystore is configured.
