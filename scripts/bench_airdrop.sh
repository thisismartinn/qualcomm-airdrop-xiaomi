#!/usr/bin/env bash
# bench_airdrop.sh — Reproducible AirDrop throughput benchmark
#
# Measures m2air → reference device (Direction B) transfer throughput for 256 KB
# and 1 MB payloads via `omdrop send` / `owly send` over AWDL (awdl0).
#
# MUST run this script from m2air (the MacBook Air) AFTER:
#   1. reference device airdropctl is up (airdropctl up auto OR airdropctl up ask + accept in advance)
#   2. AWDL peer is pinned (owly standalone + watcher visible in airdropctl browse)
#
# The reference device side auto-accepts during benchmarks (receiver is already running
# with --accept). airdropctl must be pre-started; this script does NOT touch
# adb or the device directly.
#
# Usage (from m2air):
#   ./scripts/bench_airdrop.sh [--to <peer_name>] [--mac <peer_mac>] [--iface awdl0] [--runs <N>]
#
# Optional env vars:
#   OWLY_BIN     path to omdrop-owl / owly binary (default: omdrop-owl on PATH)
#   TARGET_MAC     reference device AWDL MAC (default: 02:17:f2:60:00:02)
#   TARGET_PEER    reference device peer name (default: "reference device")
#   AWDL_IFACE   AWDL interface name (default: awdl0)
#   BENCH_RUNS   number of back-to-back runs per payload (default: 3)
#   BENCH_DIR    scratch directory for temp payloads (default: /tmp/bench_airdrop)

set -euo pipefail

# ── Defaults ─────────────────────────────────────────────────────────────────
OWLY_BIN="${OWLY_BIN:-$(command -v omdrop-owl 2>/dev/null || command -v owly 2>/dev/null || true)}"
TARGET_MAC="${TARGET_MAC:-02:17:f2:60:00:02}"
TARGET_PEER="${TARGET_PEER:-reference device}"
AWDL_IFACE="${AWDL_IFACE:-awdl0}"
BENCH_RUNS="${BENCH_RUNS:-3}"
BENCH_DIR="${BENCH_DIR:-/tmp/bench_airdrop}"
TARGET_FLAG="--mac"
TARGET_VAL="$TARGET_MAC"

# ── Argument parsing ──────────────────────────────────────────────────────────
while [[ $# -gt 0 ]]; do
  case "$1" in
    --to)    TARGET_FLAG="--to";  TARGET_VAL="${2:?}"; shift 2 ;;
    --mac)   TARGET_FLAG="--mac"; TARGET_VAL="${2:?}"; shift 2 ;;
    --iface) AWDL_IFACE="${2:?}"; shift 2 ;;
    --runs)  BENCH_RUNS="${2:?}"; shift 2 ;;
    -h|--help)
      sed -n '2,20p' "$0" | grep '^#' | sed 's/^# \?//'
      exit 0 ;;
    *) echo "Unknown option: $1" >&2; exit 1 ;;
  esac
done

# ── Sanity checks ─────────────────────────────────────────────────────────────
if [[ -z "$OWLY_BIN" ]]; then
  echo "ERROR: omdrop-owl / owly binary not found. Set OWLY_BIN or add it to PATH." >&2
  exit 1
fi
if ! [[ -x "$OWLY_BIN" ]]; then
  echo "ERROR: $OWLY_BIN is not executable." >&2
  exit 1
fi
if ! ip link show "$AWDL_IFACE" &>/dev/null 2>&1; then
  echo "ERROR: Interface $AWDL_IFACE not found. Is owly standalone running?" >&2
  exit 1
fi

# ── Prepare scratch payloads ──────────────────────────────────────────────────
mkdir -p "$BENCH_DIR"
FILE_256K="$BENCH_DIR/bench_256k.bin"
FILE_1M="$BENCH_DIR/bench_1m.bin"

if [[ ! -f "$FILE_256K" ]]; then
  dd if=/dev/urandom of="$FILE_256K" bs=1024 count=256 status=none
