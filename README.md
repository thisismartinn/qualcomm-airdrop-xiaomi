# qualcomm-airdrop-xiaomi — `nezha-wonder-exp`

**Native Apple AirDrop via Qualcomm Wondertap (`CONFIG_WONDER_SUPPORT=1` + `CONFIG_DRIVER_PASSTHRU_MODE=1`) on the Xiaomi 17 Ultra (`nezha`, SM8850 / WCN7851 `peach_v2`, HyperOS `OS4.0.7.0.XPACNXM`, kernel `6.12.69`, KernelSU).**

Zero modifications to `/vendor`, `/vendor_dlkm`, or `/boot` — strictly RAM-only `.ko` + boot-loop-guarded KernelSU `post-fs-data.sh` firmware bind-mount.

## Verified Status & Benchmarks
- **Firmware:** OnePlus 15 EU (`CPH2747_17.0.1.203`) `amss20.bin` (`WLAN.GNG.2.0-01536`, `7,475,264` B, Qualcomm common signing key) bind-mounted over `/vendor/firmware_mnt/image/peach/amss20.bin` while keeping `nezha`'s own `bd_p1.elf` and `regdb_xiaomi.bin`. Boots cleanly (`FW:2.0.0.0.32767.29 HW:PEACH_V2`) with 0 ucode/MHI/SSR errors. *(Stock `nezha` `amss20.bin` `WLAN.GNG.2.0-01294.3` lacks Wondertap handlers.)*
- **Throughput (Ch 149 / `5745 MHz`, `bw=80`, `mtu 8192`, `OWLY_VHT80=1 OWLY_AMSDU=1 OWLY_ADDBA=1`, `presence=share`, `mcs=7` verified fastest in MCS 7/8/9 A/B/C testing, 0 drops / 0 SSRs):**
  - **Send → MacBook Pro (64 MiB, VHT80 MCS7 NSS2, 7935 B A-MSDU):** **15.94 MB/s** (`127.6 Mbps`, `4.21 s` pure) — **16× faster** than legacy NDI+monitor.
  - **Send → iPhone 8 (32–64 MiB, VHT80 MCS7 NSS2):** **12.2–13.5 MB/s**.
  - **Receive ← MacBook Pro (102.3 MB):** **52.73 MB/s** (`421.9 Mbps`, `1.94 s` pure) — native Mac-to-Mac AirDrop speed.
  - **Receive ← iPhone 8 (44.0–280.1 MB):** **23–25 MB/s** (`280.1 MB` video in ~11 s, 0 drops / 0 malformed).
- **Coexistence, Auto-Wake & Daily-Driver:**
  - **Inbound BLE AirDrop prompt (`AirDropBleMonitorService`):** hardware-filtered `0x004C/0x05` `PendingIntent` scan (`SCAN_MODE_BALANCED` + `MATCH_MODE_AGGRESSIVE`, hosted in a silent `connectedDevice` foreground service so HyperOS never freezes background delivery) posts a concise `"Enable AirDrop?"` heads-up prompt (`Enable (90 s)` / `Not now`, noting Wi-Fi may pause briefly) when a nearby Apple device opens Share.
  - **Fast Share sheet & zero-copy staging:** progressive `2s → 4s → 6s` discovery, backgrounded `browse` immediately aborted on `send`, zero-copy `/proc/self/fd` direct path resolution (0 ms / 0 MB copied for large local videos), video/photo header thumbnails, ghost `Rescan` button, and **60 s** idle radio release.
  - **Instant notifications & smooth progress:** non-blocking `cmd activity broadcast` in `airdropctl`/`airdropd` (eliminating 8–10 s receive notification lag), exact `00:00` countdown dismissal in `AirDropWakeService`, real `TotalBytes` in `/Upload` for smooth 0% → 100% iOS/macOS progress rings, deterministic mDNS `service_id` (no duplicate Finder/iOS ghost icons), and pure-Rust JP2 outgoing `FileIcon` re-encoding with automatic temp cleanup.
  - **Cross-band DBS, Ch 44 & `wonder_roam`:** 2.4 GHz `wlan0` + 5 GHz Ch 149 `wondertap0` (80 MHz) runs concurrently with 0% loss; `wonder_roam` (`ucfg_wlan_cm_roam_invoke`) attempts passwordless L2 roam to a 2.4 GHz BSSID on dual-band APs and back to 5 GHz on `stop` (falling back cleanly to `wifi_suspend` on 5 GHz-only APs). Settings supports **Ch 149** (default), **Ch 44** (5 GHz EU/JP), and **Ch 6** (2.4 GHz fallback).
  - **Cold-reboot persistence:** `post-fs-data.sh` bind-mounts `amss20.bin` (with `fw_pending`/`fw_skipped` boot-loop guard), `service.sh` clears `fw_pending` and loads `qca_cld3_peach_v2-wonder.ko` in RAM, and `airdropctl` auto-detects `wondertap0` + enables `OWLY_VHT80=1 OWLY_AMSDU=1 OWLY_ADDBA=1`.
  - **UI & file saving:** aligned notification icon (`ic_qs_airdrop.xml`), fixed >21.5 MB progress overflow, accurate Wondertap `discoverable` status, and consistent saving to `Download/AirDrop` (photos & videos routed to `DCIM/AirDrop`).

