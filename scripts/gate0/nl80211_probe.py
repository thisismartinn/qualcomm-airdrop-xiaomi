#!/usr/bin/env python3
"""Gate 0 nl80211 Firmware Feasibility Probe for qca_cld3_peach_v2 (WCN7851).

Pure Python 3 standard library (AF_NETLINK / Generic Netlink / nl80211).
Zero external dependencies — runs directly on Android (via chroot/NixOS python3)
or any Linux ARM64/x86_64 host.

Probes:
  (0a) NL80211_CMD_FRAME TX of Apple 00:17:f2 AWDL Vendor-Specific Action (PSF)
       on channels 6 (2437), 44 (5220), 149 (5745) using wlan0 / p2p0 / NAN / monitor.
  (0b) NL80211_CMD_NEW_INTERFACE creation concurrent with wlan0 STA:
       P2P_CLIENT, P2P_DEVICE, NAN, ADHOC (IBSS), MONITOR.
  (0c) NL80211_CMD_FRAME TX of unassociated AWDL QoS Data frame
       (FC=0x0088, BSSID=00:25:00:ff:94:73, LLC/SNAP aa:aa:03:00:17:f2:08:00).
"""

import argparse
import errno
import os
import socket
import struct
import sys
import time

# Netlink constants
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

# nl80211 commands
NL80211_CMD_GET_WIPHY = 1
NL80211_CMD_GET_INTERFACE = 5
NL80211_CMD_NEW_INTERFACE = 7
NL80211_CMD_DEL_INTERFACE = 8
NL80211_CMD_REMAIN_ON_CHANNEL = 55
NL80211_CMD_FRAME = 59

# nl80211 attributes
NL80211_ATTR_WIPHY = 1
NL80211_ATTR_IFINDEX = 3
NL80211_ATTR_IFNAME = 4
NL80211_ATTR_IFTYPE = 5
NL80211_ATTR_MAC = 6
NL80211_ATTR_WIPHY_FREQ = 38
NL80211_ATTR_FRAME = 51
NL80211_ATTR_DURATION = 87
NL80211_ATTR_COOKIE = 88
NL80211_ATTR_OFFCHANNEL_TX_OK = 108
NL80211_ATTR_DONT_WAIT_FOR_ACK = 142
NL80211_ATTR_WDEV = 153

# nl80211 iftypes
IFTYPES = {
    "adhoc": 1,
    "station": 2,
    "ap": 3,
    "monitor": 6,
    "p2p_client": 8,
    "p2p_go": 9,
    "p2p_device": 10,
    "ocb": 11,
    "nan": 12,
}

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
                    if err == 0:
                        return 0, replies
                    return -err, replies
                if mtype == NLMSG_DONE:
                    return 0, replies
                if len(body) >= 4:
                    rcmd, rver = struct.unpack_from("BB", body, 0)
                    replies.append((rcmd, parse_attrs(body[4:])))
                    if not dump and not (mflags & 0x02):  # NLM_F_MULTI
                        # Wait for ACK if NLM_F_ACK was requested
                        pass

    def _resolve_family(self, name: str) -> int:
        err, replies = self.request(GENL_ID_CTRL, CTRL_CMD_GETFAMILY, nla_str(CTRL_ATTR_FAMILY_NAME, name))
        if err != 0 or not replies:
            raise RuntimeError(f"Failed to resolve genl family {name}: err={err}")
        fid = struct.unpack("H", replies[0][1][CTRL_ATTR_FAMILY_ID])[0]
        return fid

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

    def new_interface(self, wiphy: int, name: str, iftype: int):
        attrs = nla_u32(NL80211_ATTR_WIPHY, wiphy) + nla_str(NL80211_ATTR_IFNAME, name) + nla_u32(NL80211_ATTR_IFTYPE, iftype)
        return self.request(self.family_id, NL80211_CMD_NEW_INTERFACE, attrs)

    def del_interface(self, ifindex: int = None, wdev: int = None):
        attrs = b""
        if ifindex is not None:
            attrs += nla_u32(NL80211_ATTR_IFINDEX, ifindex)
        elif wdev is not None:
            attrs += nla_u64(NL80211_ATTR_WDEV, wdev)
        return self.request(self.family_id, NL80211_CMD_DEL_INTERFACE, attrs)

    def send_frame(self, ifindex: int, freq: int, frame: bytes, wait_ms: int = 0, offchan: bool = True, no_ack: bool = True, wdev: int = None):
        attrs = b""
        if ifindex is not None:
            attrs += nla_u32(NL80211_ATTR_IFINDEX, ifindex)
        elif wdev is not None:
            attrs += nla_u64(NL80211_ATTR_WDEV, wdev)
        attrs += nla_u32(NL80211_ATTR_WIPHY_FREQ, freq)
        attrs += nla(NL80211_ATTR_FRAME, frame)
        if wait_ms > 0:
            attrs += nla_u32(NL80211_ATTR_DURATION, wait_ms)
        if offchan:
            attrs += nla_flag(NL80211_ATTR_OFFCHANNEL_TX_OK)
        if no_ack:
            attrs += nla_flag(NL80211_ATTR_DONT_WAIT_FOR_ACK)
        return self.request(self.family_id, NL80211_CMD_FRAME, attrs)


