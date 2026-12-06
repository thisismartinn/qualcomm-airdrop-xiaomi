# qualcomm-airdrop-xiaomi — `nezha-ndi-peer-exp`

**Experimental M0 probe branch testing whether Xiaomi 17 Ultra (`nezha`, SM8850 / WCN7851, HyperOS `OS4.0.7.0.XPACNXM`, kernel `6.12.69`) stock Wi-Fi firmware accepts `WMI_PEER_TYPE_NAN_DATA` peer creation and hardware data-path TX on `awdlndi0`.**

## Status
- **State:** Experimental M0 probe implemented (`patches/nezha/0010-qcacld-3.0-nezha-awdl-ndi-peer-probe.patch`); **not yet built or tested on hardware**.
- **Goal:** Determine if stock WCN7851 FW allows creating a data peer and sending frames through the DP TX path on `awdlndi0` without firmware assert/SSR — the prerequisite for hardware Block-Ack / A-MPDU (>1 MB/s send).

## How the M0 Probe Works
Completely inert unless explicitly invoked via `/sys/module/qca_cld3_peach_v2/parameters/awdl_ndi_peer_probe` (auto-cleans up on `wma_awdl_bridge_stop()`):

```sh
# 1. Create NDI data peer on active awdlndi0 VDEV and mark DP state CONN
echo "create AA:BB:CC:DD:EE:FF" > /sys/module/qca_cld3_peach_v2/parameters/awdl_ndi_peer_probe

# 2. Queue a dummy 802.3 IPv6 frame through dev_queue_xmit() on awdlndi0
echo "tx" > /sys/module/qca_cld3_peach_v2/parameters/awdl_ndi_peer_probe

# 3. Inspect status & clean up
cat /sys/module/qca_cld3_peach_v2/parameters/awdl_ndi_peer_probe
echo "delete" > /sys/module/qca_cld3_peach_v2/parameters/awdl_ndi_peer_probe
```

## Credits
Built on `nezha-port` and **[`th0rgal/razr-airdrop`](https://github.com/th0rgal/razr-airdrop)**, **[`t4t5/omdrop-owl`](https://github.com/t4t5/omdrop-owl)**, **[`seemoo-lab/owl`](https://github.com/seemoo-lab/owl)**, and **[`namvunhatle/metroid-airdrop`](https://github.com/namvunhatle/metroid-airdrop)**.