## Key Patches
- `patches/nezha/wonder/0001-qcacld-3.0-nezha-wonder-probe.patch` — `wonder_probe` (`0`/`1`/`2`), `wonder_freq`, `wonder_bw` (default `80`), `wonder_phy`, `wonder_mcs`, `wonder_nss`, `wonder_cc`, `wonder_mac`, `wonder_roam` (`ucfg_wlan_cm_roam_invoke`), AWDL BSSID `00:25:00:ff:94:73`.
- `patches/nezha/wonder/0002-qcacld-3.0-nezha-wonder-policy-mgr-coex.patch` — `PM_PASSTHRU_MODE` in `policy_mgr` PCL for safe cross-band DBS coexistence.
- `patches/nezha/wonder/0003-qca-wifi-host-cmn-nezha-wonder-tx-meta-from-80211.patch` — direct 802.11 MAC parsing from `AF_PACKET` (`owly`), `peer->bss_peer = 1`, `DP_TX_DESC_FLAG_FAST`, and `raw_mode_war` WEP-bit SWAR for raw A-MSDU QoS Data frames.
- `patches/0017-owly-standalone-amsdu-batch.patch` — opt-in `OWLY_AMSDU=1` (with up-to-8-packet TAP burst coalescing, 7935 B VHT80 floor + `OWLY_AMSDU_MAX` override), `OWLY_ADDBA=1`, and deterministic mDNS `service_id`.
- `patches/0018-owly-upload-total-bytes.patch` — sends actual upload byte count in `/Upload` `TotalBytes` header for smooth 0% → 100% iOS/macOS progress rings.
- `patches/0019-owly-send-jp2-icon.patch` — pure-Rust `openjp2` lossy JP2 re-encoding for outgoing `OWLY_SEND_ICON` thumbnails on Apple receivers.

## CI Artifacts (`nezha-build.yml`)
Each run publishes a draft release (`nezha-wonder-<sha>-<run>`) containing:
- `nezha-airdrop-wonder-<sha>.zip` (flashable KernelSU / Magisk module)
- `airdrop.apk` (companion Android app) + `airdrop-debug.apk`
- `qca_cld3_peach_v2-wonder.ko` (+ ABI & BTF verification JSONs)
- `owly-aarch64-musl` (static ARM64 binary with A-MSDU batching, ADDBA, `TotalBytes`, and JP2 icons)
- `SHA256SUMS`

## Installation Guide (Xiaomi 17 Ultra `nezha`)

> **Safety:** Zero modifications to `/vendor`, `/vendor_dlkm`, or `/boot`. Everything runs strictly in RAM + KernelSU bind-mount with an automatic boot-loop guard (`fw_pending`/`fw_skipped`).

### Prerequisites
- Rooted Xiaomi 17 Ultra (`nezha`, SM8850 / WCN7851 `peach_v2`, HyperOS `OS4.0.7.0.XPACNXM`, kernel `6.12.69`) with **KernelSU** or **Magisk**.
- Latest release assets from **Releases**: `nezha-airdrop-wonder-<sha>.zip` and `airdrop.apk`.
- OnePlus 15 EU (`CPH2747_17.0.1.203`) `amss20.bin` (`7,475,264` B, SHA-256 `7060066b715573d01ae258198105976221c87df07eeccd3c5ddad0c26614c117`) extracted from the official OTA *(not bundled in this repo)*.

### Steps
1. **Flash the module zip** (`nezha-airdrop-wonder-<sha>.zip`) in KernelSU Manager / Magisk Manager. **Do not reboot yet.**
2. **Stage the Wondertap firmware** (via ADB or root shell):
   ```bash
   adb push amss20.bin /data/local/tmp/amss20.bin
   adb shell su -c 'mkdir -p /data/adb/modules/razr-airdrop/firmware/peach && mv /data/local/tmp/amss20.bin /data/adb/modules/razr-airdrop/firmware/peach/amss20.bin && chmod 0644 /data/adb/modules/razr-airdrop/firmware/peach/amss20.bin'
   ```
3. **Install the companion app:**
   ```bash
   adb install -r airdrop.apk
   ```
4. **Reboot.** On boot:
   - `post-fs-data.sh` bind-mounts `amss20.bin` before `cnss2` loads Wi-Fi firmware (if a boot ever fails before `boot_completed`, the next boot automatically skips the overlay).
   - `service.sh` clears `fw_pending`, loads `qca_cld3_peach_v2-wonder.ko` in RAM, and starts `airdropd`.
5. **Verify & use:**
   - Open the **AirDrop** app, grant root permission, and verify **AWDL driver** is green.
   - Set your iPhone / MacBook AirDrop to **"Everyone for 10 Minutes"**, then toggle **Ask** or **Auto-accept** (or share any file/photo via Android's Share sheet → **AirDrop**).
   - Received photos & videos are saved to `DCIM/AirDrop`; other files are saved to `Download/AirDrop`.

### Uninstall / Rollback
Disable or remove the **Native AirDrop** module in KernelSU / Magisk Manager and reboot — stock firmware and driver are restored immediately.

## Credits
Built on `nezha-port` and **[`th0rgal/razr-airdrop`](https://github.com/th0rgal/razr-airdrop)**, **[`t4t5/omdrop-owl`](https://github.com/t4t5/omdrop-owl)**, **[`seemoo-lab/owl`](https://github.com/seemoo-lab/owl)**, and **[`namvunhatle/metroid-airdrop`](https://github.com/namvunhatle/metroid-airdrop)**.

## License
- **App, Magisk/KernelSU module, scripts & docs:** [MIT License](LICENSE)
- **Kernel driver patches (`patches/0001-*`, `patches/0002-*`, `patches/nezha/wonder/*`):** GPL-2.0-only (matching Qualcomm `qcacld-3.0` / Linux kernel)
- **No proprietary firmware blobs** (`amss20.bin`) are distributed in this repository.
