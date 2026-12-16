#!/system/bin/sh
# Native AirDrop — Magisk / KernelSU late_start service
# Strictly RAM-only: never modifies /vendor, /vendor_dlkm, or /boot.

MODDIR="${0%/*}"
RUN_DIR="/data/local/tmp/awdl"
CFG_DIR="/data/adb/razr-airdrop"
LOG="$RUN_DIR/service.log"

mkdir -p "$RUN_DIR" "$CFG_DIR"
chmod 0755 "$RUN_DIR" "$CFG_DIR"

log() {
  echo "$(date '+%Y-%m-%d %H:%M:%S') [service] $*" >> "$LOG"
}

# 1. Wait for Android boot completion
log "Waiting for sys.boot_completed=1"
i=0
while [ "$(getprop sys.boot_completed)" != "1" ]; do
  sleep 2
  i=$((i + 1))
  [ "$i" -ge 90 ] && break
done
log "Boot completed (waited $((i * 2))s)"
rm -f "$CFG_DIR/fw_pending" 2>/dev/null || true

# 2. Wait briefly for stock Wi-Fi driver to settle before RAM swap
i=0
while ! grep -q '^qca_cld3_peach_v2 ' /proc/modules 2>/dev/null; do
  sleep 1
  i=$((i + 1))
  [ "$i" -ge 30 ] && break
done

# 3. Load patched AWDL / Wondertap kernel module strictly in RAM
if [ ! -e /sys/module/qca_cld3_peach_v2/parameters/awdl_enable ] &&
   [ ! -e /sys/module/qca_cld3_peach_v2/parameters/wonder_probe ]; then
  log "Loading RAM-only patched qca_cld3_peach_v2.ko"
  "$MODDIR/bin/airdropctl" load >> "$LOG" 2>&1 || log "WARN: module load returned $?"
else
  log "Patched qca_cld3_peach_v2.ko already active"
fi

# 3b. Wi-Fi was turned off by AirDrop (Wi-Fi-off option) and the phone then rebooted/crashed:
#     "svc wifi disable" persists across reboots, so restore it now.
if [ -f "$CFG_DIR/wifi_was_on" ]; then
  log "Stale wifi_was_on flag; restoring Wi-Fi"
  rm -f "$CFG_DIR/wifi_was_on"
  svc wifi enable >> "$LOG" 2>&1 || true
fi

# 4. Clear stale runtime PID files from prior boot and launch supervisor daemon
rm -f "$RUN_DIR/standalone.pid" "$RUN_DIR/receive.pid" "$RUN_DIR/send.active" 2>/dev/null || true
if [ -f "$RUN_DIR/airdropd.pid" ]; then
  _old_dpid="$(cat "$RUN_DIR/airdropd.pid" 2>/dev/null | tr -cd '0-9')"
  if [ -z "$_old_dpid" ] || ! kill -0 "$_old_dpid" 2>/dev/null ||
     ! tr '\0' ' ' < "/proc/$_old_dpid/cmdline" 2>/dev/null | grep -q 'airdropd'; then
    rm -f "$RUN_DIR/airdropd.pid" 2>/dev/null || true
  fi
fi
if [ -x "$MODDIR/bin/airdropd" ]; then
  log "Starting airdropd"
  nohup "$MODDIR/bin/airdropd" >> "$RUN_DIR/airdropd.log" 2>&1 &
fi

# 4b. Phase 3C (Dual Mode): publish com.domestic.xoscomm.IDomesticXOsComm/default for
#     native HyperOS 4 Xiaomi Share ("Share with Apple devices") unless stock already owns it
#     or user opted out via /data/adb/razr-airdrop/xos_disable.
if [ -f "$MODDIR/bin/xos_bridge" ] && [ ! -f "$CFG_DIR/xos_disable" ] &&
   [ -e /sys/module/qca_cld3_peach_v2/parameters/wonder_probe ]; then
  chmod 0755 "$MODDIR/bin/xos_bridge" 2>/dev/null || true
  # Bug #2 fix: Android 16 netpolicy APP_BACKGROUND drops incoming TCP on xos0 when
  # com.miui.mishare.connectivity receives in the background (ReceiveWindow).
  dumpsys deviceidle whitelist +com.miui.mishare.connectivity >/dev/null 2>&1 || true
  _ms_uid="$(pm list packages -U com.miui.mishare.connectivity 2>/dev/null | sed -n 's/.*uid:\([0-9][0-9]*\).*/\1/p' | head -n1)"
  if [ -n "$_ms_uid" ]; then
    cmd netpolicy add restrict-background-whitelist "$_ms_uid" >/dev/null 2>&1 || true
    log "Whitelisted com.miui.mishare.connectivity (uid=$_ms_uid) for background xos0 receive"
  fi
  if /system/bin/service check com.domestic.xoscomm.IDomesticXOsComm/default 2>&1 | grep -q ': found'; then
    log "IDomesticXOsComm/default already published; skipping xos_bridge"
  else
    log "Starting supervised xos_bridge (IDomesticXOsComm/default)"
    (
      export AIRDROPCTL_BIN="$MODDIR/bin/airdropctl"
      while [ ! -f "$CFG_DIR/xos_disable" ]; do
        "$MODDIR/bin/xos_bridge" --serve >> "$RUN_DIR/xos_bridge.log" 2>&1
        rc=$?
        echo "$(date '+%Y-%m-%d %H:%M:%S') [xos_bridge] exited rc=$rc; restarting in 3s" >> "$RUN_DIR/xos_bridge.log"
        sleep 3
      done
    ) </dev/null >/dev/null 2>&1 &
    echo $! > "$RUN_DIR/xos_bridge.sup.pid"
  fi
  # Ensure HyperOS Share Sheet entry is enabled once xos_bridge + wonder_enable are up.
  ( sleep 2; pm enable com.miui.mishare.connectivity/com.xiaomi.sharop.AirDropShareTrampolineActivity >/dev/null 2>&1 || true ) </dev/null >/dev/null 2>&1 &
fi

# 5. Optionally auto-start AWDL + receiver if user enabled auto-start in config
if [ -f "$CFG_DIR/config.env" ]; then
  # shellcheck disable=SC1090
  . "$CFG_DIR/config.env"
fi
if [ "${AUTO_START:-0}" = "1" ] && [ "${RECEIVE_MODE:-off}" != "off" ]; then
  log "AUTO_START=1 (mode=${RECEIVE_MODE}); starting AirDrop"
  "$MODDIR/bin/airdropctl" start "$RECEIVE_MODE" >> "$LOG" 2>&1 || log "WARN: auto-start returned $?"
else
  "$MODDIR/bin/airdropctl" status > "$RUN_DIR/state.json" 2>/dev/null || true
  chmod 0644 "$RUN_DIR/state.json" 2>/dev/null || true
fi
