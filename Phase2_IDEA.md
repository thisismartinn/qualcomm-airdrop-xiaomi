# Phase 2 Plan & Ideas — `nezha-wonder-exp` (Xiaomi 17 Ultra / WCN7851)

> **Context:** Phase 1 on `nezha-wonder-exp` (`12f4b75`) proved daily-driver native Apple AirDrop over Qualcomm Wondertap (`WMI_VDEV_TYPE_WIFI_PASSTHRU` / `wondertap0`) with strictly RAM-only `.ko` loading and a boot-loop-guarded OnePlus 15 `amss20.bin` bind-mount — reaching **52.73 MB/s RX** (Mac-to-Mac parity) and **15.94 MB/s TX** (Mac) / **12.2–13.5 MB/s TX** (iPhone).
>
> This document synthesizes what we learned across `nezha-wonder-exp`, `nezha-wonder-perf` (`a3707f8` / `26bd937` + `HANDOFF_NOTE.md`), and `thisismartinn/nezha-device-artifacts`, and lays out a disciplined, evidence-driven **Phase 2 roadmap** across three pillars:
> 1. **AWDL / Wondertap TX performance verification & optimization**
> 2. **UX: strict close-distance, Share-Sheet-only BLE triggering**
> 3. **Native system integration (HyperOS / Xiaomi Share & Google Quick Share)**

---

## 0. What We Learned (Repo + `nezha-wonder-perf` + Device Artifacts)

### 0.1 Proven Phase 1 Baseline (`nezha-wonder-exp` @ `12f4b75`)
- **Platform:** Xiaomi 17 Ultra (`nezha`, SM8850 `canoe`, WCN7851 `peach_v2`, HyperOS `OS4.0.7.0.XPACNXM`, Android 17, kernel `6.12.69-android16-6`).
- **Driver & Firmware:** Out-of-tree `qca_cld3_peach_v2-wonder.ko` (`5.2.1.146N` from `MiCode/vendor_qcom_opensource_wlan` `shuntian-x-oss`, `0` modversion CRC mismatches, `18/18` BTF struct layouts verified against `vmlinux.btf`) + RAM bind-mounted OnePlus 15 EU `amss20.bin` (`WLAN.GNG.2.0-01536`, `7,475,264` B, Qualcomm common key; stock `nezha` `01294.3` lacks Wondertap WMI handlers and asserts).
- **Verified Pure Throughput** (Ch 149 / 5745 MHz, VHT80, `mcs=7`, `nss=2`, `wondertap0 mtu 8192`, `awdl0 mtu 1450`, `OWLY_VHT80=1 OWLY_AMSDU=1 OWLY_ADDBA=1`, `presence=share`, `0` drops, `0` SSRs):
  - **Receive ← MacBook Pro:** **52.73 MB/s** (`421.9 Mbps`, 102.3 MB in 1.94 s pure)
  - **Receive ← iPhone 8:** **23–25 MB/s** (280.1 MB in ~11 s)
  - **Send → MacBook Pro:** **15.94 MB/s** (`127.6 Mbps`, 64 MiB in 4.21 s pure / 6.43 s wall)
  - **Send → iPhone 8:** **12.2–13.5 MB/s** (64 MiB in 5.50 s pure / 7.51 s wall)

### 0.2 Hard Lessons from `nezha-wonder-perf` (`a3707f8` / `HANDOFF_NOTE.md`)
The `nezha-wonder-perf` experiment and its `26bd937` post-mortem revealed critical traps we must **not** repeat:
1. **Wall-clock benchmarks lie:** Wall-clock includes ~2.2 s of discovery/Ask/human-accept latency and peer-sleep skew. Every Phase 2 TX test must be judged strictly on **pure transfer throughput (`accepted → done`)** from `owly` phase timestamps (`0024`), alongside `owly` STATS and kernel counters.
2. **Bundled "bigger is better" defaults yielded zero TX gain:**
   - `wondertap0 mtu 16384` + `OWLY_AMSDU_MAX=11454` was flat (~4.01 pkts/A-MSDU, same ~15.9 MB/s).
   - `0020`'s 500 µs TAP coalesce sleep added latency with no throughput gain (reverted in `26bd937`).
   - `wonder/0004` FW aggregation (`wonder_agg=2/3` setting `ampdu_enable`/`amsdu_enable`) + `OWLY_ADDBA_TX=1` yielded **no gain with Apple peers** (`addba_ok=0`, `txbp=0`, 0 drops): **Apple peers ignored our ADDBA requests**, so TX remained single-MPDU A-MSDU while RX runs full A-MPDU + Block Ack.
   - `mcs=7 → 8 → 9` was flat; `presence=fixed` gave no TX gain and cut RX in half (`52.73 → 25.8 MB/s`).
   - Raising BLE prompt rules to `REQUIRED_SIGHTINGS=2` at `-70 dBm` caused prompts to miss because `AirDropBleScanner` was still using `SCAN_MODE_BALANCED` + `MATCH_NUM_ONE_ADVERTISEMENT` (which tells the BT controller to suppress repeat sightings!).
