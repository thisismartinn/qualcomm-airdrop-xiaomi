#!/usr/bin/env bash
# bench_tx_matrix.sh — Single-variable Phase 2 AWDL / Wondertap TX A/B benchmark matrix.
#
# Runs controlled Android -> Apple peer sends over ADB, changing ONE knob at a time
# against the proven nezha-wonder-exp baseline, and reports:
#   - Pure transfer throughput (accepted -> done, excluding discovery/Ask latency)
#   - Send-start latency (linked +Nms, accepted +Nms)
#   - owly STATS (tx_unicast, tx_amsdu, tx_single, batch[1,2,3-4,5+], 149-slots)
#   - Kernel wondertap counters (txf, txbp) and SSR/assert count
#
# Always restores all overrides back to clean defaults on EXIT/INT/TERM.
#
# Usage:
#   ./scripts/bench_tx_matrix.sh --mac AA:BB:CC:DD:EE:FF [--size-mib 64] [--runs 3]
#   ./scripts/bench_tx_matrix.sh --to "MacBook Pro" [--size-mib 64] [--runs 3]
#   STAGES="baseline bbr burst_fast" ./scripts/bench_tx_matrix.sh --mac AA:BB:..

set -euo pipefail

TARGET_FLAG="--mac"
TARGET_VAL=""
SIZE_MIB=64
RUNS=3
ADB_BIN="${ADB:-adb}"
ADB_SERIAL="${ADB_SERIAL:-}"
CTL_PATH="${CTL_PATH:-/data/adb/modules/razr-airdrop/bin/airdropctl}"
CFG_DIR="/data/adb/razr-airdrop"
STAGES="${STAGES:-baseline upload_store bbr_cwnd burst_fast tap_batch16 short_gi retry7 wmm_vi fw_autorate}"

while [[ $# -gt 0 ]]; do
  case "$1" in
    --mac) TARGET_FLAG="--mac"; TARGET_VAL="${2:?}"; shift 2 ;;
    --to) TARGET_FLAG="--to"; TARGET_VAL="${2:?}"; shift 2 ;;
    --size-mib) SIZE_MIB="${2:?}"; shift 2 ;;
    --runs) RUNS="${2:?}"; shift 2 ;;
    -h|--help)
      sed -n '2,20p' "$0" | grep '^#' | sed 's/^# \?//'
      exit 0 ;;
    *) echo "Unknown arg: $1" >&2; exit 1 ;;
  esac
done

if [[ -z "$TARGET_VAL" ]]; then
  echo "ERROR: --mac <mac> or --to <name> is required" >&2
  exit 1
fi

ADB_ARGS=()
[[ -n "$ADB_SERIAL" ]] && ADB_ARGS=(-s "$ADB_SERIAL")
dev() { "$ADB_BIN" "${ADB_ARGS[@]+"${ADB_ARGS[@]}"}" shell su -c sh <<< "$1"; }

"$ADB_BIN" "${ADB_ARGS[@]+"${ADB_ARGS[@]}"}" get-state >/dev/null 2>&1 || {
  echo "ERROR: no adb device connected" >&2
  exit 1
}

KNOB_FILES=(
  upload_store
  tcp_cong
  tcp_initcwnd
  tcp_initrwnd
  awdl_txqlen
  burst_pause_us
  burst_size
  unicast_queue
  tap_batch
  unicast_guard_us
  wonder_gi
  wonder_data_retry
  wonder_nonaggr_retry
  wonder_data_tid
  wonder_mcs
  wonder_ast_override
  wonder_peer_sync
)

clear_all_knobs() {
  local rm_list=""
  for f in "${KNOB_FILES[@]}"; do
    rm_list="$rm_list $CFG_DIR/$f"
  done
  dev "rm -f $rm_list; [ -w /sys/module/qca_cld3_peach_v2/parameters/wonder_peer ] && echo clear > /sys/module/qca_cld3_peach_v2/parameters/wonder_peer 2>/dev/null || true" >/dev/null 2>&1 || true
}

restart_radio() {
  dev "$CTL_PATH stop" >/dev/null 2>&1 || true
  sleep 1
  dev "$CTL_PATH start auto" >/dev/null
  for _ in $(seq 1 25); do
    if dev "$CTL_PATH status" 2>/dev/null | grep -q '"standalone_running":true'; then
      sleep 1
      return 0
    fi
    sleep 1
  done
  echo "WARN: standalone did not confirm up within 25s" >&2
}

cleanup() {
  echo
  echo "[cleanup] Restoring clean baseline defaults..."
  clear_all_knobs
  restart_radio || true
}
trap cleanup EXIT INT TERM

