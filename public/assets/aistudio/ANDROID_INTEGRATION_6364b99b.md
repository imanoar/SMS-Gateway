# Android integration

Use [the handoff](ANDROID_HANDOFF.md) for the deployed origin and the exact request and response examples. Use [OpenAPI](openapi.yaml) for the full API schema. Keep device tokens and pending attempt state in Android-protected storage. Avoid logging API bodies because pairing and claim responses contain credentials or SMS content.

## Gateway loop

1. Redeem a pairing code over HTTPS, save the returned device ID and device token, and send the first heartbeat. If the pairing response is lost, generate a new code. The old code is single-use and the backend cannot retrieve its returned token.
2. Heartbeat every 30 seconds. Poll for a job about every 10 seconds. Serialize dispatch work on the device and persist the job ID and attempt ID. An online gateway can simulate with SMS permission unset and no selected SIM. For real jobs, report permission, readiness, a selected SIM slot and locally armed sending.
3. Retry a lost claim with the same device token. The same job and attempt are returned until the lease expires, unless the attempt already entered submitting. Keep persisted submitting attempts even when claim returns null.
4. For real jobs, determine the parts on the selected subscription using Android's SMS segmentation. Send the actual part count and SIM slot to begin. For a simulated job, use the locally estimated part count and send `simSlot: null` when no SIM is selected. Never call telephony for simulation.
5. Require a successful begin response and enforce its `authorizedUntil` timestamp. Use heartbeat `serverTime` to estimate clock offset, account for uncertainty, and fail closed when the deadline cannot be trusted. Recheck real arming, permission, selected SIM, current pause/real-SMS policy and the deadline immediately before calling telephony. The server checks recipient authorization at begin for remote jobs. The heartbeat list represents the permanent Strict Allowlist and can omit a one-time-approved remote recipient.
6. Set a durable marker immediately before invoking `SmsManager`. Serialize attempts to ensure a repeated begin response cannot call it again. After a crash with a possible invocation, report `unknown` and keep any pending broadcast outcomes. A begin retry uses the same attempt ID, part count and SIM slot and never extends the deadline.
7. Persist outbound events with one UUID per observation. Resend the same body and event ID after a lost response. If a request returns 429, respect `Retry-After`. Back off on transport errors and 5xx. Handle 401 by disconnecting and asking the operator to pair again. A 409 is a conflict and should stop that attempt unless it is a locally known obsolete event. Decode the error code for diagnosis.

## Carrier evidence

| Report | Cumulative counts | Backend status |
| --- | --- | --- |
| `simulated` | Use zero for each count in simulation. | `simulated` |
| `sent` | `sentParts` equals the segment count, and `deliveredParts` is still below the segment count. | `sent` |
| `delivered` | `sentParts` and `deliveredParts` both equal the segment count. | `delivered` |
| `failed` | All parts have definitive send failures, with zero successful parts. | `failed` |
| `failed` or `unknown` | Missing, partial, or ambiguous submission evidence. | `unknown` |

Deduplicate callbacks per part and send cumulative counts for the same attempt. `failedParts` counts definite submission failures. Missing or failed delivery receipts should leave a successfully submitted job in `sent`. Supply short machine error codes or null. A delayed callback can settle an unknown attempt while its records are retained and the original token remains active. Delayed sent reports cannot downgrade a delivered job.

If every send-part callback confirms success, report `sent` without waiting for delivery receipts. Only report `delivered` when every delivery receipt positively confirms delivery. A completed simulated job should use zero carrier counts.