3. **Good `perf` wins worth cherry-picking cleanly into Phase 2 (after on-device verification):**
   - `0023-owly-concurrent-knock.patch` — concurrent `[8770, 8771]` port knock (saves up to ~3 s dead-port wait).
   - `0024-owly-send-phase-timing.patch` + updated `bench_airdrop.sh` — `linked`/`accepted`/`done` pure-phase timing.
   - `0020-owly-addba-tx-stats.patch` (post-`26bd937` version, *without* coalesce sleep) — `tx_single`, `batch[]` histogram, `addba_req/ok`, and `peers.jsonl`.
   - `ShareActivity.kt` speculative staging + stopping BLE wake once first AirDrop peer is discovered.
   - `airdropctl` `mkdir` lockdir + `rm -rf` stale-lock steal (Toybox `flock -n` returns `EBADF` on-device) + loud FW SHA-gate fallback warning + matched OP15 `Data20.msc` mount.

### 0.3 Key Findings from `nezha-device-artifacts`
Inspecting the actual binary artifacts in `thisismartinn/nezha-device-artifacts` unlocked three major Phase 2 insights:
1. **OP15 Firmware Internals (`op15-peach-fw/Data20.msc` for `WLAN.GNG.2.0-01536`):**
   - Wondertap uses a dedicated fast-path Data Engine & latency MSDU queue (`wal_peer_control.c`: `passthru msduq: peer %d latency flow is allocated`; `wal_tx_de_fast.c`: `DE passthru1/2`; `wal_tx_send.c`: `passthru: sched 0x%x notify retry %d`, `fast_ppdu g_tx_cached_subfrms_max %d, is_ampdu %d, amsdu_size %d`).
   - Firmware exposes **`WMI_VDEV_PARAM_SU_TXOP_BURST_LIMIT_US`** and **`WMI_OEM_DATA_CMD_SET_AC_CONFIG`** (per-AC AMPDU/AMSDU/retry/PPDU duration), while `blockack.c` (`wal_ba_event_peer_rx`) ties firmware-managed Block Ack to a peer BA session — explaining why flipping `ampdu_enable` on a raw passthru BSS-peer without an accepted ADDBA session did nothing.
   - Full matched OP15 firmware set (`amss20.bin`, `Data20.msc`, `phy_ucode20.elf`, `aux_ucode20.elf`, `regdb.bin`) is available for opt-in `fw_fullset` A/B testing.
2. **Stock `nezha` Kernel Already Ships `CONFIG_TCP_CONG_BBR=y` (`nezha-device/config.gz`):**
   - `CONFIG_TCP_CONG_CUBIC=y` (default) and **`CONFIG_TCP_CONG_BBR=y`** are both built into `vmlinux`. We can test per-route `congctl bbr` + tuned `initcwnd`/`initrwnd` strictly on `awdl0` (table `250`) without touching `wlan0`/cellular or rebuilding the kernel.
3. **Stock `nezha` Already Has Half of Google's Native Quick Share (`mosey`) Kernel Plumbing (`nezha-device/cnss2.ko` + `gate0_nezha_recon.txt`):**
   - Stock `cnss2.ko` **already** contains `qcom,cnss-vendor-wlan-wonder`, `cnss_vendor_wonder_comp_bind`, and exports **`cnss_set_vendor_wonder_priv_data`** (`0x263061b2`).
   - Stock `nezha` kernel **already** loads **`mac80211.ko`** (`1,159,168` B) alongside `cfg80211.ko`.
   - Our `qca_cld3_peach_v2-wonder.ko` **already** compiles `wlan_hdd_wondertap.c` (implementing the full `struct wondertap_ops` contract) on top of OnePlus 15 Wondertap-production firmware (`WLAN.GNG.2.0-01536`).
   - That means `nezha` is structurally positioned to explore **real hardware-backed Google Quick Share ↔ AirDrop (`wonder.ko` + `mosey`)**, not a fake virtual-phy hack!

---

## 1. Pillar 1 — AWDL & Wondertap TX Performance Optimization

### Goal & Scientific Rules
Push Android → Mac (baseline **15.94 MB/s pure**) and Android → iPhone (baseline **12.2–13.5 MB/s pure**) as close to physical/AWDL ceiling as possible **without regressing RX (52.73 MB/s) or stability (0 SSR, 0 drops)**.