def build_awdl_action_psf(src_mac: bytes, seq_num: int = 1) -> bytes:
    """Build a minimal valid Apple 00:17:f2 AWDL Periodic Sync Frame (Action)."""
    # 802.11 Management Action header (24 bytes): FC=0x00d0 (Action, no DS)
    fc = 0x00D0
    dur = 0
    seq_ctrl = (seq_num & 0x0FFF) << 4
    hdr = struct.pack("<HH6s6s6sH", fc, dur, BCAST_MAC, src_mac, AWDL_BSSID, seq_ctrl)
    # Action body: Category=127 (Vendor-Specific), OUI=00:17:f2, Type=0x08 (AWDL)
    # AWDL Header: version=0x10, subtype=0x00 (PSF), reserved=0, phy_time(4), target_time(4)
    ts = int(time.monotonic() * 1e6) & 0xFFFFFFFF
    awdl_hdr = struct.pack("<B3sBBBHII", 127, b"\x00\x17\xf2", 0x08, 0x10, 0x00, 0, ts, ts)
    # Version TLV (type=21, len=2, version=0x34, devclass=0x01) + recognizable marker in ARPA TLV (type=16)
    marker = b"GATE0"
    arpa_val = bytes([0x03, len(marker)]) + marker
    tlvs = (
        struct.pack("<BHBB", 21, 2, 0x34, 0x01)
        + struct.pack("<BH", 16, len(arpa_val))
        + arpa_val
    )
    return hdr + awdl_hdr + tlvs


def build_awdl_qos_data(src_mac: bytes, dst_mac: bytes, seq_num: int = 2) -> bytes:
    """Build an unassociated 802.11 QoS Data frame carrying Apple AWDL LLC/SNAP + IPv6 probe."""
    # FC=0x0088 (QoS Data, no DS, unprotected)
    fc = 0x0088
    dur = 0
    seq_ctrl = (seq_num & 0x0FFF) << 4
    qos_ctrl = 0x0000
    hdr = struct.pack("<HH6s6s6sHH", fc, dur, dst_mac, src_mac, AWDL_BSSID, seq_ctrl, qos_ctrl)
    # LLC/SNAP Apple AWDL (8B) + AWDL data hdr (8B: 03 04 seq_le 00 00 86 dd) + 40B dummy IPv6 header + marker
    llc_snap = bytes([0xAA, 0xAA, 0x03, 0x00, 0x17, 0xF2, 0x08, 0x00])
    awdl_data = struct.pack("<BBHHBB", 0x03, 0x04, seq_num, 0x0000, 0x86, 0xDD)
    payload = b"GATE0-DATA-PROBE"
    # Minimal IPv6 header (40B): v6, next=59 (No Next Header), hop=64, fe80::1 -> ff02::1
    src_ip = bytes([0xFE, 0x80] + [0] * 13 + [1])
    dst_ip = bytes([0xFF, 0x02] + [0] * 13 + [1])
    ipv6 = struct.pack("!IHBB16s16s", 0x60000000, len(payload), 59, 64, src_ip, dst_ip)
    return hdr + llc_snap + awdl_data + ipv6 + payload


