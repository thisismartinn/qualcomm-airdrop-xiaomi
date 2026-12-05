#!/usr/bin/env bash
# Gate 0 Live RF Oracle Capture on m2air
# Captures 802.11 / AWDL frames on m2air while reference device transmits Gate 0 probe frames.
set -euo pipefail

IFACE="${1:-awdl0}"
OUT="${2:-/tmp/gate0-m2air.pcap}"
DUR="${3:-15}"

echo "=== m2air RF oracle: iface=$IFACE out=$OUT dur=${DUR}s ==="
ip -br link show "$IFACE" 2>&1 || true
sudo -n timeout "$DUR" tcpdump -i "$IFACE" -w "$OUT" -U -n 2>&1 || true
ls -la "$OUT" 2>&1 || true
tcpdump -r "$OUT" -e -n -c 30 2>&1 || true