**Non-negotiable test discipline:**
- Change **one variable at a time** against a freshly verified `exp` baseline.
- Run **`n ≥ 3` (ideally 5)** runs per config cell on awake, screen-on peers at fixed distance (~30 cm) in Everyone/auto-accept mode.
- Record **pure MB/s (`accepted → done`)**, `linked`/`accepted` overhead, `owly` `STATS` (`tx_unicast`, `tx_amsdu`, `tx_single`, `batch[]`, `dropped queue`, `radio full`, `149-slots`, `clock_steps`, `timer late`), and kernel counters (`txbp`, dmesg SSR/assert count).
- Keep a change in defaults **only** if it delivers a repeatable **≥5% pure MB/s gain** (or clear latency/stability win) with **zero RX regression and zero SSRs**.

### Stage 1.0 — Measurement Harness & Ceiling Isolation (Do First)
1. **Cherry-pick clean observability from `nezha-wonder-perf`:**
   - `0024` (send phase timing), `0020` (STATS histogram + `peers.jsonl`, *no* coalesce wait), `0023` (concurrent `[8770, 8771]` knock), pure-phase `bench_airdrop.sh`, and `mkdir`-based `airdropctl` locking.
2. **Isolate the bottleneck (`netblast` UDP vs `owly send` TCP/TLS/CPIO):**
   - Run `tools/netblast` over `awdl0` (Mac ↔ `nezha`, VHT80 Ch 149) to measure the **raw AWDL + Wondertap TX radio ceiling** without TCP/TLS/CPIO overhead.
   - Simultaneously profile `owly` CPU load (`top -b -H -n 5`) during a 64 MiB `owly send`:
     - **If `netblast` >> 16 MB/s (e.g. 28–40 MB/s):** bottleneck is in **TCP / TLS / HTTP / CPIO / `owly` userspace** → prioritize Stages 1.1 & 1.2.
     - **If `netblast` ≈ 16–20 MB/s:** bottleneck is in **AWDL slot duty-cycle / per-MPDU airtime / lack of TX Block Ack** → prioritize Stages 1.2, 1.3 & 1.4.

### Stage 1.1 — Zero-Risk Network & `owly` Upload Stack Matrix (No `.ko` Rebuild)
| Lever | Current Default | Test Matrix | Hypothesis |
|---|---|---|---|
| **TCP Congestion Control (`awdl0` route only)** | `cubic` | `congctl bbr` (already in stock kernel `CONFIG_TCP_CONG_BBR=y`) | CUBIC halves cwnd on single A-MSDU drops or AWDL slot-gap jitter; BBR paces smoothly across AWDL slots. |
| **TCP Initial Windows (`awdl0` route)** | kernel default (`10`) | `initcwnd 32 initrwnd 64`, `initcwnd 64` | Faster ramp on 10–64 MB transfers (where 4 s total leaves little time for slow-start). |
| **TAP & Socket Queue Depth** | `awdl0` default `txqueuelen=500` | `txqueuelen 1500` / `2000` + larger `AF_PACKET` `SO_SNDBUF`/`SO_RCVBUF` (4 MB) | Prevent silent tail-drops when TCP bursts arrive during non-149 slots. |
| **Upload Framing (`dvzip` vs `x-cpio`)** | Check current `owly` behavior | Verify if `owly` runs `flate2` deflate on incompressible media (`.jpg`/`.heic`/`.mp4`/`/dev/urandom`); test uncompressed `application/x-cpio` or `Compression::none()` + larger write chunk (64–256 KiB) | Eliminate CPU bottleneck / chunk overhead if `owly` is burning a core compressing random/media bytes. |

### Stage 1.2 — `owly` AWDL Pacing, A-MSDU Filling & Schedule Matrix
Because `exp` averaged **~4.01 packets/A-MSDU** (vs 5+ possible inside 7935 B) and `mcs=7→9` was flat, airtime efficiency per slot is a prime suspect:
| Lever (`owly-awdl`) | Current Default | Test Matrix | What to Watch in `STATS` |
|---|---|---|---|
| **`BURST_PAUSE_US`** | `500 µs` | `200 µs`, `100 µs`, `0 µs` | Pure MB/s vs `radio full` / kernel `txbp` / TCP retransmits. |
| **`BURST` & `UNICAST_QUEUE`** | `BURST=64`, `UNICAST_QUEUE=128` | `BURST=96/128`, `UNICAST_QUEUE=256/512` | `dropped queue`, `radio full`, cwnd stability across slot gaps. |
| **TAP `try_recv()` & `AMSDU_PACKETS`** | `8` | `12`, `16` (still zero-sleep immediate drain) | `batch[1,2,3-4,5+]` histogram; drive `tx_single` down and subframes/A-MSDU up. |
| **AWDL Slot Duty Cycle & Guard Time** | `presence=share` + `all_but(149, 6)` | Audit actual peer channel sequence & `149-slots` / `clock_steps` / `timer late` during TX; test tightening excessive TX slot-edge guard margin if `timer late` is small (<500 µs). | Active TX utilization per 64-TU EAW cycle without causing post-slot drops. |
| **Band-Aligned Channel Selection** | Always Ch `149` | Test Ch `44` (5220 MHz) when peer's Wi-Fi AP is on UNII-1 (Ch 36–48) vs Ch `149` on UNII-3 | Avoid Apple peer radio retuning/MCC when its Wi-Fi AP is on low 5 GHz. |

