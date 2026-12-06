# qualcomm-airdrop-xiaomi (`nezha`)

**Native bidirectional Apple AirDrop (AWDL) for the rooted Xiaomi 17 Ultra (`nezha`) — stock Wi-Fi firmware, zero `/boot`, `/vendor`, or `/vendor_dlkm` modifications, SELinux Enforcing, regular Wi-Fi stays connected.**

---

## Supported Device

| Field | Value |
|---|---|
| **Device** | Xiaomi 17 Ultra (`nezha`, model `25128PNA1C`) |
| **SoC / Wi-Fi** | Qualcomm SM8850 (`canoe`) / WCN7851 (`peach_v2`, stock `qcacld-3.0` `5.2.1.146N`) |
| **OS / Kernel** | HyperOS `OS4.0.7.0.XPACNXM` (Android 17, kernel `6.12.69-android16-6-g43b5ab7e247d-abogki561813157-4k`) |
| **Root** | KernelSU (RAM-only `.ko` loaded from `/data/adb/modules/razr-airdrop`; a reboot always restores stock Wi-Fi) |
| **Status** | ✅ Daily-driver verified against iPhone & MacBook Pro |

---

## Verified Capabilities

- **Bidirectional AirDrop (iPhone & Mac):**
  - **Phone → iPhone:** ~950 KB/s on 5 GHz Ch 149 (`awdl_phy=3`, VHT MCS 7 2×2, `bw=20`, `awdl_amsdu=2`, `awdl_tx_window=4`), `0` TX drops, `0` retries, `0` SSR.
  - **Phone → MacBook Pro:** Full discovery and transfer (`0` drops).
  - **iPhone / Mac → Phone:** Single and multi-file transfers (including wrapped directory bundles), decoded JPEG 2000 offer thumbnails, real-time receive progress, and automatic routing of photos/videos into `/sdcard/DCIM/AirDrop` (Gallery) and other files into `/sdcard/Download/AirDrop`.
- **Android Companion App & Quick Settings Tile:**
  - BLE Continuity (`0x004C` type `0x05`) wake, **Everyone for 10 minutes** auto-off timer, Android Share Sheet target, and live transfer notifications.
- **Strictly RAM-only & ABI-verified:**
  - Every build checks `modversions` CRCs (`0` mismatches) and kernel struct layouts against the stock `qca_cld3_peach_v2.ko` before loading. `/vendor`, `/vendor_dlkm`, and `/boot` are never touched.

---

## Architecture

```
┌────────────────────────────────────────────────────────────────────────────┐
│  Android App      : BLE Continuity wake · QS Tile · Share Sheet · Alerts   │
├────────────────────────────────────────────────────────────────────────────┤
│  owly + airdropd  : AWDL TAP (awdl0) · mDNS · HTTPS/TLS :8771 · routing    │
├────────────────────────────────────────────────────────────────────────────┤
│  qcacld-3.0 (.ko) : awdlndi0 + awdlmon0 · raw 00:17:f2 / QoS Data TX       │
│                     + WMI HW RX MAC filter (ACK) + A-MSDU / TX window      │
├────────────────────────────────────────────────────────────────────────────┤
│  Stock WCN7851 FW : Unmodified; wlan0 DBS stays connected                  │
└────────────────────────────────────────────────────────────────────────────┘
```

### Key Patches
- [`patches/nezha/`](patches/nezha/) — SM8850 / `nezha` `qcacld-3.0` (`5.2.1.146N`) + `qca-wifi-host-cmn` patches: concurrent NDI + monitor vdevs, raw AWDL TX bypass, HW ACK RX filter, `atomic_t awdl_fw_inflight` TX window + auto-gated A-MSDU (`0009`), and TX heartbeat diagnostics.
- [`patches/0003`–`0016`](patches/) — `omdrop-owl` (`owly`) static `aarch64-musl` build, Android standalone mode, periodic mDNS re-announce, two-stream HT/VHT advertisement, JPEG 2000 thumbnails, stable Ch 149 schedule & Mac discovery fixes, and multi-file `/Ask` bundle handling.

---

## Install

