#!/usr/bin/env python3
"""Dump a .ko's modversion CRCs / ABI-relevant facts (and the build kernel's key struct sizes) as JSON,
or diff two such dumps.  Works on any arm64 .ko, including the stock qca_cld3_peach_v2.ko, so the same
command can be run on the phone's stock module locally:

    python3 nezha_abi_dump.py stock/qca_cld3_peach_v2.ko --out stock.abi.json
    python3 nezha_abi_dump.py --diff stock.abi.json built.abi.json

Everything under "build_kernel_structs" comes from the *build* kernel's DWARF (pahole on vmlinux), not
from the device, and is only meaningful when compared with the same numbers taken from the device's
kernel/module.  Nothing in this file is proof that the .ko matches the device.
"""
import argparse
import json
import shutil
import subprocess
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
from verify_ko_abi import parse_ko  # noqa: E402

KEY_STRUCTS = [
    "cfg80211_ops", "net_device_ops", "ethtool_ops", "header_ops", "wiphy", "wireless_dev",
    "net_device", "sk_buff", "ieee80211_channel", "ieee80211_supported_band", "cfg80211_chan_def",
    "station_info", "cfg80211_scan_request", "cfg80211_bss", "wiphy_iftype_ext_capab",
    "ieee80211_sta_he_cap", "ieee80211_sta_eht_cap", "cfg80211_mgmt_tx_params", "vif_params",
    "regulatory_request", "ieee80211_regdomain", "rtnl_link_ops", "napi_struct", "device",
    "pci_dev", "module", "timer_list", "work_struct", "delayed_work", "kobject", "attribute_group",
]
OPS_SYMBOLS = ["wlan_hdd_cfg80211_ops", "wlan_drv_ops", "pld_pcie_ops"]


def pahole_sizes(binary: Path, structs):
    if not shutil.which("pahole"):
        return {"_error": "pahole not installed"}
    out = {}
    try:
        txt = subprocess.run(["pahole", "-s", str(binary)], capture_output=True, text=True, timeout=600).stdout
    except Exception as e:  # noqa: BLE001
        return {"_error": str(e)}
    want = set(structs)
    for line in txt.splitlines():
        parts = line.split()
        if len(parts) >= 2 and parts[0] in want and parts[0] not in out:
            out[parts[0]] = int(parts[1])
    missing = sorted(want - set(out))
    if not out:
        out["_error"] = "no DWARF/BTF struct data in binary"
    elif missing:
        out["_missing"] = missing
    return out


def dump(args):
    ko = Path(args.ko)
    info = parse_ko(ko)
    doc = {
        "schema": 1,
        "file": ko.name,
        "sha256": info["sha256"],
        "file_size": info["file_size"],
        "vermagic": info["vermagic"],
        "name": info["name"],
        "depends": info["depends"],
        "compiler_comment": info["comment"],
        "this_module_size": info["this_module_size"],
        "this_module_name_offset": info["this_module_name_offset"],
        "ops_object_sizes": info["symbol_sizes"],
        "ops_symbols_checked": OPS_SYMBOLS,
        "versions_count": info["versions_count"],
        "modversions": dict(sorted(info["versions"].items())),
        "undefined_symbol_count": info["undefined_count"],
        "cfi_external_undefined": info["cfi_undefined"],
        "signature_trailer_present": info["signature_trailer_present"],
    }
    # modinfo fields that identify the driver
    data = ko.read_bytes()
    for key in (b"version=", b"srcversion=", b"license=", b"description="):
        i = data.find(b"\0" + key)
        if i >= 0:
            v = data[i + 1:].split(b"\0", 1)[0].decode(errors="replace")
            doc.setdefault("modinfo", {})[key.decode().rstrip("=")] = v.split("=", 1)[1]
    if args.debug_ko:
        doc["module_dwarf_struct_sizes"] = pahole_sizes(Path(args.debug_ko), KEY_STRUCTS)
    if args.kernel_out:
        vml = Path(args.kernel_out) / "vmlinux"
        doc["build_kernel_structs"] = {
            "source": f"pahole {vml} (BUILD kernel; UNVERIFIED against device kernel)",
            "sizes": pahole_sizes(vml, KEY_STRUCTS) if vml.exists() else {"_error": "vmlinux missing"},
        }
        rel = Path(args.kernel_out) / "include/config/kernel.release"
        if rel.exists():
            doc["build_kernel_release"] = rel.read_text().strip()
    doc["verification"] = {
        "status": "UNVERIFIED against device",
        "how_to_verify": "run this script on the stock qca_cld3_peach_v2.ko, then "
                         "nezha_abi_dump.py --diff stock.abi.json built.abi.json",
    }
    return doc


def diff(a_path, b_path):
    a, b = (json.loads(Path(p).read_text()) for p in (a_path, b_path))
    av, bv = a["modversions"], b["modversions"]
    res = {
        "a": a_path, "b": b_path,
        "vermagic": {"a": a["vermagic"], "b": b["vermagic"], "match": a["vermagic"] == b["vermagic"]},
        "this_module_size": {"a": a["this_module_size"], "b": b["this_module_size"]},
        "ops_object_sizes": {"a": a["ops_object_sizes"], "b": b["ops_object_sizes"],
                             "match": a["ops_object_sizes"] == b["ops_object_sizes"]},
        "crc_mismatch": {k: {"a": av[k], "b": bv[k]} for k in av if k in bv and av[k] != bv[k]},
        "only_in_a": sorted(set(av) - set(bv)),
        "only_in_b": sorted(set(bv) - set(av)),
    }
    res["crc_mismatch_count"] = len(res["crc_mismatch"])
    res["abi_compatible_by_these_checks"] = (
        res["vermagic"]["match"] and res["ops_object_sizes"]["match"] and not res["crc_mismatch"]
    )
    return res


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("ko", nargs="?")
    ap.add_argument("--out")
    ap.add_argument("--kernel-out", help="kernel O= dir; adds struct sizes from its vmlinux DWARF")
    ap.add_argument("--debug-ko", help="unstripped .ko for module DWARF struct sizes")
    ap.add_argument("--diff", nargs=2, metavar=("A.json", "B.json"))
    args = ap.parse_args()
    doc = diff(*args.diff) if args.diff else dump(args)
    text = json.dumps(doc, indent=2, sort_keys=False) + "\n"
    if args.out:
        Path(args.out).write_text(text)
    else:
        print(text, end="")


if __name__ == "__main__":
    main()
