# HANDOFF NOTE — AirDrop on Xiaomi 17 Ultra (nezha, SM8850, WCN7851)

Status as of 2026-12-06, branch `claude-test`. Written for whoever picks this up next (human or Claude).
Everything below is what was **observed**; where something is a guess it says so.

## 1. Target and setup

- Device: rooted Xiaomi 17 Ultra (`nezha`), kernel `6.12.69-android16-6-g43b5ab7e247d-abogki561813157-4k`, Android 17, Wi-Fi chip WCN7851 (`qca_cld3_peach_v2`, driver 5.2.1.146N).
- Approach (inherited from the Razr port): patched `qca_cld3_peach_v2.ko` adds a monitor vdev (`awdlmon0`) + NDI vdev for AWDL, userspace `owly` (from `t4t5/omdrop-owl`) does AWDL/AirDrop, a Magisk/KernelSU module (`airdropd`, `airdropctl`) runs it, an Android app (`com.th0rgal.razrairdrop`) is the UI.
- Source used to build (Xiaomi has not published nezha): wlan driver `MiCode/vendor_qcom_opensource_wlan` `shuntian-x-oss` (Pad 9 Pro), kernel config pulled from the phone, kernel core `android16-6.12-2026-03`. See `docs/NEZHA.md`.
- Build/CI: `.github/workflows/nezha-build.yml` (ko, apk, owly, draft release). Draft releases only come from CI; no binaries in git. CI only runs when the user says go.
- Working rules: never flash from the cloud session; never claim device success without the user's test; user tests on-device (sometimes through a local Claude session).

## 2. What works (verified on device by the user or a local session)

- Module loads; AWDL on/off; discovery by iPhone 8 and sending/receiving AirDrop files.
- **Channel 149 (5745 MHz)** as AWDL channel: about 3x faster receive than channel 6 (1157 vs 376 KB/s in the A/B test; later runs 1.3–2.2 MB/s receive). Channel 149 is the default. Channel 44 was never discovered.
- Receive path: staging-write flush fix (patch 0011) so progress is real; progress from staging bytes / awdl0 rx bytes with stall guard; ETA and speed.
- Send progress: parsed from owly's `\r` progress (via `tr '\r' '\n'`), capped by `ss` acked bytes (device availability of `ss` unverified).
- Notifications: actionable Live Update (promoted ongoing), Open/Share/Dismiss actions, correct start/finish timing after reordering cleanup.
- Saving: photos/videos routed to `/sdcard/DCIM/AirDrop` (media scanner), everything else to `/sdcard/Download/AirDrop`; "Received" thumbnail strip on Home (reads `received.tsv`).
- Wi-Fi band steering after AWDL (restore to 5 GHz instead of drifting to 2.4 GHz) — fixed in code, confirmed by logs the user supplied.
- `tx_window` kernel parameter (patch 0009): loads and runs safely; **no speed gain** (see section 4).

## 3. What does NOT work / was tried and rejected

| Item | Result |
|---|---|
| `awdl_amsdu` > 0 | Crashes WCN7851 firmware (SSR). Guarded by patch 0006 (`awdl_allow_unsafe`). Root cause unknown. |
| `awdl_bw=80` (VHT80, patch 0008) | Firmware went into a bad state ("driver in a bad state, please reboot") and one run ended in a **kernel panic** during teardown. Removed from the module (`try_vht80` deleted; patch 0008 left in the tree, unused). `bw=40` was crash-free but the iPhone did not answer `/Discover`. |
| Channel 44 | iPhone never discovered us. |
| MTU increase | Pointless: TCP segment size is limited by the iPhone's own MSS (~1410). Keep MTU 1450. |
| `awdl_tx_window` 4 / 8 | No clear send gain (235–327 KB/s at W=0 vs ~282 at W=4, one 104 KB/s run at W=8). At W=4 the 200 ms completion timeout fired 23 times and two sends failed. Keep at 0. |
| Offer thumbnails from iPhone | They are JPEG 2000 (`0000000c6a502020`), Android cannot decode. Fixed in patch 0012 (owly decodes and re-encodes as JPEG). **Not yet confirmed with a real iPhone icon.** |
| Wondertap (`wlan_hdd_wondertap.c`) | Present in the Pad 9 Pro driver source but compiled out and absent from the stock phone module. Not tried. See section 6. |