### Stage 1.3 — Wondertap Driver & OP15 Firmware Config Matrix (Isolated Opt-In Knobs)
Test each lever in an isolated experimental branch/knob (never bundled into default `.ko` until proven):
1. **`data_retry_limit` (`0001` currently hardcodes `3`):** Test `3` vs `7` vs `15`. At `3`, one brief contention hit discards an entire 7.9 KB A-MSDU (5 TCP segments), triggering TCP SACK/retransmit stalls.
2. **WMM EDCA AC (`tid`) & TXOP Burst:**
   - Currently `0003` passes `tid=0` (Best Effort) for QoS Data. Test mapping AirDrop QoS Data to **`tid=4` or `tid=5` (WMM VI — Video)** for shorter AIFS, smaller CWmin, and hardware TXOP bursting.
   - Test `WMI_VDEV_PARAM_SU_TXOP_BURST_LIMIT_US` (confirmed in OP15 `Data20.msc`!) to allow back-to-back A-MSDUs inside a single TXOP without re-contending for the medium.
3. **Short Guard Interval (`wonder_gi=1` / 400 ns):** Isolated clean knob (no unrelated `0004` behavioral changes) — +11% PHY rate on VHT80 MCS7 (`780 → 866.7 Mbps`).
4. **Firmware Rate Adaptation (`rate_adaptation_enable=1` + `tx_rate_mask`):**
   - `wondertap_init_params` already supports `rate_adaptation_enable` and `tx_rate_mask` (currently unused in `0001`). Check `caps.bits.rate_adaptation` from `get_capabilities()` and A/B test FW rate adaptation vs fixed MCS7 at both close (30 cm) and mid-range (3 m) distances.
5. **Matched OP15 Firmware Full Set (`fw_fullset`):** A/B test OP15 `phy_ucode20.elf` + `aux_ucode20.elf` + `Data20.msc` vs mixed `amss20.bin`-only (behind the existing boot-loop guard) to check if matched ucode improves CCA/TX scheduling or stability.
6. **HE (Wi-Fi 6, `wonder_phy=3`) Falsification Test:** Single-run check against modern Apple Silicon Mac & newer iPhone (expected VHT-only for AWDL, verify and document definitively).

### Stage 1.4 — Root-Causing TX Block Ack / A-MPDU (The 2×–3× Breakthrough Target)
Why RX hits **52.73 MB/s** while TX sits at **15.94 MB/s** is fundamentally asymmetry in **A-MPDU / Block Ack**:
- On RX, Apple sends an ADDBA Request, `owly` (`OWLY_ADDBA=1`) replies with ADDBA Response (`status=0`), and Apple blasts full A-MPDUs into WCN7851.
- On TX, `owly` `0020` (`OWLY_ADDBA_TX=1`) sent ADDBA Requests and got **`addba_ok=0`** (Apple ignored them).
- **Investigation plan:**
  1. Capture an OTA monitor pcap of **(a)** native Mac ↔ iPhone AirDrop ADDBA handshake on Ch 149 and **(b)** our `OWLY_ADDBA_TX=1` ADDBA Request frame.
  2. Byte-diff every field: 802.11 BSSID (`00:25:00:ff:94:73`), Action Category (`3`), Dialog Token, BA Parameter Set (A-MSDU Supported bit, Immediate BA Policy = `1`, TID = `0`, Buffer Size = `64`), BA Timeout, Starting Sequence Control (SSC), and **timing** (does Apple only accept ADDBA *after* first QoS Data / during an AW slot / after peer-state handshake?).
  3. Once Apple responds with `ADDBA Response (status=0)`, check WCN7851 firmware side (`Data20.msc`: `wal_tx_send.c` `fast_ppdu` / `is_ampdu` + `wonder_agg=2`): verify whether WCN7851 passthru aggregates consecutive raw frames into an A-MPDU on `bss_peer`, or if dynamic peer registration is required.
  4. **Cross-pollination from Pillar 3B:** If we bring up Google's `mosey_server` + `wonder.ko` on `nezha`, capturing its `nlmon0` + OTA frames will immediately reveal the exact production AWDL/Wondertap config Google uses on Qualcomm WCN7851!

