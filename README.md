# qualcomm-airdrop-xiaomi — `nezha-wonder-exp`

**High-speed native Apple AirDrop via Qualcomm Wondertap (`WMI_VDEV_TYPE_WIFI_PASSTHRU` / `wondertap0`) on the rooted Xiaomi 17 Ultra (`nezha`) — up to 52.7 MB/s receive & 15.9 MB/s send, strictly RAM-only `.ko` + boot-loop-guarded firmware bind-mount, zero `/boot`, `/vendor`, or `/vendor_dlkm` modifications.**

---

## Supported Device & Stack

| Field | Value |
|---|---|
| **Device** | Xiaomi 17 Ultra (`nezha`, model `25128PNA1C`) |
| **SoC / Wi-Fi** | Qualcomm SM8850 (`canoe`) / WCN7851 (`peach_v2`, `qcacld-3.0` `5.2.1.146N`) |
| **OS / Kernel** | HyperOS `OS4.0.7.0.XPACNXM` (Android 17, kernel `6.12.69-android16-6-g43b5ab7e247d-abogki561813157-4k`) |
| **Firmware** | OnePlus 15 EU (`CPH2747_17.0.1.203`) `amss20.bin` (`WLAN.GNG.2.0-01536`, `7,475,264` B, Qualcomm common key) bind-mounted in RAM; stock `nezha` `bd_p1.elf` & `regdb_xiaomi.bin` untouched |
| **Root** | KernelSU / Magisk (RAM-only `.ko` + `post-fs-data.sh` bind-mount with `fw_pending`/`fw_skipped` boot-loop guard) |
| **Status** | Phase 1 complete — cold-reboot & daily-driver verified against iPhone & MacBook Pro |

---

## Benchmarks (Ch 149 / 5745 MHz, VHT80, `mcs=7`, `mtu 8192`)

Measured with `OWLY_VHT80=1 OWLY_AMSDU=1 OWLY_ADDBA=1`, `presence=share`, `0` drops, `0` SSRs:

| Direction | Peer & Payload | Throughput | Notes |
|---|---|---:|---|
| **Receive ← Mac** | MacBook Pro (`102.3 MB`) | **52.73 MB/s** (`421.9 Mbps`) | `1.94 s` pure; native Mac-to-Mac speed |
| **Receive ← iPhone** | iPhone 8 (`44–280.1 MB`) | **23–25 MB/s** | `280.1 MB` MP4 in ~11 s, `0` malformed |
| **Send → Mac** | MacBook Pro (`64 MiB`) | **15.94 MB/s** (`127.6 Mbps`) | `4.21 s` pure, VHT80 MCS7 NSS2, 7935 B A-MSDU (**16×** vs NDI) |
| **Send → iPhone** | iPhone 8 (`32–64 MiB`) | **12.2–13.5 MB/s** | `mcs=7` verified fastest in MCS 7/8/9 A/B/C testing |

---

## Verified Capabilities

- **Background BLE Auto-Wake (`AirDropBleMonitorService`):** Hardware-filtered Apple Continuity (`0x004C` type `0x05`) `PendingIntent` scan (`SCAN_MODE_BALANCED` + `MATCH_MODE_AGGRESSIVE`, hosted in a silent `connectedDevice` foreground service so HyperOS never freezes delivery) posts an `"Enable AirDrop?"` heads-up prompt (`Enable (90 s)` / `Not now`) when a nearby Apple device opens Share.
- **Fast Share Sheet & Zero-Copy Staging:** Progressive `2 s → 4 s → 6 s` discovery, immediate `browse` abort on `send`, zero-copy `/proc/self/fd` path resolution (0 ms / 0 MB copied for local videos), video/photo header thumbnails, and 60 s idle radio release.
- **Native UX Polish:** Non-blocking `cmd activity broadcast` notifications (eliminating 8–10 s receive lag), real `TotalBytes` in `/Upload` for smooth 0% → 100% iOS/macOS progress rings, pure-Rust JP2 outgoing `FileIcon` re-encoding (post-Accept banner thumbnail), deterministic mDNS `service_id`, and automatic routing of photos/videos to `DCIM/AirDrop` and other files to `Download/AirDrop`.
- **Cross-Band DBS & Channels:** Concurrent 2.4 GHz `wlan0` + 5 GHz Ch 149 `wondertap0` (80 MHz) with 0% loss; `wonder_roam` (`ucfg_wlan_cm_roam_invoke`) attempts passwordless L2 roam to 2.4 GHz on dual-band APs and back on `stop` (cleanly falling back to `wifi_suspend` on 5 GHz-only APs). Supports **Ch 149** (default), **Ch 44** (5 GHz EU/JP), and **Ch 6** (2.4 GHz).
- **Hardened IPC & Boot Safety:** `airdropd` verifies IPC file owner UID (`0` or `com.th0rgal.razrairdrop`), rejects symlinks/shell metacharacters, and prunes stale IPC files; `AirDropBroadcastReceiver` is gated by signature-level `com.th0rgal.razrairdrop.permission.INTERNAL`. Every `.ko` build verifies `0` modversion CRC mismatches and BTF struct layouts against stock.

