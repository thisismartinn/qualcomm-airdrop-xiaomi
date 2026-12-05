#!/usr/bin/env bash
# Build the Razr 60 Ultra AirDrop companion Android APK cleanly on Linux x86_64 or ARM64 NixOS.
set -euo pipefail

REPO_ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
APP_DIR="$REPO_ROOT/android-app"
BUILD_OUT="${BUILD_OUT:-$REPO_ROOT/build-out}"

# 1. Locate Android SDK
if [[ -z "${ANDROID_HOME:-}" ]]; then
  for cand in \
    "$HOME/.local/share/android-sdk-arm64" \
    "$HOME/Android/Sdk" \
    "/opt/android-sdk"; do
    if [[ -d "$cand/platforms" ]]; then
      export ANDROID_HOME="$cand"
      break
    fi
  done
fi
if [[ -z "${ANDROID_HOME:-}" || ! -d "$ANDROID_HOME/platforms" ]]; then
  echo "ERROR: ANDROID_HOME not found. Install Android SDK (platform 35 + build-tools 35.0.0) and export ANDROID_HOME." >&2
  exit 1
fi
export ANDROID_SDK_ROOT="$ANDROID_HOME"

# 2. Locate JDK 17/21
if [[ -z "${JAVA_HOME:-}" ]]; then
  if command -v javac >/dev/null 2>&1; then
    export JAVA_HOME="$(dirname "$(dirname "$(readlink -f "$(command -v javac)")")")"
  else
    for cand in /nix/store/*-openjdk-21* /nix/store/*-openjdk-17* /usr/lib/jvm/java-21-* /usr/lib/jvm/java-17-*; do
      if [[ -x "$cand/bin/javac" ]]; then
        export JAVA_HOME="$cand"
        break
      fi
    done
  fi
fi
if [[ -z "${JAVA_HOME:-}" || ! -x "$JAVA_HOME/bin/javac" ]]; then
  echo "ERROR: JDK 17+ not found. Set JAVA_HOME." >&2
  exit 1
fi

# 3. Locate Gradle
GRADLE_BIN="${GRADLE_BIN:-$(command -v gradle || true)}"
if [[ -z "$GRADLE_BIN" ]]; then
  for cand in /nix/store/*-gradle-8*/bin/gradle; do
    if [[ -x "$cand" ]]; then
      GRADLE_BIN="$cand"
      break
    fi
  done
fi
if [[ -z "$GRADLE_BIN" || ! -x "$GRADLE_BIN" ]]; then
  echo "ERROR: Gradle 8.x not found. Set GRADLE_BIN or install gradle." >&2
  exit 1
fi

# 4. On ARM64 Linux (e.g. Apple Silicon / 16k page kernel), wrap x86_64 aapt2 via qemu-x86_64 if native aapt2 fails
EXTRA_GRADLE_ARGS=()
if [[ "$(uname -m)" == "aarch64" ]]; then
  NATIVE_AAPT2="$ANDROID_HOME/build-tools/35.0.0/aapt2"
  if ! ( "$NATIVE_AAPT2" version ) >/dev/null 2>&1; then
    QEMU_X86="$(command -v qemu-x86_64 || ls /nix/store/*qemu-user*/bin/qemu-x86_64 2>/dev/null | head -n1 || true)"
    X86_AAPT2="$(ls /nix/store/*-aapt-*/bin/aapt2 2>/dev/null | head -n1 || true)"
    if [[ -x "$QEMU_X86" && -x "$X86_AAPT2" ]]; then
      AAPT2_WRAPPER="$APP_DIR/.gradle/aapt2-wrapper/aapt2"
      mkdir -p "$(dirname "$AAPT2_WRAPPER")"
      cat > "$AAPT2_WRAPPER" <<EOF
#!/bin/sh
exec "$QEMU_X86" "$X86_AAPT2" "\$@"
EOF
      chmod +x "$AAPT2_WRAPPER"
      EXTRA_GRADLE_ARGS+=("-Pandroid.aapt2FromMavenOverride=$AAPT2_WRAPPER")
    fi
  fi
fi

# Ensure local.properties points to ANDROID_HOME (not committed to git)
printf 'sdk.dir=%s\n' "$ANDROID_HOME" > "$APP_DIR/local.properties"

echo "Building RazrAirDrop debug APK..."
echo "  ANDROID_HOME=$ANDROID_HOME"
echo "  JAVA_HOME=$JAVA_HOME"
echo "  GRADLE_BIN=$GRADLE_BIN"

cd "$APP_DIR"
"$GRADLE_BIN" --no-daemon "${EXTRA_GRADLE_ARGS[@]}" assembleDebug assembleRelease

APK_SRC="$APP_DIR/app/build/outputs/apk/debug/app-debug.apk"
mkdir -p "$BUILD_OUT"
APK_DST="$BUILD_OUT/razr-airdrop-debug.apk"
cp "$APK_SRC" "$APK_DST"

# R8-shrunk release build (signed with the debug key); same applicationId as the debug APK, so install one or the other.
REL_SRC="$APP_DIR/app/build/outputs/apk/release/app-release.apk"
REL_DST="$BUILD_OUT/razr-airdrop.apk"
cp "$REL_SRC" "$REL_DST"

sha256sum "$APK_DST" "$REL_DST"
ls -lh "$APK_DST" "$REL_DST"