## 4. Main causes of the problems (best current understanding)

**Slow speed**
1. **No firmware peer, no Block-Ack / A-MPDU.** Frames are captured/injected on a monitor vdev and bridged through userspace (AF_PACKET -> owly -> TAP). Every frame is a single MPDU with its own contention and ACK overhead. PHY (VHT MCS8, 2 streams, 20 MHz) would allow ~21 MB/s; we get ~0.3 MB/s send and ~1.9 MB/s receive.
2. **Send is ~7x slower than receive.** The iPhone's sends are not aggregated either, but its stack is efficient; ours goes through the WMI management TX path one frame at a time. A-MSDU would help but crashes the firmware.
3. **Schedule overlap (unmeasured).** owly defaults to `--presence share`: it only claims slots where the sync master is on our channel. The radio is fixed on 149. How much of the 64 TU slot cycle the iPhone actually spends on 149 is unknown. This may be the single biggest unknown.
4. TCP over AWDL has long slot gaps; owly's upload watchdog (patch 0006) was relaxed (4 KiB / 120 s) so slow periods do not abort transfers.

**"AirDrop did not turn off after 10 minutes" (Everyone window)**
- `check_auto_off` in `airdropd` returned early whenever a send was active (`send.active`), before the Everyone deadline was checked. A leftover/long send could hold the radio on indefinitely. Fixed (commit fe92e7a): deadline checked first, 120 s grace for an active transfer, stale `send.active` removed, reason logged. The user confirmed they did **not** press Extend. Not re-verified on device after the fix.

**Ask-mode finished transfers not detected**
- In ask mode owly prints the saved path on the same line as `accept? [y/N] `. `airdropd` did not parse it. Fixed (commit f3b9d2e). Verified only via logs; not re-confirmed after build.

**Discovery instability (iPhone sometimes cannot see the phone)**
- Not root-caused. Known factors: iOS keeps its AWDL radio asleep until it hears an Apple Continuity AirDrop BLE advertisement (the app broadcasts one while the share sheet is open); the phone must be reachable on a channel/slot the iPhone visits; Contacts-Only mode on the iPhone ("receiver doesn't list us" after ~10 min in the last test). Heartbeat logging (`disc:` lines) was added to collect evidence.

## 5. What is lacking

- **Diagnostics that actually work.** The last test's `disc:` lines all ended `owly[none]`: owly logs STATS at info level, default is warn. Fixed in commit be38c19 (`RUST_LOG=warn,owly_awdl=info`) — **not yet built**. Until built, `no_overlap`, rx/tx counters and peer add/remove are invisible.
- Measurements are thin: `n = 1–2` per cell in the `tx_window` test, no variance. Send-speed numbers have a wall-clock lower bound in one case.
- No per-slot RX statistics, no received-frame-size histogram, no record of the iPhone's channel sequence.
- No kernel crash root cause for A-MSDU or VHT80 (no ramdump analysis; only logs of the symptom).
- `ss` availability on the device is unverified (send progress cap depends on it).
- Docs: `docs/NEZHA.md` was updated for VHT80/`tx_window`; `docs/NOTES.md` still describes the older Razr state.

## 6. Still to be seen (open questions)

