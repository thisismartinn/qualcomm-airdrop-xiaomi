# Gate 2 Bug Report — `wlan0` Unicast RX Stall While `awdlmon0` Is `UP` (Xiaomi 17 Ultra / `nezha`)

**Date:** 2026-12-05  
**Release / Build:** `nezha-b36ebd3-13` (CI run `47394784007`)  
**Branch:** `nezha-port` (`thisismartinn/qualcomm-airdrop-xiaomi`)

---

## 1. Environment

- **Device:** Xiaomi 17 Ultra (`nezha`, model `25128PNA1C`, SoC `SM8850` / `canoe`, WLAN `WCN7851` / `peach_v2`)
- **OS / Kernel:** HyperOS `OS4.0.7.0.XPACNXM`, kernel `6.12.69-android16-6-g43b5ab7e247d-abogki561813157-4k` (KernelSU)
- **Module under test:** `qca_cld3_peach_v2-awdl.ko` (`sha256: 18aaf847dd8067cf1fccf37d592b0ce119cb3126c97998ad0a857a09c13707f0`, RAM-loaded from `/data/local/tmp/awdl/`; `/vendor`, `/vendor_dlkm`, and `/boot` untouched)
- **Gate Status:**
  - **Gate 0:** PASS
  - **Gate 1a (`qca_cld3_peach_v2-baseline.ko`, post-`CONFIG_QCOM_IOMMU_UTIL=1` fix):** PASS (`insmod=0`, `is_smmu_enabled: 1`, `opt_dp: enable pipes`, 10/10 ping 0% loss, zero `dmesg` errors)
  - **Gate 1b (`qca_cld3_peach_v2-awdl.ko`, `awdl_enable=0`):** PASS (`insmod=0`, 21 `awdl_*` sysfs parameters present, 10/10 ping 0% loss, zero `dmesg` errors)
  - **Gate 2 (Concurrent `wlan0` + `awdlmon0`):** **FAIL** (`awdlmon0` comes UP with `rx_flt=1/1(1)` and captures radiotap frames with zero kernel errors, but `wlan0` loses unicast RX while `awdlmon0` is `UP`)

---

## 2. Problem Summary

1. Bringing up `awdlmon0` via `/data/local/tmp/awdl/awdl_up.sh up` succeeds cleanly:
   - `awdlndi0` (`ndi_vdev=3`) and `awdlmon0` (`mon_vdev=4`) are created and started.
   - `AWDLRXFILTER` arms cleanly (`rx_flt=1/1(1)`).
   - `awdlmon0` actively receives radiotap frames on Ch 6 (`2437 MHz`) — **10,296 packets (6.74 MB)** observed in a few seconds.
   - **Zero** `WARNING`, `BUG`, `Call trace`, `kCFI`, `arm-smmu`, or `ipa_assert` entries in `dmesg`.
2. **However, the instant `ip link set awdlmon0 up` executes, `wlan0` stops receiving unicast RX packets:**
   - `ping -I wlan0` to both LAN gateway and `1.1.1.1` drops to **100% packet loss**.
   - `wlan0` `TX` counters continue incrementing while `RX` counters remain frozen.
   - After ~15 s, Android/driver triggers `__hdd_nud_failure_work: Data stall due to NUD failure` and eventually disconnects `wlan0`.
3. **The instant `ip link set awdlmon0 down` executes** (even while `awdl_enable=1` and `awdlndi0` / `vdev 3` remain active), `wlan0` **immediately** recovers to **0% packet loss** (`4–20 ms` RTT to LAN gateway).

---

## 3. Isolation Test Matrix