# Stage payload once on device (/dev/urandom, deterministic size).
DEV_PAYLOAD="/data/local/tmp/bench_phase2_${SIZE_MIB}mib.bin"
SIZE_BYTES=$((SIZE_MIB * 1048576))
echo "[prep] Ensuring ${SIZE_MIB} MiB (${SIZE_BYTES} B) payload on device..."
dev "if [ ! -f $DEV_PAYLOAD ] || [ \$(stat -c %s $DEV_PAYLOAD 2>/dev/null || echo 0) != $SIZE_BYTES ]; then dd if=/dev/urandom of=$DEV_PAYLOAD bs=1048576 count=$SIZE_MIB 2>/dev/null; fi"

SUMMARY_FILE="$(mktemp)"
printf '| Stage | Pure Avg (MB/s) | Pure Runs (MB/s) | Accepted (+ms) | AST Overrides | Kernel / Drops |\n' > "$SUMMARY_FILE"
printf '|---|---:|---|---:|---:|---|\n' >> "$SUMMARY_FILE"

STAGE_NEEDS_PEER=0

apply_stage_knobs() {
  local stage="$1"
  STAGE_NEEDS_PEER=0
  clear_all_knobs
  case "$stage" in
    baseline)
      dev "echo 0 > $CFG_DIR/wonder_peer_sync && echo 0 > $CFG_DIR/wonder_ast_override && echo 7 > $CFG_DIR/wonder_mcs && echo 0 > $CFG_DIR/wonder_gi" ;;
    upload_store)
      dev ": > $CFG_DIR/upload_store" ;;
    bbr_cwnd)
      dev "echo bbr > $CFG_DIR/tcp_cong && echo 32 > $CFG_DIR/tcp_initcwnd && echo 64 > $CFG_DIR/tcp_initrwnd && echo 1500 > $CFG_DIR/awdl_txqlen" ;;
    burst_fast)
      dev "echo 0 > $CFG_DIR/burst_pause_us && echo 128 > $CFG_DIR/burst_size && echo 256 > $CFG_DIR/unicast_queue" ;;
    tap_batch16)
      dev "echo 16 > $CFG_DIR/tap_batch" ;;
    short_gi)
      dev "echo 1 > $CFG_DIR/wonder_gi" ;;
    retry7)
      dev "echo 7 > $CFG_DIR/wonder_data_retry && echo 7 > $CFG_DIR/wonder_nonaggr_retry" ;;
    wmm_vi)
      dev "echo 5 > $CFG_DIR/wonder_data_tid" ;;
    fw_autorate)
      dev "echo 255 > $CFG_DIR/wonder_mcs" ;;
    peer_ast_mcs7)
      STAGE_NEEDS_PEER=1
      dev "echo 0 > $CFG_DIR/wonder_peer_sync && echo 1 > $CFG_DIR/wonder_ast_override && echo 7 > $CFG_DIR/wonder_mcs" ;;
    peer_ast_mcs9)
      STAGE_NEEDS_PEER=1
      dev "echo 0 > $CFG_DIR/wonder_peer_sync && echo 1 > $CFG_DIR/wonder_ast_override && echo 9 > $CFG_DIR/wonder_mcs" ;;
    peer_ast_mcs9_sgi)
      STAGE_NEEDS_PEER=1
      dev "echo 0 > $CFG_DIR/wonder_peer_sync && echo 1 > $CFG_DIR/wonder_ast_override && echo 9 > $CFG_DIR/wonder_mcs && echo 1 > $CFG_DIR/wonder_gi" ;;
    peer_ast_ra)
      STAGE_NEEDS_PEER=1
      dev "echo 0 > $CFG_DIR/wonder_peer_sync && echo 1 > $CFG_DIR/wonder_ast_override && echo 255 > $CFG_DIR/wonder_mcs" ;;
    peer_ast_off)
      STAGE_NEEDS_PEER=1
      dev "echo 0 > $CFG_DIR/wonder_peer_sync && echo 0 > $CFG_DIR/wonder_ast_override && echo 7 > $CFG_DIR/wonder_mcs" ;;
    *)
      echo "ERROR: unknown stage '$stage'" >&2; return 1 ;;
  esac
}

register_stage_peer() {
  local mac=""
  if [[ "$TARGET_FLAG" == "--mac" ]]; then
    mac="$TARGET_VAL"
  else
    mac="$(dev 'grep -m1 -oE "([0-9a-fA-F]{2}:){5}[0-9a-fA-F]{2}" /data/local/tmp/awdl/peers.txt 2>/dev/null' | tr -d '\r\n')"
  fi
  if [[ -z "$mac" ]]; then
    echo "  WARN: peer_ast stage requested but no MAC available (pass --mac <AA:BB:CC:DD:EE:FF>)" >&2
    return 1
  fi
  dev "echo \"add $mac\" > /sys/module/qca_cld3_peach_v2/parameters/wonder_peer"
  local pstat
  pstat="$(dev 'cat /sys/module/qca_cld3_peach_v2/parameters/wonder_peer 2>/dev/null' | tr -d '\r\n')"
  echo "  peer:   $pstat"
}

