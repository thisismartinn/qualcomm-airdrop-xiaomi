# nezha: checks already run against the stock module

Stock module: `qca_cld3_peach_v2.ko` from a Xiaomi 17 Ultra (nezha), HyperOS 4.0.7.0.XPACNXM,
driver 5.2.1.146N, sha256 `202977ca...f75`. Its ABI dump is `artifacts/nezha-stock/stock_qca_cld3_peach_v2.abi.json`
(610 modversion CRCs, vermagic, ops sizes). The `.ko` itself is not committed.

| Check | Stock | Built (per NEZHA.md) | Result |
|---|---|---|---|
| vermagic | `6.12.69-android16-6-4k SMP preempt mod_unload modversions aarch64` | same | match |
| `wlan_hdd_cfg80211_ops` | 1048 B | 1048 B | match |
| `struct module` | 1600 B | 1600 B | match |
| `wlan_drv_ops` / `pld_pcie_ops` | 720 / 168 B | not yet compared | pending |
| Wondertap (`strings \| grep -i wonder`) | none | n/a | not in stock; lead is dead |
| IPA outstanding buffers | **stock uses it** ("Unable to get IPA outstanding buffers") | guessed 2xu32 shim | **risk**: layout unverified |
| CRC diff (610 symbols) | | | **pending the CI-built .ko** |

## Run the CRC diff when CI finishes
Download `qca_cld3_peach_v2-awdl.abi.json` from the draft release, then:
```bash
scripts/nezha/check_vs_stock.sh qca_cld3_peach_v2-awdl.abi.json
```
Any `crc_mismatch` means do not load. Check `only_in_a`/`only_in_b` for the cnss2/ipam symbols listed in NEZHA.md risk 4,
and for the IPA outstanding-buffers symbol (its CRC must match or the shim struct is wrong).
