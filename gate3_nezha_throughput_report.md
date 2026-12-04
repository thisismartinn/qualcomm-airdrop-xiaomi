# Gate 3 — Native Apple AirDrop & Throughput Tuning Report (Xiaomi 17 Ultra / `nezha`)

**Date:** 2026-12-05  
**Release / Build:** `nezha-b36ebd3-13` (CI run `47394784007`)  
**Branch:** `nezha-port` (`thisismartinn/qualcomm-airdrop-xiaomi`)  
**Safety Invariant:** `/vendor`, `/vendor_dlkm`, and `/boot` untouched; all modules and tools loaded strictly in RAM from `/data/local/tmp/awdl/`.

---

## 1. Environment

- **Device:** Xiaomi 17 Ultra (`nezha`, `25128PNA1C`, SM8850 / `canoe`, WCN7851 / `peach_v2`)
- **OS / Kernel:** HyperOS `OS4.0.7.0.XPACNXM`, `6.12.69-android16-6-g43b5ab7e247d-abogki561813157-4k` (KernelSU)
- **Artifacts (`nezha-b36ebd3-13`):**
  - `qca_cld3_peach_v2-awdl.ko` (`sha256: 18aaf847dd8067cf1fccf37d592b0ce119cb3126c97998ad0a857a09c13707f0`)
  - `owly-aarch64-musl` (`sha256: 0af2252198b5f1f0a6047ea134e6d19bb043c2b2f399ba92104bd721b74e9a99`)
- **Peer Device:** Apple iPhone 8 (`public.jpeg` / AirDrop over AWDL TLS port `8770`)

---

## 2. Gate 3 Functional Verification (End-to-End Bidirectional AirDrop)

| Direction | Payload | Size | SHA-256 | Result | Concurrent 5 GHz `wlan0` Ping |
|---|---|---:|---|---|---|
| **Discovery (`browse --no-ble`)** | mDNS / HTTPS `/Discover` over `awdl0` | — | — | **PASS** (resolved iPhone peer on `[fe80::...]:8770`) | 5/5 (0% loss) |
| **Phone → iPhone (`send`)** | `nezha_gate3_test.bin` | 64 KiB (`65,813 B` on wire) | `58e4be508716dfa852beab4d1a98e7a2add5c65ab7c4d8809553af2d7bae2cd6` | **PASS** (`accepted` → `delivered`, `SEND_RC=0`) | 5/5 (0% loss, avg `5.02 ms`) |
| **iPhone → Phone (`receive --accept`)** | `TrueShot_1796407573.jpg` | 2.34 MiB (`2,453,433 B`) | `a04119190f9237d1c2b53eaf5ccdd327d61fbc70a8f2a04205bcb1c876a4dc52` | **PASS** (saved intact to `/sdcard/Download/`) | 10/10 (0% loss, avg `5.28 ms`) |

- **`awdl0` TAP & Android RPDB:**
  - `awdl0`: `inet6 fe80::17:f2ff:fe60:2/64 scope link nodad`
  - `ip -6 rule`: `100: from all oif awdl0 lookup 250`, `101: from all iif awdl0 lookup 250`
  - Clean teardown: `killall owly-aarch64-musl` + `/data/local/tmp/awdl/awdl_up.sh down` → `tx_acc=6056 tx_sub=6047 tx_cmp=6047 tx_drop=35 tx_pend=0 tx_st=0 rx_flt=0/0(1)` (**0 drops** across the clean browse + 64 KB send + 2.45 MB receive).

---

## 3. Throughput Tuning & Benchmark Matrix (`bench_2m.bin`, 2.0 MiB / 2,099,567 bytes)

