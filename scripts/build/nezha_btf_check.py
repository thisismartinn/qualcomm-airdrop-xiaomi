#!/usr/bin/env python3
"""Compare struct sizes and named-member bit offsets between the device's
device_btf_layouts.json and a built vmlinux (via pahole DWARF).

Usage:
    nezha_btf_check.py <device_btf_layouts.json> <vmlinux> [--out report.json]
"""
import argparse
import json
import re
import shutil
import subprocess
import sys
from pathlib import Path

# Matches pahole member lines at top level (single tab indent) with offset comment:
#   type name; /*   120     8 */
#   type name:4; /*   120: 0   4 */
#   int (*fn)(...); /*   120     8 */
COMMENT_RE = re.compile(r"/\*\s*(\d+)(?::\s*(\d+))?\s+\d+\s*\*/\s*$")
SIZE_RE = re.compile(r"/\*\s*size:\s*(\d+),")
FN_PTR_RE = re.compile(r"\(\s*\*\s*([A-Za-z_][A-Za-z0-9_]*)\s*\)")
IDENT_RE = re.compile(r"([A-Za-z_][A-Za-z0-9_]*)\s*(?:\[[^\]]*\])*\s*(?::\s*\d+\s*)?;\s*$")


def parse_pahole_struct(vmlinux: Path, name: str):
    res = subprocess.run(
        ["pahole", "-C", name, str(vmlinux)],
        capture_output=True, text=True, timeout=120,
    )
    if res.returncode != 0 or not res.stdout.strip():
        return None
    size = None
    members = {}
    depth = 0
    in_struct = False
    for line in res.stdout.splitlines():
        if not in_struct:
            if re.match(rf"^struct\s+{re.escape(name)}\s*\{{", line):
                in_struct = True
                depth = 1
            continue
        sm = SIZE_RE.search(line)
        if sm and depth <= 1:
            size = int(sm.group(1))
        if depth == 1:
            cm = COMMENT_RE.search(line)
            if cm:
                byte_off = int(cm.group(1))
                bit_in_byte = int(cm.group(2)) if cm.group(2) is not None else 0
                bit_off = byte_off * 8 + bit_in_byte
                decl = line[:cm.start()].strip()
                fm = FN_PTR_RE.search(decl)
                if fm:
                    mname = fm.group(1)
                else:
                    im = IDENT_RE.search(decl)
                    mname = im.group(1) if im else None
                if mname and mname not in members:
                    members[mname] = bit_off
        depth += line.count("{") - line.count("}")
        if depth <= 0:
            break
    return {"size": size, "members_bit_offset": members} if size is not None else None


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("device_btf_json", type=Path)
    ap.add_argument("vmlinux", type=Path)
    ap.add_argument("--out", type=Path)
    args = ap.parse_args()

    if not shutil.which("pahole"):
        print("ERROR: pahole not installed", file=sys.stderr)
        sys.exit(2)

    dev = json.loads(args.device_btf_json.read_text())
    report = {
        "device_btf_json": str(args.device_btf_json),
        "vmlinux": str(args.vmlinux),
        "structs_checked": 0,
        "members_compared": 0,
        "size_mismatches": {},
        "offset_mismatches": {},
        "missing_in_vmlinux": [],
        "per_struct": {},
    }

    for sname, dinfo in sorted(dev.items()):
        binfo = parse_pahole_struct(args.vmlinux, sname)
        if not binfo:
            report["missing_in_vmlinux"].append(sname)
            continue
        report["structs_checked"] += 1
        dsize, bsize = dinfo["size"], binfo["size"]
        if dsize != bsize:
            report["size_mismatches"][sname] = {"device": dsize, "built": bsize}
        dm = dinfo["members_bit_offset"]
        bm = binfo["members_bit_offset"]
        common = sorted(set(dm) & set(bm))
        mism = {}
        for m in common:
            if dm[m] != bm[m]:
                mism[m] = {"device_bit": dm[m], "built_bit": bm[m]}
        report["members_compared"] += len(common)
        if mism:
            report["offset_mismatches"][sname] = mism
        report["per_struct"][sname] = {
            "size_match": dsize == bsize,
            "device_size": dsize,
            "built_size": bsize,
            "members_compared": len(common),
            "offset_mismatches": len(mism),
        }

    report["all_offsets_match"] = (
        report["structs_checked"] > 0
        and not report["size_mismatches"]
        and not report["offset_mismatches"]
    )
    txt = json.dumps(report, indent=2)
    if args.out:
        args.out.write_text(txt + "\n")
    print(
        f"BTF_LAYOUT_CHECK: all_offsets_match={report['all_offsets_match']} "
        f"structs={report['structs_checked']} members_compared={report['members_compared']} "
        f"size_mismatches={len(report['size_mismatches'])} offset_mismatches={len(report['offset_mismatches'])}"
    )
    if report["size_mismatches"]:
        print("SIZE_MISMATCHES:", json.dumps(report["size_mismatches"]))
    if report["offset_mismatches"]:
        print("OFFSET_MISMATCHES:", json.dumps(report["offset_mismatches"]))
    sys.exit(0 if report["all_offsets_match"] else 1)


if __name__ == "__main__":
    main()