---

## 2. Pillar 2 — UX: Close-Distance, Share-Sheet-Only BLE Triggering

### Problem Analysis (Why False Triggers or Misses Happen Today)
Inspecting `AirDropBleScanner.kt` (both `exp` and `perf`) reveals three root causes:
1. **Loose BLE matching:** `ScanFilter` currently checks only `manufacturerId=0x004C, data[0]=0x05`.
   - It does **not** validate the full Apple Continuity `0x05` AirDrop TLV (`len=0x12`, 8 zero bytes at `[2..9]`, `version >= 0x01`, 4×2-byte truncated SHA-256 contact hashes at `[11..18]`, trailing `0x00`).
   - It misses **compound Continuity advertisements** where another TLV (e.g., `0x10` Nearby Info) precedes `0x05` in the same `0x004C` payload.
   - It cannot distinguish a real **Apple Share Sheet** (`0x05` with **non-zero contact hashes** emitted at high burst cadence ~20–100 ms while Share Sheet is open) from ambient/background `0x05` noise or another Android/owly wake beacon (all-zero hashes).
2. **Distance threshold is too wide (`-75 dBm`):** `-75 dBm` reaches 3–6 meters (across a room or café table), causing unwanted prompts when someone else opens Share nearby.
3. **Why `perf`'s multi-sighting check broke prompts:** `startScanInternal()` used `SCAN_MODE_BALANCED` + `MATCH_NUM_ONE_ADVERTISEMENT`, which asks the BT controller to report **only one packet per scan cycle** — directly fighting `REQUIRED_SIGHTINGS=2`!

### Phase 2 Design — Strict Share-Sheet Verification + Two-Stage Active Scan

```
[Stage 1: Idle Hardware-Offloaded Scan]
  PendingIntent · SCAN_MODE_BALANCED · 0x004C filter · ~0% idle battery
        │
        │ Valid 0x05 AirDrop TLV heard AND rssi >= coarse gate (-68 dBm)
        ▼
[Stage 2: 1.5 s Active Confirmation Burst (SCAN_MODE_LOW_LATENCY)]
  Direct ScanCallback · CALLBACK_TYPE_ALL_MATCHES (no ONE_ADVERTISEMENT throttle!)
  Collects all 0x05 frames from matching RPA/hash over 1.5 s:
    1. Strict TLV check: type=0x05, len=0x12, zeros[8], version>=0x01
    2. Share-Sheet signal check:
       - Non-zero contact hash bytes [11..18] (configurable toggle for Android-to-Android)
       - Sustained burst cadence (>= 3 packets in 1.5 s, proving Share Sheet is actively open)
    3. Close-distance check:
       - Trimmed-mean / median RSSI >= user threshold (default: -60 dBm ≈ ~0.5–1.0 m)
       - Use path-loss (txPower - rssi) when BLE 5 txPower is reported
    4. Context guards:
       - Not in pocket (proximity sensor), optional "Only when unlocked", respect DND/Game mode
        │
        ▼ PASS
  Trigger Prompt (or opt-in Ultra-Close Auto-Enable if median RSSI >= -48 dBm!)
  + Keep lightweight 5 s watcher: auto-dismiss prompt if 0x05 beacon stops (user closed Share Sheet)
```

### Concrete UX Deliverables
1. **Full Apple Continuity TLV Walker (`AirDropBleScanner.kt`):**
   - Parse every `(type, len, value)` inside `0x004C` manufacturer data rather than assuming offset `0`.
   - Validate exact AirDrop `0x05` layout and extract `(version, hasNonZeroContactHash, hashFingerprint)` — using `hashFingerprint` (non-PII local short key, never logged in plaintext) + BLE RPA to group sightings reliably.
   - Optionally inspect companion `0x10` (Nearby Info) packets from the same RPA (screen-on / active device state) to reject locked-phone ambient traffic.
2. **Two-Stage Confirmation Burst:**
   - Idle battery stays identical to Phase 1 (hardware-filtered `PendingIntent` `SCAN_MODE_BALANCED`), while Stage 2 runs for only **1.5–2.0 s** when a close candidate appears — solving both false positives *and* the `perf` missed-prompt bug!
