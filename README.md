# qualcomm-airdrop-xiaomi — `nezha-wonder-exp` (Archived)

**Archived experimental branch that tested Qualcomm Wondertap (`CONFIG_WONDER_SUPPORT=1` + `CONFIG_DRIVER_PASSTHRU_MODE=1`) on the Xiaomi 17 Ultra (`nezha`, SM8850 / WCN7851, HyperOS `OS4.0.7.0.XPACNXM`, kernel `6.12.69`).**

## Verdict: No-Go on Stock Firmware
- **Module build & load:** `qca_cld3_peach_v2-wonder.ko` built with `0` modversion CRC mismatches and loaded cleanly in RAM (`INSMOD_RC=0`).
- **Capabilities probe:** `wlan_hdd_wondertap_get_capabilities()` succeeded (`rc=0, raw=0x1f02`).
- **VDEV start failure:** `wlan_hdd_wondertap_init(5745/20MHz)` created `VDEV_2` (`device mode 17` / `WMI_VDEV_TYPE_WIFI_PASSTHRU`), and **Xiaomi's signed stock WCN7851 firmware (`amss.bin`) immediately asserted** on `WMI_VDEV_START_REQUEST_CMDID` (`cmnos_assert_patched.c:604`, `line#10047`), returning `rc=-14` (`-EFAULT`) and recovering cleanly via SSR.
- **Conclusion:** Wondertap cannot be enabled via host kernel driver changes on this stock firmware. Use `nezha-port` for daily-driver AirDrop, or see `nezha-ndi-peer-exp` for the NDI data-peer probe.

## Credits
Built on `nezha-port` and **[`th0rgal/razr-airdrop`](https://github.com/th0rgal/razr-airdrop)**, **[`t4t5/omdrop-owl`](https://github.com/t4t5/omdrop-owl)**, **[`seemoo-lab/owl`](https://github.com/seemoo-lab/owl)**, and **[`namvunhatle/metroid-airdrop`](https://github.com/namvunhatle/metroid-airdrop)**.