1. Does the new `disc:` STATS output show `no_overlap` > 0 or low per-slot RX? That decides whether the limit is the schedule or per-frame overhead.
2. Does `echo fixed > /data/adb/razr-airdrop/presence` (announce channel 149 in all 16 slots; truthful since the radio never leaves 149) improve discovery or throughput? Untested, default stays `share`.
3. Does the Everyone window now turn AirDrop off within ~2 minutes of the deadline, even with a send in progress?
4. Does the JPEG 2000 thumbnail decode on a real iPhone icon?
5. Does the phone's WCN7851 firmware accept a `WMI_VDEV_TYPE_WIFI_PASSTHRU` vdev (Wondertap)? Unknown; only the Pad 9 Pro driver tree has the code.
6. Is the receive range of 1.3–2.2 MB/s stable, or was the earlier 1.16 MB/s the typical case?

## 7. What still needs other implementation for it to work well

- **Firmware peer on the NDI vdev + Block-Ack/A-MPDU** (the only realistic route to several MB/s; metroid-airdrop issue #10 plans it; their own expectation is 2–8 MB/s, firmware may refuse NDI peers). Needs: peer create/assoc, ADDBA handling (owly would forward the iPhone's ADDBA request), REO/BA reorder, raw TX/RX encap on the vdev, and a kernel shim replacing the userspace TAP path. High risk of firmware assert/SSR on this chip.
- **Wondertap/passthrough probe (option A, not started):** Xiaomi's driver has a vendor-supported passthrough vdev with fixed rate (up to EHT/320 MHz), firmware retry limits for aggregated/non-aggregated frames, and a registered DP peer. Plan: a separate `qca_cld3_peach_v2-wonder.ko` variant (never replaces the daily module), RAM-only, opt-in, first test = create/destroy the vdev with no traffic. Caveats: its init also changes the regulatory country code, restarts the psoc, and disables `wlan0` power-save; compiling it in changes driver structs, so it needs its own build variant (`gen_ddk_kbuild.py --wonder` exists but only compiles it in, nothing calls it). Decide after the diagnostics show whether the schedule or the data path is the limit.
- **A-MSDU root cause** (so `awdl_amsdu=2` can be enabled): metroid reports ~7x UDP pps with `amsdu=2` + `tx_window=4` on WCN7750, but on WCN7851 it triggers an SSR. Needs firmware-side evidence (ramdump / SSR reason), not guesses.
- **Discovery:** answer iPhone discovery queries promptly and follow the peer's channel sequence more closely (roadmap items inherited from the Razr notes); needs the STATS data first.
- Optional: `ss` fallback for send progress; Everyone/auto-off UI clarity (the screenshot "0:00 left while still on" came from the daemon skipping the shutdown).

## 8. Where things are

| Thing | Path |
|---|---|
| Kernel patches | `patches/nezha/0001..0009` (0008 VHT80 unused, 0009 tx_window opt-in) |
| owly patches | `patches/0003..0012`, applied by `scripts/build/build_owly.sh` |
| Daemon / control | `magisk-module/bin/airdropd`, `magisk-module/bin/airdropctl` |
| Android app | `android-app/` |
| Build pipeline | `scripts/build/build_nezha.sh`, `.github/workflows/nezha-build.yml` |
| Port documentation | `docs/NEZHA.md`, `docs/NEZHA-CHECKS.md`, `docs/NOTES.md`, `docs/AWDL-SPEC.md` |
| Original Razr handoff | `HANDOFF.md` |

Module toggles (device, `/data/adb/razr-airdrop/`): `tx_window` (N), `presence` (`fixed`/`share`). Kernel parameters live under `/sys/module/qca_cld3_peach_v2/parameters/`; `awdl_status` shows `freq`, `bw`, `tx_retry`, `tx_drop`, `tx_win`, `tx_win_to`.

## 9. Build state

- Last CI build: draft `nezha-10e6ee6-32` (includes patch 0009, VHT80 removal, Everyone fix, ask-mode fix, thumbnails, `disc:` heartbeat). Tested by the user for `tx_window` (see section 3).
- Not yet built: commit be38c19 (owly STATS logging, `presence` flag).
