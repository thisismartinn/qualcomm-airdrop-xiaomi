#!/system/bin/sh
# Native AirDrop — boot-time Wondertap firmware bind-mount (optional, boot-loop safe).
# Activates ONLY when $MODDIR/firmware/peach/amss20.bin is present.
# Never modifies /vendor, /vendor_dlkm, or /boot.

MODDIR="${0%/*}"
CFG_DIR="/data/adb/razr-airdrop"
FW_SRC="$MODDIR/firmware/peach/amss20.bin"
FW_DST="/vendor/firmware_mnt/image/peach/amss20.bin"
PENDING="$CFG_DIR/fw_pending"
SKIPPED="$CFG_DIR/fw_skipped"

[ -f "$FW_SRC" ] || exit 0
[ -f "$FW_DST" ] || exit 0

mkdir -p "$CFG_DIR" 2>/dev/null || true

# Boot-loop guard: if the previous boot armed fw_pending and never reached
# sys.boot_completed=1 (which clears fw_pending in service.sh), fall back to
# stock firmware automatically.
if [ -f "$PENDING" ]; then
  rm -f "$PENDING"
  : > "$SKIPPED" 2>/dev/null || true
  exit 0
fi

# Respect explicit fallback marker until removed (or module reinstalled).
[ -f "$SKIPPED" ] && exit 0

: > "$PENDING" 2>/dev/null || true
chmod 0440 "$FW_SRC" 2>/dev/null || true
chown system:system "$FW_SRC" 2>/dev/null || true
chcon --reference="$FW_DST" "$FW_SRC" 2>/dev/null || true
mount --bind "$FW_SRC" "$FW_DST" 2>/dev/null || rm -f "$PENDING"
