# qualcomm-airdrop-xiaomi — `feat/live-photo`

**Feature branch adding bidirectional Apple Live Photo ↔ Xiaomi Motion Photo (with audio) on top of `nezha-port` for the Xiaomi 17 Ultra (`nezha`, SM8850 / WCN7851, HyperOS `OS4.0.7.0.XPACNXM`, kernel `6.12.69`).**

## Status
- **State:** Implemented & CI-built; **pending on-device verification** before merging into `nezha-port`.
- **Unit / integration tests:** `owly-airdrop` **82/82 unit + 5/5 integration tests passed** with `0017-owly-live-photo-capabilities.patch`.

## What This Branch Adds (on top of `nezha-port`)
- **`owly` (`patches/0017-owly-live-photo-capabilities.patch`):**
  - Advertises `IsAirDropable: true` in `/Discover`.
  - Skips AppleDouble directory sidecars (`./._*.pvt`) and allows unique-inode photo-library hardlinks inside `.pvt` bundles.
  - Sends `.pvt` / `.photosasset` directories with Apple Live Photo UTIs (`com.apple.private.live-photo-bundle` / `com.apple.photos.asset-bundle`).
- **Incoming iPhone Live Photo → Xiaomi Motion Photo (`MotionPhotoConverter.kt`):**
  - Converts `.pvt` / `.photosasset` bundles (and loose `.HEIC`/`.JPG` + `.MOV` pairs) into `MVIMG_*.jpg` with QuickTime LPCM→AAC audio in `/sdcard/DCIM/AirDrop`.
- **Outgoing Xiaomi Motion Photo → Apple Live Photo (`LivePhotoEncoder.kt`):**
  - Packages `MVIMG_*.jpg` into `.pvt` bundles (MakerNote UUID, QuickTime `.MOV` with `mebx` + v2 LPCM audio, zero re-encoding).
  - Adds a **"Send as Live Photo"** toggle in the Share Sheet and both global toggles in Settings.

## Credits
Live Photo ↔ Motion Photo converter/encoder ported from **[`DarkXonline/qualcomm-airdrop`](https://github.com/DarkXonline/qualcomm-airdrop)**. Base AWDL stack built on **[`th0rgal/razr-airdrop`](https://github.com/th0rgal/razr-airdrop)**, **[`t4t5/omdrop-owl`](https://github.com/t4t5/omdrop-owl)**, **[`seemoo-lab/owl`](https://github.com/seemoo-lab/owl)**, and **[`namvunhatle/metroid-airdrop`](https://github.com/namvunhatle/metroid-airdrop)**.
