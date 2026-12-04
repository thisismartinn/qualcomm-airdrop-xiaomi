# Xiaomi 17 Ultra (`nezha`, SM8850 / canoe) port

**Status: builds only. Nothing here has been loaded on, or tested against, any phone.**
The `.ko` is **UNVERIFIED** against the device. **The ABI diff against the stock module FAILS (see "CI result and ABI diff"): do not load it.**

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
| Kernel config | `MiCode/Xiaomi_Kernel_OpenSource` `popsicle-w-oss` (`canoe_perf.bzl` + `popsicle_perf.bzl`, 17/17 Pro/17 Pro Max, same SoC). `nezha_perf.bzl` is referenced by `kleaf-scripts/targets/nezha.bzl` but **not published**; `target_variants.bzl` maps `nezha -> canoe`. | Closest published phone config. |
| Vendor headers | same repo, `shuntian-x-oss` (`include/`, e.g. `linux/qcom-iommu-util.h`) | Header-only, Android 17 generation. |
| Kernel core | `aosp-mirror/kernel_common` `android16-6.12-lts` @ `914e412` = **6.12.53**, `SUBLEVEL` relabelled to 69 | The exact device commit (`43b5ab7e247d`) and 6.12.69 are not on the reachable mirror; `android.googlesource.com` is blocked from the build sandbox. |
| IPA headers | `MotorolaMobilityLLC/kernel-msm-techpack-dataipa` `MMI-V2VL35.42-60-14` @ `53823cd` | Xiaomi dataipa unavailable; needs a shim (below). |
| Compiler | Android clang r536225 in CI (`nezha-build.yml` downloads it and sets `CLANG_DIR`); Ubuntu `clang 19.1.1` fallback for local runs | r536225 is on googlesource, which is blocked from the build sandbox but reachable from GitHub runners. Local sandbox builds used the Ubuntu fallback and are **not** the CI binaries. |

## Build

```bash
scripts/build/build_nezha.sh            # STAGES="fetch kernel baseline awdl"
# outputs under $WORK_DIR/out (default ./work-nezha/out):
#   qca_cld3_peach_v2-baseline.ko / -awdl.ko, *.abi.json, SHA256SUMS, sources.txt
```

Needs ~25 GB disk, clang-19/lld-19/llvm-19, bison, flex, libssl/libelf/libdw dev, python3, pahole.
The reference kernel build (vmlinux, `cfg80211`, `rfkill`) takes ~1-2 h on 4 cores; it supplies `Module.symvers`
(modversion CRCs) and the module build flags. CI: `.github/workflows/nezha-build.yml` builds it and attaches the
`.ko`, ABI JSON and hashes to a **draft release** (nothing binary is committed).

Baseline (unpatched) result: driver `5.2.1.146N`, vermagic matches the device string exactly.

## Adaptations to the build pipeline (vs the Razr `build_all.sh`)

- `gen_ddk_kbuild.py`: `--kernel-version` (Kconfig `KERNELVERSION`, was hard-coded 6.6.46), canoe target, `_private_ipaths`,
  8th feature-grep flag (`CFG80211_SETUP_LINK_RECONFIG_SUPPORT`), `-Wno-enum-compare`, `CONFIG_IPA3=y` (Kleaf gets it from the
  `ipam` dep; without it IPA headers fall to broken stubs), optional `--wonder`.
- Stock Razr `Module.symvers` is not available for nezha. CRCs for kernel-exported symbols come from the reference kernel
  build; `cnss_utils`, `cnss_nl`, `cnss_prealloc` are built from the wlan platform repo to supply theirs.
- **Kernel config:** GKI `gki_defconfig` + Xiaomi canoe/popsicle perf fragments, `NL80211_TESTMODE=y` (it changed
  `cfg80211_ops` size on Razr), `CFG80211=m`, `LTO_NONE`, `CFI_CLANG=y` kept (modules must carry kcfi preambles),
  `DEBUG_INFO_BTF` **off** (see below).
- **IPA shim** (`scripts/build/nezha-compat/`): the Motorola IPA headers lack `ipa_wdi_get_outstanding_buffers` and
  `struct ipa_wdi_outstanding_buffs`. A two-`u32` struct is declared. **Layout is a guess.**