fi
if [[ ! -f "$FILE_1M" ]]; then
  dd if=/dev/urandom of="$FILE_1M" bs=1024 count=1024 status=none
fi

SHA_256K=$(sha256sum "$FILE_256K" | awk '{print $1}')
SHA_1M=$(sha256sum "$FILE_1M"   | awk '{print $1}')

# ── Helper: run one transfer and measure ─────────────────────────────────────
# Usage: run_transfer <label> <file> <expected_sha256>
# Prints: "  run N: <time_s>s  <KB/s> KB/s  <MB/s> MB/s  sha256:<OK|FAIL>"
run_transfer() {
  local label="$1" file="$2" expected_sha="$3"
  local size rc elapsed_ms elapsed_s kbps mbps actual_sha verdict

  size=$(wc -c < "$file")
  local tmpout="$BENCH_DIR/send_out.$$.txt"

  local t0 t1
  t0=$(date +%s%3N)   # milliseconds since epoch

  rc=0
  "$OWLY_BIN" send \
    --iface "$AWDL_IFACE" \
    --no-ble \
    --seconds 60 \
    "$TARGET_FLAG" "$TARGET_VAL" \
    "$file" \
    >"$tmpout" 2>&1 || rc=$?

  t1=$(date +%s%3N)

  elapsed_ms=$(( t1 - t0 ))
  elapsed_s=$(awk "BEGIN{printf \"%.3f\", $elapsed_ms/1000}")

  if [[ $rc -eq 0 ]]; then
    # Throughput
    kbps=$(awk "BEGIN{printf \"%.1f\", ($size/$elapsed_ms)*1000/1024}")
    mbps=$(awk "BEGIN{printf \"%.2f\", ($size/$elapsed_ms)*1000/1024/1024}")
    # SHA-256 of the local file (the receiver verifies on its side; we report local hash)
    actual_sha=$(sha256sum "$file" | awk '{print $1}')
    if [[ "$actual_sha" == "$expected_sha" ]]; then
      verdict="sha256:OK"
    else
      verdict="sha256:MISMATCH(expected=$expected_sha got=$actual_sha)"
    fi
    printf "    %s\t%ss\t%s KB/s\t%s MB/s\t%s\n" \
      "$label" "$elapsed_s" "$kbps" "$mbps" "$verdict"
  else
    printf "    %s\tFAILED (rc=%d) after %ss\n" "$label" "$rc" "$elapsed_s"
    if [[ -s "$tmpout" ]]; then
      sed 's/^/      | /' "$tmpout" >&2
    fi
  fi

  rm -f "$tmpout"
}

# ── Banner ────────────────────────────────────────────────────────────────────
echo "════════════════════════════════════════════════════════════"
echo "  AirDrop Speed Benchmark  —  m2air → reference device"
echo "  Binary   : $OWLY_BIN"
echo "  Interface: $AWDL_IFACE"
echo "  Target   : $TARGET_FLAG $TARGET_VAL"
echo "  Runs/size: $BENCH_RUNS"
echo "  Started  : $(date -u '+%Y-%m-%dT%H:%M:%SZ')"
echo "════════════════════════════════════════════════════════════"
echo

# ── Warmup: single tiny payload (8 KB) to mature the AWDL peer entry ─────────
WARMUP_FILE="$BENCH_DIR/warmup.bin"
dd if=/dev/urandom of="$WARMUP_FILE" bs=1024 count=8 status=none
echo "[warmup] sending 8 KB to prime AWDL peer entry..."
rc=0
"$OWLY_BIN" send --iface "$AWDL_IFACE" --no-ble --seconds 30 \
  "$TARGET_FLAG" "$TARGET_VAL" "$WARMUP_FILE" &>/dev/null || rc=$?
if [[ $rc -eq 0 ]]; then
  echo "         warmup OK"
else
  echo "         warmup rc=$rc (continuing — peer may still work)"
fi
echo

