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

# Built-in verified amss20.bin profiles:
#   s26u: Samsung Galaxy S26 Ultra (WLAN.GNG.2.0.c1-00044, Wonder Gen-2 w/ WMI svc 496/506)
#   op15: OnePlus 15 (WLAN.GNG.2.0-01536, Wonder Gen-1)
# Override expected hash via $CFG_DIR/fw_sha256 if testing another FW build.
S26U_AMSS_SHA256="71fc5c2eb2df048b6c4b494564cfbef730db879a3d8b4426c31ad23b5d448860"
S26U_AMSS_SIZE="7364672"
S26U_REGDB_SHA256="f3806be1cf67999b4ed4ecf19b4adfb5d53d8a8f1091d349e86b0952f65e80bb"
OP15_AMSS_SHA256="7060066b715573d01ae258198105976221c87df07eeccd3c5ddad0c26614c117"
OP15_AMSS_SIZE="7475264"

_fw_size="$(stat -c %s "$FW_SRC" 2>/dev/null || echo 0)"
_fw_actual="$(sha256sum "$FW_SRC" 2>/dev/null | cut -d' ' -f1)"
FW_PROFILE=""

if [ -f "$CFG_DIR/fw_sha256" ]; then
  _ov="$(tr -cd '0-9a-fA-F' < "$CFG_DIR/fw_sha256" 2>/dev/null | tr 'A-F' 'a-f' | head -c 64)"
  case "$_ov" in
    ????????????????????????????????????????????????????????????????)
      if [ "$_fw_actual" = "$_ov" ]; then
        FW_PROFILE="custom"
      else
        fw_log "custom fw_sha256 mismatch: got $_fw_actual want $_ov; not mounting"
        : > "$CFG_DIR/fw_bad_sha" 2>/dev/null || true
        exit 0
      fi
      ;;
  esac
fi

if [ -z "$FW_PROFILE" ]; then
  if [ "$_fw_actual" = "$S26U_AMSS_SHA256" ] && [ "$_fw_size" = "$S26U_AMSS_SIZE" ]; then
    FW_PROFILE="s26u"
  elif [ "$_fw_actual" = "$OP15_AMSS_SHA256" ] && [ "$_fw_size" = "$OP15_AMSS_SIZE" ]; then
    FW_PROFILE="op15"
  else
    fw_log "unrecognized amss20.bin (size=$_fw_size sha256=$_fw_actual); not mounting"
    : > "$CFG_DIR/fw_bad_sha" 2>/dev/null || true
    exit 0
  fi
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
  printf '%s\n' "$FW_PROFILE" > "$CFG_DIR/fw_active" 2>/dev/null || true
  fw_log "bind-mounted $FW_SRC (profile=$FW_PROFILE sha256 ok) at $FW_DST"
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
    fw_log "bind-mounted matched $_name (sha256 ok) at $_dst"
  else
    fw_log "WARN: $_name bind mount failed; keeping stock"
  fi
}

if [ "$FW_PROFILE" = "s26u" ] || [ "$FW_PROFILE" = "custom" ]; then
  # Matched Xiaomi 18 Pro Max (madrid) regulatory database for S26U WLAN.GNG.2.0.c1-00044.
  # Override expected hash via $CFG_DIR/regdb_sha256 if testing a newer madrid build.
  REGDB_SRC="$MODDIR/firmware/peach/regdb_xiaomi.bin"
  REGDB_WANT="$S26U_REGDB_SHA256"
  if [ -f "$CFG_DIR/regdb_sha256" ]; then
    _rov="$(tr -cd '0-9a-fA-F' < "$CFG_DIR/regdb_sha256" 2>/dev/null | tr 'A-F' 'a-f' | head -c 64)"
    case "$_rov" in
      ????????????????????????????????????????????????????????????????) REGDB_WANT="$_rov" ;;
    esac
  fi
  REGDB_DST=""
  if [ -f "/vendor/firmware_mnt/image/peach/regdb_xiaomi.bin" ]; then
    REGDB_DST="/vendor/firmware_mnt/image/peach/regdb_xiaomi.bin"
  elif [ -f "/vendor/firmware_mnt/image/peach/regdb.bin" ]; then
    REGDB_DST="/vendor/firmware_mnt/image/peach/regdb.bin"
  fi
  if [ -f "$REGDB_SRC" ]; then
    if [ -n "$REGDB_DST" ]; then
      fw_bind_checked "$REGDB_SRC" "$REGDB_DST" "$REGDB_WANT" "regdb_xiaomi.bin"
    else
      fw_log "WARN: regdb_xiaomi.bin present but no stock regdb target found under /vendor/firmware_mnt/image/peach/"
    fi
  elif [ "$FW_PROFILE" = "s26u" ]; then
    fw_log "WARN: s26u amss20.bin mounted without regdb_xiaomi.bin (18PM madrid regdb recommended)"
  fi
