# Motorola SM8750 reference device (`leap_geuw`) Native Apple AirDrop (AWDL / `omdrop`) — Maxwell Specification

## Target Platform
- **Device:** Motorola SM8750 reference device (`leap_geuw`), Snapdragon 8 Elite (SM8750 / `sun`), Qualcomm FastConnect 7900 / WCN7851 (`peach_v2`).
- **Stock WLAN Driver:** `qca_cld3_peach_v2.ko` (`QWLAN_VERSIONSTR "5.2.1.114E"`).
- **Matched Open-Source Tree:** `MotorolaMobilityLLC` tags `MMI-V2VL35.42-*` (Android 15, Linux `6.6.46`, `CLANG_VERSION=r510928`) / `MMI-W1VLS36H.59-*` (Android 16, Linux `6.6.118`) across:
  - `vendor-qcom-opensource-wlan-qcacld-3.0`
  - `vendor-qcom-opensource-wlan-qca-wifi-host-cmn`
  - `vendor-qcom-opensource-wlan-fw-api`
  - `kernel-msm` & `kernel-common`
- **Live RF Oracle & Peer:** `m2air` running Apple Silicon `brcmfmac` AWDL + `omdrop`, connected via USB `adb` to the reference device.

## Safety Invariant (Non-Negotiable)
- NEVER overwrite `/vendor/lib/modules`, `/vendor_dlkm`, or `/boot`.
- Always load experimental `qca_cld3_peach_v2.ko` strictly from `/data/local/tmp/` via `rmmod`/`insmod` so any panic reboots cleanly to stock Wi-Fi.

---

## Gate 0 — Firmware Feasibility (Zero Kernel Build, Fail Fast)
Run `scripts/gate0/device_recon.sh` + `scripts/gate0/nl80211_probe.py` on reference device while `scripts/gate0/m2air_rf_oracle.sh` captures over-the-air 802.11 frames on `m2air`:
1. **0(a) `00:17:f2` Action TX:** Does stock WCN7851 firmware transmit arbitrary `00:17:f2` Vendor-Specific Action frames (AWDL PSF) via `NL80211_CMD_FRAME` on channels 6 (2437), 44 (5220), 149 (5745), verified by real OTA capture on `m2air`?
2. **0(b) Concurrent Secondary vdev:** Can stock firmware create a secondary vdev (`p2p_client`, `p2p_device`, `nan`/NDI, `adhoc`, `monitor`) while `wlan0` STA stays associated?
3. **0(c) Unassociated AWDL Data Path:** Does `NL80211_CMD_FRAME` or `WMI_MGMT_TX_SEND_CMDID` (`tx_params_valid=true, frame_type=DATA`) / `WMI_PEER_TYPE_NAN_DATA` allow unassociated QoS Data (`FC=0x0088`, BSSID `00:25:00:ff:94:73`, LLC/SNAP `aa:aa:03:00:17:f2:08:00`) without a 4-way handshake?
4. **Refutation Criterion (`FALSE_GOAL`):** If stock reference device WCN7851 firmware hard-drops `00:17:f2` Action TX or WMI RAW Data TX (`WMA_TX_SEND_DATA_TYPE`) with no WMI bypass, record a `FALSE_GOAL` dossier with `pcap` + `dmesg` receipts and stop early.

---

## Gate 1 — Out-of-Tree `qca_cld3_peach_v2.ko` Build & Round-Trip
1. Pull stock `qca_cld3_peach_v2.ko` and `/proc/config.gz` from the reference device via `adb`.
2. Audit exact `vermagic`, `srcversion`, ELF modversion CRCs (`repos/OPAirDrop/tools/kernel/module_abi.py`), `CONFIG_CFI_CLANG`, `CONFIG_LTO_CLANG_THIN`, and `ro.build.display.id` to select the exact `MMI-*VL*` tag.
3. Build unmodified baseline `qca_cld3_peach_v2.ko` matching exact `vermagic` and symbol CRCs.
4. Push to `/data/local/tmp/qca_cld3_peach_v2.ko`, verify clean `rmmod` + `insmod` round-trip over `adb`, confirm `wlan0` reconnects and passes traffic cleanly.

