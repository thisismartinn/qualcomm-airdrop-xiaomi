#!/usr/bin/env bash
# Out-of-tree build of qca_cld3_peach_v2.ko for Xiaomi 17 Ultra (nezha, SM8850/canoe,
# kernel 6.12.69-android16-6-4k).  Baseline (unpatched) and AWDL (patches/nezha) variants.
#
# NOTHING here touches a phone.  See docs/NEZHA.md for what is and is not verified.
#
# Stages (STAGES="fetch kernel baseline awdl" by default):
#   fetch     clone Xiaomi wlan (shuntian-x-oss), Xiaomi kernel overlay, ACK android16-6.12, dataipa headers
#   kernel    configure + build vmlinux / modules_prepare / cfg80211 / cnss platform modules (CRC + flags source)
#   baseline  build unpatched qca_cld3_peach_v2.ko
#   awdl      apply patches/nezha/*.patch, build qca_cld3_peach_v2-awdl.ko, dump ABI JSON
set -euo pipefail

REPO_ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
WORK_DIR="${WORK_DIR:-$PWD/work-nezha}"
OUT_DIR="${OUT_DIR:-$WORK_DIR/out}"
JOBS="${JOBS:-$(nproc)}"
STAGES="${STAGES:-fetch kernel baseline awdl}"

# Pinned sources (override via env).
WLAN_URL="${WLAN_URL:-https://github.com/MiCode/vendor_qcom_opensource_wlan}"
WLAN_REF="${WLAN_REF:-ef048ab4bb4c0279eab6658e92a0db0e03705b57}"   # shuntian-x-oss, driver 5.2.1.146N
XKERN_URL="${XKERN_URL:-https://github.com/MiCode/Xiaomi_Kernel_OpenSource}"
XKERN_BRANCH="${XKERN_BRANCH:-popsicle-w-oss}"                       # Xiaomi 17/17 Pro/17 Pro Max (canoe) kernel config only
ACK_URL="${ACK_URL:-https://android.googlesource.com/kernel/common}"
ACK_BRANCH="${ACK_BRANCH:-android16-6.12-2026-03}"                  # exact 6.12.69 ACK branch
ACK_SUBLEVEL="${ACK_SUBLEVEL:-69}"
LOCALVERSION_STR="${LOCALVERSION_STR:--android16-6-4k}"
XSOC_BRANCH="${XSOC_BRANCH:-shuntian-x-oss}"                         # vendor soc-repo headers (Android 17 Xiaomi kernel overlay)
IPA_URL="${IPA_URL:-https://github.com/MotorolaMobilityLLC/kernel-msm-techpack-dataipa}"
IPA_TAG="${IPA_TAG:-MMI-V2VL35.42-60-14}"                            # headers only; not Xiaomi's (unavailable)

# Toolchain. Device module was built with Android clang 19.0.1 r536225. CI downloads it and sets CLANG_DIR;
# without CLANG_DIR (e.g. a sandbox that cannot reach googlesource) Ubuntu clang-19 is the fallback.
CLANG_DIR="${CLANG_DIR:-/usr/lib/llvm-19}"
export PATH="$CLANG_DIR/bin:$PATH"

SRC="$WORK_DIR/src"; KOUT="$WORK_DIR/kout"; ACK="$SRC/ack"
mkdir -p "$SRC" "$KOUT" "$OUT_DIR"
MK=(make -C "$ACK" O="$KOUT" ARCH=arm64 LLVM=1 LLVM_IAS=1 LOCALVERSION= KBUILD_GENDWARFKSYMS_STABLE=1)

has() { [[ " $STAGES " == *" $1 "* ]]; }

