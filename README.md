# qualcomm-airdrop-xiaomi — `nezha-wonder-exp`

**Experimental branch testing Qualcomm Wondertap (`CONFIG_WONDER_SUPPORT=1` + `CONFIG_DRIVER_PASSTHRU_MODE=1`) on the Xiaomi 17 Ultra (`nezha`, SM8850 / WCN7851, HyperOS `OS4.0.7.0.XPACNXM`, kernel `6.12.69`).**

## Hardware Probe Status
- **Stock `nezha` FW (`WLAN.GNG.2.0-01294.3`):** No-Go — `passthru` is not compiled in; `WMI_VDEV_START_REQUEST_CMDID` asserts (`cmnos_assert_patched.c:604`, `rc=-14`).
- **OnePlus 15 EU `amss20.bin` (`WLAN.GNG.2.0-01536`, Qualcomm common signing key):** **PASS** via one-shot KernelSU boot bind-mount (zero `/vendor` modifications, keeping `nezha`'s own `bd_p1.elf` and `regdb_xiaomi.bin`):
  - Boots cleanly (`FW:2.0.0.0.32767.29 HW:PEACH_V2`), `wlan0` 5/5 pings.
  - `WMI_VDEV_START_REQUEST_CMDID` (`vdev_id 2`, `5745 MHz`, `chanmode 24`) succeeds with `rc=0`, `set_freq rc=0`, `wondertap0` UP (`link/ieee802.11/radiotap`), clean `deinit`, zero asserts/SSRs.
- **Current build (`0002` + upgraded `0001`):**
  - Fixes `policy_mgr_mode_specific_modification_on_pcl()` missing `case PM_PASSTHRU_MODE:` (`unexpected mode 7` -> `-EPERM` when `wlan0` was already connected) for `STA + Wondertap` DBS coexistence.
  - Adds runtime sysfs knobs (`wonder_freq`, `wonder_bw`, `wonder_phy`, `wonder_mcs`, `wonder_nss`, `wonder_cc`) and live update (`echo 3 > wonder_probe`) to test `owly` + 20/40/80 MHz throughput on `wondertap0`.

## Credits
Built on `nezha-port` and **[`th0rgal/razr-airdrop`](https://github.com/th0rgal/razr-airdrop)**, **[`t4t5/omdrop-owl`](https://github.com/t4t5/omdrop-owl)**, **[`seemoo-lab/owl`](https://github.com/seemoo-lab/owl)**, and **[`namvunhatle/metroid-airdrop`](https://github.com/namvunhatle/metroid-airdrop)**.