1. Download the latest `nezha` KernelSU module zip (`razr-airdrop-magisk-*.zip`) and companion APK (`razr-airdrop.apk`) from [Releases](../../releases) (verify `SHA256SUMS`).
2. Flash the zip in **KernelSU** and reboot.
3. Install `razr-airdrop.apk`, grant root + Nearby Devices / Bluetooth / Notifications permissions, and add the **AirDrop** Quick Settings tile.
4. *(Optional CLI via root)*:
   ```sh
   airdropctl status
   airdropctl everyone 10
   airdropctl browse 8
   airdropctl send --to "iPhone" /sdcard/DCIM/Camera/photo.jpg
   ```

> [!NOTE]
> The kernel module (`qca_cld3_peach_v2-awdl.ko`) is compiled against `6.12.69-android16-6` / `OS4.0.7.0.XPACNXM` and will refuse to load if a system OTA changes the kernel ABI. Rebuild after any HyperOS kernel update.

---

## Build from Source

```sh
# 1. Build 6.12.69 reference kernel + nezha qca_cld3_peach_v2-awdl.ko
scripts/build/build_nezha.sh

# 2. Verify 0 modversion CRC mismatches against stock module
scripts/nezha/check_vs_stock.sh out/qca_cld3_peach_v2-awdl.abi.json

# 3. Build static owly binaries, Android APK, and KernelSU module zip
scripts/build/build_owly.sh
scripts/build/build_android_apk.sh
scripts/build/package_magisk_module.sh
```

See [`docs/NEZHA.md`](docs/NEZHA.md) and [`docs/NEZHA-CHECKS.md`](docs/NEZHA-CHECKS.md) for device bring-up notes, Gate 0–3 verification receipts, and BTF struct-offset checks.

---

## Known Limitations & Experiments

- **Send throughput (~1 MB/s):** Outgoing frames currently traverse the WMI management TX path (no firmware Block-Ack / A-MPDU).
- **Wondertap (archived in `nezha-wonder-exp`):** Tested on `OS4.0.7.0.XPACNXM`; Xiaomi's stock WCN7851 firmware asserts inside `amss.bin` (`WMI_VDEV_START_REQUEST_CMDID`) on `WMI_VDEV_TYPE_WIFI_PASSTHRU` (device mode 17), so Wondertap is not usable on this stock firmware.
- **No simultaneous Wi-Fi Hotspot (SoftAP):** WCN7851's policy manager cannot run SoftAP concurrently with the AWDL monitor vdev.

---

## Credits & License

This port stands on the shoulders of several open-source projects and researchers:

- **[`th0rgal/razr-airdrop`](https://github.com/th0rgal/razr-airdrop)** (and the `qualcomm-airdrop` project) — original Qualcomm `qcacld-3.0` RAM-only AWDL driver architecture, companion Android app, daemon (`airdropd`/`airdropctl`), and Magisk/KernelSU module.
- **[`t4t5/omdrop-owl`](https://github.com/t4t5/omdrop-owl)** — Rust AWDL & AirDrop protocol implementation (`owly`, MIT).
- **[`seemoo-lab/owl`](https://github.com/seemoo-lab/owl)** & **[Open Wireless Link](https://owlink.org/)** (SEEMOO, TU Darmstadt) — foundational AWDL reverse-engineering and open specification.
- **[`namvunhatle/metroid-airdrop`](https://github.com/namvunhatle/metroid-airdrop)** — `atomic_t awdl_fw_inflight` TX window & auto-gated A-MSDU tuning, stable Ch 149 schedule, and Mac discovery fixes.
- **[`DarkXonline/qualcomm-airdrop`](https://github.com/DarkXonline/qualcomm-airdrop)** — Xiaomi/HyperOS refinements and bidirectional Apple Live Photo ↔ Xiaomi Motion Photo support.
- Kernel patches modify Qualcomm `qcacld-3.0` / `qca-wifi-host-cmn` (GPL-2.0 / ISC dual-licensed open-source WLAN driver).

**License:** Original scripts, KernelSU/Magisk module, and Android app code are **MIT**; kernel patches are **GPL-2.0** matching the driver files they modify. Apple, AirDrop, and AWDL are trademarks of Apple Inc. Independent interoperability project, unaffiliated with Apple, Qualcomm, or Xiaomi.
