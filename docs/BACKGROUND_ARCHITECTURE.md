# Tukri SMS Gateway V2.0.1 — Background Architecture & Android 15/16 Audit

## 1. Event-Driven Architecture (Zero Idle Polling / Zero Indefinite FGS)

Tukri SMS Gateway V2.0.1 replaces v1.1.1's indefinite `dataSync` foreground service and 10-second polling loop with a durable, event-driven FCM + WorkManager architecture compliant with Android 14/15/16 background execution rules:

```text
Cloudflare Backend (sms.tukri.bd)
       │
       │  1. Data-only FCM v1 wake-up to FID (type="sms_jobs_available", version="2")
       ▼
TukriFirebaseMessagingService (onMessageReceived — synchronous runBlocking handoff)
       │
       │  2. Persist durable pendingWakeUpSync=true in DataStore + enqueue unique WorkManager job
       ▼
GatewaySyncWorker  ◀─── Periodic 15m Recovery Worker (recoveryIntervalSeconds)
       │           ◀─── ConnectivitySyncMonitor (network restored)
       │           ◀─── GatewayBootReceiver (BOOT_COMPLETED / MY_PACKAGE_REPLACED / USER_UNLOCKED)
       │           ◀─── Continuation Worker (APPEND_OR_REPLACE when mid-run wake-up or drain cap hit)
       │           ◀─── Operator "Sync Now" / Gateway Enable toggle
       │
       │  3. POST /api/v1/devices/sync (reason: push | recovery | network | operator | drain)
       │  4. Resolve Primary SIM or Authorized Backup SIM (pre-/begin)
       │  5. POST /api/v1/devices/jobs/{jobId}/begin (sole recipient authority)
       ▼
AndroidSmsDispatcher (Native SmsManager — preserved untouched from v1.1.1)
       │
       │  6. Carrier Sent & Delivery PendingIntents
       ▼
SmsCallbackReceiver (preserved from v1.1.1 + sanitized telemetry hooks)
       │
       │  7. Room durable state update + PendingJobEventEntity outbox
       ▼
EventSyncWorker ──▶ POST /api/v1/devices/jobs/{jobId}/events (idempotent eventId)
```

---

## 2. V2.0.1 Durability & Race-Free Guarantees

