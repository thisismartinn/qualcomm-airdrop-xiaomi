#!/usr/bin/env bash
# device_runner.sh — Local OpenCode (orbrouter/obliterated) runner for USB/device
# driver & radio diagnostics on the Motorola SM8750 reference device.
#
# Keeps all low-level device interaction and raw logs isolated from the
# orchestrating Gemini session, returning only a concise sanitized report.

set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
LOG_DIR="${ROOT_DIR}/logs"
REPORT_DIR="${ROOT_DIR}/reports"
mkdir -p "${LOG_DIR}" "${REPORT_DIR}"

MODEL="${DEVICE_RUNNER_MODEL:-orbrouter/obliterated}"
OPENCODE_BIN="${OPENCODE_BIN:-$(command -v opencode || echo /etc/profiles/per-user/thomas/bin/opencode)}"
SESSION_ID=""
TAG="run"

usage() {
  cat <<'EOF'
Usage: ./scripts/device_runner.sh [OPTIONS] "<task>"

Options:
  --tag <name>       Short label for report/log filenames (default: run)
  --session <id>     Reuse an existing OpenCode session ID
  --model <id>       Override model (default: orbrouter/obliterated)
  -h, --help         Show this help
EOF
}

while [[ $# -gt 0 ]]; do
  case "$1" in
    --tag)
      TAG="${2:-run}"
      shift 2
      ;;
    --session)
      SESSION_ID="${2:-}"
      shift 2
      ;;
    --model)
      MODEL="${2:-orbrouter/obliterated}"
      shift 2
      ;;
    -h|--help)
      usage
      exit 0
      ;;
    --)
      shift
      break
      ;;
    -*)
      echo "Unknown option: $1" >&2
      usage >&2
      exit 2
      ;;
    *)
      break
      ;;
  esac
done

TASK="${*:-}"
if [[ -z "${TASK}" ]]; then
  echo "Error: missing task description." >&2
  usage >&2
  exit 2
fi

SAFE_TAG="$(printf '%s' "${TAG}" | tr -cs 'A-Za-z0-9._-' '_' | sed 's/^_//;s/_$//')"
TS="$(date -u +%Y%m%dT%H%M%SZ)"
RUN_ID="${TS}_${SAFE_TAG:-run}"
RAW_LOG="${LOG_DIR}/${RUN_ID}.raw.log"
STDERR_LOG="${LOG_DIR}/${RUN_ID}.stderr.log"
RAW_OUT="${LOG_DIR}/${RUN_ID}.stdout.raw.txt"
REPORT_FILE="${REPORT_DIR}/${RUN_ID}.md"
LATEST_FILE="${REPORT_DIR}/latest.md"

read -r -d '' PROMPT <<EOF || true
You are the local hardware & driver test runner on host m2air (working directory: ${ROOT_DIR}) for the Motorola SM8750 reference device Wi-Fi/AWDL driver bring-up project.

TASK:
${TASK}

EXECUTION RULES:
1. Perform all necessary USB/ADB, driver, interface, and radio checks directly via your bash tool.
2. Save any raw kernel/device logs you collect into: ${RAW_LOG}
3. Always leave the device Wi-Fi in a clean, working state if you unload/reload drivers unless the task explicitly says otherwise.
4. Keep your final response strictly concise (<= 35 lines) using this exact structure:
   - STATUS: OK | FAIL | PARTIAL
   - SUMMARY:
     - (2 to 6 crisp technical bullets: error codes, C function names, Kconfig/ABI flags, interface/IP states, packet counts)
   - NEXT_ACTION: (concrete next engineering step, e.g. specific Kconfig or C change)
   - RAW_LOG: ${RAW_LOG}

STRICT OUTPUT SANITIZATION RULES (CRITICAL):
- NEVER paste raw dmesg/logcat lines, kernel timestamps, hex dumps, or SELinux audit/avc lines in your final response.
- NEVER quote raw shell commands containing su, rmmod, insmod, or /dev/block paths in your final response.
- Paraphrase all findings in clean, neutral driver-engineering prose.
EOF

CMD=("${OPENCODE_BIN}" run -m "${MODEL}" --auto --archived)
if [[ -n "${SESSION_ID}" ]]; then
  CMD+=(--session "${SESSION_ID}")
fi
CMD+=("${PROMPT}")

set +e
(cd "${ROOT_DIR}" && "${CMD[@]}") > "${RAW_OUT}" 2> "${STDERR_LOG}"
RC=$?
set -e

# Belt-and-suspenders sanitization before handing stdout back to the orchestrator:
# drop banner lines, raw kernel timestamp lines, SELinux avc lines, and raw privileged snippets.
awk '
  /^> build / { next }
  /avc:[[:space:]]*denied/ { next }
  /type=1400 audit\(/ { next }
  /^\[[[:space:]]*[0-9]+\.[0-9]+\]/ { next }
  {
    gsub(/su -c/, "[device-root-cmd]")
    gsub(/\/dev\/block\/by-name\/[A-Za-z0-9_.-]+/, "[device-partition]")
    print
  }
' "${RAW_OUT}" > "${REPORT_FILE}"

cp "${REPORT_FILE}" "${LATEST_FILE}"

echo "=== device_runner report (${RUN_ID}, exit=${RC}) ==="
cat "${REPORT_FILE}"
echo "=== saved: ${REPORT_FILE} ==="

exit "${RC}"
