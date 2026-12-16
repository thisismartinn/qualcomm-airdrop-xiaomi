#!/usr/bin/env bash
# Reproducible static ARM64 (aarch64-unknown-linux-musl) build for owly / owlyd / omdrop-owl.
set -euo pipefail

REPO_ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
WORK_DIR="${WORK_DIR:-$PWD/work}"
OUT_DIR="${OUT_DIR:-$WORK_DIR/out}"
OMDROP_OWL_URL="${OMDROP_OWL_URL:-https://github.com/t4t5/omdrop-owl.git}"

mkdir -p "$WORK_DIR/src" "$WORK_DIR/toolchains/rustup" "$WORK_DIR/toolchains/cargo" "$OUT_DIR"

export RUSTUP_HOME="$WORK_DIR/toolchains/rustup"
export CARGO_HOME="$WORK_DIR/toolchains/cargo"
export PATH="$CARGO_HOME/bin:$PATH"

if [[ ! -x "$CARGO_HOME/bin/cargo" ]]; then
  curl --proto '=https' --tlsv1.2 -sSf https://sh.rustup.rs \
    | sh -s -- -y --no-modify-path --default-toolchain stable --target aarch64-unknown-linux-musl
fi
rustup target add aarch64-unknown-linux-musl >/dev/null 2>&1 || true

SRC_DIR="$WORK_DIR/src/omdrop-owl"
OMDROP_OWL_REV="${OMDROP_OWL_REV:-e7041f5f1cd5837d21b70f430ebd3777f9f5e1e0}"
if [[ ! -d "$SRC_DIR/.git" ]]; then
  git clone --no-checkout "$OMDROP_OWL_URL" "$SRC_DIR"
fi
git -C "$SRC_DIR" fetch -q origin "$OMDROP_OWL_REV" || git -C "$SRC_DIR" fetch -q origin
git -C "$SRC_DIR" checkout -q "$OMDROP_OWL_REV"
git -C "$SRC_DIR" reset --hard -q "$OMDROP_OWL_REV"
git -C "$SRC_DIR" clean -fdq

PATCH_FILES=(
  0003-omdrop-owl-musl-renameat2.patch
  0004-omdrop-owl-android-standalone.patch
  0005-owly-mdns-periodic-reannounce.patch
  0006-owly-upload-speed-watchdog.patch
  0007-owly-listen-only.patch
  0008-owly-advertise-two-stream-ht.patch
  0009-owly-advertise-vht80-container.patch
  0010-owly-thumbnails.patch
  0011-owly-flush-staging-writes.patch
  0012-owly-jpeg2000-thumbnails.patch
  0013-owly-stable-schedule-149-all-slots.patch
  0014-owly-fast-discovery.patch
  0015-owly-browse-from-an-ephemeral-port.patch
  0016-owly-multifile-ask-fix.patch
  0017-owly-standalone-amsdu-batch.patch
  0018-owly-upload-total-bytes.patch
  0019-owly-send-jp2-icon.patch
  0020-owly-tx-tuning-and-stats.patch
  0021-owly-concurrent-knock-and-phase-timing.patch
  0022-owly-wonder-tsf-channel-hopping.patch
  0023-owly-model-name-env.patch
  0024-owly-fast-browse-discovery.patch
  0025-owly-store-compressed-media.patch
  0026-owly-service-response-mdns-bridge.patch
)
for pf in "${PATCH_FILES[@]}"; do
  git -C "$SRC_DIR" apply --check "$REPO_ROOT/patches/$pf" \
    || { echo "ERROR: patch does not apply at $OMDROP_OWL_REV: $pf" >&2; exit 1; }
  git -C "$SRC_DIR" apply "$REPO_ROOT/patches/$pf"
done

CLANG_BIN="${CLANG_BIN:-$(command -v clang-18 || command -v clang)}"
AR_BIN="${AR_BIN:-$(command -v llvm-ar-18 || command -v llvm-ar)}"

cd "$SRC_DIR"
CC_aarch64_unknown_linux_musl="$CLANG_BIN" \
CFLAGS_aarch64_unknown_linux_musl="--target=aarch64-unknown-linux-musl" \
AR_aarch64_unknown_linux_musl="$AR_BIN" \
CARGO_TARGET_AARCH64_UNKNOWN_LINUX_MUSL_RUSTFLAGS="-C linker=rust-lld -C linker-flavor=ld.lld -C target-feature=+crt-static -C link-self-contained=yes" \
  cargo build --release --target aarch64-unknown-linux-musl -p owly-cli -p owlyd -p omdrop-owl

for bin in owly owlyd omdrop-owl; do
  cp "target/aarch64-unknown-linux-musl/release/$bin" "$OUT_DIR/$bin-aarch64-musl"
done
# netblast: tiny UDP pacing/throughput tool (tools/netblast), optional diagnostic.
(
  cd "$REPO_ROOT/tools/netblast"
  CC_aarch64_unknown_linux_musl="$CLANG_BIN" \
  CFLAGS_aarch64_unknown_linux_musl="--target=aarch64-unknown-linux-musl" \
  AR_aarch64_unknown_linux_musl="$AR_BIN" \
  CARGO_TARGET_AARCH64_UNKNOWN_LINUX_MUSL_RUSTFLAGS="-C linker=rust-lld -C linker-flavor=ld.lld -C target-feature=+crt-static -C link-self-contained=yes" \
    cargo build --release --target aarch64-unknown-linux-musl \
    && cp target/aarch64-unknown-linux-musl/release/netblast "$OUT_DIR/netblast-aarch64-musl"
) || echo "WARNING: netblast build failed (non-fatal)"
ls -lh "$OUT_DIR"/*-aarch64-musl