| Profile | Channel / Freq | `bw` | `phy` | Rate / MCS / NSS | `amsdu` | Transfer (`accepted` → `delivered`) | Throughput | Speedup | `Δtx_cmp` | `Δtx_drop` | `Δtx_amsdu` | 5 GHz `wlan0` Ping | Status |
|---|---|---:|---:|---|---:|---:|---:|---:|---:|---:|---:|---|---|
| **1. Ch 6 Baseline** | Ch 6 (`2437`) | 20 | 0 (OFDM) | `6 Mbps` | 0 | `105.96 s` | **0.019 MiB/s** (`19.3 KB/s`) | 1.0× | `+4,863` | **0** | 0 | 5/5 (0% loss, 5.18 ms) | **PASS** |
| **2a. Ch 6 + A-MSDU** | Ch 6 (`2437`) | 20 | 0 (OFDM) | `54 Mbps` | **2** | stalled | — | — | `+159` | **+38** | `+11` | — | **FAIL (WCN7851 FW SSR)** |
| **2b. Ch 6 OFDM 54M** | Ch 6 (`2437`) | 20 | 0 (OFDM) | `54 Mbps` | 0 | `21.28 s` | **0.094 MiB/s** (`96.3 KB/s`) | **5.0×** | `+2,612` | **0** | 0 | 5/5 (0% loss, 6.40 ms) | **PASS** |
| **3. Ch 149 VHT 80M** | Ch 149 (`5745`) | **80** | 3 (VHT) | `MCS 8 / NSS 2` | 0 | panic on bring-up/TX | — | — | — | — | — | — | **FAIL (FW SSR → kernel panic)** |
| **3a. Ch 149 OFDM 54M** | Ch 149 (`5745`) | 20 | 0 (OFDM) | `54 Mbps` | 0 | (iPhone timed out) | — | — | `+1,023` | **0** | 0 | 3/5 MCC (then dropped) | **STABLE (0 SSR, 0 drops)** |
| **3b-probe A/B/C** | Ch 149 (`5745`) | 20 | 3 (VHT) / 4 (HE) | `MCS 8 / NSS 1 & 2` | 0 | `browse` probe | — | — | `+957` | **0** | 0 | — | **PASS (all 3 PHYs clean, 0 drops)** |
| **3b. Ch 149 VHT 20M** | Ch 149 (`5745`) | **20** | **3 (VHT)** | **`MCS 8 / NSS 2`** | **0** | **`5.33 s`** (`9.36 s` wall) | **0.375 MiB/s** (`393.7 KB/s`) | **20.0×** | **`+1,910`** | **0** | 0 | disconnected (5 GHz MCC) | **PASS (fastest clean!)** |
| **3c. Ch 149 VHT 40M** | Ch 149 (`5745`) | **40** | 3 (VHT) | `MCS 8 / NSS 2` | 0 | no `/Discover` reply | — | — | `+930` | **0** | 0 | disconnected | **STABLE (0 SSR, no peer reply)** |

---

## 4. Key Engineering Findings & Failure Logs

### Finding A — `awdl_phy=3` (VHT) + `awdl_mcs=8` + `awdl_nss=2` on Ch 149 `bw=20` Is Clean and 20× Faster
- Stepping up one knob at a time on Ch 149 (`5745 MHz`, `bw=20`, `amsdu=0`) proved that `awdl_phy=3` (VHT, NSS 1 & 2) and `awdl_phy=4` (HE, NSS 2) all operate with **0 TX drops** and **0 SSR**.
- `bench_2m.bin` (2,099,567 bytes) transferred in **5.33 s** (`0.375 MiB/s` / `393.7 KB/s`) vs **105.96 s** baseline (**20.0× speedup**), with `tx_acc=3596 → 5506`, `tx_cmp=3596 → 5506`, `tx_drop=0`.
- **5 GHz MCC note:** With `wlan0` on 5 GHz Ch 52 (`5260 MHz`, `-73 dBm`) and `awdlmon0` on 5 GHz Ch 149 (`5745 MHz`), both vdevs share the 5 GHz radio (MCC), which caused marginal `-73 dBm` `wlan0` to drop after ~30 s. On 5 GHz `wlan0` + 2.4 GHz Ch 6 `awdlmon0` (DBS), `wlan0` maintained **0% packet loss** continuously.

### Finding B — `awdl_amsdu=2` Triggers WCN7851 Firmware SSR (Profile 2a)
As soon as A-MSDU coalescing fired (`tx_amsdu=11`), `tx_drop` jumped from `35` to `73` (`+38` drops) and `cnss2` triggered a firmware SSR:
```text
# Pre-send:
enabled=1 mon=awdlmon0 up=1 mon_vdev=4 ndi_vdev=3 freq=2437 mac=02:17:f2:60:00:02 tx_acc=12159 tx_sub=12150 tx_cmp=12150 tx_drop=35 tx_pend=0 tx_amsdu=0 tx_st=0 rx_flt=1/1(1)
# Mid-send (stalled):
enabled=1 mon=awdlmon0 up=1 mon_vdev=4 ndi_vdev=3 freq=2437 mac=02:17:f2:60:00:02 tx_acc=12331 tx_sub=12285 tx_cmp=12309 tx_drop=73 tx_pend=0 tx_amsdu=11 tx_st=0 rx_flt=1/1(1)
```
`dmesg` at SSR recovery (`[9724.487]`–`[9725.006]`):
```text
[ 9724.488212] peach_v2: [13738:E:DP] dp_lpass_connect_htc_service: LPASS_DATA_MSG connect service successful
[ 9724.489326] cnss: CNSS and direct link share IOMMU group
[ 9724.496204] sysfs: cannot create duplicate filename '/devices/platform/soc/1c00000.pcie/pci0000:00/0000:00:00.0/0000:01:00.0/net/awdlndi0/unit_test_target'
[ 9724.506827] sysfs: cannot create duplicate filename '/devices/platform/soc/1c00000.pcie/pci0000:00/0000:00:00.0/0000:01:00.0/net/awdlndi0/11be_rate'
[ 9724.516148] sysfs: cannot create duplicate filename '/devices/platform/soc/1c00000.pcie/pci0000:00/0000:00:00.0/0000:01:00.0/net/awdlndi0/dp_tx_delay_stats'
[ 9724.993876] AWDLRXFILTER: clear vdev=3 freq=2437 mac=02:17:f2:60:00:02 status=0
[ 9724.993900] AWDLRXFILTER: set vdev=3 freq=2437 mac=02:17:f2:60:00:02 status=0
[ 9725.006236] AWDLRXFILTER: reply vdev=3 status=1
[ 9725.006269] AWDL: synced channel freq=2437 MHz
```
**Root cause hypothesis:** WCN7851 (`peach_v2`) raw-TX / WMI/HTT A-MSDU descriptor or sub-frame header format differs from `awdl_amsdu=2` (which was tuned for SM8750 / earlier firmware), causing firmware assertion when `tx_amsdu > 0`.

