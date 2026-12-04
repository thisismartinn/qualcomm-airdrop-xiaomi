# HyperOS 4 + KernelSU UI AirDrop Bug Report (Xiaomi 17 Ultra / `nezha`)

**Date:** 2026-12-05  
**Release / Build:** `nezha-fb02447-17` (`nezha-airdrop-ksu-v1.0.0.zip` + `razr-airdrop-debug.apk`)  
**Device:** Xiaomi 17 Ultra (`nezha`, SM8850 / WCN7851 `peach_v2`, HyperOS `OS4.0.7.0.XPACNXM`, Android 17 / SDK 37, kernel `6.12.69-android16-6-g43b5ab7e247d-abogki561813157-4k`, KernelSU)  
**Companion Raw Log Bundle:** [`hyperos4_ui_airdrop_logs.txt`](./hyperos4_ui_airdrop_logs.txt)

---

## Executive Summary

Post-boot RAM-only auto-load (`service.sh`), `airdropd`, BLE wake (`AirDropBleWake`), Quick Settings tile, and small-to-medium Share Sheet transfers (e.g., 4 MB photo to iPhone) **all work with 0 TX drops (`35,482 / 35,482` completions, `tx_drop=0`) and 0 kernel errors** while `wlan0` stays connected on 5 GHz (`5260 MHz`).

However, live UI testing uncovered **four concrete userspace / SELinux / UX bugs** on HyperOS 4 (Android 17 / SDK 37) + KernelSU:

1. **Bug 1 (High) — `sepolicy.rule` blocks rootless IPC on Android 17 (`untrusted_app_34`)**
2. **Bug 2 (High) — 19.5 MB Share Sheet send fails due to 120 s timeout / `ShareActivity` lifecycle cancellation + Ch 6 throughput (~96 KB/s)**
3. **Bug 3 (High) — Send to MacBook plays AirDrop sound on MacBook but fails to deliver**
4. **Bug 4 (Medium) — `airdropd` 600 s idle auto-off timer does not reset on active `send` and tears down `awdl0` unexpectedly**

---

## Bug 1 — `sepolicy.rule` Missing `untrusted_app_34` (Android 17) & `ksu` (KernelSU)

### Symptom
Every IPC call from `com.th0rgal.razrairdrop` to `/data/local/tmp/awdl/ipc/` is denied by SELinux (`permissive=0`), forcing the app to fall back to spawning `su` for every status/browse/send operation.

### Evidence (`dmesg` / `logcat`)
```text
avc: denied { write } for comm="DefaultDispatch" name="ipc" dev="dm-62" ino=468344
  scontext=u:r:untrusted_app_34:s0:c27,c257,c512,c768
  tcontext=u:object_r:shell_data_file:s0 tclass=dir permissive=0 app=com.th0rgal.razrairdrop

avc: denied { ioctl } for comm="owly" path="socket:[393208]" dev="sockfs" ino=393208 ioctlcmd=0x8933
  scontext=u:r:ksu:s0 tcontext=u:r:ksu:s0 tclass=unix_dgram_socket permissive=1
```

### Root Cause
In `magisk-module/sepolicy.rule`:
- Rules 1–7 target `{ su magisk shell }` (missing `ksu`).
- Rule 8 targets `untrusted_app`, whereas Android 17 (SDK 37) / HyperOS 4 runs the app in `untrusted_app_34`.

### Recommended Fix
Update `magisk-module/sepolicy.rule`:
- Change `{ su magisk shell }` → `{ su ksu magisk shell }`
- Change `allow untrusted_app shell_data_file ...` → `allow untrusted_app_all shell_data_file ...` (or `{ untrusted_app untrusted_app_34 }`).

---

## Bug 2 — 19.5 MB Share Sheet Send Fails (Timeout / Lifecycle / No Error Logged)

### Symptom
- A 4 MB photo sent via Share Sheet appeared stuck halfway for ~40–45 s and then completed.
- A **19.5 MB** file sent via Share Sheet failed with no error preserved in `airdropd.log` or `state.json` (`"last_error":""`).

### Evidence
- **Driver / radio were 100% healthy throughout:**
  - `awdl_status`: `tx_acc=35482 tx_sub=35482 tx_cmp=35482 tx_drop=0 tx_pend=0 tx_amsdu=0 tx_st=0` (over 20,000 TX packets completed during the 19.5 MB attempt with **0 drops** and 0 `dmesg` errors).
  - `wlan0` stayed connected on `5260 MHz` throughout.
- **Configured defaults in `airdropd`:** `awdl_freq=2437` (Ch 6), `awdl_bw=20`, `awdl_phy=0` (OFDM), `awdl_rate_mbps=54`, `awdl_amsdu=0` → **~96 KB/s** (~205 s for 19.5 MB).
- **`AirDropController.kt:325`:**
  ```kotlin
  val res = runCtl("send $targetArgs -- $quotedFiles", timeoutMs = 120_000L)
  ```
  - 120 s timeout is shorter than the ~205 s needed for 19.5 MB on Ch 6.
