#!/usr/bin/env bash
# Build the HyperOS Xiaomi Share 5 GHz Coex + ReceiveWindow LSPosed module APK.
set -euo pipefail

REPO_ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
MOD_DIR="$REPO_ROOT/lsposed-coex"
BUILD_OUT="${BUILD_OUT:-$REPO_ROOT/build-out}"

if [[ -z "${ANDROID_HOME:-}" ]]; then
  for cand in \
    "$HOME/.local/share/android-sdk-arm64" \
    "$HOME/Android/Sdk" \
    "/usr/local/lib/android/sdk" \
    "/opt/android-sdk"; do
    if [[ -d "$cand/platforms" ]]; then
      export ANDROID_HOME="$cand"
      break
    fi
  done
fi
if [[ -z "${ANDROID_HOME:-}" || ! -d "$ANDROID_HOME/platforms" ]]; then
  echo "ERROR: ANDROID_HOME not found." >&2
  exit 1
fi
export ANDROID_SDK_ROOT="$ANDROID_HOME"

GRADLE_BIN="${GRADLE_BIN:-$(command -v gradle || true)}"
if [[ -z "$GRADLE_BIN" || ! -x "$GRADLE_BIN" ]]; then
  echo "ERROR: Gradle 8.x not found. Set GRADLE_BIN or install gradle." >&2
  exit 1
fi

printf 'sdk.dir=%s\n' "$ANDROID_HOME" > "$MOD_DIR/local.properties"

echo "Building AirDrop 5GHz Coex LSPosed APK..."
echo "  ANDROID_HOME=$ANDROID_HOME"
echo "  GRADLE_BIN=$GRADLE_BIN"

cd "$MOD_DIR"
"$GRADLE_BIN" --no-daemon :app:assembleRelease

mkdir -p "$BUILD_OUT"
cp "$MOD_DIR/app/build/outputs/apk/release/app-release.apk" "$BUILD_OUT/airdrop-coex-lsposed.apk"
ls -lh "$BUILD_OUT/airdrop-coex-lsposed.apk"