stage_fetch() {
  [[ -d $SRC/wlan/.git ]] || { git clone --filter=blob:none --no-checkout "$WLAN_URL" "$SRC/wlan"; }
  git -C "$SRC/wlan" fetch -q origin "$WLAN_REF" 2>/dev/null || git -C "$SRC/wlan" fetch -q origin
  git -C "$SRC/wlan" checkout -q -f "$WLAN_REF"
  [[ -d $SRC/xkern/.git ]] || git clone --depth 1 -b "$XKERN_BRANCH" "$XKERN_URL" "$SRC/xkern"
  [[ -d $SRC/xsoc/.git ]] || git clone --depth 1 -b "$XSOC_BRANCH" "$XKERN_URL" "$SRC/xsoc"
  [[ -d $SRC/dataipa/.git ]] || git clone --depth 1 -b "$IPA_TAG" "$IPA_URL" "$SRC/dataipa"
  if [[ ! -d $ACK/.git ]]; then
    git clone --depth 1 --single-branch -b "$ACK_BRANCH" "$ACK_URL" "$ACK"
  else
    git -C "$ACK" fetch -q --depth 1 origin "$ACK_BRANCH"
    git -C "$ACK" checkout -q -f FETCH_HEAD
  fi
  # Ensure SUBLEVEL matches the device (android16-6.12-2026-03 is already 69).
  sed -i "s/^SUBLEVEL = .*/SUBLEVEL = $ACK_SUBLEVEL/" "$ACK/Makefile"
  git -C "$ACK" update-index --assume-unchanged Makefile
  ln -sfn ../qca-wifi-host-cmn "$SRC/wlan/qcacld-3.0/cmn"
  ln -sfn ../fw-api "$SRC/wlan/qcacld-3.0/api"
  { echo "wlan  $(git -C "$SRC/wlan" rev-parse HEAD)"
    echo "xkern $(git -C "$SRC/xkern" rev-parse HEAD)"
    echo "xsoc  $(git -C "$SRC/xsoc" rev-parse HEAD)"
    echo "ack   $(git -C "$ACK" rev-parse HEAD)"
    echo "ipa   $(git -C "$SRC/dataipa" rev-parse HEAD)"; } > "$OUT_DIR/sources.txt"
}

stage_kernel() {
  local DEV_CFG="$REPO_ROOT/artifacts/nezha-stock/device_config.gz"
  cat > "$WORK_DIR/nezha.extra.fragment" <<EOF
# CONFIG_LOCALVERSION_AUTO is not set
CONFIG_LOCALVERSION="$LOCALVERSION_STR"
# CONFIG_MODULE_SIG_ALL is not set
# CONFIG_MODULE_SIG_FORCE is not set
# CONFIG_MODULE_SIG_PROTECT is not set
CONFIG_MODULE_SIG_PROTECT_LIST=""
# CONFIG_TRIM_UNUSED_KSYMS is not set
CONFIG_UNUSED_KSYMS_WHITELIST=""
CONFIG_NL80211_TESTMODE=y
CONFIG_CFG80211=m
CONFIG_ARM_SMMU=m
EOF
  if [[ -f "$DEV_CFG" ]]; then
    zcat "$DEV_CFG" > "$KOUT/.config.base"
    "$ACK/scripts/kconfig/merge_config.sh" -m -O "$KOUT" "$KOUT/.config.base" \
        "$WORK_DIR/nezha.extra.fragment" >/dev/null
  else
    "${MK[@]}" gki_defconfig
    for b in canoe_perf popsicle_perf; do python3 "$REPO_ROOT/scripts/build/bzl_to_config.py" "$SRC/xkern/configs/$b.bzl"; done > "$WORK_DIR/canoe_perf.fragment"
    cp "$KOUT/.config" "$KOUT/.config.base"
    "$ACK/scripts/kconfig/merge_config.sh" -m -O "$KOUT" "$KOUT/.config.base" \
        "$WORK_DIR/canoe_perf.fragment" "$WORK_DIR/nezha.extra.fragment" >/dev/null
  fi
  "${MK[@]}" olddefconfig
  "${MK[@]}" syncconfig
  "${MK[@]}" -s kernelrelease | tee "$OUT_DIR/kernelrelease.txt"
  # vmlinux provides the exported-symbol CRCs; building rfkill.ko triggers modpost to emit
  # KOUT/Module.symvers (all vmlinux CRCs, without ACK's cfg80211.ko which comes from vendor_exports.json).
  "${MK[@]}" -j"$JOBS" vmlinux modules_prepare
  "${MK[@]}" -j1 net/rfkill/rfkill.ko
  [[ -s "$KOUT/Module.symvers" ]] || { echo "ERROR: $KOUT/Module.symvers missing or empty" >&2; exit 1; }
  local BTF_JSON="$REPO_ROOT/artifacts/nezha-stock/device_btf_layouts.json"
  if [[ -f "$BTF_JSON" ]]; then
    python3 "$REPO_ROOT/scripts/build/nezha_btf_check.py" "$BTF_JSON" "$KOUT/vmlinux" --out "$OUT_DIR/btf_layout_check.json"
  fi
  stage_vendor_symvers
}