3. **Distance Presets + Live On-Device Calibration Meter (`MainActivity.kt`):**
   - Presets:
     - **Touch / Desk (~30 cm):** `-52 dBm`
     - **Close (~1 m, Default):** `-60 dBm`
     - **Nearby (~2–3 m):** `-70 dBm`
   - **Live Calibration Tool** in Settings: shows real-time RSSI + packet cadence + `0x05` TLV status when the user opens Share on their iPhone/Mac, letting them tap *"Use this distance"* instead of guessing dBm numbers.
4. **Anti-Annoyance & HyperOS Polish:**
   - **Per-sender snooze:** Tapping `"Not now"` snoozes that device's RPA/hash for **5 minutes** (not 45 s) so a nearby open Share Sheet never spams.
   - **Auto-dismiss when Share Sheet closes:** If the `0x05` beacon disappears for >4 s while the prompt is still unactioned, cancel the notification automatically.
   - **Pocket & Lockscreen Guards:** Check proximity sensor before popping heads-up; opt-in toggle *"Only trigger when screen is unlocked"*.
   - **Opt-in Ultra-Close Instant Receive (`≥ -48 dBm` sustained ~1 s):** Automatically arms 90 s discoverable with a subtle haptic tick (NameDrop / Touch-to-Share feel) when holding the iPhone right next to `nezha`.
   - **Carry-over from `perf`:** Stop outgoing BLE wake advertising in `ShareActivity` as soon as the first AirDrop peer is discovered, and speculatively stage files/thumbnails during discovery.

---

## 3. Pillar 3 — Native System Integration (Xiaomi Share & Google Quick Share)

On `nezha` (`HyperOS 4`, China ROM `OS4.0.7.0.XPACNXM`, Android 17), there are **three complementary integration tracks** — ordered from zero-hook immediate wins to deep OS-native integration.

### Track 3A — Immediate Native Share Sheet & HyperOS Integration (Hook-Free, Low Risk)
Deliver native feel quickly without depending on LSPosed or proprietary ROM blobs:
1. **Android Direct Share Targets (`ShortcutManagerCompat` + `res/xml/shortcuts.xml`):**
   - Publish active/recently-seen AirDrop peers (from `peers.jsonl` / `peer_names.tsv`) as dynamic **Direct Share** shortcuts.
   - Result: `"MacBook Pro · AirDrop"` and `"iPhone · AirDrop"` appear **directly in the top row of the native HyperOS/Android Share Sheet** (Gallery, Files, Browser, WeChat). One tap jumps straight to zero-copy staging + `AirDropTransferService` with no intermediate picker screen!
2. **Xiaomi Share Control Center Toggle Sync (Root-Only, Zero Hooks):**
   - Add an opt-in daemon observer in `airdropd` watching Xiaomi Share's system setting/state (`Settings.System`/`Settings.Global` `mishare_enabled` or `com.miui.mishare.connectivity` service state — verified in Gate XS-0).
   - When the user toggles **Xiaomi Share** on in HyperOS Control Center, `airdropd` automatically enables AirDrop receive (e.g. Everyone 10 min / ask mode); turning Xiaomi Share off stops AirDrop cleanly.
   - Keeps QS tiles clean (no extra AirDrop QS tile needed!) and makes AirDrop behave like an extension of Xiaomi Share.
3. **HyperOS 4 Live Updates / Hyper Island & Touch-to-Share:**
   - Polish `AirDropLiveAlert.kt` for Android 16/17 promoted Live Updates (`POST_PROMOTED_NOTIFICATIONS`) so progress rings, sender avatar, and completion banners render natively in HyperOS's **Hyper Island** capsule.
   - Match HyperOS 4 bottom-sheet visual language (background blur, MiSans/system typography, haptic feedback on peer discovery & transfer complete).
   - Explore optional **NFC Touch-to-Share** (NDEF/HCE tap or ultra-close BLE trigger) to mirror HyperOS 3/4's Touch-to-Share UX.

### Track 3B — Native Google Quick Share ↔ AirDrop (`mosey` + `wonder.ko`) — High-Leverage Path
In 2026, Google rolled out native **Quick Share ↔ AirDrop interoperability** (`com.google.android.mosey` / `Quick Share Extension` + `mosey_server`) across Pixel 9/10, Samsung Galaxy S24–S26, OnePlus 15, and Xiaomi 17T Pro / Xiaomi 18 Pro Max (HyperOS 4).