| # | `wlan0` Freq | `awdlmon0` State & Freq | `awdl_sta_regular_rx` | `awdl_mo_data_rx` | `awdl_rx_filter_enable` | `awdlmon0` RX | `wlan0` Ping |
|---|---|---|---|---|---|---|---|
| 1 | 2437 MHz | `UP`, 2437 MHz | `1` | `1` | `1` (`rx_flt=1/1`) | 10,296 pkts (6.74 MB) | **0/10 (100% loss)** |
| 2 | 2437 MHz | `UP`, 5745 MHz (opposite band) | `1` | `1` | `1` (`rx_flt=1/1`) | 0 pkts | **0/10 (100% loss)** |
| 3 | 2437 MHz | `UP`, 2437 MHz | `0` | `1` | `1` (`rx_flt=1/1`) | 2,170 pkts (365 KB) | **0/5 (100% loss)** |
| 4 | 2437 MHz | `UP`, 2437 MHz | `1` | `0` | `1` (`rx_flt=1/1`) | 2,560 pkts (1.36 MB) | **0/5 (100% loss)** |
| 5 | 2437 MHz | `DOWN` (`awdl_enable=1`, `ndi_vdev=3`) | `1` | `1` | `1` (`rx_flt=0/0`) | — | **PASS** (replies received) |
| 6 | 2437 MHz | `UP`, 2437 MHz | `1` | `1` | `0` (`rx_flt=0/0`) | — | **0/3 (100% loss)** (`wlan0` TX `307→312`, RX `222→222`) |
| 7 | 2437 MHz | `DOWN` (`ndi_vdev=3` still active) | `1` | `1` | `0` | — | **3/3 (0% loss, 11.0 ms avg)** |

---

## 4. Key Diagnostic Observations

### 4.1 Strictly Scoped to `ip link set awdlmon0 up`
- **`awdl_enable=1` alone (`awdlndi0` / `vdev 3`) does NOT stall `wlan0`** (Test 5).
- **`AWDLRXFILTER` is NOT the cause** — disabling it (`awdl_rx_filter_enable=0`) still produces 100% `wlan0` RX loss when `awdlmon0` is `UP` (Test 6).
- **Bringing `awdlmon0` down (`ip link set awdlmon0 down`) immediately restores `wlan0` RX** without disabling `awdl_enable` or tearing down `awdlndi0` (Test 7).

### 4.2 TX Works & Broadcast RX Works — Only Unicast STA RX Is Lost
- In Test 6, `wlan0` `TX` incremented (`307 → 312`) while `wlan0` `RX` stayed completely frozen (`222 → 222`).
- During Test 1's DHCP renewal after NUD failure, **broadcast** `DHCP-A RX` still reached host `dp_rx` on `wlan0`:
  ```text
  [soft_i] peach_v2: [0:I:QDF] DHCP-R TX: SA:<REDACTED_STA_MAC> DA:ff:ff:ff:**:**:ff msdu_id:0 status: succ
  [dp_rx_] peach_v2: [7672:I:QDF] DHCP-A RX: SA:<REDACTED_GW_MAC> DA:ff:ff:ff:**:**:ff
  ```
  Meanwhile, unicast ICMP Echo Replies and unicast ARP/NUD replies never reached `wlan0`.

### 4.3 Relevant `dmesg` Excerpts

On `ip link set awdlmon0 up`:
```text
AWDLMON: enabled OTHER_BSS saved_flags=0x0
AWDL: ready mon=awdlmon0 ndi=awdlndi0 ndi_vdev=3 freq=2437 mac=02:17:f2:60:00:02 ndi_mac=02:17:f2:60:80:02
peach_v2: __hdd_mon_open: hdd_wlan_start_modules() successful !
peach_v2: __hdd_mon_open: hdd_start_adapters() successful !
peach_v2: hdd_set_mon_rx_cb: Acquire wakelock for STA + monitor mode
peach_v2: [W:TXRX] pdev=0000000000000000, pdev_id=0, soc=0000000000000000 vdev=0000000000000000
peach_v2: [I:WMI] send_vdev_start_cmd_tlv: vdev_id 4 freq 2437 chanmode 31 ...
peach_v2: [W:DP] dp_txrx_set_vdev_param_be: invalid param 31
peach_v2: [W:DP] dp_txrx_set_vdev_param_be: invalid param 32
AWDLRXFILTER: set vdev=3 freq=2437 mac=02:17:f2:60:00:02 status=0
AWDLRXFILTER: reply vdev=3 status=1
AWDLBRIDGE: started ndi_vdev=3 mon=awdlmon0 freq=2437
AWDL: awdlmon0 UP on freq=2437 MHz mac=02:17:f2:60:00:02
```