### BTF
`pahole` 1.25 (Ubuntu 24.04) fails on 6.12 vmlinux (`Reached the limit of per-CPU variables: 4096`, `FAILED: load BTF`).
BTF does not affect module ABI, struct layout or modversion CRCs (`CONFIG_GENDWARFKSYMS` uses DWARF). Disabled for the reference
kernel only. If the stock module carries a `.BTF` section, ours does not (harmless to load; shows up in the diff).

## Patches (`patches/nezha/`)

Paths are relative to the wlan repo root (`a/qcacld-3.0/...`, `a/qca-wifi-host-cmn/...`); apply with `git apply` from there.

| Patch | Origin | Port notes |
|---|---|---|
| `0001-qcacld-3.0-nezha-concurrent-awdl` | Razr `0001` | All hunks kept. Applied with offsets (up to +263 lines). One hunk rejected and was re-inserted by hand: the `hdd_awdl_ndi_create/destroy` block appended after `hdd_ndp_peer_departed_handler()` in `wlan_hdd_nan_datapath.c` (trailing context changed). No source change was needed to compile on 6.12 / this qcacld. |
| `0002-qca-wifi-host-cmn-nezha-awdl-mon-coexist` | Razr `0002` | One hunk re-applied by hand in `dp_mon_filter.c`: the guard `dp_mon_skip_filter_config(soc)` is now `dp_mon_mode_local_pkt_capture(soc)`. Intent unchanged (AWDL monitor filter path on peach). |
| `0003-qcacld-3.0-nezha-awdl-bw-he` | **new** (performance) | Adds `awdl_bw` (20/40/80/160, default **20** = old behaviour). Previously the TX `bw_mask` and monitor channel width were hard-coded to 20 MHz. Width applies on 5 GHz only. `awdl_phy=4` (HE) already works through `BIT(phy)`; description updated. |

Hunk intent retained from the Razr work: concurrent NDI + monitor vdevs, raw `00:17:f2` action and `0x0088` QoS-data TX
bypass, `WMI_VDEV_ADD_MAC_ADDR_TO_RX_FILTER_CMDID` HW-ACK filter, MAC slot lifecycle, `awdl_*` module parameters
(`/sys/module/qca_cld3_peach_v2/parameters/awdl_*`).

Not verified: that the new qcacld mgmt/data TX or monitor paths still behave like 5.2.1.114E at runtime. Only compilation
is proven. The 146N DP code has differences (`dp_mon_mode_local_pkt_capture`, wondertap/passthru hooks in `dp_tx.c`,
`wlan_dp_txrx.c`) that the AWDL TX bypass and monitor filter may interact with.

## Performance ("native level") — what is and is not done

Existing knobs (from the Razr patch, all runtime module parameters): `awdl_rate_mbps` (OFDM 6..54, **default 6**),
`awdl_phy` (0 OFDM / 2 HT / 3 VHT / 4 HE), `awdl_mcs`, `awdl_nss`, `awdl_amsdu` (0/1/2), `awdl_amsdu_bytes`,
`awdl_attempts`. New: `awdl_bw`. Defaults are conservative because they were tuned for correctness on Razr.
**No throughput has been measured on any Xiaomi device**, so "native speed" is not claimed. A candidate profile to *try*
on-device (untested): `awdl_freq=5745 awdl_bw=80 awdl_phy=4 awdl_mcs=7..11 awdl_nss=2 awdl_amsdu=2`; step the settings up
one at a time and watch `awdl_status` TX completion/drop counters.

Reference projects looked at (read-only):
- `34306/AirDropVivoCN`: Vivo X300 Ultra, root + KernelSU scripts; its README says nothing about drivers, bands or throughput. Nothing was transferable.
- `thelok1s/mosey-extended`: Google Quick Share "wonder" interop on Pixel/Broadcom; on other phones it provides a virtual phy with
  no RF I/O. Not applicable to this approach.

**Lead worth checking on-device:** the Xiaomi wlan tree contains Google's `wlan_hdd_wondertap.c` (fixed TX rate/BW up to 320 MHz,
frame filter, set-freq via `pld_set_vendor_wonder_priv_data`), compiled only when built with `CONFIG_WONDER_SUPPORT` (default
off here). Whether the stock nezha module includes it is unknown (`strings qca_cld3_peach_v2.ko | grep -i wonder`). If it does,
that is likely the vendor-native route behind other phones' "native" support, and a TX-rate/BW source worth reusing.

## CI result and ABI diff (run `nezha-port` @ `dab5459`)