### Finding C — `awdl_bw=80` on Ch 149 Triggers WCN7851 Firmware SSR → Kernel Panic in `skb_queue_purge_reason` (Profile 3)
- `awdl_bw=20` and `awdl_bw=40` on Ch 149 (`5745 MHz`) with `awdl_phy=3`, `awdl_mcs=8`, `awdl_nss=2` both ran with **zero SSR**.
- `awdl_bw=80` on Ch 149 (`5745 MHz`) triggered an immediate firmware SSR when `owly standalone --channel 149` started transmitting, and during the SSR vdev teardown (`vdev 2/3/4`), `rcu_nocb_cb_kthread` panicked with a NULL dereference (`ro.boot.bootreason=kernel_panic,null`).

Excerpt from `/sys/fs/pstore/console-ramoops-0`:
```text
[ 9957.857906] peach_v2: [13738:E:WMI] send_wow_delete_pattern_cmd_tlv:1703, WMI stop in progress, wmi_handle:0000000000000000
[ 9957.869230] peach_v2: [30169:E:WMI] send_vdev_stop_cmd_tlv:1319, WMI stop in progress, wmi_handle:0000000000000000
[ 9957.869251] peach_v2: [30169:E:CMN_MLME] tgt_vdev_mgr_stop_send: VDEV_3: Tx Ops Error : 16
[ 9957.881707] peach_v2: [30169:E:CMN_MLME] tgt_vdev_mgr_stop_send: VDEV_4: Tx Ops Error : 16
[ 9957.881763] peach_v2: [30169:E:CMN_MLME] tgt_vdev_mgr_down_send: VDEV_4: Tx Ops Error : 16
[ 9957.881771] peach_v2: [30169:E:WMA] wma_mon_mlme_vdev_down_send: Failed to send vdev down cmd: vdev 4
[ 9958.023581][   T62] Unable to handle kernel NULL pointer dereference at virtual address 0000000000000008
[ 9958.023628][   T62] Internal error: Oops: 0000000096000046 [#1] PREEMPT SMP
[ 9958.024222][   T62] pc : skb_queue_purge_reason+0xc8/0x118
[ 9958.024229][   T62] lr : skb_queue_purge_reason+0x98/0x118
[ 9958.024276][   T62] Call trace:
[ 9958.024278][   T62]  skb_queue_purge_reason+0xc8/0x118
[ 9958.024282][   T62]  netlink_sock_destruct+0x20/0x98
[ 9958.024286][   T62]  __sk_destruct+0x50/0x2b8
[ 9958.024290][   T62]  __sk_free+0x120/0x164
[ 9958.024294][   T62]  sk_free+0x35/0x78
[ 9958.024298][   T62]  deferred_put_nlk_sk+0x48/0x94
[ 9958.024301][   T62]  rcu_do_batch+0x1f8/0x71c
[ 9958.024305][   T62]  rcu_nocb_cb_kthread+0x214/0x464
[ 9958.024323][   T62] Kernel panic - not syncing: Oops: Fatal exception in interrupt
```

### Finding D — `awdl_bw=40` on Ch 149 Is Crash-Free, but Peer Did Not Answer `/Discover`
- `awdl_bw=40` (`center_freq1=5755 MHz`) ran with 0 SSR and `+930` TX completions (`Δtx_drop=0`), but the iPhone did not respond to `/Discover` (likely expecting 20 MHz `5745` or 80 MHz `5775` channelization on Ch 149, or iPhone screen locked between runs).

---

## 5. Recommended Safe Profiles (Current Build `nezha-b36ebd3-13`)

- **Best Concurrent DBS Profile (5 GHz `wlan0` 0% loss + 2.4 GHz Ch 6 AWDL):**
  `awdl_freq=2437`, `awdl_bw=20`, `awdl_phy=0`, `awdl_rate_mbps=54`, `awdl_amsdu=0` → **~96 KB/s**, 0 drops, 0% `wlan0` loss.
- **Fastest Stable Profile (5 GHz Ch 149 AWDL):**
  `awdl_freq=5745`, `awdl_bw=20`, `awdl_phy=3` (VHT), `awdl_mcs=8`, `awdl_nss=2`, `awdl_amsdu=0` → **~394 KB/s (20× baseline)**, **0 drops**, 0 SSR.
- **Avoid until patched:** `awdl_amsdu > 0` (FW SSR) and `awdl_bw=80` (FW SSR → SSR teardown panic).