# Overlay verified stock device CRCs onto KOUT/Module.symvers (after BTF layout check passes)
# and generate KBUILD_EXTRA_SYMBOLS for all stock vendor modules.
stage_vendor_symvers() {
  local STOCK_ABI="$REPO_ROOT/artifacts/nezha-stock/stock_qca_cld3_peach_v2.abi.json"
  local VEXP="$REPO_ROOT/artifacts/nezha-stock/vendor_exports.json"
  if [[ -f "$STOCK_ABI" && -f "$VEXP" && -s "$KOUT/Module.symvers" ]]; then
    python3 "$REPO_ROOT/scripts/build/nezha_stock_symvers.py" \
      "$KOUT/Module.symvers" "$STOCK_ABI" "$VEXP" "$WORK_DIR/vendor.symvers"
  elif [[ -f "$VEXP" ]]; then
    python3 "$REPO_ROOT/scripts/build/nezha_vendor_symvers.py" "$VEXP" "$WORK_DIR/vendor.symvers" \
      cfg80211 cnss2 ipam cnss_utils cnss_nl cnss_prealloc
  else
    : > "$WORK_DIR/vendor.symvers"
  fi
}

# Optional fallback: build cnss_utils / cnss_nl / cnss_prealloc from source when vendor_exports.json is absent.
stage_platform() {
  local P="$WORK_DIR/platform"
  rm -rf "$P"; mkdir -p "$P"; git -C "$SRC/wlan" archive HEAD platform | tar -x -C "$P"
  P="$P/platform"; : > "$WORK_DIR/platform.symvers"
  local m d c
  for m in cnss_utils:CONFIG_CNSS_UTILS cnss_genl:CONFIG_CNSS_GENL cnss_prealloc:CONFIG_WCNSS_MEM_PRE_ALLOC; do
    d=${m%%:*}; c=${m##*:}
    "${MK[@]}" M="$P/$d" "$c=m" CONFIG_CNSS_OUT_OF_TREE=y WLAN_PLATFORM_ROOT="$P" \
      KCPPFLAGS="-DCONFIG_CNSS_OUT_OF_TREE -DCONFIG_WCNSS_MEM_PRE_ALLOC" KBUILD_MODPOST_WARN=1 -j"$JOBS" modules \
      && cat "$P/$d/Module.symvers" >> "$WORK_DIR/platform.symvers" \
      || echo "WARN: platform module $d failed; its CRCs will be missing (UNVERIFIED)"
  done
}

# Copy dataipa headers and append the compat shim (see nezha-compat/).
prepare_ipa_inc() {
  local dst="$WORK_DIR/ipa-inc"
  rm -rf "$dst"; mkdir -p "$dst"
  cp -a "$SRC/dataipa/drivers/platform/msm/include/." "$dst/"
  python3 - "$dst/linux/ipa_wdi3.h" "$REPO_ROOT/scripts/build/nezha-compat/ipa_wdi_outstanding.h.inc" <<'PY'
import sys
p, inc = sys.argv[1:3]
s = open(p).read()
marker = "#else /* IS_ENABLED(CONFIG_IPA3) */"
assert s.count(marker) == 1
open(p, "w").write(s.replace(marker, open(inc).read() + marker))
PY
}

gen_and_make() {  # $1=src root containing qcacld-3.0, remaining args passed to gen_ddk_kbuild.py
  local root="$1"; shift
  prepare_ipa_inc
  [[ -f "$WORK_DIR/vendor.symvers" ]] || stage_vendor_symvers
  [[ -x "$KOUT/tools/bpf/resolve_btfids/resolve_btfids" ]] || "${MK[@]}" -j"$JOBS" tools/bpf/resolve_btfids
  python3 "$REPO_ROOT/scripts/build/gen_ddk_kbuild.py" \
    --qcacld-dir "$root/qcacld-3.0" --kernel-src "$ACK" --kernel-out "$KOUT" \
    --wlan-platform-inc "$SRC/wlan/platform/inc" \
    --dataipa-inc "$WORK_DIR/ipa-inc" \
    --kernel-version "6.12.$ACK_SUBLEVEL" --target canoe --variant gki --chipset peach-v2 \
    --extra-cflag="-I$SRC/xsoc/include" --extra-cflag="-I$SRC/xsoc/include/uapi" \
    --extra-cflag="-DCONFIG_QCOM_IOMMU_UTIL=1" \
    --disable-panic-on-bug ${GEN_ARGS:-} "$@"
  "${MK[@]}" M="$root/qcacld-3.0" KBUILD_MODPOST_WARN=1 KBUILD_EXTRA_SYMBOLS="$WORK_DIR/vendor.symvers" -j"$JOBS" modules
}

finish() {  # $1=root $2=out name
  llvm-strip --strip-debug -o "$OUT_DIR/$2.ko" "$1/qcacld-3.0/qca_cld3_peach_v2.ko"
  python3 "$REPO_ROOT/scripts/build/nezha_abi_dump.py" "$OUT_DIR/$2.ko" \
    --kernel-out "$KOUT" --debug-ko "$1/qcacld-3.0/qca_cld3_peach_v2.ko" --out "$OUT_DIR/$2.abi.json"
  ( cd "$OUT_DIR" && sha256sum "$2.ko" "$2.abi.json" >> SHA256SUMS )
}

stage_baseline() {
  rm -rf "$WORK_DIR/baseline"; mkdir -p "$WORK_DIR/baseline"
  git -C "$SRC/wlan" archive HEAD | tar -x -C "$WORK_DIR/baseline"
  gen_and_make "$WORK_DIR/baseline"
  finish "$WORK_DIR/baseline" qca_cld3_peach_v2-baseline
}

stage_awdl() {
  rm -rf "$WORK_DIR/awdl"; mkdir -p "$WORK_DIR/awdl"
  git -C "$SRC/wlan" archive HEAD | tar -x -C "$WORK_DIR/awdl"
  # Isolate from parent repo .git (otherwise git apply inside $GITHUB_WORKSPACE/work-nezha/awdl silently skips all hunks!).
  git -C "$WORK_DIR/awdl" init -q
  # patches/nezha/*.patch are relative to the wlan repo root (a/qcacld-3.0/..., a/qca-wifi-host-cmn/...)
  for p in "$REPO_ROOT"/patches/nezha/*.patch; do
    git -C "$WORK_DIR/awdl" apply --whitespace=nowarn "$p" || { echo "PATCH FAILED: $p"; exit 1; }
  done
  grep -q 'wlan_hdd_awdl.h' "$WORK_DIR/awdl/qcacld-3.0/core/hdd/src/wlan_hdd_main.c" \
    || { echo "ERROR: patches/nezha did not apply to wlan_hdd_main.c" >&2; exit 1; }
  ln -sfn ../qca-wifi-host-cmn "$WORK_DIR/awdl/qcacld-3.0/cmn"
  ln -sfn ../fw-api "$WORK_DIR/awdl/qcacld-3.0/api"
  gen_and_make "$WORK_DIR/awdl" --config-override CONFIG_FEATURE_MONITOR_MODE_SUPPORT=y
  finish "$WORK_DIR/awdl" qca_cld3_peach_v2-awdl
  # Sanity-check that the AWDL controller and sysfs parameters were actually compiled in.
  for sym in awdl_enable awdl_status awdl_bw awdlmon; do
    strings "$OUT_DIR/qca_cld3_peach_v2-awdl.ko" | grep -q "$sym" \
      || { echo "ERROR: $sym missing from qca_cld3_peach_v2-awdl.ko (FEATURE_MONITOR_MODE_SUPPORT not active?)" >&2; exit 1; }
  done
}

stage_wonder() {
  rm -rf "$WORK_DIR/wonder"; mkdir -p "$WORK_DIR/wonder"
  git -C "$SRC/wlan" archive HEAD | tar -x -C "$WORK_DIR/wonder"
  git -C "$WORK_DIR/wonder" init -q
  for p in "$REPO_ROOT"/patches/nezha/wonder/*.patch; do
    [[ -f "$p" ]] || continue
    git -C "$WORK_DIR/wonder" apply --whitespace=nowarn "$p" || { echo "PATCH FAILED: $p"; exit 1; }
  done
  ln -sfn ../qca-wifi-host-cmn "$WORK_DIR/wonder/qcacld-3.0/cmn"
  ln -sfn ../fw-api "$WORK_DIR/wonder/qcacld-3.0/api"
  gen_and_make "$WORK_DIR/wonder" --wonder --wonder-inc "$REPO_ROOT/patches/nezha/wonder/include"
  finish "$WORK_DIR/wonder" qca_cld3_peach_v2-wonder
  for sym in wlan_hdd_wondertap_register_ops wonder_probe; do
    strings "$OUT_DIR/qca_cld3_peach_v2-wonder.ko" | grep -q "$sym" \
      || { echo "ERROR: $sym missing from qca_cld3_peach_v2-wonder.ko (DRIVER_PASSTHRU_MODE not active?)" >&2; exit 1; }
  done
}

has fetch && stage_fetch
has kernel && stage_kernel
has platform && stage_platform
has baseline && stage_baseline
has awdl && stage_awdl
has wonder && stage_wonder
echo "=== DONE ==="; ls -l "$OUT_DIR"
