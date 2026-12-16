#!/usr/bin/env bash
# Assemble a flashable RAM-only Magisk / KernelSU module zip for reference device Native AirDrop.
# Uses prebuilt artifacts from build-out/ (zero edits to /vendor, /vendor_dlkm, or /boot).
set -euo pipefail

REPO_ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
MOD_SRC="$REPO_ROOT/magisk-module"
BUILD_OUT="${BUILD_OUT:-$REPO_ROOT/build-out}"

KO_PATH="${KO_PATH:-$BUILD_OUT/qca_cld3_peach_v2-awdl.ko}"
OWLY_PATH="${OWLY_PATH:-$BUILD_OUT/owly-aarch64-musl}"
XOS_BRIDGE_PATH="${XOS_BRIDGE_PATH:-}"

VERSION="$(grep -E '^version=' "$MOD_SRC/module.prop" | head -n1 | cut -d= -f2)"
OUT_ZIP="${OUT_ZIP:-$BUILD_OUT/razr-airdrop-magisk-v${VERSION}.zip}"

if [[ ! -f "$KO_PATH" ]]; then
  echo "ERROR: Missing patched AWDL kernel module: $KO_PATH" >&2
  exit 1
fi
if [[ ! -f "$OWLY_PATH" ]]; then
  echo "ERROR: Missing static ARM64 owly binary: $OWLY_PATH" >&2
  exit 1
fi

STAGE_DIR="$(mktemp -d "${TMPDIR:-/tmp}/razr-airdrop-magisk.XXXXXX")"
trap 'rm -rf "$STAGE_DIR"' EXIT

KO_BASENAME="$(basename "$KO_PATH")"
cp -a "$MOD_SRC/." "$STAGE_DIR/"
mkdir -p "$STAGE_DIR/bin"
cp "$KO_PATH" "$STAGE_DIR/$KO_BASENAME"
cp "$OWLY_PATH" "$STAGE_DIR/bin/owly"
if [[ -n "$XOS_BRIDGE_PATH" && -f "$XOS_BRIDGE_PATH" ]]; then
  cp "$XOS_BRIDGE_PATH" "$STAGE_DIR/bin/xos_bridge"
fi

# Compatibility gate data: airdropctl refuses to insmod unless the running kernel and the
# stock module's vermagic match what this .ko was built against.
KREL_FILE="${KERNELRELEASE_FILE:-$(dirname "$KO_PATH")/kernelrelease.txt}"
KREL=""
[[ -f "$KREL_FILE" ]] && KREL="$(tr -d '[:space:]' < "$KREL_FILE")"
KO_VERMAGIC="$(strings -a "$KO_PATH" 2>/dev/null | sed -n 's/^vermagic=//p' | head -n1)"
{
  echo "KERNELRELEASE=\"$KREL\""
  echo "KO_VERMAGIC=\"$KO_VERMAGIC\""
  echo "KO_SHA256=\"$(sha256sum "$KO_PATH" | cut -d' ' -f1)\""
} > "$STAGE_DIR/compat.env"
echo "compat.env: KERNELRELEASE='$KREL' KO_VERMAGIC='$KO_VERMAGIC'"
if [[ -z "$KREL" ]]; then echo "WARNING: no kernelrelease.txt; compat gate will only check vermagic" >&2; fi

chmod 0755 \
  "$STAGE_DIR/META-INF/com/google/android/update-binary" \
  "$STAGE_DIR/customize.sh" \
  "$STAGE_DIR/service.sh" \
  "$STAGE_DIR/uninstall.sh" \
  "$STAGE_DIR/bin/owly" \
  "$STAGE_DIR/bin/airdropctl" \
  "$STAGE_DIR/bin/airdropd"
[[ -f "$STAGE_DIR/bin/xos_bridge" ]] && chmod 0755 "$STAGE_DIR/bin/xos_bridge"
[[ -f "$STAGE_DIR/post-fs-data.sh" ]] && chmod 0755 "$STAGE_DIR/post-fs-data.sh"
chmod 0644 \
  "$STAGE_DIR/META-INF/com/google/android/updater-script" \
  "$STAGE_DIR/module.prop" \
  "$STAGE_DIR/sepolicy.rule" \
  "$STAGE_DIR/$KO_BASENAME" \
  "$STAGE_DIR/compat.env"

(
  cd "$STAGE_DIR"
  SUM_FILES=(compat.env "$KO_BASENAME" bin/owly bin/airdropctl bin/airdropd service.sh sepolicy.rule)
  [[ -f bin/xos_bridge ]] && SUM_FILES+=(bin/xos_bridge)
  [[ -f post-fs-data.sh ]] && SUM_FILES+=(post-fs-data.sh)
  sha256sum "${SUM_FILES[@]}" > SHA256SUMS.txt
)
chmod 0644 "$STAGE_DIR/SHA256SUMS.txt"

mkdir -p "$(dirname "$OUT_ZIP")"
rm -f "$OUT_ZIP"

# Package deterministically with Python zipfile (preserves POSIX permissions, requires no external zip binary)
python3 - "$STAGE_DIR" "$OUT_ZIP" <<'PY'
import os
import stat
import sys
import zipfile

stage_dir, out_zip = sys.argv[1], sys.argv[2]

entries = []
for root, dirs, files in os.walk(stage_dir):
    dirs.sort()
    files.sort()
    for name in files:
        full = os.path.join(root, name)
        rel = os.path.relpath(full, stage_dir).replace(os.sep, "/")
        entries.append((full, rel))

with zipfile.ZipFile(out_zip, "w", compression=zipfile.ZIP_DEFLATED, compresslevel=6) as zf:
    for full, rel in entries:
        st = os.stat(full)
        mode = stat.S_IMODE(st.st_mode)
        zi = zipfile.ZipInfo(rel, date_time=(2026, 11, 28, 0, 0, 0))
        zi.create_system = 3  # Unix
        zi.external_attr = (stat.S_IFREG | mode) << 16
        zi.compress_type = zipfile.ZIP_DEFLATED
        with open(full, "rb") as fh:
            zf.writestr(zi, fh.read())

print(f"Packaged {len(entries)} files -> {out_zip}")
PY

sha256sum "$OUT_ZIP"
ls -lh "$OUT_ZIP"