---

## Gate 2 — Concurrent `awdl0` / Raw Radiotap Interface & IPv6 `ping6`
### Clean Architecture (Single `.ko` + Open-Source Rust `owly` / `omdrop`)
Instead of porting `mac80211.ko` + `wonder.ko` + proprietary Mosey/LSPosed (`OPAirDrop`), expose a clean concurrent raw 802.11 radiotap netdev directly from `qca_cld3_peach_v2.ko` for `owly-awdl` (`repos/omdrop-owl/crates/owly-radio/src/native.rs`):
1. **NDI Firmware vdev (`WMI_VDEV_TYPE_NDI = 7`):**
   - Created concurrently with `wlan0` STA (with `policy_mgr` STA+NDI/MON concurrency & DBS handling for 2.4G STA + 5G ch 149 AWDL).
   - Self-peer created + HTT peer-map; host-only UP transition (no `WMI_VDEV_UP`, per `wma_utils.c` SM8750 proof).
   - Tuned to social channel 149 (5745 MHz, 20 MHz) or 6/44 (configurable).
2. **Hardware 802.11 ACK via Native RX MAC Filter:**
   - Call `wmi_unified_set_mac_addr_rx_filter()` (`WMI_VDEV_ADD_MAC_ADDR_TO_RX_FILTER_CMDID`, already present in Motorola `5.2.1.114E`) with our AWDL MAC + frequency; handle `WMI_VDEV_ADD_MAC_ADDR_TO_RX_FILTER_STATUS_EVENTID` in `target_if_p2p.c` (`status == 1`).
3. **Raw 802.11 TX Bridge (Monitor Netdev `.ndo_start_xmit`):**
   - Hook `wlan_mon_drv_ops.ndo_start_xmit` on our concurrent monitor netdev (`ARPHRD_IEEE80211_RADIOTAP`).
   - Strip radiotap header; accept `PROBE_REQ`, `ACTION` (including `00:17:f2` PSF/MIF and Block Ack ADDBA Resp), and unassociated AWDL QoS Data (`FC=0x0088`, LLC/SNAP `aa:aa:03:00:17:f2:08:00`).
   - Ordered workqueue submits via `wlan_mgmt_txrx_mgmt_frame_tx()` pinned to the NDI self-peer with `tx_params_valid=true`, `frame_type=WMA_TX_SEND_DATA_TYPE` (for QoS Data), configurable OFDM/HT/VHT rate & retry limit, and optional A-MSDU aggregation.
4. **Concurrent Monitor RX + STA Coexistence:**
   - Preserve `wlan0` STA `HOST_BUF` RXDMA offsets and filters (`dp_mon_filter.c`) while enabling `QDF_MONITOR_FLAG_OTHER_BSS` + `FILTER_MGMT_ACTION | FILTER_MGMT_ACT_NO_ACK` and AWDL Data delivery to the monitor netdev (`PF_PACKET` → `owly-awdl`).
   - Optional throughput upgrade: learn peer MAC → `WMI_PEER_TYPE_NAN_DATA` + `wmi_vdev_param_rx_decap_type = htt_cmn_pkt_type_raw` + ADDBA/REO native RX.
5. **Gate 2 Acceptance Oracle:**
   - `wlan0` STA stays associated and passes ping while `awdl0` is up.
   - Real over-the-air `PSF`/`MIF` exchange with `m2air` verified by `m2air` packet capture and `omdrop peers` / `owly` peer table.
   - Real IPv6 `ping6 fe80::...%awdl0` succeeds bidirectionally between reference device and `m2air`.

---

## Gate 3 — End-to-End AirDrop File Transfer
1. Pair `awdl0` with BLE Continuity `0x05` AirDrop wake beacon (via reference device Bluetooth HCI / `btmgmt` / BlueZ inside NixOS container or Android BLE).
2. Run `omdrop` / `owly` inside the reference device NixOS container.
3. Complete real bidirectional (or reference device ↔ `m2air` / iPhone) AirDrop file transfer with SHA-256 verification.
4. Deliver reproducible patches, build script, and certified verification report.