def fmt_err(err: int) -> str:
    if err == 0:
        return "OK (0)"
    return f"ERR {err} ({errno.errorcode.get(err, 'UNKNOWN')})"


def main():
    ap = argparse.ArgumentParser(description="Gate 0 nl80211 probe for qca_cld3_peach_v2")
    ap.add_argument("--iface", default="wlan0", help="Primary STA interface (default: wlan0)")
    ap.add_argument("--freqs", default="2437,5220,5745", help="Comma-separated frequencies in MHz")
    ap.add_argument("--count", type=int, default=5, help="Frames per burst")
    ap.add_argument("--probe-vdevs", action="store_true", help="Test concurrent secondary vdev creation")
    ap.add_argument("--probe-tx", action="store_true", help="Test NL80211_CMD_FRAME Action & Data TX")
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

    if not target:
        print(f"ERROR: interface {args.iface!r} not found", file=sys.stderr)
        sys.exit(1)

    wiphy = target["wiphy"]
    freqs = [int(x) for x in args.freqs.split(",") if x.strip()]

    if args.probe_vdevs:
        print("\n=== Gate 0(b): Concurrent Secondary vdev Creation (while wlan0 STA exists) ===")
        for label in ["p2p_client", "p2p_device", "nan", "adhoc", "monitor"]:
            name = f"g0_{label[:8]}"
            err, replies = nl.new_interface(wiphy, name, IFTYPES[label])
            print(f"  NEW_INTERFACE {label:10s} ({name}): {fmt_err(err)}")
            if err == 0 and replies:
                attrs = replies[0][1]
                new_ifidx = struct.unpack("I", attrs[NL80211_ATTR_IFINDEX])[0] if NL80211_ATTR_IFINDEX in attrs else None
                new_wdev = struct.unpack("Q", attrs[NL80211_ATTR_WDEV])[0] if NL80211_ATTR_WDEV in attrs else None
                print(f"    -> created ifindex={new_ifidx} wdev={new_wdev}; cleaning up...")
                derr, _ = nl.del_interface(ifindex=new_ifidx, wdev=new_wdev)
                print(f"    -> DEL_INTERFACE: {fmt_err(derr)}")

    if args.probe_tx:
        src_mac = target["mac"] or bytes([0x02, 0xAA, 0xBB, 0xCC, 0xDD, 0xEE])
        print(f"\n=== Gate 0(a) & 0(c): NL80211_CMD_FRAME TX on {args.iface} (mac={':'.join(f'{b:02x}' for b in src_mac)}) ===")
        for freq in freqs:
            act = build_awdl_action_psf(src_mac, seq_num=100)
            dat = build_awdl_qos_data(src_mac, BCAST_MAC, seq_num=200)
            act_ok = 0
            dat_ok = 0
            last_act_err = 0
            last_dat_err = 0
            for n in range(args.count):
                e1, _ = nl.send_frame(target["ifindex"], freq, act, wait_ms=0, offchan=True, no_ack=True)
                last_act_err = e1
                if e1 == 0:
                    act_ok += 1
                e2, _ = nl.send_frame(target["ifindex"], freq, dat, wait_ms=0, offchan=True, no_ack=True)
                last_dat_err = e2
                if e2 == 0:
                    dat_ok += 1
                time.sleep(0.05)
            print(f"  freq={freq} MHz | 00:17:f2 Action: {act_ok}/{args.count} ({fmt_err(last_act_err)}) | QoS Data 0x0088: {dat_ok}/{args.count} ({fmt_err(last_dat_err)})")


if __name__ == "__main__":
    main()