**Why `nezha` is uniquely ready for this (proven by `nezha-device-artifacts`):**
```
Google Quick Share UI / com.google.android.mosey
        │  Binder (com.google.pixel.service.IService / vendor_service_contexts)
        ▼
   mosey_server (native Rust daemon, nl80211)
        │  cfg80211 / mac80211 (wonder0)
        ▼
    wonder.ko  ◄── [MISSING PIECE: small RAM-only kernel bridge]
        │  cnss_vendor_wonder_comp_bind / cnss_set_vendor_wonder_priv_data
        ▼
    cnss2.ko   ◄── [ALREADY PRESENT in stock nezha!]
        │  struct wondertap_priv / struct wondertap_ops
        ▼
qca_cld3_peach_v2-wonder.ko (wlan_hdd_wondertap.c) ◄── [ALREADY BUILT & PROVEN!]
        │  WMI_VDEV_TYPE_WIFI_PASSTHRU
        ▼
OP15 amss20.bin (WLAN.GNG.2.0-01536) ◄── [ALREADY PROVEN AT 52.7 MB/s!]
```

Unlike community virtual-phy workarounds (`thelok1s/mosey-extended`), `nezha` already has **real hardware Wondertap RF I/O** on WCN7851!

**Phased Feasibility Gates (Track 3B):**
- **Gate QS-0 (On-Device Recon — zero risk):**
  - Check Device Tree on `nezha` (`/proc/device-tree` for `qcom,cnss-vendor-wlan-wonder`) to see whether `cnss_vendor_wonder_dev_probe` already probes at boot.
  - Dump stock `mac80211.ko` exports/CRCs (to add to `vendor_exports.json` if building `wonder.ko`).
  - Inspect HyperOS 4 China ROM (`OS4.0.7.0.XPACNXM`) GMS / Quick Share state: is Google Quick Share (`com.google.android.gms` Nearby Share) present/activatable on China ROM, and does Xiaomi already include any HyperOS 4 Quick Share/Apple transfer hooks?
- **Gate QS-1 (RAM-Only `wonder.ko` Bridge + Dual-Mode `0003`):**
  - Build an ABI-verified, RAM-only `wonder.ko` (matching `patches/nezha/wonder/include/wonder/wondertap.h` + `mac80211.ko` CRCs + `vmlinux.btf`, following the same open-source Qualcomm/OPLUS `wonder` bridge contract).
  - Make `wonder/0003` (`dp_tx_set_metadata_passthru`) **dual-mode** so it cleanly supports **both** `wonder.ko` (`wonder_txd` in `skb->cb`) and our `owly` standalone `AF_PACKET` raw-802.11 path without breaking Phase 1!
- **Gate QS-2 (Quick Share Extension / `mosey` Staging & Capture):**
  - Test user-staged (never committed to git!) `com.google.android.mosey` / `mosey_server` + KSU SELinux `vendor_service_contexts` overlay + GMS Quick Share enablement on China ROM.
  - **Double payoff:** Even if China ROM GMS quirks make full daily-driver Quick Share tricky, running `mosey_server` once on `nezha` lets us capture **`nlmon0` + OTA Ch 149 pcaps** of Google's official Qualcomm Wondertap AWDL stack — directly revealing how Google drives TX rates, channel switching, and Block Ack to push `owly` TX speed even higher!

### Track 3C — Native Xiaomi Share (`com.miui.mishare.connectivity`) Integration
On HyperOS 4 China ROM, **Xiaomi Share** is the primary system share bar inside Gallery, Files, and every app's share sheet.

**Phased Feasibility Gates (Track 3C):**
- **Gate XS-0 (On-Device HyperOS 4 Recon):**
  - Inspect `com.miui.mishare.connectivity`, `com.xiaomi.mi_connect_service`, and `com.android.intentresolver` via `adb shell dumpsys package` and `settings list system/global/secure`.
  - Check whether HyperOS 4 (`OS4.0.7.0.XPACNXM`) already ships Xiaomi's newer HyperOS 4 **"Transfer with Apple Devices"** hooks/UI (seen on Xiaomi 18 Pro Max / 17T Pro) or hidden feature flags/props!
  - Identify exact `Settings` keys / broadcasts emitted when Xiaomi Share is toggled on/off or when the HyperOS Share Sheet opens.
- **Option XS-1 (Hook-Free Integration — Default in Core Module):**
  - Direct Share targets (Track 3A) + Xiaomi Share toggle sync + unified received-file UX (`DCIM/AirDrop` / `Download/AirDrop` or optional `Download/MiShare` alignment).
