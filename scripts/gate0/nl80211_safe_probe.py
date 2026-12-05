#!/usr/bin/env python3
"""Safe step-by-step Gate 0 nl80211 probe for qca_cld3_peach_v2 (WCN7851).

Never calls NEW_INTERFACE (which triggers +PANIC_ON_BUG in stock driver).
Tests read-only GET_INTERFACE first, then optionally:
  --mode list    : list existing nl80211 interfaces (wlan0, p2p0, wifi-aware0)
  --mode action  : transmit Apple 00:17:f2 AWDL PSF Action frames via NL80211_CMD_FRAME
  --mode data    : transmit unassociated 0x0088 QoS Data frames via NL80211_CMD_FRAME
"""

import argparse
import errno
import socket
import struct
import sys
import time

NETLINK_GENERIC = 16
NLM_F_REQUEST = 0x01
NLM_F_ACK = 0x04
NLM_F_DUMP = 0x300
NLMSG_ERROR = 2
NLMSG_DONE = 3

GENL_ID_CTRL = 0x10
CTRL_CMD_GETFAMILY = 3
CTRL_ATTR_FAMILY_ID = 1
CTRL_ATTR_FAMILY_NAME = 2

NL80211_CMD_GET_INTERFACE = 5
NL80211_CMD_FRAME = 59

NL80211_ATTR_WIPHY = 1
NL80211_ATTR_IFINDEX = 3
NL80211_ATTR_IFNAME = 4
NL80211_ATTR_IFTYPE = 5
NL80211_ATTR_MAC = 6
NL80211_ATTR_WIPHY_FREQ = 38
NL80211_ATTR_FRAME = 51
NL80211_ATTR_DURATION = 87
NL80211_ATTR_OFFCHANNEL_TX_OK = 108
NL80211_ATTR_DONT_WAIT_FOR_ACK = 142
NL80211_ATTR_WDEV = 153

AWDL_BSSID = bytes([0x00, 0x25, 0x00, 0xFF, 0x94, 0x73])
BCAST_MAC = bytes([0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF])


def nla_align(n: int) -> int:
    return (n + 3) & ~3


def nla(attr_type: int, payload: bytes) -> bytes:
    length = 4 + len(payload)
    pad = nla_align(length) - length
    return struct.pack("HH", length, attr_type) + payload + (b"\x00" * pad)


def nla_u32(attr_type: int, val: int) -> bytes:
    return nla(attr_type, struct.pack("I", val))


def nla_u64(attr_type: int, val: int) -> bytes:
    return nla(attr_type, struct.pack("Q", val))


def nla_str(attr_type: int, s: str) -> bytes:
    return nla(attr_type, s.encode("ascii") + b"\x00")


def nla_flag(attr_type: int) -> bytes:
    return nla(attr_type, b"")


def parse_attrs(data: bytes) -> dict:
    attrs = {}
    off = 0
    while off + 4 <= len(data):
        length, attr_type = struct.unpack_from("HH", data, off)
        if length < 4 or off + length > len(data):
            break
        attrs[attr_type & 0x3FFF] = data[off + 4 : off + length]
        off += nla_align(length)
    return attrs


