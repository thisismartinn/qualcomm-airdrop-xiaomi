#!/usr/bin/env bash
# Gate 0 Read-Only Reconnaissance on Motorola SM8750 reference device (leap_geuw)
# Safety Invariant: NEVER writes to /vendor, /vendor_dlkm, or /boot.
set -euo pipefail

# Set ADB_SERIAL when more than one device is attached.
SERIAL="${ADB_SERIAL:-$(adb get-serialno)}"

echo "=== [1] Device & Build Properties ==="
adb -s "$SERIAL" shell '
for p in ro.product.model ro.product.device ro.build.display.id ro.build.fingerprint \
         ro.board.platform ro.soc.model ro.build.version.release ro.build.version.sdk \
         ro.vendor.build.fingerprint; do
  printf "%s=%s\n" "$p" "$(getprop "$p")"
done
echo "UNAME=$(uname -a)"
'

echo "=== [2] Kernel Config, Modules & WLAN Driver Metadata ==="
adb -s "$SERIAL" shell "su -c '
ls -la /proc/config.gz /vendor/lib/modules/qca_cld3* /vendor_dlkm/lib/modules/qca_cld3* 2>&1 || true
echo --- LOADED WLAN/CNSS/CFG/MAC MODULES ---
cat /proc/modules | grep -iE \"qca|wlan|cnss|cfg80211|mac80211|wifi\" || true
MOD=\$(find /vendor /vendor_dlkm -name \"qca_cld3_peach_v2.ko\" 2>/dev/null | head -n 1)
echo \"STOCK_MOD=\$MOD\"
if [ -n \"\$MOD\" ]; then
  ls -la \"\$MOD\"
  sha256sum \"\$MOD\"
  modinfo \"\$MOD\"
fi
echo --- MODULE PARAMETERS ---
ls -la /sys/module/qca_cld3_peach_v2/parameters/ 2>&1 || true
for f in con_mode country_code; do
  [ -r \"/sys/module/qca_cld3_peach_v2/parameters/\$f\" ] && echo \"\$f=\$(cat /sys/module/qca_cld3_peach_v2/parameters/\$f)\"
done
echo --- FIRMWARE FILES ---
ls -la /vendor/firmware_mnt/image/amss* /vendor/firmware/wlan/qca_cld/peach_v2/ 2>&1 || true
echo --- WCNSS INI ---
find /vendor -name \"WCNSS_qcom_cfg.ini\" 2>/dev/null
echo --- DMESG WLAN/FW VERSION ---
dmesg | grep -iE \"qca_cld|peach|fw version|firmware|wmi_service|NAN|NDI|PASSTHRU|WCN7851|cnss\" | tail -n 60
'"

echo "=== [3] Network Interfaces, iw Capabilities & NixOS Container ==="
adb -s "$SERIAL" shell "su -c '
ip -br link
ip -br addr
which iw tcpdump python3 2>&1 || true
iw dev 2>&1 || true
iw list 2>&1 | head -n 140 || true
echo --- NIXOS / LINUX CONTAINERS ---
ls -la /data/local/ /data/adb/ /data/nixos* /data/linux* 2>&1 || true
find /data -maxdepth 3 -iname \"*nix*\" -o -iname \"*omdrop*\" -o -iname \"*owly*\" 2>/dev/null | head -n 40
'"
