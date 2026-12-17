# qualcomm-airdrop-xiaomi — Xiaomi 17 Ultra (`nezha`)

**High-speed native Apple AirDrop via Qualcomm Wondertap Gen-2 (`WMI_VDEV_TYPE_WIFI_PASSTHRU` / `wondertap0`) on the rooted Xiaomi 17 Ultra (`nezha`) — up to 57.5 MB/s send & 52.7 MB/s receive, 5 GHz Wi-Fi MCC coexistence (`0x7f7f` TSF hopping), and opt-in Native HyperOS Xiaomi Share Dual Mode in 1 zip + 1 unified APK. Strictly RAM-only `.ko` + boot-loop-guarded firmware bind-mount, zero `/boot`, `/vendor`, or `/vendor_dlkm` modifications.**

---

## Supported Device & Stack

| Field | Value |
|---|---|
| **Device** | Xiaomi 17 Ultra (`nezha`, model `25128PNA1C`) |
| **SoC / Wi-Fi** | Qualcomm SM8850 (`canoe`) / WCN7851 (`peach_v2`, `qcacld-3.0` `5.2.1.146N`) |
| **OS / Kernel** | HyperOS 4 (Android 16 / SDK 36, kernel `6.12.69-android16-6-g43b5ab7e247d-abogki561813157-4k`) |
| **Firmware** | Samsung Galaxy S26 Ultra WCN7851 Wonder Gen-2 bundle (`amss20.bin`, `phy_ucode20.elf`, `aux_ucode20.elf`, `Data20.msc`) bind-mounted in RAM; stock `nezha` `bd_p1.elf` & `regdb_xiaomi.bin` untouched *(OnePlus 15 `amss20.bin` also supported)* |
| **Root / Hooks** | KernelSU / Magisk (RAM-only `.ko` + `post-fs-data.sh` bind-mount with `fw_pending`/`fw_skipped` boot-loop guard); optional LSPosed / Vector for Native HyperOS Xiaomi Share 5 GHz Coex |
| **Status** | **`nezha-wonder`** (default branch) — Phase 3D security-hardened Unified Dual Mode daily driver |

---

## Hardware-Verified Benchmarks (Ch 149 / 5745 MHz, VHT80)

Measured on `nezha` with `0` WLAN SSR / firmware asserts:

| Mode & Direction | Peer & Payload | Throughput | Notes |
|---|---|---:|---|
| **Companion TX → Mac (`awdl0`)** | MacBook Pro (`128 MiB`) | **57.5 MB/s** (`460 Mbps`) | S26U Wonder Gen-2 + HW peer-AST A-MPDU |
| **Companion RX ← Mac (`awdl0`)** | MacBook Pro (`102.3 MB`) | **52.7 MB/s** (`422 Mbps`) | Native Mac-to-Mac speed |
| **Native Gallery TX → Mac (`xos0`)** | MacBook Pro (`27.6 MB` MP4) | **25.1 MB/s** (`201 Mbps`) | `1.10 s`, per-route `congctl bbr` + `mtu lock 1450` (global `cubic` untouched) |
| **5 GHz MCC Background RX (`xos0`)** | MacBook Pro (`64 MiB`, `5180 + 5745 MHz`) | **12.2 MB/s avg / 38.8 MB/s peak** | `0%` `wlan0` ping loss (`177/177`) with `0x7f7f` TSF hopping |

---

## Key Capabilities

