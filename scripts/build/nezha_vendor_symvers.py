#!/usr/bin/env python3
"""Turn artifacts/nezha-stock/vendor_exports.json into a Module.symvers fragment (KBUILD_EXTRA_SYMBOLS).
usage: nezha_vendor_symvers.py vendor_exports.json OUT module [module...]
Only the named modules are emitted (e.g. cnss2 ipam: vendor modules that cannot be built here)."""
import json, sys
src, out, *mods = sys.argv[1:]
d = json.load(open(src))
with open(out, "w") as f:
    for m in mods:
        for sym, crc in sorted(d[m].items()):
            f.write(f"{crc}\t{sym}\t{m}\tEXPORT_SYMBOL\t\n")
