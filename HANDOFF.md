# Handoff — Motorola SM8750 reference device Native AirDrop (`owly` / AWDL)

## Final Objective — ACHIEVED & HARDWARE-VERIFIED (2026-11-27)
Run native Apple AirDrop (`owly` / AWDL) on the USB-connected **Motorola SM8750 reference device** (`leap_geuw`, Snapdragon 8 Elite SM8750, WCN7851 `peach_v2` Wi-Fi 7 chipset, Android 15 kernel `6.6.46-android15-8-gdc5d78f28e6b-ab12946690-4k`) **concurrently with normal Wi-Fi (`wlan0`)**, using a patched `qca_cld3_peach_v2-awdl.ko` loaded dynamically in RAM from `/data/local/tmp/awdl/` (zero modification to `/vendor`, `/vendor_dlkm`, or `/boot`).

---

## Gate Summary (All Gates Complete)

1. **Gate 0 — RF Oracle & Stock Driver Recon (`PASS`)**
   - Stock driver `qca_cld3_peach_v2.ko` (`5.2.1.114E`) blocks vendor-specific AWDL `00:17:f2` Action frames in host `cfg80211_mgmt_tx`.
   - Safe RAM-only `rmmod`/`insmod` lifecycle confirmed with automatic `wlan0` re-association.

2. **Gate 1 — Stock Baseline Out-of-Tree Rebuild & ABI Parity (`PASS`)**
   - **Root cause of `-5` (`-EIO`) in `__hdd_soc_probe`**: Motorola's mixed-build vendor fragments (`sun_perf.config`, `moto-sun.config`, `moto-sun-leap.config`) enable `CONFIG_NL80211_TESTMODE=y` and `CONFIG_CNSS2_SSR_DRIVER_DUMP=y`. Without `CONFIG_NL80211_TESTMODE=y`, `struct cfg80211_ops` shrank from **1032 B** to **1016 B**, shifting every ops pointer after `.testmode_cmd` by 16 bytes so `wiphy_register()` rejected `.add_key && !.del_key` with `-EINVAL` (`-22`), mapped to `-EIO` (`-5`) by `cds_open()`.
   - **Fix**: Added vendor config fragments under `stock-artifacts/`, merged them in `scripts/build/build_all.sh`, aligned `scripts/build/gen_ddk_kbuild.py`, and enforced `cfg80211_ops == 1032`, `net_device_ops == 664`, `wlan_drv_ops == 704`, `pld_pcie_ops == 168`, and 1,209 `modversions` CRCs in `scripts/build/verify_ko_abi.py`.
   - **Receipt**: `reports/20261127T193835Z_gate1-verify.md` (`qca_cld3_peach_v2-baseline.ko` `SHA-256: 5f4bf5b8c65beb1bc0707ab39249656531c828dec1f6065c77d9d264a3836c63`, 0 `WARN`/`BUG`, 0% ping loss).

