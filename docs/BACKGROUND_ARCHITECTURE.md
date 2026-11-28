# Tukri SMS Gateway V2.0.3 — Deep-Idle Diagnosis, Background Architecture & Foreground Service Audit

## 1. Evidence-Based Diagnosis of Redmi Note 14 Prolonged Deep-Idle Failure

### Observed Symptom
On the physical Redmi Note 14 (HyperOS), Tukri SMS Gateway V2.0.2 reliably dispatches real SMS while the app is closed and the screen was **recently** turned off. However, after prolonged screen-off inactivity, remote SMS jobs (from both client-key cURL requests and Web Dashboard Playground) **expire without delivery** until the operator reopens the app or taps **Sync Now**.

### Root Causes Identified (Platform + Code Audit)

| Layer | Confirmed Root Cause | Impact During Prolonged Screen-Off Idle |
|---|---|---|
| **1. Android Deep Doze + Normal-Priority FCM** *(Primary Platform Cause)* | V2.0.2 relied exclusively on **normal-priority** data-only FCM (`android.priority = "NORMAL"`) plus 15-minute WorkManager recovery. Per official Android Doze & Firebase Cloud Messaging documentation, **normal-priority FCM messages are intentionally deferred during Deep Doze** until the next Doze maintenance window, and **WorkManager jobs (including periodic 15m recovery and standard expedited work without a high-priority FCM wake exemption) are deferred in Deep Doze**. | Recently turned-off screen = device is still in Light Idle / Awake → normal FCM & WorkManager fire immediately. After prolonged unplugged idle → Deep Doze stretches maintenance windows to 30m → 60m → 120m+ → short-TTL SMS jobs (e.g., 5–10m) expire before Android delivers the wake-up or wakes WorkManager. |
| **2. Xiaomi / Redmi HyperOS Background & Battery Management** | HyperOS enforces OEM-specific process sleep, Autostart gating, and MIUI/HyperOS Battery Saver independently of standard AOSP battery optimization. Android APIs cannot query HyperOS Autostart directly. | Even if AOSP battery optimization is partially relaxed, HyperOS can restrict background process launch or suppress normal-priority background network sockets when unplugged. |
| **3. Missing `onDeletedMessages()` Handler (Fixed in V2.0.3)** | `TukriFirebaseMessagingService` did not override `onDeletedMessages()`. When FCM drops or collapses pending messages during prolonged idle/offline periods, Android invokes `onDeletedMessages()` rather than `onMessageReceived()`. | Dropped/collapsed FCM wake-ups during long idle were missed instead of triggering immediate durable recovery sync. |
| **4. Missing Deep-Idle & FCM Priority Telemetry (Fixed in V2.0.3)** | V2.0.2 did not record `PowerManager.isDeviceIdleMode`, `isPowerSaveMode`, `UsageStatsManager.getAppStandbyBucket()`, `BatteryManager` charging state, `NET_CAPABILITY_VALIDATED` separately from `NET_CAPABILITY_INTERNET`, `RemoteMessage.originalPriority` vs `priority`, or WorkManager enqueue-to-start latency (`delayMs`) and `expeditedRequested`. | Operators could not tell from Diagnostics whether a failure happened in backend/FCM transport, FCM deprioritization (`HIGH → NORMAL`), Doze deferral before `WORK_STARTED`, or unvalidated Doze network sockets. |
| **5. Missing Compliant Urgent Notification Channel (Fixed in V2.0.3)** | High-priority FCM (`android.priority = "HIGH"`) wakes devices from Doze and grants a brief expedited WorkManager exemption, **only if** the app posts a visible notification; otherwise Google Play Services automatically deprioritizes future high-priority messages to `NORMAL` over a 7-day rolling window. V2.0.2 had no dedicated urgent wake channel or masked alert helper. | Switching the backend to high-priority FCM without posting a masked user-visible alert would cause silent FCM deprioritization after a few days. |

---

## 2. V2.0.3 Event-Driven Deep-Idle Hardened Architecture

```text
Cloudflare Backend (sms.tukri.bd)
       │
       │  1. Data-only FCM v1 wake-up to FID
       │     (type="sms_jobs_available", version="2", recommended android.priority="HIGH", urgent="true")
       ▼
TukriFirebaseMessagingService (synchronous runBlocking(Dispatchers.IO))
       │
       │  2. Inspect originalPriority vs deliveredPriority (detect FCM deprioritization!)
       │  3. Capture sanitized DeepIdleEnvironmentSnapshot (Doze, PowerSave, StandbyBucket, Charging, NetValidated)
       │  4. If HIGH/urgent & Urgent Alerts ON: post masked operator alert on channel `tukri_urgent_gateway_wake`
       │     (zero phone numbers/OTPs/SMS text, 30s cooldown, single ID 2003 — BEFORE any network call!)
       │  5. Persist durable pendingWakeUpSync=true + timestamp (WAKE_PERSISTED)
       │  6. Enqueue API 31+ expedited GatewaySyncWorker (NetworkType.CONNECTED, chain recovery)
       │  7. Also handle onDeletedMessages() -> durable WAKE_PERSISTED + immediate recovery sync
       ▼
GatewaySyncWorker  ◀─── Periodic 15m Recovery Worker (KEEP on cold-start restore)
       │           ◀─── ConnectivitySyncMonitor (validated internet loss/restore)
       │           ◀─── GatewayBootReceiver (BOOT_COMPLETED / MY_PACKAGE_REPLACED / USER_UNLOCKED)
       │           ◀─── Continuation Worker (APPEND_OR_REPLACE when running or drain cap hit)
       │           ◀─── Operator "Sync Now" / Gateway Enable / Deduplicated Dashboard Recovery
       │
       │  8. Log WORK_STARTED with enqueue-to-start latency (delayMs), expeditedRequested & DeepIdleSnapshot
       │  9. ensureStartupRestored() -> POST /api/v1/devices/sync -> clear pendingWakeUpSync ONLY on success
       │ 10. Resolve Primary / Authorized Backup SIM -> POST /api/v1/devices/jobs/{jobId}/begin (sole authority)
       ▼
AndroidSmsDispatcher (Native SmsManager — preserved untouched)
       ▼
SmsCallbackReceiver (preserved) ──▶ Room Outbox ──▶ EventSyncWorker ──▶ POST /api/v1/devices/jobs/{jobId}/events
```