elif [ "$FW_PROFILE" = "op15" ]; then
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
fi

# Hardware-verified +58.8% RX winner (30.59 MB/s vs 19.26 MB/s, 0 malformed):
# dp_rx_buffer_size=4096 fits 3895 B Mac A-MSDUs in a single RX buffer.
# Enabled by default inside the boot-loop guard; opt-out via: touch $CFG_DIR/rx_buf_stock.
# Opt-in Phase 3B INI experiments:
#   touch $CFG_DIR/enable_sbs   -> override enable_sbs=1 (test 5G-Low + 5G-High dual-MAC SBS)
#   touch $CFG_DIR/mcc_adaptive -> override gEnableMCCAdaptiveScheduler=1
_ini_rx4k=0; [ ! -f "$CFG_DIR/rx_buf_stock" ] && _ini_rx4k=1
_ini_sbs=0;  [ -f "$CFG_DIR/enable_sbs" ] && _ini_sbs=1
_ini_mcca=0; [ -f "$CFG_DIR/mcc_adaptive" ] && _ini_mcca=1

if [ "$_ini_rx4k" = 1 ] || [ "$_ini_sbs" = 1 ] || [ "$_ini_mcca" = 1 ]; then
  INI_DST="/vendor/firmware/wlan/qca_cld/peach_v2/WCNSS_qcom_cfg.ini"
  INI_GEN="$CFG_DIR/WCNSS_qcom_cfg.ini"
  if [ -r "$INI_DST" ]; then
    _emit_ini_overrides() {
      [ "$_ini_rx4k" = 1 ] && echo 'dp_rx_buffer_size=4096'
      [ "$_ini_sbs" = 1 ]  && echo 'enable_sbs=1'
      [ "$_ini_mcca" = 1 ] && echo 'gEnableMCCAdaptiveScheduler=1'
    }
    _added=0
    while IFS= read -r _line || [ -n "$_line" ]; do
      case "$_line" in
        dp_rx_buffer_size=*|dp_rx_buffer_size\ =*) [ "$_ini_rx4k" = 1 ] && continue ;;
        enable_sbs=*|enable_sbs\ =*) [ "$_ini_sbs" = 1 ] && continue ;;
        gEnableMCCAdaptiveScheduler=*|gEnableMCCAdaptiveScheduler\ =*) [ "$_ini_mcca" = 1 ] && continue ;;
        END) [ "$_added" = 1 ] || { _emit_ini_overrides; _added=1; } ;;
      esac
      printf '%s\n' "$_line"
    done < "$INI_DST" > "$INI_GEN.tmp" 2>/dev/null
    if [ -s "$INI_GEN.tmp" ]; then
      [ "$_added" = 1 ] || _emit_ini_overrides >> "$INI_GEN.tmp"
      mv -f "$INI_GEN.tmp" "$INI_GEN"
      chmod 0644 "$INI_GEN" 2>/dev/null || true
      chcon --reference="$INI_DST" "$INI_GEN" 2>/dev/null || true
      if mount --bind "$INI_GEN" "$INI_DST" 2>/dev/null; then
        fw_log "bind-mounted WCNSS_qcom_cfg.ini (rx4k=$_ini_rx4k sbs=$_ini_sbs mcc_adaptive=$_ini_mcca)"
      else
        fw_log "WARN: WCNSS_qcom_cfg.ini bind mount failed; keeping stock INI"
      fi
    else
      rm -f "$INI_GEN.tmp"
    fi
  fi
fi