run_stage() {
  local stage="$1"
  echo
  echo "═══════════════════════════════════════════════════════════"
  echo " STAGE: $stage (runs=$RUNS, size=${SIZE_MIB} MiB)"
  echo "═══════════════════════════════════════════════════════════"
  apply_stage_knobs "$stage"
  restart_radio

  if [[ "$STAGE_NEEDS_PEER" == "1" ]]; then
    register_stage_peer || true
  fi

  local ast0 ast1 ast_delta
  ast0="$(dev 'cat /sys/module/qca_cld3_peach_v2/parameters/wonder_ast_overrides 2>/dev/null || echo 0' | tr -cd '0-9')"
  ast0="${ast0:-0}"

  local pure_list=()
  local acc_list=()
  for r in $(seq 1 "$RUNS"); do
    local t0 t1 out wall_ms linked_ms acc_ms done_ms pure_ms pure_mbs
    t0="$(python3 -c 'import time; print(int(time.time()*1000))')"
    out="$(dev "$CTL_PATH send $TARGET_FLAG \"$TARGET_VAL\" --seconds 45 $DEV_PAYLOAD" 2>&1 || true)"
    t1="$(python3 -c 'import time; print(int(time.time()*1000))')"
    wall_ms=$((t1 - t0))

    linked_ms="$(printf '%s' "$out" | sed -n 's/.*linked +\([0-9][0-9]*\)ms.*/\1/p' | head -n1)"
    acc_ms="$(printf '%s' "$out" | sed -n 's/.*accepted +\([0-9][0-9]*\)ms.*/\1/p' | head -n1)"
    done_ms="$(printf '%s' "$out" | sed -n 's/.*done +\([0-9][0-9]*\)ms.*/\1/p' | head -n1)"

    if [[ -n "$acc_ms" && -n "$done_ms" && "$done_ms" -gt "$acc_ms" ]] && printf '%s' "$out" | grep -q '"ok":true'; then
      pure_ms=$((done_ms - acc_ms))
      pure_mbs="$(python3 -c "print(f'{$SIZE_BYTES / ($pure_ms / 1000.0) / 1_000_000:.2f}')")"
      pure_list+=("$pure_mbs")
      acc_list+=("$acc_ms")
      echo "  run $r: OK  pure=${pure_mbs} MB/s (${pure_ms} ms)  wall=${wall_ms} ms  linked=+${linked_ms:-?}ms  accepted=+${acc_ms}ms"
    else
      echo "  run $r: FAIL  wall=${wall_ms} ms  out=$(printf '%s' "$out" | tail -c 220)"
    fi
    sleep 2
  done

  local kstat owly_stat ssr_cnt
  ast1="$(dev 'cat /sys/module/qca_cld3_peach_v2/parameters/wonder_ast_overrides 2>/dev/null || echo 0' | tr -cd '0-9')"
  ast1="${ast1:-0}"
  ast_delta=$((ast1 - ast0))
  kstat="$(dev 'cat /sys/module/qca_cld3_peach_v2/parameters/wonder_probe 2>/dev/null' | tr -d '\r\n')"
  owly_stat="$(dev 'grep -h STATS /data/local/tmp/awdl/standalone.log 2>/dev/null | tail -n1' | tr -d '\r\n')"
  ssr_cnt="$(dev 'dmesg 2>/dev/null | grep -ciE "(peach_v2|qca_cld3|cnss).*(subsystem.*restart|firmware.*assert|firmware hang|Asserted in:)|cmnos_assert" || echo 0' | tr -d '\r\n')"
  echo "  ast_overrides delta: +${ast_delta} (total=${ast1})"
  echo "  kernel: $kstat"
  echo "  owly:   $owly_stat"
  echo "  dmesg ssr/assert (cumulative): $ssr_cnt"

  local avg_pure="FAIL" avg_acc="?" runs_str="-"
  if [[ ${#pure_list[@]} -gt 0 ]]; then
    runs_str="$(IFS=,; echo "${pure_list[*]}")"
    avg_pure="$(python3 -c "vals=[${runs_str}]; print(f'{sum(vals)/len(vals):.2f}')")"
    avg_acc="$(python3 -c "vals=[$(IFS=,; echo "${acc_list[*]}")]; print(int(sum(vals)/len(vals)))")"
  fi
  printf '| `%s` | **%s** | %s | %s | +%s | ssr=%s; `%s` |\n' \
    "$stage" "$avg_pure" "$runs_str" "$avg_acc" "$ast_delta" "$ssr_cnt" "$kstat" >> "$SUMMARY_FILE"
}

echo "TX Matrix Benchmark (peer must be awake in Everyone/auto-accept mode)"
echo "Stages: $STAGES"
for st in $STAGES; do
  run_stage "$st"
done

echo
echo "═══════════════════════════════════════════════════════════"
echo " SUMMARY (pure accepted -> done MB/s, higher is better)"
echo "═══════════════════════════════════════════════════════════"
cat "$SUMMARY_FILE"
rm -f "$SUMMARY_FILE"