3. **Gate 2 — Concurrent `wlan0` STA + `awdlmon0` / `awdl0` AWDL Link (`PASS`)**
   - **Cross-band DBS coexistence**: `wlan0` STA associated on 5 GHz (`5180 MHz`, 11ax) concurrently with `awdlndi0` (`WMI_VDEV_TYPE_NDI=7`) + `awdlmon0` (`ARPHRD_IEEE80211_RADIOTAP`, MTU 8192) on AWDL social channel 6 (`2437 MHz`, 2.4 GHz), with WCN7851 hardware 802.11 ACK filter armed via `WMI_VDEV_ADD_MAC_ADDR_TO_RX_FILTER_CMDID` (`rx_flt=1/1(1)`).
   - **Key kernel fixes in `patches/0001` & `0002`**:
     - Distinct locally-administered SME session MAC on `awdlndi0` (`mac[4] ^= 0x80`) so `awdlmon0` owns `awdl_mac` without `sme_check_for_duplicate_session` rejection.
     - Proper `osif_vdev_sync` registration (`wiphy_dev`) and `is_virtual_iface = true` before `hdd_close_adapter` so Linux 6.6 `wlan_cfg80211_unregister_netdevice` tears down cleanly with zero reboots/panics.
     - `netif_tx_wake_all_queues` on `awdlmon0` open & flow-control wake so all 16 netdev TX queues drain without manual XPS pinning.
     - Silent skip of non-raw Ethernet-decapped MSDUs under `NO_RX_PKT_HDR_TLV` on Peach (`dp_rx_mon_dest_1.0.c`).
   - **Key userspace fixes in `patches/0004-omdrop-owl-android-standalone.patch`**:
     - `owly standalone` subcommand driving `owly_radio::native::Native` directly on `awdlmon0` + `/dev/net/tun` (`awdl0`) without D-Bus, Polkit, or `nl80211`.
     - `cfg.qos_data = true` (`fc::QOS_DATA = 0x0088`) so 100% of IPv6/TCP/mDNS frames traverse WCN7851's `wma_awdl_bridge_xmit` (`33,691 / 33,691` completed, `tx_drop = 0`).
     - `cfg.accept_psf_peers = true`, dual-port `/Discover` (`8770` + `8771`), and automatic Android IPv6 RPDB policy routing (`table 250` prio `100`/`101`).
   - **Receipts**: `reports/20261127T213434Z_gate2-gate3-qosdata.md` & `reports/20261127T215820Z_final-ko-stage.md` (mutual OTA AWDL peer sync between reference device `02:17:f2:60:00:02` and `m2air` `1e:57:dc:e0:54:d7`, bidirectional IPv6 TCP/TLS & mDNS over `awdl0`, while `wlan0` maintains 0% packet loss; note that `m2air`'s Broadcom firmware drops unsolicited host-initiated ICMPv6 Echo Requests on its own TX side while passing all multicast and TCP/TLS data).

4. **Gate 3 — End-to-End Native Apple AirDrop File Transfer (`PASS`)**
   - Full native AirDrop HTTPS/TLS transfer over AWDL IPv6 (`fe80::17:f2ff:fe60:2%awdl0` -> `[fe80::1c57:dcff:fee0:54d7%awdl0]:8771`) while `wlan0` remained associated on `5180 MHz` (`192.168.1.185`, 0% ping loss):
     - Bonjour `_airdrop._tcp.local` discovery -> `POST /Discover` (`200 OK`) -> `POST /Ask` (`200 OK`) -> `POST /Upload` (`200 OK`, `65,887 B` CPIO/gzip `dvzip` stream).
     - Payload `razr_airdrop_gate3_proof.bin` (`65,602` bytes) verified byte-for-byte identical on both devices (`SHA-256: ba8eeca1e1ab493a1fbc04b571873bbe0911672c4bfbf3466bdf069fc4c766b4`).
   - **Receipt**: `reports/20261127T213434Z_gate2-gate3-qosdata.md`.

---

## Published Branches & Artifact Hashes (`Th0rgal/razr60-ultra-pif`)
- **Source / Patches / Build Scripts**: branch `feat/awdl-airdrop`
- **Prebuilt `.ko` & Static ARM64 Binaries (`45f31ef`)**: branch `feat/awdl-airdrop-bins`
  - `qca_cld3_peach_v2-baseline.ko`: `5f4bf5b8c65beb1bc0707ab39249656531c828dec1f6065c77d9d264a3836c63`
  - `qca_cld3_peach_v2-awdl.ko`: `dd13831f6b1af84432a2330934cbcdd249614f362359d129136e2e5b9a3c25a1`
  - `owly-aarch64-musl`: `d40edbf6b013e18c989c852ef765e4c0bc6a6cc04b5999ab54eb01d50afe3c3f`

## Quick On-Device Usage (RAM-Only under `/data/local/tmp/awdl/`)
```sh
# 1. Load patched module in RAM (stock /vendor_dlkm untouched)
/data/local/tmp/awdl/awdl_up.sh load

# 2. Bring up concurrent awdlmon0 on channel 6 (2437 MHz) alongside 5 GHz wlan0
/data/local/tmp/awdl/awdl_up.sh up

# 3. Start userspace AWDL daemon (creates awdl0 TAP + Android IPv6 RPDB rules)
HOME=/data/local/tmp/awdl /data/local/tmp/awdl/owly-aarch64-musl standalone \
  --monitor awdlmon0 --tap awdl0 --channel 6 --mac 02:17:f2:60:00:02 --name "reference device" &

# 4. Browse / Send / Receive AirDrop files concurrently with Wi-Fi
HOME=/data/local/tmp/awdl /data/local/tmp/awdl/owly-aarch64-musl browse --iface awdl0 --no-ble
HOME=/data/local/tmp/awdl /data/local/tmp/awdl/owly-aarch64-musl send --iface awdl0 --no-ble /path/to/file
HOME=/data/local/tmp/awdl /data/local/tmp/awdl/owly-aarch64-musl receive --iface awdl0 --dir /sdcard/Download --accept

# 5. Clean teardown
killall owly-aarch64-musl
/data/local/tmp/awdl/awdl_up.sh down
```
