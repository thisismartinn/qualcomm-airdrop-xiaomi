#!/usr/bin/env python3
"""Overlay verified device stock CRCs onto KOUT/Module.symvers and generate vendor.symvers.

Only intended to be used AFTER nezha_btf_check.py confirms struct sizes and member
offsets match the device's vmlinux.btf.

Usage:
    nezha_stock_symvers.py <kout_module_symvers> <stock_abi.json> <vendor_exports.json> <out_vendor_symvers>
"""
import json
import sys
from pathlib import Path

VENDOR_PREFIX_MAP = (
    ("qmi_", "qmi_helpers"),
    ("qcom_iommu_", "qcom_iommu_util"),
    ("qcom_va_md_", "qcom_va_minidump"),
    ("qcom_register_ssr_", "rproc_qcom_common"),
    ("qcom_unregister_ssr_", "rproc_qcom_common"),
)


def main():
    kout_symvers = Path(sys.argv[1])
    stock_abi = json.loads(Path(sys.argv[2]).read_text())
    vendor_exports = json.loads(Path(sys.argv[3]).read_text())
    out_vendor = Path(sys.argv[4])

    stock_crcs = stock_abi["modversions"]

    # 1. Write vendor.symvers from vendor_exports.json (exact stock vendor module CRCs)
    vendor_syms = set()
    vendor_lines = []
    for mod in ("cfg80211", "cnss2", "ipam", "cnss_utils", "cnss_nl", "cnss_prealloc"):
        for sym, crc in sorted(vendor_exports.get(mod, {}).items()):
            vendor_syms.add(sym)
            vendor_lines.append(f"{crc}\t{sym}\t{mod}\tEXPORT_SYMBOL\t\n")

    # 2. Update KOUT/Module.symvers in place with exact stock vmlinux CRCs
    kout_lines = []
    seen_kout = set()
    overridden = 0
    for line in kout_symvers.read_text().splitlines():
        parts = line.split("\t")
        if len(parts) >= 4:
            crc, sym, mod, exp = parts[0], parts[1], parts[2], parts[3]
            ns = parts[4] if len(parts) > 4 else ""
            seen_kout.add(sym)
            if sym in stock_crcs and sym not in vendor_syms:
                if crc != stock_crcs[sym]:
                    overridden += 1
                crc = stock_crcs[sym]
            kout_lines.append(f"{crc}\t{sym}\t{mod}\t{exp}\t{ns}\n")
        else:
            kout_lines.append(line + "\n")

    # 3. Add remaining stock vendor symbols (qmi_helpers, qcom_iommu_util, qcom_va_minidump, rproc_qcom_common)
    extra_vendor = 0
    for sym, crc in sorted(stock_crcs.items()):
        if sym in vendor_syms or sym in seen_kout:
            continue
        for prefix, mod in VENDOR_PREFIX_MAP:
            if sym.startswith(prefix):
                vendor_syms.add(sym)
                vendor_lines.append(f"{crc}\t{sym}\t{mod}\tEXPORT_SYMBOL\t\n")
                extra_vendor += 1
                break

    kout_symvers.write_text("".join(kout_lines))
    out_vendor.write_text("".join(vendor_lines))
    print(
        f"nezha_stock_symvers: overridden_vmlinux={overridden} "
        f"vendor_exports={len(vendor_lines) - extra_vendor} extra_vendor={extra_vendor}"
    )


if __name__ == "__main__":
    main()