Workflow `.github/workflows/nezha-build.yml`: jobs `ko`, `apk`, `release` all succeeded; the **draft** release `nezha-dab5459-4`
holds `qca_cld3_peach_v2-{baseline,awdl}.ko` + `.abi.json`, `kernelrelease.txt`, `sources.txt`, `SHA256SUMS`, `razr-airdrop-debug.apk`.
No binaries are committed to git. (Earlier runs failed in `ko`: `modpost` could not see `rfkill_*` when `cfg80211.ko` was built in
parallel or in a separate `make`; fixed by one `make -j1 net/rfkill/rfkill.ko net/wireless/cfg80211.ko`.)

`nezha_abi_dump.py --diff artifacts/nezha-stock/stock_qca_cld3_peach_v2.abi.json qca_cld3_peach_v2-awdl.abi.json`:

| Check | Result |
|---|---|
| vermagic | match (`6.12.69-android16-6-4k SMP preempt mod_unload modversions aarch64`) |
| `ops_object_sizes` | match |
| `struct module` size | 1600 vs 1600 |
| **CRC mismatches** | **252** (e.g. `__alloc_skb`, `__cfg80211_get_bss`, `__dma_sync_single_for_cpu`) |
| imported by stock, missing in ours | 118 (e.g. `cnss_athdiag_read`, `cnss_auto_suspend`, `cnss_device_crashed`); cause not investigated; the vendor-CRC overlay is not wired into `build_nezha.sh` |
| `abi_compatible_by_these_checks` | **false** |

