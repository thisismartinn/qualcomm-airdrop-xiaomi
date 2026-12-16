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
[ -f "$MODPATH/bin/xos_bridge" ] && set_perm "$MODPATH/bin/xos_bridge" 0 0 0755

mkdir -p /data/adb/razr-airdrop
chmod 0755 /data/adb/razr-airdrop

# Preserve user-supplied Wondertap firmware blobs across module zip updates.
OLD_FW_DIR="/data/adb/modules/razr-airdrop/firmware/peach"
if [ -d "$OLD_FW_DIR" ]; then
  mkdir -p "$MODPATH/firmware/peach"
  chmod 0755 "$MODPATH/firmware" "$MODPATH/firmware/peach"
  _preserved=0
  for _f in "$OLD_FW_DIR"/*; do
    [ -f "$_f" ] || continue
    _bn="$(basename "$_f")"
    if [ ! -f "$MODPATH/firmware/peach/$_bn" ]; then
      cp -f "$_f" "$MODPATH/firmware/peach/$_bn" 2>/dev/null || continue
      chmod 0440 "$MODPATH/firmware/peach/$_bn" 2>/dev/null || true
      chown system:system "$MODPATH/firmware/peach/$_bn" 2>/dev/null || true
      chcon u:object_r:firmware_file:s0 "$MODPATH/firmware/peach/$_bn" 2>/dev/null || true
      _preserved=$((_preserved + 1))
    fi
  done
  [ "$_preserved" -gt 0 ] && ui_print "- Preserved $_preserved firmware blob(s) in firmware/peach/"
fi

ui_print "- Installed to $MODPATH"
ui_print "- Reboot to load patched AWDL module in RAM and start airdropd"
