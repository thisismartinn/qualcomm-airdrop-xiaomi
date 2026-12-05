#!/usr/bin/env bash
# Reproducible out-of-tree build script for Motorola SM8750 reference device (leap_geuw)
# qca_cld3_peach_v2.ko (Gate 1 baseline + Gate 2 AWDL) & static ARM64 owly.
set -euo pipefail

REPO_ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
WORK_DIR="${WORK_DIR:-$PWD/work}"
OUT_DIR="${OUT_DIR:-$WORK_DIR/out}"
MOTO_TAG="${MOTO_TAG:-MMI-V2VL35.42-60-14}"
JOBS="${JOBS:-$(nproc)}"

mkdir -p "$WORK_DIR/src" "$WORK_DIR/toolchains" "$WORK_DIR/kbuild-out" "$OUT_DIR"

# 1. Fetch AOSP clang-r510928 + build-tools if not present
CLANG_DIR="$WORK_DIR/toolchains/clang-r510928"
BT_DIR="$WORK_DIR/toolchains/build-tools"
PBT_DIR="$WORK_DIR/toolchains/plat-build-tools"

if [[ ! -x "$CLANG_DIR/bin/clang" ]]; then
  mkdir -p "$CLANG_DIR"
  curl -fSL "https://android.googlesource.com/platform/prebuilts/clang/host/linux-x86/+archive/refs/heads/main-kernel-build-2024/clang-r510928.tar.gz" \
    | tar -xz -C "$CLANG_DIR"
fi
if [[ ! -d "$BT_DIR/include" ]]; then
  mkdir -p "$BT_DIR"
  curl -fSL "https://android.googlesource.com/kernel/prebuilts/build-tools/+archive/refs/heads/main/linux-x86.tar.gz" \
    | tar -xz -C "$BT_DIR"
fi
if [[ ! -x "$PBT_DIR/bin/bison" ]]; then
  mkdir -p "$PBT_DIR/share/bison"
  curl -fSL "https://android.googlesource.com/platform/prebuilts/build-tools/+archive/refs/heads/main-kernel-build-2024/linux-x86.tar.gz" \
    | tar -xz -C "$PBT_DIR"
  curl -fSL "https://android.googlesource.com/platform/prebuilts/build-tools/+archive/refs/heads/main-kernel-build-2024/common/bison.tar.gz" \
    | tar -xz -C "$PBT_DIR/share/bison"
fi

# 2. Clone Motorola Mobility open-source repos at exact tag if missing
clone_moto() {
  local repo="$1" dst="$2"
  if [[ ! -d "$dst/.git" ]]; then
    git clone --depth 1 --branch "$MOTO_TAG" "https://github.com/MotorolaMobilityLLC/$repo.git" "$dst"
  fi
}

clone_moto kernel-msm "$WORK_DIR/src/kernel-msm"
clone_moto vendor-qcom-opensource-wlan-platform "$WORK_DIR/src/wlan-platform"
clone_moto kernel-msm-techpack-dataipa "$WORK_DIR/src/dataipa"
clone_moto vendor-qcom-opensource-wlan-qcacld-3.0 "$WORK_DIR/src/moto-wlan/qcacld-3.0"
clone_moto vendor-qcom-opensource-wlan-qca-wifi-host-cmn "$WORK_DIR/src/moto-wlan/qca-wifi-host-cmn"
clone_moto vendor-qcom-opensource-wlan-fw-api "$WORK_DIR/src/moto-wlan/fw-api"
ln -sfn ../qca-wifi-host-cmn "$WORK_DIR/src/moto-wlan/qcacld-3.0/cmn"
ln -sfn ../fw-api "$WORK_DIR/src/moto-wlan/qcacld-3.0/api"

# 3. Prepare kernel output directory matching exact reference device GKI ABI
export PATH="$CLANG_DIR/bin:$PBT_DIR/bin:$BT_DIR/bin:$PATH"
export LD_LIBRARY_PATH="$BT_DIR/lib64:$PBT_DIR/lib64:${LD_LIBRARY_PATH:-}"
export BISON_PKGDATADIR="$PBT_DIR/share/bison"
export M4="$PBT_DIR/bin/m4"
export CC="$CLANG_DIR/bin/clang"
export LD="$CLANG_DIR/bin/ld.lld"

KBUILD_OUT="$WORK_DIR/kbuild-out"
cp "$REPO_ROOT/stock-artifacts/reference_kernel.config" "$KBUILD_OUT/.config"
# Merge Motorola's sun_perf + moto-sun + moto-sun-leap mixed-build vendor fragments
# (CRITICAL: sets CONFIG_CFG80211=m, CONFIG_NL80211_TESTMODE=y, CONFIG_QCOM_VA_MINIDUMP=m,
# CONFIG_QCOM_RPROC_COMMON=m, etc. Without CONFIG_NL80211_TESTMODE=y, struct cfg80211_ops
# shrinks from 1032 to 1016 bytes and shifts all ops pointers by 16 bytes at runtime!)
cat \
  "$REPO_ROOT/stock-artifacts/sun_perf.config" \
  "$REPO_ROOT/stock-artifacts/moto-sun.config" \
  "$REPO_ROOT/stock-artifacts/moto-sun-leap.config" \
  >> "$KBUILD_OUT/.config"
