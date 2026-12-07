# Xiaomi 17 Ultra (`nezha`, SM8850 / canoe) port

**Status: HARDWARE-VERIFIED (Gates 0–3 PASS on `nezha-b36ebd3-13`).**
Bidirectional native Apple AirDrop (`owly` + `qca_cld3_peach_v2-awdl.ko`, RAM-only from `/data/local/tmp/awdl/`, zero `/vendor` or `/boot` modifications) is working concurrently with 5 GHz `wlan0` Wi-Fi.

## Target (as read from the phone, not by this repo)

| | |
|---|---|
| Kernel | `6.12.69-android16-6-g43b5ab7e247d-abogki561813157-4k`, 4K pages, VA_BITS=39, `MODVERSIONS=y`, `MODULE_SIG=y` (not forced) |
| vermagic | `6.12.69-android16-6-4k SMP preempt mod_unload modversions aarch64` |
| Stock Wi-Fi module | `qca_cld3_peach_v2.ko`, driver `5.2.1.146N`, Android clang 19.0.1 (r536225) |
| Stock depends | powerinsight_interface, cfg80211, cnss_prealloc, qcom_iommu_util, ipam, sched-walt, qcom_va_minidump, cnss_nl, hwid, cnss_utils, cnss2, rproc_qcom_common, qmi_helpers |

## What was built from what

Xiaomi has not published `nezha` sources. The closest published match is used:

| Role | Source | Why |
|---|---|---|
| wlan driver | `MiCode/vendor_qcom_opensource_wlan` `shuntian-x-oss` @ `ef048ab` (Pad 9 Pro, Android 17) | Driver is **5.2.1.146N, identical to the phone**. The 17/17 Pro/17 Pro Max branch (`popsicle-w-oss`) is only 5.2.1.137C and lacks `DRIVER_PASSTHRU_MODE`. |
| Kernel config | `artifacts/nezha-stock/device_config.gz` (pulled from `/proc/config.gz` on the phone), with `MiCode/Xiaomi_Kernel_OpenSource` `popsicle-w-oss` (`canoe_perf.bzl` + `popsicle_perf.bzl`) kept as fallback if `device_config.gz` is absent | Exact device kernel config, plus minimal module-build overrides (`CFG80211=m`, `NL80211_TESTMODE=y`, `ARM_SMMU=m`, `DEBUG_INFO_BTF=n`, `MODULE_SIG_ALL/PROTECT=n`, `TRIM_UNUSED_KSYMS=n`). |
| Vendor headers | `MiCode/Xiaomi_Kernel_OpenSource` `shuntian-x-oss` (`include/`, e.g. `linux/qcom-iommu-util.h`) | Header-only, Android 17 generation. |
| Kernel core | `https://android.googlesource.com/kernel/common` branch `android16-6.12-2026-03` (**exact 6.12.69**) | Matches the device's `6.12.69` kernel version directly (the phone runs Xiaomi's OGKI build `6.12.69-android16-6-g43b5ab7e247d-abogki561813157-4k`). |
| Vendor CRCs | `artifacts/nezha-stock/vendor_exports.json` (extracted from the phone's `/vendor_dlkm/lib/modules/*.ko`) | Supplies exact stock CRCs for `cfg80211`, `cnss2`, `ipam`, `cnss_utils`, `cnss_nl`, and `cnss_prealloc` via `nezha_vendor_symvers.py`. |
| IPA headers | `MotorolaMobilityLLC/kernel-msm-techpack-dataipa` `MMI-V2VL35.42-60-14` @ `53823cd` | Xiaomi dataipa unavailable; needs a shim (below). |
| Compiler | Android clang r536225 in CI (`nezha-build.yml` downloads it and sets `CLANG_DIR`); Ubuntu `clang 19.1.1` fallback for local runs | Matches the stock module's Android clang 19.0.1 (`r536225`, commit `b3a530ec...`). |

## Build

```bash
scripts/build/build_nezha.sh            # STAGES="fetch kernel baseline awdl"
# outputs under $WORK_DIR/out (default ./work-nezha/out):
#   qca_cld3_peach_v2-baseline.ko / -awdl.ko, *.abi.json, SHA256SUMS, sources.txt
```

Needs ~25 GB disk, clang-19/lld-19/llvm-19, bison, flex, libssl/libelf/libdw dev, python3, pahole.
The reference kernel build (`vmlinux`, `modules_prepare`, `net/rfkill/rfkill.ko`) takes ~20–30 min in CI; it supplies
`KOUT/Module.symvers` (`vmlinux` CRCs) and the module build flags, while vendor module CRCs come from `vendor_exports.json`.
CI: `.github/workflows/nezha-build.yml` builds it, runs `scripts/nezha/check_vs_stock.sh` (`out/abi_diff.json`), and attaches
the `.ko`, ABI JSONs, diff, APK, and hashes to a **draft release** (nothing binary is committed).

Baseline (unpatched) result: driver `5.2.1.146N`, vermagic matches the device string exactly.

## Adaptations to the build pipeline (vs the reference device `build_all.sh`)

- `gen_ddk_kbuild.py`: `--kernel-version` (Kconfig `KERNELVERSION`, was hard-coded 6.6.46), canoe target, `_private_ipaths`,
  8th feature-grep flag (`CFG80211_SETUP_LINK_RECONFIG_SUPPORT`), `-Wno-enum-compare`, `CONFIG_IPA3=y` (Kleaf gets it from the
  `ipam` dep; without it IPA headers fall to broken stubs), optional `--wonder`.
- Stock reference device `Module.symvers` is not available for nezha. CRCs for `vmlinux`-exported symbols come from the reference kernel
  build (`net/rfkill/rfkill.ko` triggers `modpost` to emit `KOUT/Module.symvers` without pulling in ACK's `cfg80211.ko`), while
  vendor module CRCs (`cfg80211`, `cnss2`, `ipam`, `cnss_utils`, `cnss_nl`, `cnss_prealloc`) are generated into
  `KBUILD_EXTRA_SYMBOLS` from `artifacts/nezha-stock/vendor_exports.json` via `scripts/build/nezha_vendor_symvers.py`.
- **Kernel config:** seeded from `artifacts/nezha-stock/device_config.gz`, with `NL80211_TESTMODE=y` (changed `cfg80211_ops`
  size on reference device), `CFG80211=m`, `CONFIG_ARM_SMMU=m` (needed for `qdf_iommu_domain_get_attr`), `LTO_NONE`, `CFI_CLANG=y` kept
  (modules must carry kcfi preambles), `MODULE_SIG_ALL/PROTECT` off, and `DEBUG_INFO_BTF` **off** (see below).
- **IPA shim** (`scripts/build/nezha-compat/`): the Motorola IPA headers lack `ipa_wdi_get_outstanding_buffers` and
  `struct ipa_wdi_outstanding_buffs`. Verified against stock `ipam.ko` (`ipa3_get_outstanding_buffers_wdi3` writes `u32` at
  `+0x0` and `u32` at `+0x4`, nothing else) and stock `qca_cld3_peach_v2.ko` — layout is **exact** and CRC comes from
  `vendor_exports.json`.

### BTF
`pahole` 1.25 (Ubuntu 24.04) fails on 6.12 vmlinux (`Reached the limit of per-CPU variables: 4096`, `FAILED: load BTF`).
BTF does not affect module ABI, struct layout or modversion CRCs (`CONFIG_GENDWARFKSYMS` uses DWARF). Disabled for the reference
kernel only. If the stock module carries a `.BTF` section, ours does not (harmless to load; shows up in the diff).

## Patches (`patches/nezha/`)

Paths are relative to the wlan repo root (`a/qcacld-3.0/...`, `a/qca-wifi-host-cmn/...`); apply with `git apply` from there.

| Patch | Origin | Port notes |
|---|---|---|
| `0001-qcacld-3.0-nezha-concurrent-awdl` | reference device `0001` | All hunks kept. Applied with offsets (up to +263 lines). One hunk rejected and was re-inserted by hand: the `hdd_awdl_ndi_create/destroy` block appended after `hdd_ndp_peer_departed_handler()` in `wlan_hdd_nan_datapath.c` (trailing context changed). No source change was needed to compile on 6.12 / this qcacld. |
| `0002-qca-wifi-host-cmn-nezha-awdl-mon-coexist` | reference device `0002` | One hunk re-applied by hand in `dp_mon_filter.c`: the guard `dp_mon_skip_filter_config(soc)` is now `dp_mon_mode_local_pkt_capture(soc)`. Intent unchanged (AWDL monitor filter path on peach). |
| `0003-qcacld-3.0-nezha-awdl-bw-he` | **new** (performance) | Adds `awdl_bw` (20/40/80/160, default **20** = old behaviour). Previously the TX `bw_mask` and monitor channel width were hard-coded to 20 MHz. Width applies on 5 GHz only. `awdl_phy=4` (HE) already works through `BIT(phy)`; description updated. |
| `0004-qcacld-3.0-nezha-awdl-tx-submit-retry` | **new** (reliability) | Retries a failed submit (`E_FAILURE`/`E_RESOURCES`) of unicast `0x0088` QoS data up to 10 times (0.5-1.5 ms apart); adds `tx_retry=` to `awdl_status`. Not applied to Action frames. Effect on throughput/stability not established. |
| `0005-qca-wifi-host-cmn-nezha-awdlmon-cfg-debug-log` | **new** (debug only) | `AWDLMON_CFG:` logging in `dp_mon_ht2_rx_ring_cfg()` for the 2.4 GHz unicast RX stall. No behaviour change. |
| `0006-qcacld-3.0-nezha-awdl-guard-unsafe-params` | **new** (safety) | `awdl_bw` above 40 MHz and `awdl_amsdu` above 0 are refused unless `awdl_allow_unsafe=1` (both crashed the WCN7851 firmware). |
| `0007-qcacld-3.0-nezha-awdl-tx-heartbeat-diagnostics` | **new** (debug only) | One `AWDLHB:` dmesg line per ~5 s while frames flow: queue depth, `NETDEV_TX_BUSY` count, first-submit failure types, enqueue-to-worker wait, `wlan_mgmt_txrx_mgmt_frame_tx()` duration. No behaviour change; to find the TX bottleneck. Not yet built in CI or tested on a device. |

Hunk intent retained from the reference device work: concurrent NDI + monitor vdevs, raw `00:17:f2` action and `0x0088` QoS-data TX
bypass, `WMI_VDEV_ADD_MAC_ADDR_TO_RX_FILTER_CMDID` HW-ACK filter, MAC slot lifecycle, `awdl_*` module parameters
(`/sys/module/qca_cld3_peach_v2/parameters/awdl_*`).

Not verified: that the new qcacld mgmt/data TX or monitor paths still behave like 5.2.1.114E at runtime. Only compilation
is proven. The 146N DP code has differences (`dp_mon_mode_local_pkt_capture`, wondertap/passthru hooks in `dp_tx.c`,
`wlan_dp_txrx.c`) that the AWDL TX bypass and monitor filter may interact with.

## Performance ("native level") — what is and is not done

Existing knobs (from the reference device patch, all runtime module parameters): `awdl_rate_mbps` (OFDM 6..54, **default 6**),
`awdl_phy` (0 OFDM / 2 HT / 3 VHT / 4 HE), `awdl_mcs`, `awdl_nss`, `awdl_amsdu` (0/1/2), `awdl_amsdu_bytes`,
`awdl_attempts`. New: `awdl_bw`. Defaults are conservative because they were tuned for correctness on reference device.
**No throughput has been measured on any Xiaomi device**, so "native speed" is not claimed. A candidate profile to *try*
on-device: see the measured profiles in `gate3_nezha_throughput_report.md` (branch `bug-report`): `awdl_freq=5745 awdl_bw=20 awdl_phy=3 awdl_mcs=8
awdl_nss=2 awdl_amsdu=0` ran about 20x faster than baseline with 0 drops. **`awdl_bw=80` and `awdl_amsdu>0` crash the WCN7851 firmware** (SSR; `bw=80`
also panicked the kernel during teardown). Patch 0006 refuses them unless `awdl_allow_unsafe=1`.

Reference projects looked at (read-only):
- `34306/AirDropVivoCN`: Vivo X300 Ultra, root + KernelSU scripts; its README says nothing about drivers, bands or throughput. Nothing was transferable.
- `thelok1s/mosey-extended`: Google Quick Share "wonder" interop on Pixel/Broadcom; on other phones it provides a virtual phy with
  no RF I/O. Not applicable to this approach.

**Wondertap status:** the Xiaomi wlan tree contains Google's `wlan_hdd_wondertap.c` (fixed TX rate/BW up to 320 MHz,
frame filter, set-freq via `pld_set_vendor_wonder_priv_data`), compiled only when built with `CONFIG_WONDER_SUPPORT` (default
off here). Stock `qca_cld3_peach_v2.ko` does **not** include it (`strings | grep -i wonder` is empty; see `docs/NEZHA-CHECKS.md`),
**however** stock `cnss2.ko` *does* export `cnss_set_vendor_wonder_priv_data` (`0x263061b2` in `vendor_exports.json`). Testing a
`--wonder` build against stock WCN7851 firmware remains a potential future experiment once a baseline/AWDL `.ko` loads cleanly.

## CI result and ABI diff (run `nezha-port` @ `bcfb8ab`, draft `nezha-bcfb8ab-7`)

Workflow `.github/workflows/nezha-build.yml`: jobs `ko`, `apk`, `release` all succeeded; the **draft** release `nezha-bcfb8ab-7`
holds `qca_cld3_peach_v2-{baseline,awdl}.ko` + `.abi.json`, `abi_diff.json`, `kernelrelease.txt`, `sources.txt`, `SHA256SUMS`,
and `razr-airdrop-debug.apk`. No binaries are committed to git.

`scripts/nezha/check_vs_stock.sh qca_cld3_peach_v2-awdl.abi.json`:

| Check | Result |
|---|---|
| vermagic | match (`6.12.69-android16-6-4k SMP preempt mod_unload modversions aarch64`) |
| `ops_object_sizes` | match (`cfg80211_ops` 1048, `wlan_drv_ops` 144/720, `pld_pcie_ops` 168) |
| `struct module` size | 1600 vs 1600 |
| `vmlinux.btf` struct sizes | all 14 compared core structs (`device`, `net_device`, `sk_buff`, `wiphy`, `wireless_dev`, `pci_dev`, etc.) match byte-for-byte |
| Vendor module CRCs (152 symbols) | **152 / 152 matched (0 mismatches)** across `cfg80211`, `cnss2`, `ipam`, `cnss_utils`, `cnss_nl`, `cnss_prealloc` (`depends=` lists all 6) |
| **CRC mismatches (`vmlinux`)** | **203** (down from 252; every primitive-only symbol matches, every struct-taking `vmlinux` symbol mismatches) |
| imported by stock, missing in ours (`only_in_a`) | **24** (down from 118; mostly Xiaomi-proprietary `powerinsight_*`/`hwid`/`walt_*` plus `qmi_*`/`qcom_*`) |
| `abi_compatible_by_these_checks` | **false** |

Interpretation: switching to exact ACK `6.12.69` (`android16-6.12-2026-03`), `device_config.gz`, and `vendor_exports.json`
resolved all 152 vendor module CRCs and cut `only_in_a` from 118 to 24. Run `e30cad8` (`nezha-e30cad8-8`, without
`KBUILD_GENDWARFKSYMS_STABLE=1`) increased mismatches from 203 → 208 (0 improved), proving the device kernel **was** built with
`--stable` and the remaining 203 `vmlinux` mismatches come from Xiaomi's unpublished OGKI kernel patches (`abogki561813157`)
affecting the recursive `gendwarfksyms` type graph. Commit `e1d7b85` (CI run `47363260751`, in progress) restores
`KBUILD_GENDWARFKSYMS_STABLE=1`, adds a field-by-field BTF struct-offset gate (`scripts/build/nezha_btf_check.py` against
`artifacts/nezha-stock/device_btf_layouts.json`), and overlays exact stock CRCs (`scripts/build/nezha_stock_symvers.py`) only
after all 18 core structs pass offset verification.

## Resources

| What | Where |
|---|---|
| Stock module ABI dump | `artifacts/nezha-stock/stock_qca_cld3_peach_v2.abi.json` |
| Device kernel config, BTF struct layouts & vendor export CRCs | `artifacts/nezha-stock/device_config.gz`, `device_btf_layouts.json`, `vendor_exports.json` (+ `nezha_btf_check.py`, `nezha_stock_symvers.py`, `nezha_vendor_symvers.py`) |
| Private device artifacts (stock + vendor `.ko`, `config.gz`, `vmlinux.btf`) | `thisismartinn/nezha-device-artifacts` (private; vendor binaries, do not publish) |
| Android clang r536225 in CI | built directly on `nezha-port` (old `nezha-clang-r536225` branch merged & deleted) |
| Draft releases with the CI `.ko`/APK | latest: `nezha-e30cad8-8` (draft; `e1d7b85` run `47363260751` in progress) |
| Check procedures | `docs/NEZHA-CHECKS.md`, `scripts/nezha/check_vs_stock.sh` |
| Wondertap | `DRIVER_PASSTHRU_MODE` needs `CONFIG_WONDER_SUPPORT`; present in the source, absent in stock `qca_cld3_peach_v2.ko` (though `cnss2.ko` exports `cnss_set_vendor_wonder_priv_data`); left off (`--wonder` opts in) |
| Reference projects | `34306/AirDropVivoCN`, `thelok1s/mosey-extended`: nothing directly transferable without working Qualcomm wondertap |
| Share sheet | the APK's `ShareActivity` handles `SEND`/`SEND_MULTIPLE` (`*/*`); read from source, not seen on a device |

## Known unverified / risks

1. **ABI vs the device module.** `bcfb8ab` had 203 `vmlinux` CRC mismatches (`e30cad8` without `--stable` had 208). Commit
   `e1d7b85` (run `47363260751`) verifies all 18 core structs field-by-field against `device_btf_layouts.json` and applies
   exact stock CRCs via `nezha_stock_symvers.py`. `wlan_hdd_cfg80211_ops` = 1048 B, `net_device_ops` = 720 B, `struct module` = 1600 B.
2. **Kernel source is ACK `android16-6.12-2026-03` (6.12.69), not Xiaomi's unpublished OGKI commit (`43b5ab7e247d`).**
   Field-by-field struct layout parity is enforced by `nezha_btf_check.py` against the device's `vmlinux.btf`.
3. **Compiler:** CI uses Android clang 19.0.1 r536225 (same as stock); local fallback uses Ubuntu clang 19.1.1.
4. **Vendor symbols:** `cfg80211`, `cnss2`, `ipam`, `cnss_utils`, `cnss_nl`, `cnss_prealloc`, plus `qmi_helpers`,
   `qcom_iommu_util`, `qcom_va_minidump`, and `rproc_qcom_common` are all supplied by `nezha_stock_symvers.py`.
5. **IPA shim struct layout (verified):** disassembled `ipa3_get_outstanding_buffers_wdi3` in stock `ipam.ko` and its caller in
   stock `qca_cld3_peach_v2.ko` — confirmed exact 2×`u32` layout (`+0x0` TX, `+0x4` RX). Risk closed.
6. **Struct layouts in `vmlinux.btf`:** 14 core struct sizes verified identical; `nezha_btf_check.py` in CI now checks exact
   member bit offsets across 18 core structs.
7. `MODULE_SIG=y` and `MODULE_SIG_PROTECT=y`: the `.ko` is unsigned (`MODULE_SIG_FORCE` is off); safe as long as
   `qca_cld3_peach_v2` is not in the kernel's `protected_module_names_list`.
8. Hashes depend on the toolchain and paths; the release's `SHA256SUMS` is authoritative for what CI built.

## Checking the open differences (local, with the stock module)

Run these against your stock `qca_cld3_peach_v2.ko`. Any CRC mismatch (step 1) means **do not load**.

1. **ABI diff** (CRCs, vermagic, ops sizes, `struct module` size):
   ```bash
   scripts/nezha/check_vs_stock.sh qca_cld3_peach_v2-awdl.abi.json
   ```
   (Or dump a different device's stock module first with `python3 scripts/build/nezha_abi_dump.py stock/qca_cld3_peach_v2.ko --out stock.abi.json`.)
   Built values to compare: `wlan_hdd_cfg80211_ops` 1048 B, `net_device_ops` 720 B, `struct module` 1600 B.
2. **Device kernel struct sizes** (only if the device kernel exposes BTF):
   ```bash
   adb shell su -c 'cat /sys/kernel/btf/vmlinux' > vmlinux.btf
   pahole -C cfg80211_ops,net_device_ops,wiphy,net_device vmlinux.btf
   ```
   Compare with `build_kernel_structs.sizes` in our JSON. If `cfg80211_ops` differs, check `zcat /proc/config.gz | grep NL80211_TESTMODE`
   (it changed the size on reference device).
3. **Compiler / kcfi:** `llvm-readelf -p .comment stock.ko` (CI builds use Android clang 19.0.1 r536225, matching stock). Compare
   `llvm-nm stock.ko | grep -c __cfi_` with ours; zero on either side is a red flag. Codegen differences are only settled by step 1
   showing no CRC mismatch.
4. **IPA shim:** `llvm-nm -u stock.ko | grep outstanding`. Stock imports `ipa_wdi_get_outstanding_buffers` (`0x736eca7b`, matched
   via `vendor_exports.json`).
5. **Missing-CRC symbols** (`qmi_*`, `qcom_*`; see risk 4): review `only_in_a`/`only_in_b` in the diff, and read the first `insmod`
   log for any "no symbol version" messages.
6. **Wondertap:** `strings stock.ko | grep -i wonder` (already verified absent on stock `nezha`).

## Gate 0 Results (On-Device Verified)

Full redacted recon, `iw list` combinations, `nl80211` probe, and `rmmod`/`insmod` logs are recorded in
`artifacts/nezha-stock/gate0_nezha_recon.txt`.

1. **ADB & Root:** `uid=0(root)` (`u:r:ksu:s0`), kernel `6.12.69-android16-6-g43b5ab7e247d-abogki561813157-4k`
   (`ro.build.fingerprint=Xiaomi/nezha/nezha:17/CP2A.260605.016/OS4.0.7.0.XPACNXM:user/release-keys`, `SM8850` / `canoe`).
2. **Stock Module & Firmware:**
   - `/vendor_dlkm/lib/modules/qca_cld3_peach_v2.ko` (`21411008` B, SHA-256 `202977cadf13b330a21838f3dd222cb0886eb0649d705937a778d7da69085f75`).
   - `vermagic`: `6.12.69-android16-6-4k SMP preempt mod_unload modversions aarch64`, `built_with: DDK`.
   - PCIe device `0x110e`, firmware `/vendor/firmware_mnt/image/peach/amss20.bin`, regdb `peach/regdb_xiaomi.bin` (24278 B), BDF `peach/bd_p1.elf` (125280 B), INI `/vendor/etc/wifi/peach_v2/WCNSS_qcom_cfg.ini`.
   - `iw` and `tcpdump` present in `/system/bin/`; `python3` not installed.
   - `iw list` confirms concurrent `managed` + `NAN` + `P2P-client`/`P2P-GO` (`total <= 3, #channels <= 3`), `managed` + `AP` + `NAN` (`total <= 3, #channels <= 3`), and `monitor <= 2`.
3. **Safe `nl80211` Probe (`scripts/gate0/nl80211_safe_probe.rs`, static `aarch64-unknown-linux-musl`):**
   - `--mode list`: enumerated `wlan0` (`ifindex=40`, `managed`, 2437 MHz), `p2p0` (`managed`), `p2p1` (`P2P-device`), `wifi-aware0` (`NAN`).
   - `--iface wlan0 --mode action --freqs 5220,5745,2437 --count 10`: `0/10` on all 3 channels with `ERR 107 (ENOTCONN)` and zero driver errors/panics — confirming stock `cfg80211` blocks unassociated category-127 Action frames (`00:25:00:ff:94:73`) on managed `wlan0` at the host check.
4. **Stock `rmmod` / `insmod` Lifecycle (RAM-only):**
   - `svc wifi disable` → `rmmod qca_cld3_peach_v2` (`RMMOD_RC=0`) → `insmod /vendor_dlkm/lib/modules/qca_cld3_peach_v2.ko` (`INSMOD_RC=0`) → `svc wifi enable`.
   - Clean PCIe/QMI/FW/IPA bring-up (`FW ready event received`, `IPA is ready`), zero SSR/watchdog or `MODULE_SIG_PROTECT` errors, and `wlan0` automatically recovered (`UP,LOWER_UP`).

## Gate 1–3 Results (On-Device Verified on `nezha-b36ebd3-13`)

All tests loaded strictly in RAM from `/data/local/tmp/awdl/` (`/vendor`, `/vendor_dlkm`, and `/boot` untouched):

1. **ABI & BTF Verification (`nezha-b36ebd3-13`):**
   - `BTF_LAYOUT_CHECK`: `all_offsets_match=True` (`18/18` core structs, `1,090/1,090` named member bit offsets match `vmlinux.btf`, 0 size/offset mismatches).
   - `overridden_vmlinux=0`: all `vmlinux` CRCs matched naturally once `CONFIG_DEBUG_INFO_BTF=y` + `pahole v1.29` kept `CONFIG_DEBUG_INFO_BTF_MODULES` and `CONFIG_SCHED_CLASS_EXT` enabled.
   - `ABI_COMPAT=True`, `CRC_MISMATCH=0`, `260/260` kernel callback kCFI preambles match stock, IPA shim (`2×u32`) verified exact against stock `ipam.ko`.
2. **Gate 1a & 1b (`qca_cld3_peach_v2-baseline.ko` & `-awdl.ko`, `awdl_enable=0`) — PASS:**
   - Required `-DCONFIG_QCOM_IOMMU_UTIL=1` so `cds_smmu_mem_map_setup()` enables IPA SMMU S1 mapping (`is_smmu_enabled: 1`, `opt_dp: enable pipes. Do not enable autonomy`).
   - `RMMOD_RC=0`, `INSMOD_RC=0`, `wlan0` associated on 5 GHz (`5260 MHz`), 10/10 pings 0% loss, all 21 `/sys/module/qca_cld3_peach_v2/parameters/awdl_*` files live, zero `WARN`/`BUG`/`CFI`/`arm-smmu`/`ipa_assert`.
3. **Gate 2 (Concurrent 5 GHz `wlan0` + 2.4 GHz Ch 6 `awdlmon0` DBS) — PASS:**
   - `awdlmon0` (`mon_vdev=4`, `ndi_vdev=3`) UP on Ch 6 (`2437 MHz`) with `rx_flt=1/1(1)`, capturing 13,241 packets (7.79 MB) simultaneously while `wlan0` (`5260 MHz`) maintained 10/10 pings with 0% loss (4.0 ms avg).
   - Clean teardown (`awdl_up.sh down`), 5/5 post-teardown pings 0% loss.
   - *Known issue under investigation:* when `wlan0` is on **2.4 GHz** (`2437 MHz`) rather than 5 GHz, `wlan0` loses unicast RX while `awdlmon0` is `UP` (recovers immediately on `awdlmon0 down`).
4. **Gate 3 (End-to-End Bidirectional Native Apple AirDrop) — PASS:**
   - `owly-aarch64-musl standalone` brought up `awdl0` (`fe80::17:f2ff:fe60:2/64`) + Android IPv6 RPDB rules (`table 250` prio `100`/`101`) and discovered native Apple AirDrop peers over HTTPS/TLS (`:8770`).
   - **Phone → iPhone:** 64 KB binary (`nezha_gate3_test.bin`) accepted & delivered (`65,813 / 65,813 B`, `SEND_RC=0`), `wlan0` 5/5 pings 0% loss (5.02 ms avg).
   - **iPhone → Phone:** 2.45 MB JPEG photo received cleanly to `/sdcard/Download/TrueShot_1796407573.jpg` (`2,453,433 B`), `wlan0` 10/10 pings 0% loss (5.28 ms avg).
   - All 5,347 TX frames across the session completed with 0 drops; clean teardown, zero `BUG`/`kCFI`/`arm-smmu`/`ipa_assert`.

## What remains

1. **Throughput tuning:** `awdl_bw=80` and `awdl_amsdu>0` are known to crash the firmware (see above); `awdl_bw=40` was crash-free but the iPhone did not answer `/Discover`. Root-cause the A-MSDU and 80 MHz SSRs before enabling them.
2. **2.4 GHz `wlan0` + `awdlmon0` coexistence:** patch 0005 re-adds `AWDLMON_CFG:` logging in `dp_mon_ht2_rx_ring_cfg()` (earlier version was dropped when 0002 was rewritten). Collect `dmesg | grep AWDLMON_CFG` with `wlan0` on 2.4 GHz and on 5 GHz before changing any code. Also: `airdropctl` forces AWDL to 2437 MHz when `wlan0` is on a different 5 GHz channel (avoids MCC; branch `claude-test`).
3. **Daily-driver packaging:** update `magisk-module` defaults (`Xiaomi 17 Ultra`) and package a flashable KernelSU/Magisk zip + companion APK in CI.

## VHT80 (removed from the module)

Patch 0008 (VHT80 NDI layout) is still in `patches/nezha/`, but the module no longer enables it: `awdl_bw=80` left the WCN7851
firmware in a bad state ("driver in a bad state, please reboot") and one run ended in a kernel panic. `airdropctl` always uses
20 MHz and deletes any stale `try_vht80` flag. Channel 149 (VHT MCS8 NSS2, 20 MHz) is the performance default.

## TX window (patch 0009, opt-in)

`awdl_tx_window` limits how many AWDL frames are in flight in the firmware (0 = unlimited, the default). A frame whose completion
does not arrive within 200 ms stops blocking the queue (`tx_win_to` in `awdl_status` counts these). Idea from metroid-airdrop
issue #18 (WCN7750). Enable for a test with `echo 4 > /data/adb/razr-airdrop/tx_window` and restart AirDrop; keep `awdl_amsdu=0`.

## Wondertap (`WMI_VDEV_TYPE_WIFI_PASSTHRU` / `wondertap0`) — Verified Daily-Driver

Stock `nezha` `amss20.bin` (`WLAN.GNG.2.0-01294.3`, `7,319,616` B) does not compile in Wondertap passthrough handlers, whereas OnePlus 15 EU (`CPH2747_17.0.1.203`) `amss20.bin` (`WLAN.GNG.2.0-01536`, `7,475,264` B, signed with the same Qualcomm common key) boots cleanly on `nezha` (`FW:2.0.0.0.32767.29 HW:PEACH_V2`) via a boot-loop-guarded KernelSU `post-fs-data.sh` bind-mount (`fw_pending`/`fw_skipped`) while keeping `nezha`'s own `bd_p1.elf` and `regdb_xiaomi.bin` untouched.

### Kernel & Userspace Patches (`patches/nezha/wonder/` + `patches/0017-*`)
1. `0001-qcacld-3.0-nezha-wonder-probe.patch`: exposes `wonder_probe` (`0`/`1`/`2`), `wonder_freq`, `wonder_bw` (default `80`), `wonder_phy`, `wonder_mcs`, `wonder_nss`, `wonder_cc`, and `wonder_mac`, targeting Apple AWDL BSSID `00:25:00:ff:94:73`.
2. `0002-qcacld-3.0-nezha-wonder-policy-mgr-coex.patch`: adds `PM_PASSTHRU_MODE` to `policy_mgr` PCL handling so `wondertap0` coexists with `wlan0` in DBS (2.4 GHz `wlan0` + 5 GHz Ch 149 `wondertap0`, or 5 GHz `wlan0` + 2.4 GHz Ch 6 `wondertap0`).
3. `0003-qca-wifi-host-cmn-nezha-wonder-tx-meta-from-80211.patch`: parses raw 802.11 MAC headers directly from `AF_PACKET` (`owly`) without `wonder.ko`'s 4-byte `struct wonder_txd`, sets `peer->bss_peer = 1` on the passthrough self-peer, keeps `DP_TX_DESC_FLAG_FAST`, and applies `raw_mode_war` WEP-bit SWAR for raw A-MSDU QoS Data frames.
4. `0017-owly-standalone-amsdu-batch.patch`: adds opt-in `OWLY_AMSDU=1` (with non-blocking up-to-8-packet TAP burst coalescing in `driver.rs`/`native.rs`) and `OWLY_ADDBA=1` in `owly standalone`.

### Hardware-Verified Benchmarks (Ch 149 / `5745 MHz`, `bw=80`, `mtu 8192`, 0 SSRs/errors)
| Direction & Peer | Settings | Payload | Pure Time | Pure Speed |
|---|---|---|---|---|
| **Send → iPhone 8** | VHT80 MCS7 NSS2, `OWLY_VHT80=1 OWLY_AMSDU=1` | `33,554,432` B (32 MiB) | `2.49 s` | **13.49 MB/s** (`108 Mbps`) |
| **Receive ← MacBook Pro** | HE80 MCS9 NSS2, `OWLY_VHT80=1 OWLY_AMSDU=1 OWLY_ADDBA=1` | `55,538,361` B (53 MiB) | `2.89 s` | **19.25 MB/s** (`154 Mbps`) |

### Daily-Driver & Reboot Persistence
- `magisk-module/post-fs-data.sh` bind-mounts `$MODDIR/firmware/peach/amss20.bin` before `cnss2` loads firmware (inert if absent; auto-disables on `fw_pending` if a boot fails).
- `magisk-module/service.sh` clears `fw_pending` after `sys.boot_completed=1` and loads `qca_cld3_peach_v2-wonder.ko` in RAM.
- `magisk-module/bin/airdropctl` auto-detects `wonder_probe`, brings up `wondertap0` at `5745/80 MHz` with `OWLY_VHT80=1 OWLY_AMSDU=1 OWLY_ADDBA=1` (or falls back to `2437 MHz` Reverse DBS if `wlan0` stays on 5 GHz), and restores `wlan0` cleanly on `stop`.