class Nl80211:
    def __init__(self):
        self.sock = socket.socket(socket.AF_NETLINK, socket.SOCK_RAW, NETLINK_GENERIC)
        self.sock.bind((0, 0))
        self.sock.settimeout(3.0)
        self.seq = 1
        self.family_id = self._resolve_family("nl80211")

    def _next_seq(self) -> int:
        s = self.seq
        self.seq += 1
        return s

    def request(self, family: int, cmd: int, attrs: bytes = b"", dump: bool = False):
        seq = self._next_seq()
        genl_hdr = struct.pack("BBH", cmd, 1, 0)
        payload = genl_hdr + attrs
        flags = NLM_F_REQUEST | (NLM_F_DUMP if dump else NLM_F_ACK)
        nl_len = 16 + len(payload)
        nl_hdr = struct.pack("IHHII", nl_len, family, flags, seq, 0)
        self.sock.send(nl_hdr + payload)

        replies = []
        while True:
            buf = self.sock.recv(65536)
            off = 0
            while off + 16 <= len(buf):
                mlen, mtype, mflags, mseq, mpid = struct.unpack_from("IHHII", buf, off)
                body = buf[off + 16 : off + mlen]
                off += nla_align(mlen)
                if mtype == NLMSG_ERROR:
                    err = struct.unpack_from("i", body, 0)[0]
                    return (-err if err < 0 else 0), replies
                if mtype == NLMSG_DONE:
                    return 0, replies
                if len(body) >= 4:
                    rcmd, rver = struct.unpack_from("BB", body, 0)
                    replies.append((rcmd, parse_attrs(body[4:])))

    def _resolve_family(self, name: str) -> int:
        err, replies = self.request(GENL_ID_CTRL, CTRL_CMD_GETFAMILY, nla_str(CTRL_ATTR_FAMILY_NAME, name))
        if err != 0 or not replies:
            raise RuntimeError(f"Failed to resolve genl family {name}: err={err}")
        return struct.unpack("H", replies[0][1][CTRL_ATTR_FAMILY_ID])[0]

    def list_interfaces(self):
        err, replies = self.request(self.family_id, NL80211_CMD_GET_INTERFACE, dump=True)
        if err != 0:
            raise RuntimeError(f"GET_INTERFACE failed: {errno.errorcode.get(err, err)}")
        ifaces = []
        for _, attrs in replies:
            ifaces.append({
                "wiphy": struct.unpack("I", attrs[NL80211_ATTR_WIPHY])[0] if NL80211_ATTR_WIPHY in attrs else None,
                "ifindex": struct.unpack("I", attrs[NL80211_ATTR_IFINDEX])[0] if NL80211_ATTR_IFINDEX in attrs else None,
                "wdev": struct.unpack("Q", attrs[NL80211_ATTR_WDEV])[0] if NL80211_ATTR_WDEV in attrs else None,
                "ifname": attrs[NL80211_ATTR_IFNAME].rstrip(b"\x00").decode("ascii", "replace") if NL80211_ATTR_IFNAME in attrs else "",
                "iftype": struct.unpack("I", attrs[NL80211_ATTR_IFTYPE])[0] if NL80211_ATTR_IFTYPE in attrs else None,
                "mac": attrs[NL80211_ATTR_MAC] if NL80211_ATTR_MAC in attrs else None,
                "freq": struct.unpack("I", attrs[NL80211_ATTR_WIPHY_FREQ])[0] if NL80211_ATTR_WIPHY_FREQ in attrs else None,
            })
        return ifaces

    def send_frame(self, ifindex: int = None, wdev: int = None, freq: int = 5220, frame: bytes = b"", wait_ms: int = 0, offchan: bool = True, no_ack: bool = True):
        attrs = b""
        if wdev is not None:
            attrs += nla_u64(NL80211_ATTR_WDEV, wdev)
        elif ifindex is not None:
            attrs += nla_u32(NL80211_ATTR_IFINDEX, ifindex)
        attrs += nla_u32(NL80211_ATTR_WIPHY_FREQ, freq)
        attrs += nla(NL80211_ATTR_FRAME, frame)
        if wait_ms > 0:
            attrs += nla_u32(NL80211_ATTR_DURATION, wait_ms)
        if offchan:
            attrs += nla_flag(NL80211_ATTR_OFFCHANNEL_TX_OK)
        if no_ack:
            attrs += nla_flag(NL80211_ATTR_DONT_WAIT_FOR_ACK)
        return self.request(self.family_id, NL80211_CMD_FRAME, attrs)


def build_awdl_action_psf(src_mac: bytes, seq_num: int = 1, master_chan: int = 6) -> bytes:
    """Build an exact Apple/Broadcom-validated 00:17:f2 AWDL Periodic Sync Frame (Variant E)."""
    fc = 0x00D0
    dur = 0
    seq_ctrl = (seq_num & 0x0FFF) << 4
    hdr = struct.pack("<HH6s6s6sH", fc, dur, BCAST_MAC, src_mac, AWDL_BSSID, seq_ctrl)
    ts = int(time.monotonic() * 1e6) & 0xFFFFFFFF
    def tlv(t: int, body: bytes) -> bytes:
        return bytes([t]) + struct.pack("<H", len(body)) + body
    chflags = {6: 0x2B, 44: 0x1D, 149: 0x1D, 0: 0x00}
    slots = [44, 44, 149, 0, 0, 0, 0, 44, 6, 44, 149, 44, 0, 0, 0, 44]
    chanseq = bytes([15, 1, 0, 3]) + struct.pack("<H", 0xFFFF) + b"".join(
        bytes([chflags[c], c]) for c in slots
    )
    sync_params = (
        struct.pack("<BHBBHHH", 6, 0, 6, 0, 16, 110, 0x1000)
        + struct.pack("<HHH", 16, 16, 0)
        + bytes([3, 3, 3, 3])
        + src_mac
        + bytes([4, 0])
        + struct.pack("<HH", 0, 0)
        + chanseq
        + b"\x00\x00"
    )
    election_v1 = struct.pack("<BHBB", 0, 0, 0, 0) + src_mac + struct.pack("<II", 510, 510) + b"\x00\x00"
    service = bytes.fromhex("0000008800b02008000120020441")
    election_v2 = src_mac + src_mac + struct.pack("<IIIIIII", 10, 0, 510, 510, 0, 0, 10)
    dp_head = bytes.fromhex("239f43410007000000000000000000")
    dp_tail = bytes.fromhex("0400000000007d190000320e00000000000048720000f6240000")
    datapath = dp_head + src_mac + dp_tail
    htcap = bytes.fromhex("00006f881bffff00000000000000009600010000")
    vhtcap = bytes.fromhex("bf0c76f0b113faff0000faff0020")
    version = bytes([0x10, 0x08])
    tlv33 = bytes.fromhex("0100000005860100000000000000")
    awdl_body = (
        struct.pack("<BBBBII", 8, 0x10, 0, 0, ts, ts)
        + tlv(4, sync_params)
        + tlv(18, chanseq + b"\x00\x00\x00")
        + tlv(5, election_v1)
        + tlv(6, service)
        + tlv(24, election_v2)
        + tlv(12, datapath)
        + tlv(7, htcap)
        + tlv(17, vhtcap)
        + tlv(21, version)
        + tlv(33, tlv33)
    )
    return hdr + bytes([127, 0x00, 0x17, 0xF2]) + awdl_body


