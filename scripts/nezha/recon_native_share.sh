#!/usr/bin/env bash
# recon_native_share.sh — Read-only on-device recon for Phase 2 Native Integration:
#   - Gate QS-0: Google Quick Share / mosey / wonder.ko / cnss-vendor-wlan-wonder DT node
#   - Gate XS-0: HyperOS 4 Xiaomi Share (com.miui.mishare.connectivity) toggles & Apple hooks
#
# Makes ZERO changes on the device. Safe to run anytime via USB/wireless ADB.

set -euo pipefail

ADB_BIN="${ADB:-adb}"
ADB_SERIAL="${ADB_SERIAL:-}"
ADB_ARGS=()
[[ -n "$ADB_SERIAL" ]] && ADB_ARGS=(-s "$ADB_SERIAL")
dev() { "$ADB_BIN" "${ADB_ARGS[@]+"${ADB_ARGS[@]}"}" shell su -c sh <<< "$1" 2>&1 || true; }

"$ADB_BIN" "${ADB_ARGS[@]+"${ADB_ARGS[@]}"}" get-state >/dev/null 2>&1 || {
  echo "ERROR: no adb device reachable" >&2
  exit 1
}

echo "=== [0] Device / HyperOS Build ==="
dev 'getprop ro.product.device; getprop ro.build.fingerprint; uname -r'

echo
echo "=== [1] Gate QS-0: Kernel Wondertap / wonder.ko / mac80211 / DT ==="
dev 'find /proc/device-tree -iname "*wonder*" 2>/dev/null || true'
dev 'dmesg | grep -iE "wonder|passthru" | tail -n 20'
dev 'lsmod | grep -iE "mac80211|cfg80211|cnss2|peach|wonder"'
dev 'ls -la /vendor_dlkm/lib/modules/*mac80211* /vendor_dlkm/lib/modules/*wonder* /vendor/lib/modules/*wonder* 2>/dev/null || true'

echo
echo "=== [2] Gate QS-0: Google Quick Share / Mosey / GMS Nearby ==="
dev 'pm list packages | grep -iE "mosey|nearby|quickshare|gms"'
dev 'ls -la /vendor/bin/*mosey* /system/bin/*mosey* /product/priv-app/*Mosey* /vendor/etc/selinux/*service_contexts* 2>/dev/null || true'
dev 'grep -i mosey /vendor/etc/selinux/vendor_service_contexts /system/etc/selinux/plat_service_contexts 2>/dev/null || true'
dev 'dumpsys package com.google.android.gms | grep -iE "quickshare|nearby|mosey|airdrop" | head -n 30'

echo
echo "=== [3] Gate XS-0: HyperOS 4 Xiaomi Share & IDomesticXOsComm ==="
dev 'pm list packages | grep -iE "mishare|mi_connect|interconnect|share|intentresolver|chooser"'
dev 'echo "mishare_switch_status=$(settings get system mishare_switch_status 2>/dev/null)"'
dev 'service check com.domestic.xoscomm.IDomesticXOsComm/default 2>&1 || true'
dev 'for ns in system global secure; do echo "--- settings $ns ---"; settings list $ns | grep -iE "mishare|share|airdrop|apple|nearby|quick" | head -n 40; done'
dev 'dumpsys package com.miui.mishare.connectivity | grep -iE "versionName|versionCode|Activity|Service|Receiver|airdrop|apple|quick|sharop" | head -n 55'

echo
echo "=== [4] Phase 3 Readiness: KernelSU Preinit & WLAN INI ==="
dev '/data/adb/ksu/bin/ksud -V 2>/dev/null || which ksud magisk 2>/dev/null || true'
dev 'cat /sys/module/firmware_class/parameters/path 2>/dev/null || true'
dev 'grep -iE "dp_rx_buffer_size|gEnableMCC|gEnableTDLS" /vendor/firmware/wlan/qca_cld/peach_v2/WCNSS_qcom_cfg.ini 2>/dev/null || true'

echo
echo "=== [5] Current AirDrop / Wondertap Status ==="
dev '/data/adb/modules/razr-airdrop/bin/airdropctl status 2>/dev/null || true'
dev 'cat /sys/module/qca_cld3_peach_v2/parameters/wonder_probe 2>/dev/null || true'
dev 'cat /data/adb/razr-airdrop/fw.log 2>/dev/null | tail -n 15 || true'
