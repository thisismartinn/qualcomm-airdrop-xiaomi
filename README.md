# qualcomm-airdrop-xiaomi — `nezha-wonder-exp`

**Native Apple AirDrop via Qualcomm Wondertap (`CONFIG_WONDER_SUPPORT=1` + `CONFIG_DRIVER_PASSTHRU_MODE=1`) on the Xiaomi 17 Ultra (`nezha`, SM8850 / WCN7851 `peach_v2`, HyperOS `OS4.0.7.0.XPACNXM`, kernel `6.12.69`, KernelSU).**

Zero modifications to `/vendor`, `/vendor_dlkm`, or `/boot` — strictly RAM-only `.ko` + boot-loop-guarded KernelSU `post-fs-data.sh` firmware bind-mount.

## Verified Status & Benchmarks
- **Firmware:** OnePlus 15 EU (`CPH2747_17.0.1.203`) `amss20.bin` (`WLAN.GNG.2.0-01536`, `7,475,264` B, Qualcomm common signing key) bind-mounted over `/vendor/firmware_mnt/image/peach/amss20.bin` while keeping `nezha`'s own `bd_p1.elf` and `regdb_xiaomi.bin`. Boots cleanly (`FW:2.0.0.0.32767.29 HW:PEACH_V2`) with 0 ucode/MHI/SSR errors. *(Stock `nezha` `amss20.bin` `WLAN.GNG.2.0-01294.3` lacks Wondertap handlers.)*
- **Throughput (Ch 149 / `5745 MHz`, `bw=80`, `mtu 8192`, `OWLY_VHT80=1 OWLY_AMSDU=1 OWLY_ADDBA=1`, 0 drops / 0 SSRs):**
  - **Send → iPhone 8 (32 MiB, VHT80 MCS7 NSS2):** **13.49 MB/s** (`108 Mbps`, `2.49 s` pure) — **14× faster** than legacy NDI+monitor.
  - **Receive ← MacBook Pro (55.5 MB, HE80 MCS9 NSS2):** **19.25 MB/s** (`154 Mbps`, `2.89 s` pure).
- **Coexistence & Daily-Driver:**
  - DBS coexistence verified in both directions (2.4 GHz `wlan0` + 5 GHz Ch 149 `wondertap0`, and 5 GHz `wlan0` + 2.4 GHz Ch 6 `wondertap0`, 0% packet loss).
  - Full cold-reboot persistence verified: `post-fs-data.sh` bind-mounts `amss20.bin` (with `fw_pending`/`fw_skipped` boot-loop guard), `service.sh` clears `fw_pending` and loads `qca_cld3_peach_v2-wonder.ko` in RAM, and `airdropctl` auto-detects `wondertap0` + enables `OWLY_VHT80=1 OWLY_AMSDU=1 OWLY_ADDBA=1`.
  - Received files save consistently to `Download/AirDrop` (photos & videos routed to `DCIM/AirDrop`).

## Key Patches
- `patches/nezha/wonder/0001-qcacld-3.0-nezha-wonder-probe.patch` — `wonder_probe` (`0`/`1`/`2`), `wonder_freq`, `wonder_bw` (default `80`), `wonder_phy`, `wonder_mcs`, `wonder_nss`, `wonder_cc`, `wonder_mac`, AWDL BSSID `00:25:00:ff:94:73`.
- `patches/nezha/wonder/0002-qcacld-3.0-nezha-wonder-policy-mgr-coex.patch` — `PM_PASSTHRU_MODE` in `policy_mgr` PCL for DBS coexistence.
- `patches/nezha/wonder/0003-qca-wifi-host-cmn-nezha-wonder-tx-meta-from-80211.patch` — direct 802.11 MAC parsing from `AF_PACKET` (`owly`), `peer->bss_peer = 1`, `DP_TX_DESC_FLAG_FAST`, and `raw_mode_war` WEP-bit SWAR for raw A-MSDU QoS Data frames.
- `patches/0017-owly-standalone-amsdu-batch.patch` — opt-in `OWLY_AMSDU=1` (with up-to-8-packet TAP burst coalescing) and `OWLY_ADDBA=1` in `owly standalone`.

## CI Artifacts (`nezha-build.yml`)
Each run publishes a draft release (`nezha-wonder-<sha>-<run>`) containing:
- `qca_cld3_peach_v2-wonder.ko` (+ ABI & BTF verification JSONs)
- `owly-aarch64-musl` (static ARM64 binary with A-MSDU batching & ADDBA)
- Companion Android APK (`*.apk`)
- `SHA256SUMS`

## Credits
Built on `nezha-port` and **[`th0rgal/razr-airdrop`](https://github.com/th0rgal/razr-airdrop)**, **[`t4t5/omdrop-owl`](https://github.com/t4t5/omdrop-owl)**, **[`seemoo-lab/owl`](https://github.com/seemoo-lab/owl)**, and **[`namvunhatle/metroid-airdrop`](https://github.com/namvunhatle/metroid-airdrop)**.