### 2.1 Durable Pending Wake-Up Persistence (Process-Death & Worker-Finish Race Protection)
- In `TukriFirebaseMessagingService.onMessageReceived`, valid wake-ups execute synchronously (`runBlocking` on FCM's dedicated worker thread) so `GatewayCoordinator.onFcmWakeUpReceived()` finishes **before** `onMessageReceived` returns.
- `onFcmWakeUpReceived()` persists `pendingWakeUpSync = true` and `pendingWakeUpReason` into DataStore **before** calling `GatewayWorkScheduler.enqueuePushSync(...)`.
- If a wake-up arrives while a sync cycle is releasing its lock, `GatewayCoordinator` re-checks `pendingWakeUpRequested` and durable `pendingWakeUpSync` immediately after unlocking and signals `SyncCycleOutcome.Completed(needsContinuation = true)`.
- If the OS kills the process before `GatewaySyncWorker` starts, `restorePersistentStateOnStartup()` detects persisted `pendingWakeUpSync == true` on next startup/boot and immediately enqueues recovery sync.

### 2.2 Bounded Queue Draining & Continuation Chaining
- When `/sync` returns a job with `moreEligible == true`, `GatewayCoordinator` loops with `reason = "drain"` up to `SafetyLimits.MAX_DRAIN_ITERATIONS_PER_CYCLE` (`10` jobs per worker invocation) so no single worker holds resources indefinitely.
- When the cap is reached with `moreEligible == true` (or a mid-run wake-up arrived), `GatewaySyncWorker` chains `GatewayWorkScheduler.enqueueContinuationSync(...)` using `ExistingWorkPolicy.APPEND_OR_REPLACE` so pending queue items drain promptly without race drops.

### 2.3 Persistent Enablement (`gatewayEnabled`)
- Stored in DataStore (`AppPreferencesRepository.gatewayEnabled`); defaults to `false` on fresh install and on upgrade from v1.1.1.
- Once explicitly enabled by the administrator, background processing survives screen lock, app minimization, swipe from Recents, process death, app updates, and post-reboot device unlock.
- Immediately set to `false` on operator disable, Emergency Stop, or HTTP `401 REVOKED_DEVICE_TOKEN`.

### 2.4 Crash, Callback-Loss, Outbox & Audited HTTP 409 Handling
- **Duplicate Send Protection:** Room's `sms_records` enforces uniqueness on `remoteAttemptId` (`CLAIMED → AUTHORIZING → SUBMITTING → SENT → DELIVERED / FAILED / UNKNOWN`). A committed attempt is never re-dispatched by `SmsManager`.
- **Bounded 90s `SUBMITTING` Timeout:** `MessageRepository.resolveTimedOutSubmissions(90_000L)` resolves silent modem callback drops to `UNKNOWN` (`CALLBACK_TIMEOUT`) and enqueues an outbox event without resending.
- **Audited HTTP `409 Conflict` Handling:**
  - Known obsolete/duplicate codes (`DUPLICATE_EVENT`, `OBSOLETE_EVENT`, `ALREADY_REPORTED`, `EVENT_ALREADY_RECORDED`, `JOB_ALREADY_CLOSED`, `ATTEMPT_ALREADY_CLOSED`, `ATTEMPT_EXPIRED`) cleanly close the outbox row.
  - Unexpected `409` conflicts (e.g., `OWNERSHIP_CONFLICT`, `INVALID_STATE_TRANSITION`) are **preserved** on the outbox row (`HTTP 409 (<CODE>): ...`), logged as errors in Diagnostics, appended to the message timeline (guarded against missing parent records), and surfaced on Dashboard. `EventSyncWorker` returns `Result.success()` when only unexpected `409` rows remain so WorkManager never spin-loops.

### 2.5 Authorized Backup SIM Failover
- Primary SIM is always preferred when active and ready.
- If the administrator explicitly authorizes a **Backup SIM** on the SIMs screen and the Primary SIM becomes unavailable, `JobClaimService` resolves the Authorized Backup SIM **before** `/begin` and reports its `simSlot`. Unauthorized SIMs are never silently used.

---

## 3. Operational Observability (15 Indicators & Sanitized Events)

- **Dashboard tracks 15 distinct operational indicators:** `firebaseConfigLoaded`, `firebaseInitialized`, `fcmRegistered`, `backendRegistered`, `isConnected`, `gatewayEnabled`, `periodicRecoveryScheduled`, `lastWakeUp`, `lastPushSync`, `lastRecoverySync`, `lastJobClaim`, `lastSmsSubmitted`, `lastDeliveryCallback`, `pendingUploads`, and `lastError`.
- **Sanitized Diagnostics emit exact lifecycle events:** `FIREBASE_INITIALIZED`, `FCM_REGISTRATION_STARTED`, `FCM_REGISTRATION_SUCCEEDED`, `FCM_REGISTRATION_FAILED`, `BACKEND_PUSH_REGISTRATION_SUCCEEDED`, `FCM_WAKE_RECEIVED`, `BACKGROUND_WORK_ENQUEUED`, `BACKGROUND_WORK_STARTED`, `JOB_CLAIMED`, `DISPATCH_AUTHORIZED`, `SMS_SENT`, `SMS_DELIVERED`, and `EVENT_UPLOAD_SUCCEEDED`. All bearer tokens, pairing codes, raw FIDs, phone numbers, and SMS bodies are masked by `DiagnosticMasker`.

---

## 4. Android 15 / 16 Foreground Service Compliance & Honest Platform Limits

- `FOREGROUND_SERVICE` and `FOREGROUND_SERVICE_DATA_SYNC` permissions remain removed from `AndroidManifest.xml`, and `GatewayForegroundService` does not exist in V2.0.1.
- **OS & Hardware Boundaries (Non-Bypassable):**
  1. **Device Powered Off:** Jobs remain queued on Cloudflare until boot + first unlock.
  2. **Direct Boot (Before First Unlock):** Credential-encrypted storage (Keystore, Room, DataStore) unlocks after the first PIN/pattern entry (`ACTION_USER_UNLOCKED`), triggering `GatewayBootReceiver`.
  3. **Explicit "Force Stop" in Android Settings:** Blocks FCM broadcasts, WorkManager, and boot receivers until the user manually launches the app again.
  4. **OEM Battery Managers:** Require Battery = **Unrestricted** and **Autostart = ON** (see `docs/DEDICATED_DEVICE_SETUP.md`).
  5. **Google Play Services Version:** Modern FID-based FCM registration requires Google Play Services `>= 261200000` on the physical handset.