---

## Architecture

```
┌──────────────────────────────────────────────────────────────────────────────┐
│  Android App       : BLE Continuity wake · QS Tile · Share Sheet · Alerts    │
│                      (signature-gated BroadcastReceiver, zero-copy staging)  │
├──────────────────────────────────────────────────────────────────────────────┤
│  owly + airdropd   : AWDL TAP (awdl0) · mDNS · HTTPS/TLS :8771 · UID IPC     │
│                      OWLY_VHT80 / AMSDU (7935 B) / ADDBA · TotalBytes · JP2  │
├──────────────────────────────────────────────────────────────────────────────┤
│  qcacld-3.0 (.ko)  : WMI_VDEV_TYPE_WIFI_PASSTHRU (wondertap0)                │
│                      DP_TX_DESC_FLAG_FAST + raw_mode_war · PM_PASSTHRU_MODE  │
│                      wonder_roam (ucfg_wlan_cm_roam_invoke)                  │
├──────────────────────────────────────────────────────────────────────────────┤
│  WCN7851 Firmware  : RAM bind-mounted amss20.bin (WLAN.GNG.2.0-01536)        │
│                      Stock nezha bd_p1.elf & regdb_xiaomi.bin untouched      │
└──────────────────────────────────────────────────────────────────────────────┘
```

### Technical Patch Breakdown

**Kernel Driver (`patches/nezha/wonder/`):**
- [`0001-qcacld-3.0-nezha-wonder-probe.patch`](patches/nezha/wonder/0001-qcacld-3.0-nezha-wonder-probe.patch) — Exposes `wonder_probe` (`0`/`1`/`2`), `wonder_freq`, `wonder_bw` (default `80`), `wonder_phy`, `wonder_mcs`, `wonder_nss`, `wonder_cc`, `wonder_mac`, `wonder_roam` (`ucfg_wlan_cm_roam_invoke`), and AWDL BSSID `00:25:00:ff:94:73`.
- [`0002-qcacld-3.0-nezha-wonder-policy-mgr-coex.patch`](patches/nezha/wonder/0002-qcacld-3.0-nezha-wonder-policy-mgr-coex.patch) — Registers `PM_PASSTHRU_MODE` in `policy_mgr` PCL for safe cross-band DBS coexistence with `wlan0`.
- [`0003-qca-wifi-host-cmn-nezha-wonder-tx-meta-from-80211.patch`](patches/nezha/wonder/0003-qca-wifi-host-cmn-nezha-wonder-tx-meta-from-80211.patch) — Parses 802.11 MAC headers directly from `AF_PACKET` (`owly`), sets `peer->bss_peer = 1`, enables `DP_TX_DESC_FLAG_FAST`, and applies `raw_mode_war` WEP-bit SWAR for raw A-MSDU QoS Data frames.

**Userspace `owly` (`patches/0017`–`0019`):**
- [`0017-owly-standalone-amsdu-batch.patch`](patches/0017-owly-standalone-amsdu-batch.patch) — Opt-in `OWLY_AMSDU=1` (up-to-8-packet TAP burst coalescing, 7935 B VHT80 floor + `OWLY_AMSDU_MAX` override), `OWLY_ADDBA=1`, and deterministic mDNS `service_id`.
- [`0018-owly-upload-total-bytes.patch`](patches/0018-owly-upload-total-bytes.patch) — Sends actual upload byte count in `/Upload` `TotalBytes` header for accurate 0% → 100% progress rings on iOS/macOS.
- [`0019-owly-send-jp2-icon.patch`](patches/0019-owly-send-jp2-icon.patch) — Pure-Rust `openjp2` lossy JPEG 2000 re-encoding of outgoing `OWLY_SEND_ICON` thumbnails for Apple `sharingd`.

---

## Install

> [!NOTE]
> `qca_cld3_peach_v2-wonder.ko` is built against kernel `6.12.69-android16-6` (`OS4.0.7.0.XPACNXM`) and will refuse to load if an OTA changes the kernel ABI. Rebuild after any HyperOS kernel update.

### Prerequisites
- Rooted Xiaomi 17 Ultra (`nezha`) with **KernelSU** or **Magisk**.
- Latest `nezha-wonder-*` assets from [Releases](../../releases): `nezha-airdrop-wonder-<sha>.zip` and `airdrop.apk` (verify `SHA256SUMS`).
- OnePlus 15 EU (`CPH2747_17.0.1.203`) `amss20.bin` (`7,475,264` B, SHA-256 `7060066b715573d01ae258198105976221c87df07eeccd3c5ddad0c26614c117`) extracted from the official OTA *(not distributed in this repository)*.