def build_awdl_qos_data(src_mac: bytes, dst_mac: bytes, seq_num: int = 2) -> bytes:
    fc = 0x0088
    dur = 0
    seq_ctrl = (seq_num & 0x0FFF) << 4
    qos_ctrl = 0x0000
    hdr = struct.pack("<HH6s6s6sHH", fc, dur, dst_mac, src_mac, AWDL_BSSID, seq_ctrl, qos_ctrl)
    llc_snap = bytes([0xAA, 0xAA, 0x03, 0x00, 0x17, 0xF2, 0x08, 0x00])
    awdl_data = struct.pack("<BBHHBB", 0x03, 0x04, seq_num, 0x0000, 0x86, 0xDD)
    payload = b"GATE0-DATA"
    src_ip = bytes([0xFE, 0x80] + [0] * 13 + [1])
    dst_ip = bytes([0xFF, 0x02] + [0] * 13 + [1])
    ipv6 = struct.pack("!IHBB16s16s", 0x60000000, len(payload), 59, 64, src_ip, dst_ip)
    return hdr + llc_snap + awdl_data + ipv6 + payload


def fmt_err(err: int) -> str:
    return "OK (0)" if err == 0 else f"ERR {err} ({errno.errorcode.get(err, 'UNKNOWN')})"


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--iface", default="wlan0")
    ap.add_argument("--freqs", default="5220,5745,2437")
    ap.add_argument("--count", type=int, default=20)
    ap.add_argument("--mode", choices=["list", "action", "data"], default="list")
    ap.add_argument("--dst", default="ff:ff:ff:ff:ff:ff")
    ap.add_argument("--wait-ms", type=int, default=0)
    ap.add_argument("--use-wdev", action="store_true")
    args = ap.parse_args()

    nl = Nl80211()
    ifaces = nl.list_interfaces()
    print("=== Current nl80211 interfaces ===")
    target = None
    for i in ifaces:
        mac_s = ":".join(f"{b:02x}" for b in i["mac"]) if i["mac"] else "none"
        print(f"  wiphy={i['wiphy']} ifindex={i['ifindex']} wdev={i['wdev']} name={i['ifname']!r} type={i['iftype']} mac={mac_s} freq={i['freq']}")
        if i["ifname"] == args.iface:
            target = i

    if args.mode == "list":
        return

    if not target:
        print(f"ERROR: interface {args.iface!r} not found", file=sys.stderr)
        sys.exit(1)

    src_mac = target["mac"]
    dst_mac = bytes(int(x, 16) for x in args.dst.split(":"))
    freqs = [int(x) for x in args.freqs.split(",") if x.strip()]

    print(f"\n=== Mode={args.mode} on {args.iface} (ifindex={target['ifindex']} mac={':'.join(f'{b:02x}' for b in src_mac)}) ===")
    for freq in freqs:
        ok = 0
        last_err = 0
        for n in range(args.count):
            if args.mode == "action":
                frame = build_awdl_action_psf(src_mac, seq_num=100 + n)
            else:
                frame = build_awdl_qos_data(src_mac, dst_mac, seq_num=200 + n)
            e, _ = nl.send_frame(
                ifindex=None if args.use_wdev else target["ifindex"],
                wdev=target["wdev"] if args.use_wdev else None,
                freq=freq,
                frame=frame,
                wait_ms=args.wait_ms,
                offchan=True,
                no_ack=True,
            )
            last_err = e
            if e == 0:
                ok += 1
            time.sleep(0.04)
        print(f"  freq={freq} MHz | {args.mode}: {ok}/{args.count} ({fmt_err(last_err)})")


if __name__ == "__main__":
    main()
