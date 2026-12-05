# Field notes: reference device (SM8750 / WCN7851)

## Verified results (2026-11-27/28)

| Test | Result |
|---|---|
| Stock driver rebuild, ABI parity (`cfg80211_ops`=1032 B, 1,209 modversion CRCs) | pass |
| Concurrent `wlan0` STA + `awdlndi0` (NDI) + `awdlmon0` (monitor) | pass, 0% ping loss on `wlan0` |
| 10× `awdl_enable 0↔1` cycles (MAC-slot leak fix) | pass, under SELinux Enforcing |
| reference device → MacBook Air (Broadcom AWDL) AirDrop, 65 KB, SHA-256 match | pass |
| iPhone Air → reference device, `IMG_7578.MOV` 11.4 MB into `/sdcard/Download/AirDrop` | pass after the FUSE fix below |
| iPhone 13 mini discovery from reference device share sheet | pass with the BLE wake beacon |

## Notable bugs found

- **`-EIO` in `__hdd_soc_probe`**: Motorola vendor fragments enable `CONFIG_NL80211_TESTMODE`. Without it, `struct cfg80211_ops` is 16 B smaller and `wiphy_register` rejects it.
- **Dynamic MAC slot leak** on AWDL teardown, which exhausted interface MACs after a few toggles.
- **`renameat2(RENAME_NOREPLACE)` returns `EINVAL` on Android's MediaProvider FUSE `/sdcard`** (kernel 6.6 `fuse_rename2` maps daemon `ENOSYS` to `EINVAL`). owly now falls back to an existence check plus `rename(2)`.
- iOS keeps its AWDL radio asleep until it hears an Apple Continuity **AirDrop BLE** advertisement (`0x004C`, type `0x05`). The app broadcasts one while the share sheet is open.
- SoftAP is mutually exclusive with the AWDL monitor vdev in WCN7851's policy manager.

## Why it is slower than iPhone↔iPhone

The observed state during an iPhone → reference device transfer was `awdl_phy=0`, `awdl_rate_mbps=6` and `tx_amsdu=0`, with RX going through `awdlmon0`:

1. **No Block-Ack / A-MPDU on receive.** The frames are captured on a monitor vdev and bridged in userspace, so the firmware never sets up a BA session with the iPhone. The iPhone ends up sending (mostly) single MPDUs.
2. **Legacy-rate replies.** TCP ACKs and the reference device's other frames go out as OFDM 6 Mbps (`awdl_phy=0`).
3. **Partial schedule overlap.** The reference device stays on one channel (149) and isn't fully synchronized with the iPhone's AWDL channel sequence. The iPhone only sends data while it believes the reference device is awake.
4. **Capabilities advertised.** If the reference device's AWDL frames advertise only basic rates, the iPhone picks conservative rates and widths. (Suspected, not yet confirmed.)
5. **Userspace data path**: AF_PACKET, then owly, then TUN, then the kernel TCP stack. This adds CPU overhead and latency per packet.

The same causes explain **slow discovery by the iPhone**: the reference device announces on a fixed timer (`64 × 16 ms every 3 s`) instead of answering the iPhone's discovery queries right away and following its schedule.

## Roadmap (by expected gain and effort)

1. `awdl_phy=3` (VHT) with a higher `awdl_mcs` for the reference device's own TX. Trivial to try, but must be checked for firmware rejection.
2. owly: advertise HT/VHT 80 MHz capabilities, answer the iPhone's discovery queries right away, follow the peer's channel sequence (6 / 44 / 149) instead of staying on one channel.
3. Driver: move AWDL data from the monitor path to the NDI vdev with a firmware peer, so firmware BA/A-MPDU, reordering and retries apply. This is the only realistic way to reach several MB/s. Full parity would need native AWDL scheduling in firmware.