### Steps
1. **Flash** `nezha-airdrop-wonder-<sha>.zip` in KernelSU / Magisk Manager. **Do not reboot yet.**
2. **Stage `amss20.bin`** for the RAM bind-mount:
   ```sh
   adb push amss20.bin /data/local/tmp/amss20.bin
   adb shell su -c 'mkdir -p /data/adb/modules/razr-airdrop/firmware/peach && mv /data/local/tmp/amss20.bin /data/adb/modules/razr-airdrop/firmware/peach/amss20.bin && chmod 0644 /data/adb/modules/razr-airdrop/firmware/peach/amss20.bin'
   ```
3. **Install** the companion app:
   ```sh
   adb install -r airdrop.apk
   ```
4. **Reboot.** `post-fs-data.sh` bind-mounts `amss20.bin` before `cnss2` loads Wi-Fi firmware (with automatic boot-loop skip if `boot_completed` is ever missed), and `service.sh` loads `qca_cld3_peach_v2-wonder.ko` in RAM and starts `airdropd`.
5. **Use:** Open **AirDrop**, grant root + Bluetooth/Nearby Devices + Notifications, set your iPhone/MacBook AirDrop to **"Everyone for 10 Minutes"**, and toggle **Ask** / **Auto-accept** (or share via Android's Share Sheet → **AirDrop**).

*(Optional CLI via root):*
```sh
airdropctl status
airdropctl everyone 10
airdropctl browse 6
airdropctl send --to "iPhone" /sdcard/DCIM/Camera/photo.jpg
```

### Uninstall / Rollback
Disable or remove **Native AirDrop** in KernelSU / Magisk Manager and reboot — stock firmware and driver are restored immediately.

---

## Build from Source & CI

GitHub Actions (`.github/workflows/nezha-build.yml`) builds and publishes draft releases (`nezha-wonder-<sha>-<run>`) containing `nezha-airdrop-wonder-<sha>.zip`, `airdrop.apk`, `qca_cld3_peach_v2-wonder.ko`, `owly-aarch64-musl`, ABI/BTF JSONs, and `SHA256SUMS`.

```sh
# 1. Build 6.12.69 reference kernel + Wondertap qca_cld3_peach_v2-wonder.ko
STAGES="fetch kernel wonder" scripts/build/build_nezha.sh

# 2. Verify 0 modversion CRC mismatches against stock module
scripts/nezha/check_vs_stock.sh out/qca_cld3_peach_v2-wonder.abi.json

# 3. Build static owly, companion APK, and KernelSU module zip
scripts/build/build_owly.sh
scripts/build/build_android_apk.sh
scripts/build/package_magisk_module.sh
```

---

## Known Limitations

- **Firmware requirement:** Stock `nezha` `amss20.bin` (`WLAN.GNG.2.0-01294.3`) lacks Wondertap WMI handlers and asserts on `WMI_VDEV_TYPE_WIFI_PASSTHRU`; the OnePlus 15 `amss20.bin` bind-mount is required.
- **Pre-Accept thumbnails on Apple receivers:** Modern iOS/macOS `sharingd` suppresses pre-Accept image previews for unverified non-Contact senders (without an Apple-signed PKCS#7 `SenderRecordData`); outgoing JP2 thumbnails still render on the post-Accept `"Received"` banner.
- **5 GHz-only Wi-Fi APs & SoftAP:** Single-band 5 GHz APs briefly pause `wlan0` during 5 GHz AWDL sessions (dual-band APs use `wonder_roam` for concurrent 2.4 GHz DBS); simultaneous Wi-Fi Hotspot (SoftAP) is not supported.

---

## Credits & License

Built on `nezha-port` and standing on the shoulders of:
- **[`th0rgal/razr-airdrop`](https://github.com/th0rgal/razr-airdrop)** — Qualcomm `qcacld-3.0` RAM-only AWDL architecture, companion app, `airdropd`/`airdropctl`, and module framework.
- **[`t4t5/omdrop-owl`](https://github.com/t4t5/omdrop-owl)** — Rust AWDL & AirDrop protocol stack (`owly`, MIT).
- **[`seemoo-lab/owl`](https://github.com/seemoo-lab/owl)** & **[Open Wireless Link](https://owlink.org/)** — foundational AWDL specification.
- **[`namvunhatle/metroid-airdrop`](https://github.com/namvunhatle/metroid-airdrop)** — A-MSDU/TX tuning, Ch 149 stability, and Mac discovery fixes.
- **[`DarkXonline/qualcomm-airdrop`](https://github.com/DarkXonline/qualcomm-airdrop)** — Xiaomi/HyperOS refinements.

**License:**
- **App, Magisk/KernelSU module, scripts & docs:** [MIT License](LICENSE)
- **Kernel driver patches (`patches/0001-*`, `patches/0002-*`, `patches/nezha/wonder/*`):** **GPL-2.0-only** (matching Qualcomm `qcacld-3.0` / Linux kernel)
- **No proprietary firmware blobs** (`amss20.bin`) are distributed in this repository. Apple, AirDrop, and AWDL are trademarks of Apple Inc.