- **5 GHz Wi-Fi MCC Coexistence (`0x7f7f` TSF Hopping):** Hardware-synchronized AWDL/STA channel-hopping keeps 5 GHz `wlan0` online during AWDL transfers with `0%` packet loss and immediate TSF re-sync on `clock_steps`.
- **Opt-In Native HyperOS Xiaomi Share (Dual Mode):** Disabled by default on fresh install; toggle on/off anytime with zero reboot under **Settings → Xiaomi Share Integration**. Publishes `IDomesticXOsComm/default` (`xos_bridge`), bridges AWDL Service Response ↔ mDNS (`xos0`), exposes `/proc/sys/net/wonder/wonder_enable=1`, and integrates live-aware LSPosed 5 GHz Coex hooks directly inside `airdrop.apk` (no separate Xposed APK).
- **Per-Route BBR & Fast Ramp:** Locks `fe80::/64` on `awdl0`/`xos0` (table 250) to `mtu lock 1450 congctl bbr initcwnd 32` while leaving global `tcp_congestion_control=cubic` untouched for `wlan0` and cellular.
- **Fast Companion UX:** Proximity-filtered Apple Continuity BLE auto-wake (`AirDropBleMonitorService`), zero-copy `/proc/self/fd` staging, zero-deflate media uploads, RSSI-ranked `wonder_peer` slot allocation, Android Direct Share shortcuts, JP2 outgoing thumbnails, and automatic routing of photos/videos to `DCIM/AirDrop` and other files to `Download/AirDrop`.
- **Hardened Security Model:**
  - App IPC (`@argv` newline-delimited, zero `sh -c`), `state.json`, `peers.jsonl`, `peer_names.tsv`, `received.tsv`, and offer thumbnails live strictly inside `/data/user/0/com.th0rgal.razrairdrop/no_backup/awdl` (`0700`/`0600`, app UID & SELinux MCS context) — **zero** `untrusted_app_all shell_data_file` SELinux rules and **zero** `shell` network capabilities.
  - `xos_bridge` enforces `AIBinder_getCallingUid()` (root / `AID_SYSTEM` / `com.miui.mishare.connectivity` only) and session-owner checks on `stop()`.
  - `airdropctl` confines `set-config` and `send` paths via `realpath` to user storage / app private cache.
  - `AirDropBroadcastReceiver` is gated by signature-level `com.th0rgal.razrairdrop.permission.INTERNAL`; all services and BLE receivers are `exported="false"`.

---

## Architecture

```
┌──────────────────────────────────────────────────────────────────────────────┐
│  Unified airdrop.apk : Companion UI · BLE Wake · Share Sheet · Direct Share  │
│                        + Integrated live-aware LSPosed Coex (mishare)        │
├──────────────────────────────────────────────────────────────────────────────┤
│  airdropd + xos_bridge: Private app_data_file @argv IPC (0700/0600)          │
│                         IDomesticXOsComm/default Binder HAL (UID-checked)    │
├──────────────────────────────────────────────────────────────────────────────┤
│  owly (Rust)         : AWDL TAP (awdl0 / xos0) · mDNS Bridge · HTTPS :8771   │
│                        VHT80 · A-MSDU (7935 B) · ADDBA · 0x7f7f TSF Hopping  │
├──────────────────────────────────────────────────────────────────────────────┤
│  qcacld-3.0 (.ko)    : WMI_VDEV_TYPE_WIFI_PASSTHRU (wondertap0)              │
│                        HW Peer-AST A-MPDU · PM_PASSTHRU_MODE · wonder_enable │
├──────────────────────────────────────────────────────────────────────────────┤
│  WCN7851 Firmware    : RAM bind-mounted Wonder Gen-2 bundle                  │
│                        Stock nezha bd_p1.elf & regdb_xiaomi.bin untouched    │
└──────────────────────────────────────────────────────────────────────────────┘
```

---

## Install

> [!NOTE]
> `qca_cld3_peach_v2-wonder.ko` is built against kernel `6.12.69-android16-6` and verifies `0` modversion CRC mismatches + BTF struct layouts against stock. Rebuild after any HyperOS kernel update.

### Prerequisites
- Rooted Xiaomi 17 Ultra (`nezha`) with **KernelSU** or **Magisk**.
- Latest `nezha-wonder-*` release assets from [Releases](../../releases): `nezha-airdrop-wonder-<sha>.zip` and `airdrop.apk` (verify `SHA256SUMS`).
- WCN7851 Wonder Gen-2 firmware blobs (`amss20.bin`, `phy_ucode20.elf`, `aux_ucode20.elf`, `Data20.msc`) staged in `/data/adb/modules/razr-airdrop/firmware/peach/` *(not distributed in this repository; automatically preserved across module upgrades)*.

### Steps
1. **Flash** `nezha-airdrop-wonder-<sha>.zip` in KernelSU / Magisk Manager (re-flashing preserves existing `firmware/peach/` blobs automatically).
2. **Install** the unified app:
   ```sh
   adb install -r airdrop.apk
   ```
