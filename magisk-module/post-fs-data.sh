#!/system/bin/sh
# Native AirDrop — boot-time Wondertap firmware bind-mount (optional, boot-loop safe).
# Activates ONLY when $MODDIR/firmware/peach/amss20.bin is present, passes the
# SHA-256 integrity gate, and a previous boot with it reached boot_completed.
# Never modifies /vendor, /vendor_dlkm, or /boot.

MODDIR="${0%/*}"
CFG_DIR="/data/adb/razr-airdrop"
FW_SRC="$MODDIR/firmware/peach/amss20.bin"
FW_DST="/vendor/firmware_mnt/image/peach/amss20.bin"
PENDING="$CFG_DIR/fw_pending"
SKIPPED="$CFG_DIR/fw_skipped"
FW_LOG="$CFG_DIR/fw.log"

[ -f "$FW_SRC" ] || exit 0
[ -f "$FW_DST" ] || exit 0

mkdir -p "$CFG_DIR" 2>/dev/null || true
rm -f "$CFG_DIR/fw_active" 2>/dev/null || true

fw_log() {
  echo "$(date '+%Y-%m-%d %H:%M:%S') [post-fs-data] $*" >> "$FW_LOG" 2>/dev/null || true
}

# Firmware SHA-256 gate: verified OnePlus 15 WLAN.GNG.2.0-01536 amss20.bin.
# Override expected hash via $CFG_DIR/fw_sha256 if testing a different FW build.
FW_EXPECTED_SHA256="7060066b715573d01ae258198105976221c87df07eeccd3c5ddad0c26614c117"
FW_EXPECTED_SIZE="7475264"
if [ -f "$CFG_DIR/fw_sha256" ]; then
  _ov="$(tr -cd '0-9a-fA-F' < "$CFG_DIR/fw_sha256" 2>/dev/null | head -c 64)"
  case "$_ov" in
    ????????????????????????????????????????????????????????????????) FW_EXPECTED_SHA256="$_ov"; FW_EXPECTED_SIZE="" ;;
  esac
fi
_fw_size="$(stat -c %s "$FW_SRC" 2>/dev/null || echo 0)"
_fw_actual="$(sha256sum "$FW_SRC" 2>/dev/null | cut -d' ' -f1)"
if [ -n "$FW_EXPECTED_SIZE" ] && [ "$_fw_size" != "$FW_EXPECTED_SIZE" ]; then
  fw_log "size mismatch: got $_fw_size want $FW_EXPECTED_SIZE (sha256=$_fw_actual); not mounting"
  : > "$CFG_DIR/fw_bad_sha" 2>/dev/null || true
  exit 0
fi
if [ "$_fw_actual" != "$FW_EXPECTED_SHA256" ]; then
  fw_log "sha256 mismatch: got $_fw_actual want $FW_EXPECTED_SHA256; not mounting"
  : > "$CFG_DIR/fw_bad_sha" 2>/dev/null || true
  exit 0
fi
rm -f "$CFG_DIR/fw_bad_sha" 2>/dev/null || true

# Boot-loop guard: if the previous boot armed fw_pending and never reached
# sys.boot_completed=1 (which clears fw_pending in service.sh), fall back to
# stock firmware automatically.
if [ -f "$PENDING" ]; then
  if : > "$SKIPPED" 2>/dev/null; then
    rm -f "$PENDING"
    fw_log "previous boot never completed with bind-mounted FW; latching fw_skipped, booting stock FW"
  else
    fw_log "could not write fw_skipped; leaving fw_pending armed, not mounting"
  fi
  exit 0
fi

# Respect explicit fallback marker until removed (or module reinstalled).
[ -f "$SKIPPED" ] && exit 0

: > "$PENDING" 2>/dev/null || { fw_log "could not arm fw_pending; not mounting"; exit 0; }
chmod 0440 "$FW_SRC" 2>/dev/null || true
chown system:system "$FW_SRC" 2>/dev/null || true
chcon --reference="$FW_DST" "$FW_SRC" 2>/dev/null || true
if mount --bind "$FW_SRC" "$FW_DST" 2>/dev/null; then
  : > "$CFG_DIR/fw_active" 2>/dev/null || true
  fw_log "bind-mounted $FW_SRC (sha256 ok) at $FW_DST"