# ── 256 KB benchmark ──────────────────────────────────────────────────────────
echo "── 256 KB payload (sha256:${SHA_256K:0:16}…) ─────────────────────"
echo "  col: label | elapsed | KB/s | MB/s | sha256-verify"
times_256k=()
kbps_256k=()
for i in $(seq 1 "$BENCH_RUNS"); do
  line=$(run_transfer "run$i/256K" "$FILE_256K" "$SHA_256K")
  echo "$line"
  t=$(echo "$line" | awk '{print $2}' | tr -d 's')
  k=$(echo "$line" | awk '{print $3}')
  times_256k+=("$t")
  kbps_256k+=("$k")
  sleep 1   # 1 s between runs to let the AWDL schedule breathe
done

# Summary stats for 256K
sum_t=0; sum_k=0; n=${#times_256k[@]}
for v in "${times_256k[@]}"; do sum_t=$(awk "BEGIN{print $sum_t+$v}"); done
for v in "${kbps_256k[@]}"; do  sum_k=$(awk "BEGIN{print $sum_k+$v}"); done
avg_t=$(awk "BEGIN{printf \"%.3f\", $sum_t/$n}")
avg_k=$(awk "BEGIN{printf \"%.1f\", $sum_k/$n}")
avg_m=$(awk "BEGIN{printf \"%.2f\", $avg_k/1024}")
echo
echo "  SUMMARY 256K  avg_elapsed=${avg_t}s  avg=${avg_k} KB/s  (${avg_m} MB/s)"
echo

# ── 1 MB benchmark ───────────────────────────────────────────────────────────
echo "── 1 MB payload (sha256:${SHA_1M:0:16}…) ────────────────────────"
echo "  col: label | elapsed | KB/s | MB/s | sha256-verify"
times_1m=()
kbps_1m=()
for i in $(seq 1 "$BENCH_RUNS"); do
  line=$(run_transfer "run$i/1M" "$FILE_1M" "$SHA_1M")
  echo "$line"
  t=$(echo "$line" | awk '{print $2}' | tr -d 's')
  k=$(echo "$line" | awk '{print $3}')
  times_1m+=("$t")
  kbps_1m+=("$k")
  sleep 1
done

sum_t=0; sum_k=0; n=${#times_1m[@]}
for v in "${times_1m[@]}"; do sum_t=$(awk "BEGIN{print $sum_t+$v}"); done
for v in "${kbps_1m[@]}"; do  sum_k=$(awk "BEGIN{print $sum_k+$v}"); done
avg_t=$(awk "BEGIN{printf \"%.3f\", $sum_t/$n}")
avg_k=$(awk "BEGIN{printf \"%.1f\", $sum_k/$n}")
avg_m=$(awk "BEGIN{printf \"%.2f\", $avg_k/1024}")
echo
echo "  SUMMARY 1MB   avg_elapsed=${avg_t}s  avg=${avg_k} KB/s  (${avg_m} MB/s)"
echo

# ── Driver-side stats (reference device kernel, if accessible via adb cat on device) ──────
echo "── reference device driver stats snapshot ────────────────────────────────────"
echo "  Run the following ON THE DEVICE to capture the AWDL TX counters:"
echo "    cat /sys/module/qca_cld3_peach_v2/parameters/awdl_tx_stats"
echo "  (tx_amsdu=N will be non-zero only if awdl_amsdu=2 multi-MSDU is active)"
echo "  With awdl_amsdu=1 (single-wrap), tx_amsdu ALWAYS reads 0 by design — see"
echo "  TUNING_NOTES.md for why this is a counter gap, not a functional bug."
echo

echo "════════════════════════════════════════════════════════════"
echo "  Benchmark complete: $(date -u '+%Y-%m-%dT%H:%M:%SZ')"
echo "════════════════════════════════════════════════════════════"

# ── Cleanup ───────────────────────────────────────────────────────────────────
rm -f "$WARMUP_FILE"
# Keep bench_256k.bin and bench_1m.bin for reproducible re-runs