3. **Reboot.** `post-fs-data.sh` bind-mounts the firmware in RAM with automatic boot-loop protection, and `service.sh` loads `qca_cld3_peach_v2-wonder.ko` in RAM and starts `airdropd`.
4. *(Optional — Native HyperOS Xiaomi Share Dual Mode)* In LSPosed / Vector, enable **AirDrop** with scope `com.miui.mishare.connectivity`, then toggle **Native HyperOS Xiaomi Share (Dual Mode)** ON under **AirDrop → Settings → Xiaomi Share Integration** (zero reboot required).

### Uninstall / Rollback
Disable or remove **Native AirDrop** in KernelSU / Magisk Manager and reboot — stock firmware and driver are restored immediately.

---

## Build from Source & CI

GitHub Actions ([`.github/workflows/nezha-build.yml`](.github/workflows/nezha-build.yml)) builds and publishes draft releases (`nezha-wonder-<sha>-<run>`) containing `nezha-airdrop-wonder-<sha>.zip`, `airdrop.apk`, `qca_cld3_peach_v2-wonder.ko`, `owly-aarch64-musl`, `xos_bridge-aarch64-android`, ABI/BTF JSONs, and `SHA256SUMS`.

*(Optional persistent APK signing for seamless in-place `adb install -r` upgrades across CI builds)*: set repository secrets `ANDROID_KEYSTORE_B64` (base64-encoded `.jks`/`.keystore`), `ANDROID_KEYSTORE_PASSWORD`, `ANDROID_KEY_ALIAS`, and `ANDROID_KEY_PASSWORD`.

```sh
# 1. Build 6.12.69 reference kernel + Wondertap qca_cld3_peach_v2-wonder.ko
STAGES="fetch kernel wonder" scripts/build/build_nezha.sh

# 2. Verify 0 modversion CRC mismatches against stock module
scripts/nezha/check_vs_stock.sh out/qca_cld3_peach_v2-wonder.abi.json

# 3. Build static owly, xos_bridge, unified APK, and KernelSU module zip
scripts/build/build_owly.sh
scripts/build/build_xos_bridge.sh
scripts/build/build_android_apk.sh
scripts/build/package_magisk_module.sh
```

---

## Credits & License

Standing on the shoulders of:
- **[`th0rgal/razr-airdrop`](https://github.com/th0rgal/razr-airdrop)** — Qualcomm `qcacld-3.0` RAM-only AWDL architecture, companion app, `airdropd`/`airdropctl`, and module framework.
- **[`t4t5/omdrop-owl`](https://github.com/t4t5/omdrop-owl)** — Rust AWDL & AirDrop protocol stack (`owly`, MIT).
- **[`wxxsfxyzm/MiAirDrop`](https://github.com/wxxsfxyzm/MiAirDrop)** — HyperOS 4 Xiaomi Share `IDomesticXOsComm` & LSPosed 5 GHz Coex / ReceiveWindow architecture.
- **[`seemoo-lab/owl`](https://github.com/seemoo-lab/owl)** & **[Open Wireless Link](https://owlink.org/)** — foundational AWDL specification.
- **[`namvunhatle/metroid-airdrop`](https://github.com/namvunhatle/metroid-airdrop)** — A-MSDU/TX tuning, Ch 149 stability, and Mac discovery fixes.
- **[`DarkXonline/qualcomm-airdrop`](https://github.com/DarkXonline/qualcomm-airdrop)** — Xiaomi/HyperOS refinements.

**License:**
- **App, Magisk/KernelSU module, `xos_bridge`, scripts & docs:** [MIT License](LICENSE) (LSPosed Coex classes in `com.th0rgal.razrairdrop.coex` are GPL-3.0-or-later)
- **Kernel driver patches (`patches/0001-*`, `patches/0002-*`, `patches/nezha/wonder/*`):** **GPL-2.0-only** (matching Qualcomm `qcacld-3.0` / Linux kernel)
- **No proprietary firmware blobs** are distributed in this repository. Apple, AirDrop, and AWDL are trademarks of Apple Inc.
