# Changelog

## [2.0.5] (versionCode 9)

### Fixes
- **Sync Diagnostics Field Names & `urgentAlertsReady` (`F1`)**: Aligned `SyncDiagnosticsDto` JSON keys with the backend contract (`sdkInt`, `deviceIdle`, `batteryOptimizationIgnored`, `dataSaverRestricted`, `notificationsPermitted`) and added `urgentAlertsReady` computed from notification permission, in-app urgent alerts toggle, and urgent channel `IMPORTANCE_HIGH` readiness.
- **Non-Blocking Push/Network Backoff Recovery (`F2`)**: `PUSH` and `NETWORK` enqueues now use `ExistingWorkPolicy.REPLACE` when no sync cycle or worker is running (breaking out of WorkManager retry backoff immediately without blocking the FCM thread), and `APPEND_OR_REPLACE` only while a cycle is actively running.
- **Urgent Wake Notification Posting Below HIGH (`F3`)**: `GatewayNotificationHelper` now blocks `notify()` only when app notifications are disabled or the channel is `IMPORTANCE_NONE`, continuing to post masked notifications at lower importances (such as `IMPORTANCE_DEFAULT`) to prevent FCM deprioritization while keeping `IMPORTANCE_HIGH` for readiness reporting.
- **Keystore Decrypt Failure Retry in Sync (`F4`)**: `GatewayCoordinator.runSyncCycle()` now checks `loadCredentialsDetailed()` and returns a `TransientFailure` on `DecryptFailed` so `GatewaySyncWorker` returns `Result.retry()`, keeping the pending wake and paired state intact instead of skipping or reporting unpaired.
- **Diagnostic Disk Persistence Under Burst Load (`F5`)**: `DiagnosticLogStore` now schedules disk writes at most 2 seconds after the *first* unsaved entry instead of resetting on every log, and `TukriFirebaseMessagingService`, `GatewaySyncWorker`, and `EventSyncWorker` call `flushToDisk()` off the main thread on completion.
- **CDMA Delivery Report Status Bits (`F6`)**: Fixed 3GPP2 status extraction in `DeliveryReportParser` to read `errorClass = (status ushr 24) and 0x03` (`0` delivered, `1`/`2` pending, `3` failed).

## [2.0.4] (versionCode 8)

### Reliability & Core Gateway Fixes
- **EventSyncWorker & Crash Recovery (`A1`)**: Removed premature `SUBMITTING -> UNKNOWN` marking from `EventSyncWorker`. Process-start crash recovery now runs only for rows created before the current process start and older than 90 seconds, and late native `SENT`/`DELIVERED` callbacks refine `UNKNOWN` records without resending.
- **Persistent 429 Backoff & Clean 4xx Event Handling (`A2`)**: `rateLimitedUntilEpochMs` is now persisted in DataStore across process restarts, and non-retryable 4xx event responses (including `409 INVALID_TRANSITION` / `409 EVENT_CONFLICT`) close queued events cleanly instead of wedging the queue.
- **Strict Pre-Begin Release & Lease Guard (`A3`)**: Pre-begin local rejections (expired jobs, missing SIM, disabled gateway, unsupported mode) now call `POST /api/v1/devices/jobs/{jobId}/release` with a clean reason code (`EXPIRED_JOB`, `SIM_UNAVAILABLE`, `GATEWAY_DISABLED`, `UNSUPPORTED_JOB_MODE`), and dispatch aborts if the job lease is already expired or below the 5-second safety margin.
- **Real PDU Carrier Delivery Parsing (`A4`)**: `SmsCallbackReceiver` parses the `pdu` byte array via `SmsMessage.createFromPdu()` and maps GSM/3GPP TP-ST status codes (`0` delivered, `1..63` pending, `>= 64` failed) instead of treating every `RESULT_OK` broadcast as delivered.
- **Android Keystore Resilience (`A5`)**: `SecureCredentialStore` separates missing credentials from transient Keystore/cipher decrypt errors so temporary lock-screen or process-wake glitches never falsely show the device as unpaired.
- **FCM `onDeletedMessages` & `onUnregistered` Recovery (`A6` / `A7`)**: Both callbacks trigger forced FID re-registration (`FirebaseMessaging.register()`) and expedited recovery sync; `FirebaseMessaging.register()/unregister()` awaits are now bounded with a 10-second timeout.
- **Strict FCM Wake Execution Order & Cooldown (`A8`)**: `TukriFirebaseMessagingService.onMessageReceived()` parses the payload, persists pending wake state, posts the masked notification for `HIGH` wakes (using silent `notify()` within the 30-second cooldown and a minimal disabled-gateway alert when disabled/unpaired), and enqueues WorkManager non-blocking before refreshing telemetry or writing diagnostics.
- **Single Version Source & Clean Diagnostics (`A9`)**: Removed hardcoded `SafetyLimits.APP_VERSION`/`APP_VERSION_CODE` in favor of `BuildConfig.VERSION_NAME`/`VERSION_CODE`, and restricted HTTP diagnostics to allowlisted metadata (`method`, `path`, `status`, `durationMs`) with zero raw request/response bodies.

### Optional Backend Sync Extensions (V2.0.3 Compatible)
- **Diagnostic Telemetry & Wake Reporting (`B1`–`B4`)**: Added optional `diagnostics` (Doze, battery optimization exemption, standby bucket, background restriction, charging state, `urgentChannelReady`, `lastExitReason`, `pendingOutboxCount`, `lastFcmDeprioritizedAt`) and `wake` (`messageId`, `receivedAt`, `originalPriority`, `deliveredPriority`, `syncStartedAt`, `workerDelayMs`, `expedited`) fields to `POST /api/v1/devices/sync`.
- **Automatic 422 Fallback**: If the backend returns HTTP `422 INVALID_INPUT` on an extended sync payload, the client retries once with the plain V2.0.3 payload (omitting `diagnostics`/`wake` keys completely) and caches extended-sync suppression for 6 hours.

### MIUI / HyperOS & Deep-Idle Readiness UI
- **Deep-Idle Readiness Checklist (`C`)**: Added a 7-item checklist in Settings covering Battery Optimization exemption (with direct `ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` intent + fallback), Background Restriction, Data Saver, Notification Permission, Urgent Wake Channel, MIUI/HyperOS Autostart & Battery Saver shortcuts, and Play Services FID readiness.
- **FCM Deprioritization Tracking**: Added rolling 24-hour deprioritization counters and operator warnings on Dashboard and Diagnostics.
