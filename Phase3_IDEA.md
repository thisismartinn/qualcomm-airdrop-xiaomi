# Phase 3 Idea — Native HyperOS Xiaomi Share (`IDomesticXOsComm`), Hardware A-MPDU TX (`wonder_ast_override`), & TSF-Synced 5 GHz Coexistence on `nezha`

> **Target device:** Xiaomi 17 Ultra (`nezha`), SM8850, WCN7851 (`peach_v2`), HyperOS 4 (`OS4.0.7.0.XPACNXM+`), kernel `6.12.69-android16-6`.
> **Key reference studied:** [`wxxsfxyzm/MiAirDrop`](https://github.com/wxxsfxyzm/MiAirDrop) (verified on Xiaomi 17 Pro Max `popsicle` & Redmi `myron`, HyperOS `OS4.0.8.0`, kernel `6.12.69` — same SoC, same `peach_v2` WLAN chip, same kernel branch, same HyperOS 4 `com.miui.mishare.connectivity`).
> **Status:** Design blueprint saved for Phase 3 (after Phase 2 `nezha-wonder-perf` baseline/matrix testing completes).

---

## 0. Why Phase 3 Exists

Phase 2 (`nezha-wonder-perf`) optimizes our standalone `owly` + `wondertap0` + companion-app stack (including quick wins already ported from `MiAirDrop`: `Settings.System mishare_switch_status == 2` sync, `awdl0` IPv6 DAD disable, 5 GHz SCC preservation + opt-in `wonder_allow_mcc`, STA powersave restore on stop, and opt-in `dp_rx_buffer_size=4096` INI overlay).

However, `MiAirDrop` revealed **three structural ceilings** that cannot be solved in userspace `owly` alone and warrant a dedicated **Phase 3** architecture:

| Ceiling in Phase 2 (`wondertap0` self-AST + standalone app) | Phase 3 Solution (`MiAirDrop` architecture + our BLE UX) | Expected Gain |
| --- | --- | --- |
| **TX stalls around ~18 MB/s** while RX hits 64+ MB/s: raw unicast TX uses the vdev's *self* AST entry → firmware sends **1 MPDU at a time** (no hardware A-MPDU / no Block-Ack session). | Register remote Apple peers via `SET_STATION_INFO` (HT/VHT/HE caps) + **`wonder_ast_override`** (`dp_be_tx.c: dp_tx_passthru_peer_ast`) to route unicast data frames through `peer->ast_idx` / `peer->ast_hash`. | Unlocks hardware A-MPDU + Block-Ack TX (and faster RX TCP ACKs) — breaking the ~18 MB/s ceiling. |
| **Separate companion app** required alongside Xiaomi Share; Android Direct Share only covers outgoing taps. | Expose **`com.domestic.xoscomm.IDomesticXOsComm/default`** Binder HAL (`xos_bridge` + `wonder.ko`) so **stock HyperOS 4 Xiaomi Share ("Share with Apple devices")** works natively for both send and receive. | 100% native HyperOS Share Sheet, Control Center tile, gallery/file manager integration, and native progress UI. |
| **5 GHz MCC (different 5 GHz channel)** relies on uncoordinated firmware MCC or turns Wi-Fi off when STA isn't on Ch 149–161 (SCC). | **`wonder_allow_mcc=1`** + MLO link avoidance + **`GET_MAC_TSF`-synced Wonder channel hopping** (`hopping.c`) + optional LSPosed `CoexModule` masking 5 GHz → 2412 MHz in `WifiConflictManager`. | 5 GHz Wi-Fi stays connected on *any* channel during AirDrop idle & transfer without disconnects. |

---

## 1. Track A — Hardware A-MPDU TX Breakthrough (`wonder_ast_override` + Peer Registration)

### Root Cause Confirmed
In `qca-wifi-host-cmn/dp/wifi3.0/be/dp_be_tx.c`:
- Without remote peer registration, all raw passthrough frames injected on `wondertap0` resolve to `vdev->bss_ast_idx` (the local self peer).
- WCN7851 firmware transmits self-AST raw frames as single MPDUs without Block-Ack aggregation, capping TX around ~18 MB/s even at VHT80 MCS 7–9 NSS 2.

### Phase 3 Implementation Plan
1. **Remote peer registration in WLAN driver (`wma_wonder_station.c`, `wma_wonder_passthru_peer.c`, `wma_wonder_peer_caps.c`):**
   - Handle Wonder vendor command `SET_STATION_INFO` (`NEW` / `UPDATE` / `DEL`, up to 7 active peers) populated from the peer's AWDL HT Capabilities TLV (`type=7`) and IEEE 802.11 Container TLV (`type=17`: HT/VHT/HE IEs).
   - Map `vdev->opmode == wlan_op_mode_passthrough` in `dp_tx_get_vdev_bank_config()` (`index_lookup_enable = 1`, `HAL_TX_ADDR_INDEX_SEARCH`).
2. **Remote peer AST override (`dp_tx_passthru_peer_ast` in `dp_be_tx.c`):**
   - For unicast 802.11 Data frames (`(wh[0] & 0x0c) == 0x08 && !(wh[4] & 1)`), look up `dp_peer_find_hash_find(soc, wh + 4, 0, vdev->vdev_id, DP_MOD_ID_TX)`.
   - When found (and not self), override `*ast_idx = peer->ast_idx; *ast_hash = peer->ast_hash;` behind runtime toggle `/sys/module/qca_cld3_peach_v2/parameters/wonder_ast_override` (default `Y`) with counter `wonder_ast_overrides`.
3. **Per-peer dynamic A-MSDU ceiling + `dp_rx_buffer_size=4096`:**
   - Parse peer's VHT Max MPDU (`3895`, `7991`, `11454` B) or HT Max A-MSDU (`3839` / `7935` B) rather than hardcoding a single A-MSDU limit.
   - Keep `dp_rx_buffer_size=4096` in the `WCNSS_qcom_cfg.ini` overlay so 3895 B Mac A-MSDUs always fit in a single RX buffer (plus A-MSDU remainder reconstruction fallback in userspace if ever split).
4. **Keep fixed VHT MCS 9 (not `wonder_rate_adaptation=Y`) as default:**
   - Both our Phase 2 analysis and `MiAirDrop`'s live benchmarks indicate firmware rate adaptation on passthrough wasn't faster at close range; keep `wonder_rate_adaptation` as an opt-in research switch.

---

## 2. Track B — Native HyperOS 4 Xiaomi Share (`IDomesticXOsComm` + `wonder.ko`)

### Architecture Discovered in HyperOS 4
HyperOS 4 (`com.miui.mishare.connectivity`) already ships Xiaomi's complete "Share with Apple devices" UI, BLE wake, and `com.xiaomi.sharop.service.AirDropService` from the Xiaomi 18 series. It expects a single native Binder service:
- **Service instance:** `com.domestic.xoscomm.IDomesticXOsComm/default`
- **3 Binder transactions:**
  - `1`: `start(IBinder clientToken, int channel)` (`6` or `149`, with `AIBinder_linkToDeath` auto-cleanup on client crash)
  - `2`: `stop()`
  - `3`: `status()` → string (`"STOPPED"` or `"RUNNING channel=... peers=... evloop=up"`)

### Phase 3 Components
1. **Kernel consumer (`wonder.ko`):**
   - Port AOSP `drivers/android/wonder/` (adapted for GKI `6.12.69`, as in `MiAirDrop/kernel/wonder/`), creating the `wonder` wiphy + `wonder0` monitor interface, exposing `/proc/sys/net/wonder/wonder_enable` and Wonder nl80211 vendor commands (`SET_FREQUENCY`, `SET_BSSID_FILTER`, `SET_FIXED_TX_RATE`, `SET_TX_RATE_MASK`, `SET_FEATURE`, `SET_STATION_INFO`, `GET_MAC_TSF`, `SET_CHANNEL_SCHEDULE`).
   - Built with `nezha`'s exact stock BTF + `vendor.symvers` ABI check (`scripts/build/build_nezha.sh`), RAM-only `insmod`, zero `/vendor` modifications.
2. **Native Binder bridge (`xos_bridge`) supervised by `init` (`injectrc`):**
   - Implements `IDomesticXOsComm/default` over `libbinder_ndk` (`xos.rc` injected via `injectrc`, minimal `sepolicy.rule`).
   - Drives the AWDL engine (`xos0` TAP + `wonder0` raw `AF_PACKET` with `PACKET_IGNORE_OUTGOING`, `SO_RCVBUFFORCE=1 MiB`, `accept_dad=0`/`dad_transmits=0`, mDNS bridge, and **1.5 s mDNS goodbye + action-frame withdrawal on stop** so macOS clears stale records immediately).
3. **Optional LSPosed `CoexModule` for `com.miui.mishare.connectivity`:**
   - `ReceiveWindow`: hooks `MiShareService` / `AirDropService` so `Settings.System mishare_switch_status == 2` (Control Center / Settings "Everyone for 10 min") drives `AIRDROP_FORCE_START_RECEIVE` / `AIRDROP_FORCE_STOP_RECEIVE` without needing the "Share with Apple devices" page open, **and** renews the 12-hex `AirDropConfig.setServiceId(...)` on screen-on so macOS never backs off rediscovery.
   - `CoexModule` (`StaInfoResolver`): masks 5 GHz STA frequency → `2412` inside `WifiConflictManager`'s snapshot only, preventing Xiaomi Share from force-disconnecting 5 GHz Wi-Fi when our driver handles MCC.

---

## 3. Track C — Rock-Solid 5 GHz Wi-Fi Coexistence & Preinit Firmware Selection

1. **Kernel coexistence (`wlan_hdd_wondertap.c`):**
   - `wonder_allow_mcc=1` module param (default on in Phase 3) allowing MCC when `wlan0` is on a different 5 GHz channel.
   - `hdd_wondertap_avoid_mlo_mcc()`: when Wi-Fi 7 MLO STA is active, temporarily force traffic onto the non-conflicting MLO link (e.g., 2.4 GHz or 6 GHz link) and restore all MLO links cleanly on deinit.
   - Disable off-channel TDLS (`DISABLE_ACTIVE_CHANSWITCH`) during active sessions and restore on deinit (alongside STA powersave restore already landed in Phase 2).
2. **TSF-synced firmware channel hopping (`hopping.c`):**
   - Query `wlan0` frequency every 1 s; only activate `WONDER_FEATURE_CHANNEL_HOPPING` when STA is on a conflicting 5/6 GHz channel outside the AWDL 80 MHz block (`5735–5815 MHz`).
   - Idle slot mask: `0x0707` (slots `0–2` & `8–10`, matching macOS) unioned with peer overlap slots, aligned to firmware `GET_MAC_TSF` via `SET_CHANNEL_SCHEDULE`.
   - Active transfer / no-peer / periodic 6 s discovery: dynamically expand mask to `0xffff` (all 16 slots) so full transfer throughput is preserved while Wi-Fi STA stays alive during idle.
3. **Firmware selection & boot-loop safety (`fw_select` via KernelSU module preinit):**
   - Evaluate **Samsung Galaxy S26 Ultra `amss20.bin` (`71fc5c2e...48860`) + Xiaomi 18 Pro Max `regdb_xiaomi.bin` (`f3806be1...e80bb`)** vs our current OP15 `amss20.bin` (`7060066b...c117`) for full Wonder passthrough (`SET_STATION_INFO` + `SET_CHANNEL_SCHEDULE` + MCC stability).
   - Use KernelSU **preinit** (`ksud >= 32693`) writing `/sys/module/firmware_class/parameters/path` with `pending`/`skipped` boot-failure rollback so stock firmware is always restored automatically if a boot fails — zero bind-mount timing races.

---

## 4. Track D — Unique Fusion: Close-Distance Share-Sheet-Only BLE Trigger on Top of Native Xiaomi Share

`MiAirDrop` still relies on either manually toggling Xiaomi Share "Everyone" or stock Xiaomi Share's wide-range BLE wakeup. Our Phase 2 UX gives us a unique advantage to fuse directly onto Phase 3:

- Keep our **`AppleContinuityAirDrop` + `AirDropBleScanner`** two-stage engine:
  - Stage 1: hardware-filtered `SCAN_MODE_BALANCED` on Apple `0x004C / 0x05 / 0x12`.
  - Stage 2: 1.6 s `SCAN_MODE_LOW_LATENCY` burst checking **strict `0x05` TLV**, **non-zero Share Sheet contact hashes**, **≥ 2 packets**, **median RSSI ≥ calibrated close threshold** (with Live Calibration UI), **unlocked screen**, **proximity/pocket guard**, **5-min per-sender snooze**, and **auto-dismiss** when the sender closes their Share Sheet.
- **Native Action Backend:** Instead of launching `owly` standalone, confirming the close-distance prompt (or ultra-close `≥ -48 dBm` auto-trigger) simply arms **native Xiaomi Share AirDrop receiving** (`settings put system mishare_switch_status 2` or `AIRDROP_FORCE_START_RECEIVE`, with automatic disarm when the transfer finishes or timer expires).
- Result: **Stock HyperOS 4 native UI + 50–80+ MB/s A-MPDU TX + 5 GHz Wi-Fi stays connected + zero false-positive close-distance BLE wakeup**.

---

## 5. Readiness Gates Before Starting Phase 3 Code (Verified on `nezha` `OS4.0.9.0.XPACNXM`)

Collected read-only via `./scripts/nezha/recon_native_share.sh` during Phase 2 validation (`2026-12-16`):

| Gate | Command / Check | Verified `nezha` Status (`OS4.0.9.0.XPACNXM`, `6.12.69`) |
| --- | --- | --- |
| **P3-1 (Stock Xiaomi Share)** | `dumpsys package com.miui.mishare.connectivity` | **PASS** — `5.5.1_20261126_2148` (`versionCode=50501`) present, declares `com.xiaomi.sharop.AirDropShareTrampolineActivity` and uses `Settings.System mishare_switch_status` (`0`/`1`/`2`). *(Note: HyperOS Gallery uses a custom share sheet that does not display standard `ShortcutManager` Direct Share rows, making native `IDomesticXOsComm` integration even higher value.)* |
| **P3-2 (XOS Slot Free)** | `service check com.domestic.xoscomm.IDomesticXOsComm/default` | **PASS** — `not found` (no stock conflict). |
| **P3-3 (KernelSU Preinit)** | `/data/adb/ksu/bin/ksud -V` | **PASS** — `ksud 3.3.0-131-g8cd02474 (uapi: 6)` supports module preinit. |
| **P3-4 (Stock `mac80211.ko`)** | `lsmod` + `/vendor_dlkm/lib/modules/` | **PASS** — `mac80211.ko` (`1.74 MB`) already loaded in stock kernel; no conflicting `wonder.ko` or `mosey`. |
| **P3-5 (Phase 2 Baseline to Beat)** | `bench_tx_matrix.sh` + `rx_buf_4096` | Locked in **14.98 MB/s TX** (`tap_batch=16`) and **30.59 MB/s RX** (`dp_rx_buffer_size=4096`, +58.8%). OP15 FW rejected 5 GHz MCC (`5180 + 5745 MHz`), confirming Phase 3 needs `wonder.ko` + TSF `hopping.c` + S26 Ultra `amss20.bin` / Xiaomi 18 Pro Max `regdb_xiaomi.bin` (user-supplied locally, never committed to git). |
| **P3-6 (Stock ABI Match)** | `scripts/nezha/check_vs_stock.sh` | Must pass `0` CRC mismatches for both `qca_cld3_peach_v2.ko` (Wonder provider) and `wonder.ko` (Wonder consumer) against `nezha` `6.12.69-android16-6`. |

---

## 6. Phase 3A Hardware Validation Results on OnePlus 15 `amss20.bin` (`b4cb77e`, `2026-12-16`)

Implemented in [`patches/nezha/wonder/0005-qcacld-3.0-nezha-wonder-peer-ast-ampdu.patch`](patches/nezha/wonder/0005-qcacld-3.0-nezha-wonder-peer-ast-ampdu.patch) on `nezha-wonder-exp` and validated on real `nezha` (`OS4.0.9.0.XPACNXM`, OP15 `WLAN.GNG.2.0-01536` `amss20.bin` + `Data20.msc` + `dp_rx_buffer_size=4096`):

- **Kernel plumbing (`0005`) — PASS (0 WLAN asserts, 0 `Invalid state shift`):**
  - `dp_rx_null_q_handle_invalid_peer_id_exception()` passthru bypass restored full bidirectional RX while a remote peer is registered (`ping6` 5/5 0% loss; 64 MiB RX `rx_malformed=0`, `dropped=0`).
  - Live `wonder_peer` `clear`/`del` safely deauthorizes (`OL_TXRX_PEER_STATE_DISC`) and defers `WMI_PEER_DELETE` to `wonder_probe=0` (`wondertap_deinit`), avoiding OP15 FW's live peer-delete assert (`line#3348`), while `dp_peer_delete_wifi3()` sets `DP_PEER_STATE_LOGICAL_DELETE` cleanly.
- **OP15 `amss20.bin` (`01536`) is Wonder Gen-1 — `peer_ast` regressed vs self-AST:**
  - `baseline` (self-AST, `mcs=7`) = **9.88 MB/s** vs `peer_ast_mcs7` = **5.74 MB/s** (`-41.9%`), `peer_ast_mcs9` = **5.33 MB/s** (`-46.1%`), `peer_ast_mcs9_sgi` = **3.67 MB/s**, `peer_ast_ra` (`mcs=255`) = **FAIL** (3× timeout + teardown FW assert).
  - `Data20.msc` binary inspection confirmed OP15 `01536` has only 5 basic passthru strings and lacks both Wonder Gen-2 services (`wmi_service 496 = passthru_ch_hopping`, `wmi_service 506 = passthru_rate_adapt`). Remote peer AST ignores `WMI_VDEV_PARAM_FIXED_RATE` and incurs +48.5% `tx_unicast` retransmissions.
  - **Decision:** Keep `wonder_peer_sync` **off by default** on OP15 FW; preserve `0005` opt-in plumbing for future **Wonder Gen-2 firmware** (Samsung S26 Ultra / Xiaomi 18 Pro Max `amss20.bin`).
- **Matched OP15 `fw_fullset` (`phy_ucode20.elf` + `aux_ucode20.elf`) A/B — Neutral:**
  - Booted cleanly (`0` WLAN FW errors); `baseline` **9.99 MB/s** (`+1.1%`), `peer_ast_mcs7` **5.61 MB/s** (`-2.3%`) — confirms the `peer_ast` limit is in MAC firmware (`amss20.bin`), not PHY/AUX microcode.
- **BLE AirDrop `v3` (`0x05 0x12`, `version=0x03`) + Cooldown — 100% PASS (backported to `nezha-wonder-perf`):**
  - Live Calibration, Stage-2 confirmation (`median=-26 dBm pkts=50`), exact **45.36 s** cooldown (`0` repeated scans, `0` `isScanningTooFrequently` errors), and clean auto-dismiss on Share Sheet close all verified on hardware.

---

## 7. Phase 3A Hardware Validation Results on S26 Ultra Wonder Gen-2 FW (`3bcdcd3`, `2026-12-16`)

Validated on real `nezha` (`OS4.0.9.0.XPACNXM`) with Samsung Galaxy S26 Ultra `amss20.bin` (`WLAN.GNG.2.0.c1-00044`, `71fc5c2e…48860`) + Xiaomi 18 Pro Max (`madrid`) `regdb_xiaomi.bin` (`f3806be1…e80bb`) + `dp_rx_buffer_size=4096`:

- **`0006` Wonder Gen-2 REO `MSDU_BUF` RX fix (`patches/nezha/wonder/0006-qcacld-3.0-nezha-wonder-gen2-reo-msdu-buf.patch`) — PASS (0 SSR):**
  - S26U Wonder Gen-2 delivers raw passthru RX frames on the REO exception ring as `HAL_RX_REO_MSDU_BUF_ADDR_TYPE` (`buf_type=0`, `peer_meta=0x40000000`) rather than OP15 Gen-1's `MSDU_LINK` (`buf_type=1`).
  - Claiming owned `HAL_RX_REO_MSDU_BUF_ADDR_TYPE` frames in `dp_rx_err_process()` before `dp_rx_err_exception()` eliminated the packet-21 `QDF_RX_REG_PKT_ROUTE_ERR` (reason 25) recovery completely (`0` `dp_rx_err_exception`, `0` SSR, `0` `rx_malformed`, `ping6` 5/5 0% loss).
- **Phone → Mac TX (`64 MiB × 3`) — New Record: `57.45 MB/s` avg (`60.62` peak; `60.84` SGI), `0` SSR:**
  - `baseline` (self-AST, `mcs=7`): `15.20 MB/s` avg (`15.55` median).
  - `peer_ast_mcs7` (`ast=13`, `mcs=7`): `33.33 MB/s` avg (`47.09` peak, **2.19×**).
  - **`peer_ast_mcs9` (`ast=13`, `mcs=9`, `gi=0`): `57.45 MB/s` avg (`60.62, 55.01, 56.73 MB/s`, **3.78×** vs S26U baseline / **5.8×** vs OP15 — 64 MiB in 1.10 s, 0 SSR).**
  - `peer_ast_mcs9_sgi` (`mcs=9`, `gi=1`): `42.84 MB/s` avg (`60.84` peak, higher variance).
  - `peer_ast_ra` (`mcs=255`): stalled mid-upload (`0` SSR even on teardown) — do not enable.
- **Mac → Phone RX (`64 MiB × 3`) — New Record: `39.55 MB/s` payload / `42.38 MB/s` wire peak (`25.52 MB/s` avg), `0` malformed:**
  - Unregistered S26U baseline (`wonder_peer` empty): `3.27 MB/s` avg (`1.00×` seg/frame).
  - Registered **`peer_ast_mcs9`** (`wonder_peer` active, `override=1`, `mcs=9`): **`25.52 MB/s` avg (`39.55` payload / `42.38` wire peak, `1.93×` A-MSDU aggregation, **7.8×–12.1×** vs unregistered S26U)**.
- **Live teardown & normal Wi-Fi:** `wonder_peer clear` → re-`add` → `airdropctl stop` passed with `0` FW asserts, `0` `Invalid state shift`, and normal `wlan0` 0% ping loss.
- **Profile-aware auto-defaults wired into `airdropctl` + `airdropd`:**
  - `fw_active == s26u` → automatically enables `wonder_peer_sync=1` (1 s sync + immediate `wonder_peer add` in `cmd_send`), `wonder_ast_override=1`, `wonder_mcs=9`, `wonder_gi=0`.
  - `fw_active == op15` → automatically keeps `wonder_peer_sync=0`, `wonder_ast_override=0`, `wonder_mcs=7`, `wonder_gi=0`.
  - Explicit `/data/adb/razr-airdrop/*` override files always take precedence.

---

## 8. Phase 3B Stage 1 Hardware Validation (`2840eff`, `2026-12-16`)

Validated on `nezha` (`OS4.0.9.0.XPACNXM`, `fw_active=s26u`, zero manual knob files for Test A; `wonder_allow_mcc=1` for Test B):

- **Test A — Zero-Knob S26U Auto-Defaults (2.4 GHz DBS Control): PASS (Production-Ready)**
  - `airdropctl` + `airdropd` auto-configured `mcs=9`, `gi=0`, `ast_override=Y`, and auto-registered the discovered MacBook Pro (`7e:27:f7:52:c9:e9`) in `< 1 s` with zero manual files.
  - Zero-knob Mac → Phone 64 MiB RX (`×2`): **`23.39 MB/s` avg payload** (`25.24 MB/s` wire), `0 rx_malformed`, `0 dropped`, `0 SSR`.
  - Cold ephemeral send (`airdropctl send`): pre-registered `wonder_peer` automatically, delivered at **`37.14 MB/s` pure TX** (`1,807 ms`), clean teardown (`0` FW asserts / `0` SSR).
- **Test B — Opt-In 5 GHz MCC Coexistence (`5180 MHz` `wlan0` + `5745 MHz` `wondertap0`, `0007`):**
  - `WONDER_MCC: bypassing policy_mgr_allow_concurrency for freq=5745 bw=2` succeeded cleanly with **`0` FW asserts / `0` WLAN SSR**.
  - Hardware ran single-MAC MCC (`WCNSS_qcom_cfg.ini` has `enable_sbs=0`).
  - **`wlan0` stayed 100% connected across all phases: `246/246` gateway pings (0.0% loss)** (`20/20` idle, `149/149` during TX, `77/77` during RX; regular ~2–70 ms MCC sawtooth).
  - **5 GHz MCC RX (`×3`):** **`26.50 MB/s` avg payload** (`33.12 MB/s` payload / `35.89 MB/s` wire peak), `0 rx_malformed`, `0 SSR`.
  - **5 GHz MCC TX (`×3`):** **`10.98 MB/s` avg**, **`25.62 MB/s` peak** (`4.44, 2.87, 25.62 MB/s`, `0 SSR`) — phase-dependent because uncoordinated firmware MCC dwell drifts against AWDL Ch 149 windows.
  - **Decision:** Keep `wonder_allow_mcc` **opt-in** (default off) when promoting to `nezha-wonder-perf`; evaluate `enable_sbs=1` INI A/B or Stage 2 TSF channel-hopping (`WT_CMD_SCHEDULE`, `wmi_service 496`) next on `nezha-wonder-exp` before making 5 GHz MCC default.
- **Reboot Fix:** Hardened `airdropd`, `service.sh`, and `airdropctl` (`read_pid`) to verify `/proc/<pid>/cmdline` and clean stale runtime PID files on boot so a recycled PID cannot silently block `airdropd` startup.

---

## 9. Phase 3B INI A/B (`7dc88b3`) & Stage 2 TSF Channel Hopping (`0008` + `0022`)

- **SBS / MCC-Adaptive INI A/B (`7dc88b3` on `nezha` `5180 MHz` + `5745 MHz`):**
  - `enable_sbs=1`: WCN7851 FW/BDF reports `hw_mode_id 5, supported_modes_bitmap 0x0` — **no 5G-Low + 5G-High SBS mode** is available in hardware/BDF, and enabling it degraded AWDL MCC stability.
  - `gEnableMCCAdaptiveScheduler=1`: boosted 5 GHz MCC TX median from `4.44` → **`26.90 MB/s`** (`2.67, 26.90, 27.37 MB/s`, `97/97` 0% `wlan0` loss, `0` SSR), but Run 1 still stalled (`2.67 MB/s`) because autonomous MCC drifts out of phase with AWDL Ch 149 windows.
  - Reboot PID fix (`d5af60a`) verified cleanly across both reboots (`daemon_running: true` immediately on boot).
- **Stage 2 Implementation & Hardware Validation (`8053411`, `2026-12-16` on `nezha` `5180 MHz` + `5745 MHz`):**
  - **Kernel [`0008-qcacld-3.0-nezha-wonder-ch-hopping.patch`](patches/nezha/wonder/0008-qcacld-3.0-nezha-wonder-ch-hopping.patch):** observes `WMI_SERVICE_AVAILABLE` word 7 (`WONDER_CAPS: word7=0x24010000 svc496(ch_hop)=1 svc506(ra_ampdu)=1`), exposes `wonder_tsf` (`WT_CMD_TSF` `0x31005` / `WT_EVENT_TSF` `0x31002`), and `wonder_schedule` (`WT_CMD_SCHEDULE` `0x5042`, 222/222 `last_rc=0`, **0 FW asserts / 0 SSR**).
  - **5 GHz MCC TX (`64 MiB ×3`):** **`11.00, 36.10, 37.18 MB/s`** (**`28.09` mean / `36.10` median / `37.18` peak**) — **2.6× mean / 8.1× median** vs Stage 1 MCC (`10.98 / 4.44 MB/s`), cold Run-1 stall eliminated.
  - **5 GHz MCC RX (`64 MiB ×3`):** **`17.95, 19.69, 42.80 MB/s`** (**`42.80` payload / `45.57` wire peak** — new all-time RX record on `nezha`, `0 rx_malformed`, `0 SSR`).
  - **Idle `awdl0` `ping6`:** `5/5` (0% loss, `33.6–118.2 ms` vs `428 ms` in Stage 1); 2.4 GHz DBS control stayed `hop_sta=off` (`0` schedules); teardown recovered `wlan0` to `6.16 ms` (`5/5` 0% loss).
  - **Everyday Coexistence Tuning & Hardware Validation (`830ca7c`, `2026-12-16` — ALL PASS, zero manual knobs):**
    - Tuned active transfer & periodic discovery masks to symmetric **`0x7f7f`** (`14/16` AWDL = 87.5%, slots 7 & 15 reserved for `wlan0` every `524 ms`; override via `$CFG_DIR/wonder_hop_tx_mask`), widened idle discovery `6 s → 15 s`, and promoted 5 GHz MCC + TSF hopping to **default-on for `fw_active == s26u`**.
    - **Verified `5180 MHz` + `5745 MHz` (`64 MiB ×3`):** TX **`30.77` avg / `42.05` peak MB/s** (`50/50` 0% `wlan0` loss, `508.5 ms` max RTT — **4.4× lower** than `0xffff`), RX **`32.15` avg / `39.48` peak payload MB/s** (`478.6 ms` max RTT — **5.0× lower**), idle `wlan0` `20/20` (0%, `440.1 ms` max — **2.8× lower**), **0 FW asserts / 0 SSR**.
    - Fast outbound discovery (`0024`: `250 ms` `peers.txt`, parallel `/Discover`, `OWLY_BROWSE_GRACE_MS=700`), fast inbound BLE (`569 ms` `early=true` Stage-2 + screen-off pause + HyperOS `ACTION_SCREEN_ON` unlock re-check), `OWLY_MODEL_NAME` (`0023` = `Xiaomi 17 Ultra by Leica`), and Xiaomi 17 Ultra circular hero badge.
    - **Busy-room 7-slot `wonder_peer` overflow & 300 MB video fix:** `airdropd` now skips background `wonder_peer` sync during ephemeral sends (`ephemeral_radio`/`send.active`), ranks `peers.jsonl` by strongest RSSI (`>= -72 dBm`), and caps background sync at 4/7 slots (reserving 3 firmware slots for outgoing sends); `0025-owly-store-compressed-media.patch` automatically uses `Compression::none()` for pre-compressed media (`.mp4/.mov/.heic/.jpg/...`) to eliminate deflate CPU overhead on both sender and iPhone receiver.
