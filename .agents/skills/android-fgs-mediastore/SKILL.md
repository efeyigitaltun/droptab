---
name: android-fgs-mediastore
description: Enforces Android 10-16 (API 29-36) Scoped Storage, MediaStore IS_PENDING crash reconciliation, Foreground Service timeouts, Share Sheet URI lifetimes, and offline Billing rules. Use when writing Android platform, service, storage, or billing code.
---

# Android FGS, MediaStore & Play Compliance Rules

## 1. SDK & Storage Boundaries
- Target `minSdk = 29`, `targetSdk = 36`.
- NEVER request `MANAGE_EXTERNAL_STORAGE`.
- Use Android Photo Picker or Storage Access Framework (SAF) for selecting files to send from the phone. Expose ONLY user-selected files to the PC; never create endpoints that list the entire Gallery or Downloads directory.
- Save incoming files via `MediaStore` into `Download/<AppName>` or appropriate media collections.

## 2. MediaStore IS_PENDING & Crash Reconciliation
- Create incoming `MediaStore` entries with `IS_PENDING = 1` and record the URI in local persistence before writing bytes.
- Set `IS_PENDING = 0` ONLY after the stream finishes, flushes, closes, and passes integrity checks; then remove the URI from the pending registry.
- On transfer error, disk-full (`IOException`), or user cancel, abort the stream and delete the pending URI immediately via `contentResolver.delete()`.
- On app startup, reconcile local pending records and query app-owned `IS_PENDING = 1` entries in `MediaStore` to clean up orphaned partial transfers after a crash or force-stop.
- NEVER delete any record whose `IS_PENDING` value is `0`.

## 3. Foreground Service & Locks
- Start the Foreground Service only on explicit user action. Notification must display connection status/device, active transfer progress, and a working "Stop" action.
- In `onTimeout()`, immediately stop accepting new connections, cancel active transfer coroutines, shut down Ktor with a short grace period (1-2 seconds), and call `stopSelf()`. Do not block `stopSelf()` on slow file cleanup; defer remaining cleanup to startup reconciliation.
- Do NOT add `WakeLock` or `WifiLock` preemptively. Only add them if real-device screen-off tests demonstrate OS throttling. If used, hold them strictly during active transfers with an explicit timeout and release in `finally` blocks across all exit paths.

## 4. Network, Share Sheet & Offline Billing
- Discover usable local IPv4 addresses dynamically from active network interfaces; never hardcode interface names like `wlan0` or `ap0`.
- Handle local network permission denial gracefully (API 37 `ACCESS_LOCAL_NETWORK` readiness).
- For Share Sheet intents, forward URIs with `ClipData` and `FLAG_GRANT_READ_URI_PERMISSION`. Do not assume persistable permissions and do not copy large shared files into app cache; prompt re-selection if a `SecurityException` occurs.
- For Google Play Billing, never treat a network error as "no entitlement". Keep the last verified Pro state offline, refresh on successful query, and process verified refunds/revocations.