During stall (Test 1):
```text
peach_v2: [E:DATA] __hdd_nud_failure_work: Data stall due to NUD failure
```

During opposite-band test (Test 2, `awdlmon0` on 5745 MHz):
```text
peach_v2: [0:E:HAL] hal_srng_delay_reg_force_write_detect: force write triggered, cnt 4
peach_v2: [0:E:HAL] hal_srng_delay_reg_force_write_detect: force write triggered, cnt 5
peach_v2: [0:E:HAL] hal_srng_delay_reg_force_write_detect: force write triggered, cnt 6
```

Relevant `/vendor/etc/wifi/peach_v2/WCNSS_qcom_cfg.ini` lines:
```ini
gIPAConfig=0
gIPADescSize=800
dp_rxdma_buf_ring=4096
dp_rxdma_refill_ring=16384
```

---

## 5. Suspected Root Causes & Next Debug Steps

1. **DP Monitor Filter Guard / Path in `patches/nezha/0002-qca-wifi-host-cmn-nezha-awdl-mon-coexist.patch`**:
   - In `dp_mon_ht2_rx_ring_cfg()`, `dp_mon_awdl_native_sta_filter()` only runs if:
     - `srng_type == DP_MON_FILTER_SRNG_TYPE_RXDMA_BUF`
     - `!soc->wlan_cfg_ctx->rxdma1_enable`
     - `target_type == TARGET_TYPE_PEACH`
     - `soc->rx_pkt_tlv_size && soc->rx_pkt_tlv_size == soc->rx_mon_pkt_tlv_size`
   - If any of these conditions fail on `nezha`, or if `peach_v2` routes monitor setup through a `2.0` filter path (`dp_mon_filter_setup_rx_mon_mode_2_0`), the STA `HOST_BUF` RXDMA layout/routing is overwritten when `awdlmon0` opens.
   - Notably, even when `awdlmon0` was on `5745 MHz` while `wlan0` was on `2437 MHz` (Test 2), `wlan0` still lost unicast RX — pointing to either `awdl_lmac == 0` matching `wlan0`'s LMAC/ring or a shared RXDMA/REO ring being reprogrammed.

2. **IPA Opt Data Path (`opt_dp`) Interaction**:
   - On `nezha` (`SM8850`), stock IPA runs in Opt Data Path mode (`wlan_ipa_uc_enable_pipes: opt_dp: enable pipes. Do not enable autonomy`).
   - Broadcast DHCP RX (host `dp_rx` path) continued working while unicast STA RX (REO / IPA fast path) completely stopped. Reprogramming `RXDMA_BUF` with `OTHER_BSS` / `dp_mon_awdl_native_sta_filter` may be diverting unicast `FP` data away from the REO/IPA ring or changing TLV offsets expected by `opt_dp`.

3. **Recommended Instrumentation**:
   - Add a concise `pr_info` in `dp_mon_ht2_rx_ring_cfg()` (and `dp_mon_filter_setup_rx_mon_mode_2_0()`) printing `target_type`, `srng_type`, `rxdma1_enable`, `awdl_lmac`, `max_mac_rings`, `rx_pkt_tlv_size`, `rx_mon_pkt_tlv_size`, and the return `status` of `dp_mon_awdl_native_sta_filter()`.
   - Also check whether `wlan0` on **5 GHz** (`5260 MHz`) + `awdlmon0` on **2.4 GHz Ch 6** (`2437 MHz`) behaves identically once forced onto 5 GHz.