---

## 3. Evaluation of Foreground Service (FGS) Alternatives (Android 14 / 15 / 16 & Play Policy)

An alternative architecture for dedicated gateway phones is running a persistent Foreground Service. Based on official Android 14/15/16 Foreground Service documentation and Google Play policies, **we intentionally do NOT add a persistent Foreground Service in V2.0.3**:

| FGS Type | Android 14/15/16 Platform Behavior | Play Policy & Deep-Idle Verdict |
|---|---|---|
| `dataSync` | Hard **6-hour total runtime limit per 24-hour window** on Android 15+ (`onTimeout()` forces stop or triggers `RemoteServiceException` crash). **Blocked from starting from `BOOT_COMPLETED`** on Android 15+. | **Rejected.** Cannot run 24/7, crashes after 6 hours on Android 15+, and violates Play guidelines for idle listeners. |
| `remoteMessaging` | Strictly scoped by Android & Play to **transferring user-initiated text messages across devices** (e.g., phone-to-watch continuity) so the user can continue a messaging task. | **Rejected.** Misusing `remoteMessaging` for an idle automated SMS gateway violates Play Console FGS type declarations and does not reliably bypass HyperOS kills on its own. |
| `shortService` | Hard **3-minute maximum timeout**; cannot be `START_STICKY`; causes an **ANR** if not stopped promptly. | **Rejected for continuous operation.** WorkManager API 31+ expedited jobs already handle short urgent bursts without FGS overhead. |
| `specialUse` | Requires explicit Play Console manual justification (`PROPERTY_SPECIAL_USE_FGS_SUBTYPE`), permanently displays an ongoing notification, **still does not defeat Deep Doze network blocking without charging or battery exemption**, and can still be killed by HyperOS if Autostart/Battery Saver are misconfigured. | **Not implemented.** High Play compliance friction, permanent notification clutter, and continuous battery/CPU drain without solving OEM/network root causes better than charging + coordinated high-priority FCM. |

### Recommended Production Architecture for Dedicated Gateway Handsets
1. **Continuous AC/USB External Power:** On Android, a plugged-in charging device **does not enter Deep Doze**. Keeping a dedicated SMS gateway handset connected to continuous power is the single highest-reliability measure with zero policy risk.
2. **Coordinated High-Priority Data-Only FCM + Masked Urgent Operator Alert:** When the backend sends `android.priority = "HIGH"` data-only wake-ups (even if briefly unplugged), Android wakes the app from Doze, grants expedited WorkManager execution, and V2.0.3's masked operator alert satisfies Firebase's visible-notification rule so FCM does not deprioritize future wake-ups.
3. **Battery Optimization Exemption + HyperOS Manual Hardening:** Setting Battery Optimization to **Unrestricted** (via `ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS`, avoiding Play-restricted `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`) plus manual HyperOS Autostart + Battery Saver "No restrictions".
4. **15-Minute WorkManager Recovery + `onDeletedMessages()` + `ConnectivitySyncMonitor`:** Multi-layered catch-up when temporary network loss or FCM collapse occurs.

---

## 4. Battery, Network & Cloudflare Backend Impact

- **Zero continuous idle polling:** Idle Cloudflare Worker requests remain **zero** between FCM wake-ups and 15-minute WorkManager recovery cycles.
- **Zero continuous diagnostic telemetry uploads:** `DeepIdleEnvironmentSnapshot` is captured only at local lifecycle transitions (`FCM_WAKE_RECEIVED`, `FCM_MESSAGES_DELETED`, `WORK_STARTED`, `BACKEND_SYNC_STARTED`, `BACKEND_SYNC_FAILED`, or manual operator snapshot) and persisted strictly to the local sanitized JSON ring buffer (`filesDir/sanitized_diagnostics.json`).
- **Battery impact:** Negligible on continuous AC/USB power; when unplugged, event-driven wake-ups avoid wake-lock loops and background polling drain.
- **Safety preservation:** Uncertain telecom outcomes remain `UNKNOWN` (never auto-resent); duplicate-attempt guards, `/begin` sole recipient authority, and offline outbox durability remain intact.
