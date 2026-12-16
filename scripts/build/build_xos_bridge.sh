#!/usr/bin/env bash
# Build arm64-v8a native Android Binder HAL binary (xos_bridge) using Android NDK.
set -euo pipefail

REPO_ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
OUT_DIR="${OUT_DIR:-$PWD/out-xos}"
API_LEVEL="${ANDROID_API_LEVEL:-34}"

mkdir -p "$OUT_DIR"

NDK_DIR="${ANDROID_NDK_HOME:-${ANDROID_NDK_LATEST_HOME:-${ANDROID_NDK_ROOT:-}}}"
if [[ -z "$NDK_DIR" || ! -d "$NDK_DIR" ]]; then
  for base in /usr/local/lib/android/sdk/ndk /opt/android-sdk/ndk "$HOME/Android/Sdk/ndk"; do
    if [[ -d "$base" ]]; then
      NDK_DIR="$(ls -1d "$base"/* 2>/dev/null | sort -V | tail -n1 || true)"
      [[ -n "$NDK_DIR" ]] && break
    fi
  done
fi

if [[ -z "$NDK_DIR" || ! -d "$NDK_DIR" ]]; then
  echo "ERROR: Android NDK not found (set ANDROID_NDK_HOME)" >&2
  exit 1
fi

CXX="$NDK_DIR/toolchains/llvm/prebuilt/linux-x86_64/bin/aarch64-linux-android${API_LEVEL}-clang++"
if [[ ! -x "$CXX" ]]; then
  CXX="$(ls -1 "$NDK_DIR"/toolchains/llvm/prebuilt/linux-x86_64/bin/aarch64-linux-android*-clang++ | sort -V | tail -n1)"
fi
echo "Building xos_bridge with $CXX"

"$CXX" -std=c++17 -O2 -Wall -Wextra -fPIE -pie -static-libstdc++ \
  -o "$OUT_DIR/xos_bridge-aarch64-android" \
  "$REPO_ROOT/tools/xos_bridge/xos_bridge.cpp" \
  -lbinder_ndk -ldl

ls -lh "$OUT_DIR/xos_bridge-aarch64-android"
file "$OUT_DIR/xos_bridge-aarch64-android" || true
readelf -d "$OUT_DIR/xos_bridge-aarch64-android" | grep NEEDED || true