Interpretation: `--stable` (Google's flag) and the r536225 compiler moved the count only 259 -> 252, so they are not the main cause.
The remaining cause is most likely the kernel source: the reference tree is ACK 6.12.53 (relabelled 69) with Xiaomi/vendor and
6.12.54-69 changes missing, plus vendor `cfg80211`. Approximating 6.12.69 by applying upstream stable diffs to the ACK tree did not
yield a compiling tree (conflicting backports in `mm/page_alloc.c`, `fs/f2fs`, `kernel/sched`), so that approach was abandoned.
**What unblocks it:** the exact kernel source for `6.12.69-android16-6-g43b5ab7e247d`.

## Resources

| What | Where |
|---|---|
| Stock module ABI dump | `artifacts/nezha-stock/stock_qca_cld3_peach_v2.abi.json` |
| Device kernel config, vendor export CRCs (cfg80211, cnss2, ipam, cnss_*) | `artifacts/nezha-stock/device_config.gz`, `vendor_exports.json` (+ `scripts/build/nezha_ko_exports.py`, `nezha_vendor_symvers.py`) |
| Private device artifacts (stock + vendor `.ko`, `config.gz`, `vmlinux.btf`) | `thisismartinn/nezha-device-artifacts` (private; vendor binaries, do not publish) |
| Android clang r536225 in CI | branch `nezha-clang-r536225` (merged into `nezha-port`) |
| Draft release with the CI `.ko`/APK | release `nezha-dab5459-4` (draft) |
| Check procedures | `docs/NEZHA-CHECKS.md`, `scripts/nezha/check_vs_stock.sh` |
| Wondertap | `DRIVER_PASSTHRU_MODE` needs `CONFIG_WONDER_SUPPORT`; present in the source, absent in the stock module: left off (`--wonder` opts in) |
| Reference projects | `34306/AirDropVivoCN`, `thelok1s/mosey-extended`: nothing transferable to Qualcomm/qcacld |
| Share sheet | the APK's `ShareActivity` handles `SEND`/`SEND_MULTIPLE` (`*/*`); read from source, not seen on a device |

## Known unverified / risks

1. **ABI vs the device module.** Diffed against the stock JSON: **fails** (252 CRC mismatches, see above). Built `wlan_hdd_cfg80211_ops` = 1048 B, `net_device_ops` = 720 B,
   `struct module` = 1600 B (Razr 6.6 values were 1032 / 664 / 1536). Compare with the stock module.
2. **Kernel source is 6.12.53 (relabelled 69), not the device's commit.** KMI-frozen ACK, so CRCs should mostly agree; Xiaomi
   vendor modifications and Android vendor-hook/KABI changes in 6.12.54-69 may not.
3. **Compiler:** CI uses Android clang r536225 (same as stock); local sandbox builds used Ubuntu clang 19.1.1.
4. **Missing CRCs (symbols imported from modules not built here):** `cnss_pci_allow_l1`, `cnss_pci_link_down`,
   `cnss_pci_prevent_l1`, `cnss_set_fw_log_mode`, `cnss_set_pcie_gen_speed`, `cnss_wlan_hw_enable`, `cnss_wlan_pm_control`
   (cnss2 needs the full vendor kernel config), and `ipa_get_smmu_params`, `ipa_wdi_create_smmu_mapping_per_inst`,
   `ipa_wdi_release_smmu_mapping_per_inst` (ipam). The loader accepts symbols lacking a `__versions` entry in some configurations and
   rejects them in others; check the load log. `depends=` is therefore short (`cfg80211,cnss_prealloc,cnss_nl,cnss_utils`).
5. **IPA shim struct layout** is a guess; only read for stats.
6. **Struct sizes in the JSON** (`build_kernel_structs`) come from the *build* kernel's DWARF, not the device.
7. `MODULE_SIG=y`: the `.ko` is unsigned; fine only because signing is not forced.
8. Hashes depend on the toolchain and paths; the release's `SHA256SUMS` is authoritative for what CI built.

## Checking the open differences (local, with the stock module)

Run these against your stock `qca_cld3_peach_v2.ko`. Any CRC mismatch (step 1) means **do not load**.

1. **ABI diff** (CRCs, vermagic, ops sizes, `struct module` size):
   ```bash
   python3 scripts/build/nezha_abi_dump.py stock/qca_cld3_peach_v2.ko --out stock.abi.json
   python3 scripts/build/nezha_abi_dump.py --diff stock.abi.json qca_cld3_peach_v2-awdl.abi.json
   ```
   Built values to compare: `wlan_hdd_cfg80211_ops` 1048 B, `net_device_ops` 720 B, `struct module` 1600 B.
   Without the script: `llvm-nm -S stock/qca_cld3_peach_v2.ko | grep -E 'wlan_hdd_cfg80211_ops|wlan_drv_ops|pld_pcie_ops'` (size is hex; 1048 = `0x418`).
2. **Device kernel struct sizes** (only if the device kernel exposes BTF):
   ```bash
   adb shell su -c 'cat /sys/kernel/btf/vmlinux' > vmlinux.btf
   pahole -C cfg80211_ops,net_device_ops,wiphy,net_device vmlinux.btf
   ```
   Compare with `build_kernel_structs.sizes` in our JSON. If `cfg80211_ops` differs, check `zcat /proc/config.gz | grep NL80211_TESTMODE`
   (it changed the size on Razr).
3. **Compiler / kcfi:** `llvm-readelf -p .comment stock.ko` (ours: Ubuntu clang 19.1.1). Compare `llvm-nm stock.ko | grep -c __cfi_`
   with ours; zero on either side is a red flag. Codegen differences are only settled by step 1 showing no CRC mismatch.
4. **IPA shim:** `llvm-nm -u stock.ko | grep outstanding`. Absent: the shim is irrelevant (symbol appears only in `only_in_b`).
   Present: its CRC in the diff must match, otherwise the shim struct is wrong.
5. **Missing-CRC symbols** (`cnss2`, `ipa_*`; see risk 4): in the diff, list which of them are in `only_in_a`/`only_in_b`, and read the
   first `insmod` log for "no symbol version" messages.
6. **Wondertap:** `strings stock.ko | grep -i wonder`.

## What remains (all on-device / local, none done)

1. **Device ABI check.** On the Mac, with the stock module:
   ```bash
   python3 scripts/build/nezha_abi_dump.py stock/qca_cld3_peach_v2.ko --out stock.abi.json
   python3 scripts/build/nezha_abi_dump.py --diff stock.abi.json qca_cld3_peach_v2-awdl.abi.json
   ```
   Require: vermagic match, `ops_object_sizes` equal, **zero `crc_mismatch`**, and review `only_in_a`/`only_in_b`.
   Any CRC mismatch means the module will be refused (or is unsafe) on that kernel: stop.
2. **On-device Gate 0** (`scripts/gate0/`): confirm firmware accepts `00:17:f2` actions / unassociated `0x0088` QoS data and the
   RX MAC filter, with `strings` check for wondertap.
3. **Load test** in RAM (`insmod`, modules listed in stock `depends` already loaded), `awdl_enable=0` first; check
   `dmesg` for modversions/CFI/`__hdd_soc_probe` errors; confirm `wlan0` re-associates; only then `awdl_enable=1`.
4. Throughput measurement with the profile above.

Note: the Razr userspace pieces (`scripts/device_runner.sh`, magisk module, APK, `owly`) were not adapted or tested for nezha.
