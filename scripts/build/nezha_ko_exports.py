#!/usr/bin/env python3
"""Print {symbol: crc} exported by a modversions-enabled arm64 .ko (from .symtab __crc_<sym> symbols; value is the
offset of the u32 CRC inside the __kcrctab section, or an ABS CRC on older toolchains)
as JSON.  Used to take exported CRCs of vendor modules (cfg80211, cnss2, ipam, cnss_*) from the device."""
import json, struct, sys
from pathlib import Path


def exports(path):
    d = Path(path).read_bytes()
    (e_shoff,) = struct.unpack_from("<Q", d, 0x28)
    e_shentsize, e_shnum, e_shstrndx = struct.unpack_from("<HHH", d, 0x3A)
    secs = [struct.unpack_from("<IIQQQQIIQQ", d, e_shoff + i * e_shentsize) for i in range(e_shnum)]
    out = {}
    for s in secs:
        if s[1] != 2:  # SHT_SYMTAB
            continue
        strtab = secs[s[6]]
        st = d[strtab[4]:strtab[4] + strtab[5]]
        raw = d[s[4]:s[4] + s[5]]
        for off in range(0, len(raw), 24):
            name_i, info, other, shndx, value, size = struct.unpack_from("<IBBHQQ", raw, off)
            nm = st[name_i:st.index(b"\0", name_i)].decode()
            if not nm.startswith("__crc_"):
                continue
            if shndx == 0xFFF1:
                out[nm[6:]] = f"0x{value & 0xFFFFFFFF:08x}"
            elif shndx < len(secs) and secs[shndx][1] == 1:
                (crc,) = struct.unpack_from("<I", d, secs[shndx][4] + value)
                out[nm[6:]] = f"0x{crc:08x}"
    return out


if __name__ == "__main__":
    res = {Path(p).stem: dict(sorted(exports(p).items())) for p in sys.argv[1:]}
    print(json.dumps(res, indent=1))