sed -i 's|^CONFIG_LOCALVERSION_AUTO=y|# CONFIG_LOCALVERSION_AUTO is not set|' "$KBUILD_OUT/.config"
sed -i 's|^CONFIG_MODULE_SIG_ALL=y|# CONFIG_MODULE_SIG_ALL is not set|' "$KBUILD_OUT/.config"
sed -i 's|^CONFIG_UNUSED_KSYMS_WHITELIST=.*|CONFIG_UNUSED_KSYMS_WHITELIST=""|' "$KBUILD_OUT/.config"
sed -i 's|^CONFIG_TRIM_UNUSED_KSYMS=y|# CONFIG_TRIM_UNUSED_KSYMS is not set|' "$KBUILD_OUT/.config"
printf '%s\n' '-android15-8-maybe-dirty' > "$KBUILD_OUT/localversion-android"

make -C "$WORK_DIR/src/kernel-msm" O="$KBUILD_OUT" \
  ARCH=arm64 LLVM=1 LLVM_IAS=1 LOCALVERSION="" \
  HOSTCC="$CC" HOSTCFLAGS="-I$BT_DIR/include" \
  HOSTLDFLAGS="-L$BT_DIR/lib64 -Wl,-rpath,$BT_DIR/lib64" \
  olddefconfig

# prepare + scripts builds modpost/genksyms/asm-offsets; pass -k so missing host zlib.h in resolve_btfids does not abort make before modpost/asm-offsets finish
make -k -C "$WORK_DIR/src/kernel-msm" O="$KBUILD_OUT" -j"$JOBS" \
  ARCH=arm64 LLVM=1 LLVM_IAS=1 LOCALVERSION="" \
  HOSTCC="$CC" HOSTCFLAGS="-I$BT_DIR/include" \
  HOSTLDFLAGS="-L$BT_DIR/lib64 -Wl,-rpath,$BT_DIR/lib64" \
  prepare scripts || true

"$CC" -E -P -D__KERNEL__ -D__ASSEMBLY__ -DLINKER_SCRIPT \
  -I"$WORK_DIR/src/kernel-msm/arch/arm64/include" -I"$KBUILD_OUT/arch/arm64/include/generated" \
  -I"$WORK_DIR/src/kernel-msm/include" -I"$KBUILD_OUT/include" \
  -include "$WORK_DIR/src/kernel-msm/include/linux/kconfig.h" \
  "$WORK_DIR/src/kernel-msm/scripts/module.lds.S" \
  -o "$KBUILD_OUT/scripts/module.lds"

# Format stock Module.symvers with 5 tab-separated fields (Linux 6.6 modpost format)
python3 - "$REPO_ROOT/stock-artifacts/Module.symvers" "$KBUILD_OUT/Module.symvers" << 'PYEOF'
import sys
src, dst = sys.argv[1], sys.argv[2]
out = []
for line in open(src):
    s = line.strip()
    if not s or s.startswith("#"):
        continue
    p = s.split()
    crc = f"0x{int(p[0], 16):08x}"
    ns = p[4] if len(p) > 4 else ""
    out.append(f"{crc}\t{p[1]}\t{p[2]}\t{p[3]}\t{ns}")
open(dst, "w").write("\n".join(out) + "\n")
PYEOF

build_variant() {
  local name="$1" src_root="$2" out_ko="$3" out_report="$4"
  python3 "$REPO_ROOT/scripts/build/gen_ddk_kbuild.py" \
    --qcacld-dir "$src_root/qcacld-3.0" \
    --kernel-src "$WORK_DIR/src/kernel-msm" \
    --kernel-out "$KBUILD_OUT" \
    --wlan-platform-inc "$WORK_DIR/src/wlan-platform/inc" \
    --dataipa-inc "$WORK_DIR/src/dataipa/drivers/platform/msm/include" \
    --disable-panic-on-bug

  make -C "$WORK_DIR/src/kernel-msm" O="$KBUILD_OUT" \
    M="$src_root/qcacld-3.0" \
    ARCH=arm64 LLVM=1 LLVM_IAS=1 LOCALVERSION="" \
    KBUILD_MODPOST_WARN=0 \
    -j"$JOBS" modules

  "$CLANG_DIR/bin/llvm-strip" --strip-debug \
    -o "$out_ko" "$src_root/qcacld-3.0/qca_cld3_peach_v2.ko"

  python3 "$REPO_ROOT/scripts/build/verify_ko_abi.py" \
    "$out_ko" \
    --stock-json "$REPO_ROOT/stock-artifacts/stock_ko_abi.json" \
    --symvers "$REPO_ROOT/stock-artifacts/Module.symvers" \
    --out "$out_report"
}

# 4. Gate 1 Baseline
if [[ "${BUILD_BASELINE:-1}" == "1" ]]; then
  build_variant baseline "$WORK_DIR/src/moto-wlan" \
    "$OUT_DIR/qca_cld3_peach_v2-baseline.ko" \
    "$OUT_DIR/baseline_abi_report.json"
fi

# 5. Gate 2 AWDL
if [[ "${BUILD_AWDL:-1}" == "1" ]]; then
  AWDL_SRC="$WORK_DIR/src/moto-wlan-awdl"
  rm -rf "$AWDL_SRC"
  cp -a "$WORK_DIR/src/moto-wlan" "$AWDL_SRC"
  git -C "$AWDL_SRC/qcacld-3.0" apply "$REPO_ROOT/patches/0001-qcacld-3.0-sm8750-concurrent-awdl.patch"
  git -C "$AWDL_SRC/qca-wifi-host-cmn" apply "$REPO_ROOT/patches/0002-qca-wifi-host-cmn-peach-awdl-mon-coexist.patch"
  build_variant awdl "$AWDL_SRC" \
    "$OUT_DIR/qca_cld3_peach_v2-awdl.ko" \
    "$OUT_DIR/awdl_abi_report.json"
fi

echo "=== BUILD COMPLETE ==="
ls -lh "$OUT_DIR"/*.ko