- **Option XS-2 (Optional LSPosed/Zygisk Add-on Module — True Native MiShare Bar Injection):**
  - Keep the core KernelSU module **100% LSPosed-free**; ship Xiaomi Share UI injection as an **optional companion Xposed/LSPosed module** (using **DexKit** bytecode signature lookup instead of brittle hardcoded obfuscated class names so it survives HyperOS app updates):
    1. **Discovery hook:** When the HyperOS Share Sheet opens and `com.miui.mishare.connectivity` starts scanning, trigger `airdropctl` BLE wake + AWDL browse via existing UID-hardened IPC.
    2. **Peer injection hook:** Inject discovered Apple peers (`peers.jsonl` / `/Discover`) directly into MiShare's horizontal device adapter (rendered with Apple/iPhone/MacBook/iPad icons alongside nearby Xiaomi devices!).
    3. **Send dispatch hook:** Intercept clicks on injected Apple peers, extract the Share Sheet's `List<Uri>`, and hand off directly to `AirDropTransferService` (zero-copy staging + Wondertap send) while reflecting live progress back in MiShare's peer tile / Hyper Island!
    4. **Receive UI option:** Optionally mirror incoming AirDrop ask/progress notifications in MiShare's native popup sheet style.

---

## 4. Recommended Execution Roadmap & Priorities

| Phase | Milestone | Scope | Exit Criteria |
|---|---|---|---|
| **P2-0** | **Clean Perf Baseline & Recon** | Reconnect `nezha` via ADB; cherry-pick `0023`/`0024`/`0020` (no coalesce sleep) + pure `bench_airdrop.sh` + `mkdir` lock + loud FW SHA warning; run `netblast` UDP ceiling + `owly` CPU profile + Gate QS-0 / XS-0 on-device recon. | Reproducible `n=5` pure baselines (Mac & iPhone), UDP ceiling known, `nezha` DT/MiShare/Quick Share facts logged. |
| **P2-1** | **AWDL TX Tuning Sprint** | Run single-variable A/B matrix: BBR + `initcwnd` on `awdl0` → `owly` `BURST_PAUSE_US` / `UNICAST_QUEUE` / `try_recv` cap / upload framing → Wondertap `data_retry_limit` / WMM VI `tid` / `SU_TXOP_BURST_LIMIT_US` / Short GI / `rate_adaptation` / `fw_fullset` → OTA pcap root-cause of `addba_ok=0`. | Every winning lever ≥5% pure MB/s gain verified with 0 drops, 0 SSR, and RX ≥52 MB/s intact. Target: **20–30+ MB/s TX** (or proven hardware/protocol ceiling documented). |
| **P2-2** | **Share-Sheet-Only Close-Range BLE UX** | Strict Apple `0x05` Continuity TLV parser + 2-stage `BALANCED → 1.5s LOW_LATENCY` confirmation burst + `-60 dBm` close default + live RSSI calibration meter + pocket/lockscreen guards + per-device 5 min snooze + auto-dismiss when Share Sheet closes. | Zero ambient false triggers at >2 m; >95% reliable prompt within 2 s when iPhone/Mac opens Share Sheet at ≤1 m; negligible idle battery drain. |
| **P2-3** | **Native Integration Tier 1 (Hook-Free)** | Android Direct Share targets (`ShortcutManagerCompat`) for top Share Sheet row + Xiaomi Share Control Center toggle sync + HyperOS 4 Hyper Island Live Updates polish + speculative staging. | 1-tap AirDrop peers directly in native HyperOS Share Sheet; Xiaomi Share toggle cleanly drives AirDrop receive; zero LSPosed dependency. |
| **P2-4** | **Deep Native Integration (Quick Share `wonder.ko`/`mosey` & Optional MiShare LSPosed)** | Parallel R&D based on Gate QS-0 & XS-0 findings: **(a)** RAM-only `wonder.ko` + dual-mode `0003` + Quick Share Extension (`mosey`) probe + `nlmon0` capture; **(b)** Optional DexKit-based LSPosed module injecting Apple peers directly into `com.miui.mishare.connectivity`'s Share Sheet bar. | Either native Quick Share ↔ AirDrop working on real WCN7851 hardware, or native MiShare bar injection working cleanly as an opt-in add-on — while core `owly` + Wondertap stack remains rock-solid. |

---

## 5. Safety & Repository Invariants (Carry Over Unchanged)
- **Strictly RAM-only `.ko` & boot-loop-guarded firmware mount:** Never touch `/boot`, `/vendor`, or `/vendor_dlkm`. Every `.ko` build passes `0` CRC mismatches + `18/18` BTF struct layout parity (`scripts/nezha/check_vs_stock.sh`).
- **No proprietary blobs in git:** Neither OnePlus `amss20.bin`/`phy_ucode20.elf` nor Google `mosey_server`/`com.google.android.mosey` APKs may ever be committed to this repository.
- **No unverified claims:** Never mark a TX lever, BLE threshold, or native hook as working without on-device `nezha` verification receipts.
- **CI hygiene:** Keep experimental kernel patches out of the default `patches/nezha/wonder/*.patch` glob until A/B-proven; use `[skip ci]` on docs-only commits.
