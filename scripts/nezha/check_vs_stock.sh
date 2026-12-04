#!/usr/bin/env bash
# Compare a built nezha qca_cld3_peach_v2-awdl.ko against the stock module.
# Usage: scripts/nezha/check_vs_stock.sh <built-awdl.abi.json> [stock.abi.json]
# Exit 0 only if there are zero CRC mismatches and ops/struct sizes agree.
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
BUILT="${1:?built abi json}"
STOCK="${2:-$ROOT/artifacts/nezha-stock/stock_qca_cld3_peach_v2.abi.json}"
python3 -I "$ROOT/scripts/build/nezha_abi_dump.py" --diff "$STOCK" "$BUILT"