else
  rm -f "$PENDING"
  fw_log "ERROR: bind mount failed; booting stock FW"
  exit 0
fi

fw_bind_checked() {
  _src="$1"; _dst="$2"; _want="$3"; _name="$4"
  [ -f "$_src" ] && [ -f "$_dst" ] || return 0
  _actual="$(sha256sum "$_src" 2>/dev/null | cut -d' ' -f1)"
  if [ "$_actual" != "$_want" ]; then
    fw_log "$_name sha256 mismatch (got $_actual); not mounting"
    return 0
  fi
  chmod 0440 "$_src" 2>/dev/null || true
  chown system:system "$_src" 2>/dev/null || true
  chcon --reference="$_dst" "$_src" 2>/dev/null || true
  if mount --bind "$_src" "$_dst" 2>/dev/null; then
    fw_log "bind-mounted matched $_name (sha256 ok)"
  else
    fw_log "WARN: $_name bind mount failed; keeping stock"
  fi
}

# Matched Data20.msc debug string table for OP15 01536 (harmless if absent).
fw_bind_checked "$MODDIR/firmware/peach/Data20.msc" \
  "/vendor/firmware_mnt/image/peach/Data20.msc" \
  "a5885dd2f1fbc11fc89417dd9aee7bb5dbaf73786cc3731a847e32d41810d65b" "Data20.msc"

# Optional matched OP15 phy/aux ucode set for A/B testing (opt-in: touch $CFG_DIR/fw_fullset).
if [ -f "$CFG_DIR/fw_fullset" ]; then
  fw_bind_checked "$MODDIR/firmware/peach/phy_ucode20.elf" \
    "/vendor/firmware_mnt/image/peach/phy_ucode20.elf" \
    "8198f008c4d7b8f268d32ddf03e9fc7194f679f1c0da65da141935bd889c8878" "phy_ucode20.elf"
  fw_bind_checked "$MODDIR/firmware/peach/aux_ucode20.elf" \
    "/vendor/firmware_mnt/image/peach/aux_ucode20.elf" \
    "5193d4ac8f57c7d79e060a33c481d7a9d072c918e29c793accfcbea8d312913d" "aux_ucode20.elf"
fi

# Optional dp_rx_buffer_size=4096 INI overlay (opt-in: touch $CFG_DIR/rx_buf_4096).
# Learned from MiAirDrop: stock 2048 B RX buffers split 3895 B Mac A-MSDUs across
# multiple buffers; 4096 B fits a full AWDL MPDU in one buffer. Rebuilt each boot
# from stock INI inside the boot-loop guard.
if [ -f "$CFG_DIR/rx_buf_4096" ]; then
  INI_DST="/vendor/firmware/wlan/qca_cld/peach_v2/WCNSS_qcom_cfg.ini"
  INI_GEN="$CFG_DIR/WCNSS_qcom_cfg.ini"
  if [ -r "$INI_DST" ]; then
    _added=0
    while IFS= read -r _line || [ -n "$_line" ]; do
      case "$_line" in
        dp_rx_buffer_size=*) continue ;;
        END) [ "$_added" = 1 ] || { echo 'dp_rx_buffer_size=4096'; _added=1; } ;;
      esac
      printf '%s\n' "$_line"
    done < "$INI_DST" > "$INI_GEN.tmp" 2>/dev/null
    if [ -s "$INI_GEN.tmp" ]; then
      [ "$_added" = 1 ] || echo 'dp_rx_buffer_size=4096' >> "$INI_GEN.tmp"
      mv -f "$INI_GEN.tmp" "$INI_GEN"
      chmod 0644 "$INI_GEN" 2>/dev/null || true
      chcon --reference="$INI_DST" "$INI_GEN" 2>/dev/null || true
      if mount --bind "$INI_GEN" "$INI_DST" 2>/dev/null; then
        fw_log "bind-mounted WCNSS_qcom_cfg.ini with dp_rx_buffer_size=4096"
      else
        fw_log "WARN: WCNSS_qcom_cfg.ini bind mount failed; keeping stock INI"
      fi
    else
      rm -f "$INI_GEN.tmp"
    fi
  fi
fi
