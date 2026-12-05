#!/system/bin/sh
# Safe runtime loader for Gate 2 concurrent AWDL qca_cld3_peach_v2-awdl.ko on reference device.
# NEVER modifies /vendor/lib/modules or /boot — loads strictly from /data/local/tmp/.
set -eu

KO_PATH="${KO_PATH:-/data/local/tmp/awdl/qca_cld3_peach_v2-awdl.ko}"
AWDL_FREQ="${AWDL_FREQ:-2437}"
AWDL_MAC="${AWDL_MAC:-02:17:f2:60:00:02}"
PARAMS="/sys/module/qca_cld3_peach_v2/parameters"

case "${1:-up}" in
  load)
    if [ ! -f "$KO_PATH" ]; then
      echo "Missing $KO_PATH" >&2
      exit 1
    fi
    svc wifi disable || true
    sleep 1
    rmmod qca_cld3_peach_v2 2>/dev/null || true
    insmod "$KO_PATH"
    sleep 2
    svc wifi enable || true
    echo "Loaded $KO_PATH (stock /vendor untouched)"
    ;;
  up)
    echo "$AWDL_FREQ" > "$PARAMS/awdl_freq"
    echo "$AWDL_MAC" > "$PARAMS/awdl_mac"
    echo 1 > "$PARAMS/awdl_enable"
    ip link set awdlmon0 mtu 8192 2>/dev/null || true
    ip link set awdlmon0 up
    for q in /sys/class/net/awdlmon0/queues/tx-*/xps_cpus; do
      [ -w "$q" ] && echo 0 > "$q" 2>/dev/null || true
    done
    [ -w /sys/class/net/awdlmon0/queues/tx-0/xps_cpus ] && echo ff > /sys/class/net/awdlmon0/queues/tx-0/xps_cpus 2>/dev/null || true
    cat "$PARAMS/awdl_status"
    ;;
  down)
    echo 0 > "$PARAMS/awdl_enable"
    cat "$PARAMS/awdl_status"
    ;;
  freq)
    echo "${2:-5745}" > "$PARAMS/awdl_freq"
    cat "$PARAMS/awdl_status"
    ;;
  status)
    cat "$PARAMS/awdl_status"
    ;;
  *)
    echo "Usage: $0 {load|up|down|freq <mhz|6|44|149>|status}" >&2
    exit 1
    ;;
esac