- **`logcat` lifecycle:**
  ```text
  03:45:55.573 AirDropBleWake: Apple AirDrop BLE wake advertising started (low-latency/high)
  03:46:04.717 TopActivityMonitor: prev=com.th0rgal.razrairdrop.ShareActivity -> current=com.miui.gallery.MainActivity
  03:46:17.147 AirDropBleWake: Apple AirDrop BLE wake advertising stopped
  ```
  Leaving `ShareActivity` detaches the activity and cancels its coroutine scope; `airdropctl` then deletes `send.out.<pid>` (which was 0 bytes at `03:46:04`) without writing the failure reason to `airdropd.log` or `state.json`.

### Recommended Fixes
1. **Run `sendFiles` in a Foreground Service** (with progress notification) instead of `ShareActivity`'s `lifecycleScope` so switching apps does not cancel in-flight transfers.
2. **Scale `timeoutMs` with file size** (e.g., `max(180_000L, fileSizeBytes / 30_000L * 1000L)` or disable fixed timeout while progress bytes are advancing).
3. **Persist `send.out` tail into `airdropd.log` and `state.json` (`last_error`)** whenever `owly send` exits non-zero, instead of deleting it silently.
4. **Speed:** Offer an optional **Fast 5 GHz mode** (`Ch 149 / 5745 MHz`, `awdl_bw=20`, `awdl_phy=3` VHT, `awdl_mcs=8`, `awdl_nss=2`, `awdl_amsdu=0` → **~394 KB/s**, 4× faster than Ch 6) for large files.

---

## Bug 3 — Send to MacBook Plays AirDrop Sound on MacBook, Then Fails

### Symptom
Attempting to send from Xiaomi 17 Ultra to MacBook triggers the native macOS AirDrop notification sound (confirming BLE wake + AWDL `/Discover` + `/Ask` reached the MacBook), but the transfer does not complete.

### Evidence
- **`standalone.log`:** MacBook peer `e6:70:f7:c8:1d:17` (`fe80::e470:f7ff:fec8:1d17%awdl0`) is continuously visible with strong signal (`-27` to `-31 dBm`).
- **`receive.log`:** MacBook actively connects to `Xiaomi 17 Ultra` on port `8771`:
  ```text
  receiving as "Xiaomi 17 Ultra" (5ab5acf8064c) on [fe80::17:f2ff:fe60:2]:8771, flags 0x89
  seen by [fe80::e470:f7ff:fec8:1d17%33]:61035
  ```
- **`airdropctl status` / `peers.txt`:** Both peers appear with empty names in `peers.txt`:
  ```json
  "peers":[{"mac":"e6:70:f7:c8:1d:17","name":"","rssi":null},{"mac":"fe:e0:ad:16:59:29","name":"","rssi":null}]
  ```
- **Why it failed & what's missing for diagnosis:**
  - Because `airdropctl` deletes `send.out.<pid>` on exit and doesn't log `owly send` stderr/stdout to `airdropd.log`, the exact HTTP/TLS/mDNS response from the MacBook (`/Discover` vs `/Ask` vs `/Upload` 401/403/500 or timeout) is lost.
  - On newer macOS (Sequoia / Tahoe), AirDrop frequently requires either **Everyone** (not Contacts Only) or explicit `/Ask` validation (including valid `SenderRecordData` / `FileIcon` / `Items` plist fields and `Ask` response handling) — hearing the AirDrop sound on macOS confirms `/Ask` was received, meaning the failure occurred right at `/Ask` acceptance or `/Upload`!
  - **Next diagnostic step:** Re-run one manual CLI test against the MacBook (`HOME=/data/local/tmp/awdl /data/adb/modules/razr-airdrop/bin/owly send --iface awdl0 --no-ble --mac e6:70:f7:c8:1d:17 /data/local/tmp/awdl/nezha_gate3_test.bin`) so we capture `owly`'s verbatim stderr/HTTP status code.

---

## Bug 4 — `airdropd` 600 s Auto-Off Timer Does Not Reset on Active `send`

### Symptom
`airdropd` shut down `awdl0` (`set-mode off`) at `03:47:18`, ~1 minute after the 19.5 MB send attempt, because 600 s had elapsed since `03:37:13`.

### Evidence (`airdropd.log`)
```text
2026-12-05 03:34:21 [airdropd] started pid=10349 (auto-off=600s)
2026-12-05 03:37:13 [airdropd] discoverable timer started (timeout=600s)
2026-12-05 03:47:18 [airdropd] auto-off: idle discoverable for 600s (>= 600s); running set-mode off
```

### Recommended Fix
Reset the `airdropd` idle timer whenever `airdropctl send` or `receive` is active (and never run `set-mode off` while an `owly send` or incoming upload is in progress).

---

## Summary of What Worked Cleanly on HyperOS 4 + KernelSU
- Boot-time RAM-only `qca_cld3_peach_v2-awdl.ko` load via `service.sh` (waited 10 s for `sys.boot_completed=1`, `/vendor` & `/boot` untouched).
- `airdropd` startup, Quick Settings tile toggle, and BLE wake advertising (`AirDropBleWake`: `low-latency/high` in `ShareActivity`, `balanced/medium` in background).
- Concurrent 5 GHz `wlan0` (`5260 MHz`) + Ch 6 `awdlmon0` DBS with **35,482 / 35,482 TX completions, 0 TX drops, and 0 kernel errors**.
- 4 MB photo transfer to iPhone via Android Share Sheet completed cleanly.
