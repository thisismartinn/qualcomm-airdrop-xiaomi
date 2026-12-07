#!/system/bin/sh
# Magisk / KernelSU module installer for Native AirDrop (RAM-only)
SKIPUNZIP=0

ui_print "*************************************************"
ui_print " Native AirDrop (AWDL / owly)"
ui_print " RAM-only module: zero /vendor or /boot edits"
ui_print "*************************************************"

if [ ! -f "$MODPATH/qca_cld3_peach_v2-wonder.ko" ] && [ ! -f "$MODPATH/qca_cld3_peach_v2-awdl.ko" ]; then
  abort "! Missing qca_cld3_peach_v2-wonder.ko / qca_cld3_peach_v2-awdl.ko in module zip"
fi

if [ ! -f "$MODPATH/bin/owly" ]; then
  abort "! Missing bin/owly in module zip"
fi

set_perm_recursive "$MODPATH" 0 0 0755 0644
[ -f "$MODPATH/post-fs-data.sh" ] && set_perm "$MODPATH/post-fs-data.sh" 0 0 0755
set_perm "$MODPATH/service.sh" 0 0 0755
set_perm "$MODPATH/uninstall.sh" 0 0 0755
set_perm "$MODPATH/bin/owly" 0 0 0755
set_perm "$MODPATH/bin/airdropctl" 0 0 0755
set_perm "$MODPATH/bin/airdropd" 0 0 0755

mkdir -p /data/adb/razr-airdrop
chmod 0755 /data/adb/razr-airdrop

ui_print "- Installed to $MODPATH"
ui_print "- Reboot to load patched AWDL module in RAM and start airdropd"
